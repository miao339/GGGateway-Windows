package com.gggateway.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.StringWriter
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StorageCompatibilityTest {
    @Test fun unknownStoredEnumAndMissingFieldPreservePreferencesAndHistory() {
        val state = gatewayJson.decodeFromString<GatewayPreferences>("""
            {"config":{"apiKey":"gemini-fixture","routing":"NEW","appearance":"NEW","palette":"NEW","port":443},
             "accounts":[{"signedIn":true,"tier":"NEW","cooldowns":{"test":{}},"models":[{"name":"gemini-4-neon","minimumTier":"NEW"}]}]}
        """)
        assertEquals("gemini-fixture", state.config.normalized().apiKey)
        assertEquals(GatewayConfig.DEFAULT_PORT, state.config.normalized().port)
        assertTrue(state.config.compatibleRoutes)
        assertEquals(1025, state.config.copy(port = 1025).normalized().port)
        assertEquals(AccountTier.UNKNOWN, state.accounts.single().tier)
        val model = state.accounts.single().models!!.single()
        assertFalse(model.availableTo(AccountTier.ULTRA))
        assertEquals(AccountTier.UNKNOWN, Catalog.merge(state.accounts).entries.single().requiresTier)
        assertTrue(Catalog.merge(state.accounts).models.isEmpty())
        assertEquals(InvocationStatus.ERROR, gatewayJson.decodeFromString<InvocationRecord>("""{"status":"FUTURE","protocol":"FUTURE"}""").status)
        val legacyRemoved = gatewayJson.decodeFromString<InvocationRecord>("""{"status":"SUCCESS","protocol":"ANTHROPIC","path":"/v1/messages"}""")
        assertEquals(ApiProtocol.DEBUG, legacyRemoved.protocol)
        assertEquals(InvocationStatus.SUCCESS, legacyRemoved.status)
        assertEquals(InvocationStatus.ERROR, gatewayJson.decodeFromString<InvocationRecord>("{}").status)
        assertEquals(LogLevel.INFO, gatewayJson.decodeFromString<RuntimeLog>("""{"id":1,"level":"FUTURE"}""").level)
    }

    @Test fun legacyCachedCatalogModelsDecodeWithConservativeThinkingDefaults() {
        val state = gatewayJson.decodeFromString<GatewayPreferences>("""
            {"accounts":[{"signedIn":true,"models":[
              {"name":"gemini-4-neon","displayName":"Neon"},
              {"name":"gemini-4-carbon","displayName":"Carbon"},
              {"name":"gemini-3-flash-preview","displayName":"Flash 3"},
              {"name":"gemini-2.5-flash","displayName":"Flash 2.5","canDisableThinking":true},
              {"name":"gemini-2.5-pro","displayName":"Pro 2.5"},
              {"name":"gemma-3-27b-it","displayName":"Gemma 3"}
            ]}]}
        """)
        val byName = state.accounts.single().models!!.associateBy { it.name }

        val neon = assertNotNull(byName["gemini-4-neon"])
        assertNull(neon.thinkingLevels)
        assertEquals(listOf("LOW", "MEDIUM", "HIGH", "XHIGH"), neon.effectiveThinkingLevels)
        assertEquals(listOf("-low", "-medium", "-high", "-xhigh"), neon.supportedThinkingVariants().map { it.first })

        val carbon = assertNotNull(byName["gemini-4-carbon"])
        assertEquals(listOf("LOW", "MEDIUM", "HIGH"), carbon.effectiveThinkingLevels)

        val flash3 = assertNotNull(byName["gemini-3-flash-preview"])
        assertEquals(listOf("MINIMAL", "LOW", "MEDIUM", "HIGH"), flash3.effectiveThinkingLevels)

        val flash25 = assertNotNull(byName["gemini-2.5-flash"])
        assertEquals(emptyList(), flash25.effectiveThinkingLevels)
        assertTrue(flash25.supportedThinkingVariants().isEmpty())

        val pro25 = assertNotNull(byName["gemini-2.5-pro"])
        assertTrue(pro25.supportedThinkingVariants().isEmpty())

        val gemma = assertNotNull(byName["gemma-3-27b-it"])
        assertTrue(gemma.supportedThinkingVariants().isEmpty())
    }

    @Test fun rawCaptureRebuildsSidecarWithoutDiscardingExistingUtf8Body() = runBlocking {
        val dir = Files.createTempDirectory("gateway-capture-test").toFile()
        try {
            val id = UUID.randomUUID().toString()
            val raw = dir.resolve("$id.json")
            val sidecar = dir.resolve("$id.summary")
            raw.writeText("""{"summary":{"category":"chat","clientPath":"/v1/messages"},"clientRequestBody":"原始请求🙂"}""")
            sidecar.writeText("{truncated")
            val store = RawTrafficStore(dir) { GatewayConfig(saveCaptures = true) }
            store.load()
            assertEquals(id, store.summaries.value.single().id)
            assertEquals(CaptureCategory.CHAT, store.summaries.value.single().category)
            assertContains(sidecar.readText(), "/v1/messages")
            assertEquals("原始请求🙂", store.detail(id)?.clientRequestBody)

            val largeBody = "emoji🙂\n\"\"\\".repeat(60_000)
            assertEquals(id, store.save(CapturedTraffic(CaptureSummary(id), clientRequestBody = largeBody)))
            assertEquals(largeBody, store.detail(id)?.clientRequestBody)

            val stagedBody = "a".repeat(8191) + "🙂\n引号 \" 与反斜杠 \\"
            stagedBody.byteInputStream().use { store.stageRequest(id, it) }
            assertEquals(id, store.saveStaged(CapturedTraffic(CaptureSummary(id))))
            assertEquals(stagedBody, store.detail(id)?.clientRequestBody)
            assertFalse(dir.resolve("$id.request").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun invocationAppendKeepsCompletedRowAfterTornTail() = runBlocking {
        val dir = Files.createTempDirectory("gateway-invocation-test").toFile()
        try {
            val time = Instant.now()
            val segment = dir.resolve("${QuotaDay.key(time)}-00001.jsonl")
            segment.writeText("""{"id":"partial""")
            val record = InvocationRecord(startedAt = time.toEpochMilli(), status = InvocationStatus.SUCCESS)
            val config = GatewayConfig()
            val store = InvocationStore(dir) { config }
            store.finish(record)
            assertEquals(1, store.savedCount.value)
            val reopened = InvocationStore(dir) { config }
            reopened.prune()
            assertEquals(1, reopened.savedCount.value)
            val recovered = assertNotNull(reopened.detail(record.id))
            assertEquals(InvocationStatus.SUCCESS, recovered.status)
            assertEquals(2, segment.readLines().size)
            reopened.clearCompleted()
            assertEquals(0, reopened.savedCount.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun largeCapturePreviewPreservesUnicodeAndExportsOriginalFromReorderedRecord() = runBlocking {
        val dir = Files.createTempDirectory("gateway-capture-preview").toFile()
        try {
            val id = UUID.randomUUID().toString()
            val prefix = "a".repeat(23_999)
            val body = prefix + "🙂\n\"\\" + "影".repeat(50_000)
            val headers = "Content-Type: application/json"
            dir.resolve("$id.json").writeText("""{"clientRequestHeaders":"$headers","clientRequestBo\u0064y":${value(body)},"summary":{},"clientRawResponse":"回复"}""")
            val store = RawTrafficStore(dir) { GatewayConfig(saveCaptures = true) }
            val preview = assertNotNull(store.preview(id))
            assertTrue(preview.clientRequestTruncated)
            assertEquals(prefix, preview.traffic.clientRequestBody)
            assertEquals("回复", preview.traffic.clientRawResponse)
            val output = StringWriter()
            assertTrue(store.exportClientRequest(id, headers) { output })
            assertEquals("$headers\n\n$body", output.toString())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun captureWriteRejectsBodyThatExceedsQuotaAfterJsonEscaping() = runBlocking {
        val dir = Files.createTempDirectory("gateway-capture-write-budget").toFile()
        try {
            val store = RawTrafficStore(dir) { GatewayConfig(saveCaptures = true, captureLimitMB = 1) }
            val kept = UUID.randomUUID().toString()
            val id = UUID.randomUUID().toString()
            assertEquals(kept, store.save(CapturedTraffic(CaptureSummary(kept), clientRequestBody = "small")))
            "\n".repeat(570_000).byteInputStream().use { store.stageRequest(id, it) }
            assertNull(store.saveStaged(CapturedTraffic(CaptureSummary(id))))
            assertFalse(dir.resolve("$id.tmp").exists())
            assertFalse(dir.resolve("$id.request").exists())
            assertEquals(listOf(kept), store.summaries.value.map { it.id })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun logBudgetKeepsCurrentLaunchAfterClockRollbackAndIsolatesTail() = runBlocking {
        val dir = Files.createTempDirectory("gateway-log-test").toFile()
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val budget = 1024 * 1024
            val future = dir.resolve("${System.currentTimeMillis() + 86_400_000L}-000000000001.jsonl")
            future.writeBytes(ByteArray(budget))
            val settings = GatewayConfig(logLimitMB = 1)
            val logs = RuntimeLogStore(dir, { settings }, scope)
            withTimeout(5_000) { logs.savedBytes.first { it == budget.toLong() } }
            val current = dir.resolve("${logs.launchId}-000000000001.jsonl")
            current.writeText("""{"id":""")
            logs.log("Fixture", "new launch")
            withTimeout(5_000) { logs.savedBytes.first { it in 1 until budget.toLong() } }
            assertTrue(current.isFile)
            assertFalse(future.exists())
            assertEquals("new launch", gatewayJson.decodeFromString<RuntimeLog>(current.readLines().last()).message)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test fun captureBoundsEachFragmentAndEvictedRoundsLeaveRoomForLatest() {
        val capture = RequestCapture("")
        val huge = "汉🙂".repeat(CAPTURE_FIELD_LIMIT / 2)
        repeat(24) {
            capture.clientChunk(huge, huge)
            capture.upstreamChunk(objectOf("text" to value(huge)))
        }
        for (chunks in listOf(capture.clientChunks, capture.upstreamChunks)) {
            assertTrue(chunks.size <= CAPTURE_CHUNK_COUNT)
            assertTrue(chunks.sumOf { it.toByteArray().size } <= CAPTURE_FIELD_LIMIT)
            assertTrue(chunks.all { it.toByteArray().size <= CAPTURE_CHUNK_LIMIT && '\uFFFD' !in it })
            assertTrue(chunks.first().endsWith(TRUNCATION))
            assertEquals(TRUNCATION.trim(), chunks.last())
        }
        val tiny = wireList(value("next"))
        for (number in 1..20) {
            capture.round(number, tiny, CaptureBuffer().apply { append(if (number == 1) huge else "round $number") })
        }
        assertEquals(CAPTURE_FIELD_LIMIT, capture.clientRaw.size)
        assertEquals(20, capture.lastRound?.number)
        assertEquals("round 20", capture.lastRound?.rawResponse)
        assertTrue(capture.allRounds.size in 2..16)
    }

    @Test fun expiredAndOversizedLogSegmentsDoNotConsumeRetentionBudget() = runBlocking {
        val dir = Files.createTempDirectory("gateway-log-expiry").toFile()
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val now = System.currentTimeMillis()
            val expired = dir.resolve("${now + 60_000}-000000000001.jsonl")
            expired.writeBytes(ByteArray(2 * 1024 * 1024))
            assertTrue(expired.setLastModified(now - 2 * 86_400_000L))
            val oversized = dir.resolve("${now + 120_000}-000000000001.jsonl")
            oversized.writeBytes(ByteArray(2 * 1024 * 1024))
            val recent = dir.resolve("${now - 60_000}-000000000001.jsonl")
            recent.writeText("""{"id":1,"message":"retain this launch"}""")
            val logs = RuntimeLogStore(dir, { GatewayConfig(logDays = 1, logLimitMB = 1) }, scope)
            logs.prune()
            assertFalse(expired.exists())
            assertFalse(oversized.exists())
            assertTrue(recent.isFile)
            assertEquals(recent.length(), logs.savedBytes.value)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test fun interruptedLogAppendIsRecoveredBeforeRollingSegment() = runBlocking {
        val dir = Files.createTempDirectory("gateway-log-retry").toFile()
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val segmentLimit = 256 * 1024
            val partialWrite = CompletableDeferred<Unit>()
            var writes = 0
            val store = RuntimeLogStore(dir, { GatewayConfig() }, scope) { file, lines ->
                when (++writes) {
                    1 -> {
                        file.appendText(lines.single() + "\n")
                        file.appendText(" ".repeat(segmentLimit - file.length().toInt() - 2) + "\n")
                    }
                    2 -> {
                        file.appendText(lines.single() + "\n")
                        partialWrite.complete(Unit)
                        throw IOException("Simulated append and rollback failure")
                    }
                    else -> file.appendText(lines.joinToString("\n", postfix = "\n"))
                }
            }

            store.log("Fixture", "First entry")
            withTimeout(5_000) { store.savedCount.first { it == 1L } }
            val original = dir.listFiles().orEmpty().single { it.extension == "jsonl" }
            assertEquals(segmentLimit - 1L, original.length())

            store.log("Fixture", "Retried entry")
            withTimeout(5_000) { partialWrite.await() }
            assertTrue(original.length() >= segmentLimit)

            assertEquals(listOf(2L, 1L), store.page(null, limit = 2).map { it.id })
            assertEquals(2L, store.savedCount.value)
            assertEquals(listOf(original), dir.listFiles().orEmpty().filter { it.extension == "jsonl" })
            assertEquals(original.length(), store.savedBytes.value)
            val entries = original.useLines { lines ->
                lines.filter(String::isNotBlank).map { gatewayJson.decodeFromString<RuntimeLog>(it).id }.toList()
            }
            assertEquals(listOf(1L, 2L), entries)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test fun boundedReadDistinguishesExactLimitAndOverrunWithoutCuttingEmoji() {
        val cap = 64
        val exact = "a".repeat(cap - 4) + "🙂"
        assertEquals(exact, readBounded(exact.byteInputStream(), cap))
        val prefix = "b".repeat(cap - TRUNCATION.toByteArray().size - 1)
        val oversized = prefix + "🙂" + "c".repeat(cap)
        assertEquals(prefix + TRUNCATION, readBounded(oversized.byteInputStream(), cap))
    }

    @Test fun invocationRetentionUsesPacificCalendarAndCleansMemoryAndBrokenSegments() = runBlocking {
        val dir = Files.createTempDirectory("gateway-retention-test").toFile()
        try {
            val now = Instant.parse("2026-03-09T07:30:00Z")
            val cutoff = Instant.parse("2026-03-08T08:00:00Z")
            assertEquals(cutoff, QuotaDay.retentionStart(now, 2))
            val store = InvocationStore(dir) { GatewayConfig(invocationDays = 2) }
            val expired = InvocationRecord(startedAt = cutoff.minusMillis(1).toEpochMilli(), status = InvocationStatus.SUCCESS)
            val retained = InvocationRecord(startedAt = cutoff.toEpochMilli(), status = InvocationStatus.SUCCESS)
            val latest = InvocationRecord(startedAt = now.toEpochMilli(), status = InvocationStatus.SUCCESS)
            val active = expired.copy(id = UUID.randomUUID().toString(), status = InvocationStatus.ACTIVE)
            store.publish(expired)
            store.publish(active)
            fun write(record: InvocationRecord) = dir.resolve("${QuotaDay.key(Instant.ofEpochMilli(record.startedAt))}-00001.jsonl")
                .writeText(gatewayJson.encodeToString(record) + "\n")
            write(expired)
            write(retained)
            write(latest)
            val broken = dir.resolve("2026-03-09-00002.jsonl").apply { writeText("{partial\n") }
            store.prune(now)
            assertFalse(broken.exists())
            assertEquals(2, store.savedCount.value)
            assertNull(store.detail(expired.id))
            assertEquals(InvocationStatus.ACTIVE, store.visible.value[active.id]?.status)
            assertEquals(listOf(latest.id, retained.id), store.recent(2).map { it.id })
            assertEquals(retained.id, store.detail(retained.id)?.id)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun captureUsesInstantOrderAndDoesNotKeepOlderSmallEntriesAfterBudgetCutoff() = runBlocking {
        val dir = Files.createTempDirectory("gateway-capture-budget-test").toFile()
        try {
            var config = GatewayConfig(saveCaptures = true, captureLimitMB = 2)
            val store = RawTrafficStore(dir) { config }
            val at = Instant.now().truncatedTo(ChronoUnit.SECONDS)
            suspend fun save(time: Instant, count: Int, error: String? = null): String {
                val id = UUID.randomUUID().toString()
                val summary = CaptureSummary(id, createdAt = time.toString(), errorMessage = error)
                assertEquals(id, store.save(CapturedTraffic(summary, clientRequestBody = "x".repeat(count))))
                return id
            }
            val oldest = save(at.minusMillis(100), 4096)
            val middle = save(at, 650_000)
            val newest = save(at.plusMillis(100), 650_000, "Authorization: Bearer test-secret")
            assertEquals(listOf(newest, middle, oldest), store.summaries.value.map { it.id })
            assertFalse("test-secret" in dir.resolve("$newest.json").readText())
            assertEquals("Authorization: <redacted>", store.detail(newest)?.summary?.errorMessage)
            config = config.copy(captureLimitMB = 1)
            store.prune()
            assertEquals(listOf(newest), store.summaries.value.map { it.id })
            assertFalse(dir.resolve("$middle.json").exists())
            assertFalse(dir.resolve("$oldest.json").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun logPagingFlushesPendingEntriesOutsideLiveBufferAndPreservesUtf16() = runBlocking {
        val dir = Files.createTempDirectory("gateway-log-pending-test").toFile()
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            val settings = GatewayConfig()
            val store = RuntimeLogStore(dir, { settings }, scope)
            val category = "c".repeat(127)
            val message = "x".repeat(8191)
            store.log(category + "🙂", message + "🙂")
            repeat(600) { store.log("Fixture", "row $it") }
            assertTrue(store.latest.value.all { it.id > 1 })
            val earlier = store.page(null, before = 2).single()
            assertEquals(category, earlier.category)
            assertEquals(message, earlier.message)
            assertTrue(store.savedBytes.value > 0)
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            dir.deleteRecursively()
        }
    }

    @Test fun bufferedTraceMeasuresFirstResponseAndZeroTokenStreamsDoNotAlterRate() {
        val store = InvocationStore(java.io.File(".")) { GatewayConfig() }
        var nowMs = 120L
        val trace = InvocationTrace(store, InvocationRecord(status = InvocationStatus.ACTIVE)) { nowMs }
        trace.observe(GenerationChunk(parts = listOf(objectOf("text" to value("upstream fragment")))))
        assertEquals(120L, trace.record.ttftMs)
        nowMs = 950L
        trace.returningBufferedResponse()
        assertEquals(120L, trace.record.ttftMs)
        val successful = InvocationRecord(delivery = Delivery.SSE.label, status = InvocationStatus.SUCCESS,
            durationMs = 1100, ttftMs = 100, outputTokens = 30)
        val zero = successful.copy(outputTokens = 0, durationMs = 50_000)
        assertNull(zero.tokensPerSecond)
        assertEquals(30.0, InvocationCounts.calculate(listOf(successful, zero)).averageSpeed)
    }

    @Test fun decodeSpeedExcludesFirstChunkTokensAndSupportsNonStreaming() = runBlocking {
        val dir = Files.createTempDirectory("android-tps").toFile()
        try {
            val store = InvocationStore(dir) { GatewayConfig(retainInvocations = false) }
            var now = 0L

            val streamTrace = InvocationTrace(store, InvocationRecord(delivery = Delivery.SSE.label, status = InvocationStatus.ACTIVE)) { now }
            now = 2_000L
            streamTrace.observe(GenerationChunk(
                parts = listOf(objectOf("text" to value("thought"), "thought" to value(true))),
                usage = Usage(input = 39, output = 0, thoughts = 127, total = 166),
            ))
            now = 3_000L
            streamTrace.observe(GenerationChunk(
                parts = listOf(objectOf("text" to value("answer"))),
                usage = Usage(input = 39, output = 123, thoughts = 127, total = 289),
            ))
            now = 3_200L
            streamTrace.observe(GenerationChunk(
                finish = "STOP",
                usage = Usage(input = 39, output = 123, thoughts = 127, total = 289),
            ))
            streamTrace.finish(InvocationStatus.SUCCESS, 200, null, null, 0)
            val streamed = store.detail(streamTrace.record.id)!!
            assertEquals(2_000L, streamed.generationStartMs)
            assertEquals(127L, streamed.generationStartTokens)
            assertEquals(3_000L, streamed.generationEndMs)
            assertEquals(123.0, streamed.tokensPerSecond)

            val syncTrace = InvocationTrace(store, InvocationRecord(delivery = Delivery.ONE.label, status = InvocationStatus.ACTIVE)) { now }
            now = 1_000L
            syncTrace.observe(GenerationChunk(
                parts = listOf(objectOf("text" to value("thought"), "thought" to value(true))),
                usage = Usage(input = 20, output = 0, thoughts = 80, total = 100),
            ))
            now = 1_500L
            syncTrace.observe(GenerationChunk(
                parts = listOf(objectOf("text" to value("reply"))),
                usage = Usage(input = 20, output = 100, thoughts = 80, total = 200),
            ))
            now = 1_600L
            syncTrace.returningBufferedResponse()
            syncTrace.finish(InvocationStatus.SUCCESS, 200, null, null, 0)
            val synced = store.detail(syncTrace.record.id)!!
            assertEquals(200.0, synced.tokensPerSecond)

            val singleTrace = InvocationTrace(store, InvocationRecord(delivery = Delivery.SSE.label, status = InvocationStatus.ACTIVE)) { now }
            now = 1_000L
            singleTrace.observe(GenerationChunk(
                parts = listOf(objectOf("text" to value("only chunk"))),
                usage = Usage(input = 10, output = 50, thoughts = 0, total = 60),
            ))
            now = 1_300L
            singleTrace.finish(InvocationStatus.SUCCESS, 200, null, null, 0)
            val single = store.detail(singleTrace.record.id)!!
            assertNull(single.tokensPerSecond)

            val counts = InvocationCounts.calculate(listOf(streamed, synced, single))
            assertEquals((123.0 + 100.0) * 1_000.0 / (1_000.0 + 500.0), counts.averageSpeed!!, 0.001)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun invocationStorageLimitAndRuntimeLogSavedCountTrackPruningAndReopen() = runBlocking {
        val invDir = Files.createTempDirectory("gateway-inv-limit-test").toFile()
        val logDir = Files.createTempDirectory("gateway-log-count-test").toFile()
        val scope = CoroutineScope(coroutineContext + Job())
        try {
            var invConfig = GatewayConfig(retainInvocations = true, invocationDays = 30, invocationLimitMB = 10)
            val invStore = InvocationStore(invDir) { invConfig }
            val now = System.currentTimeMillis()
            val older = InvocationRecord(
                id = "older",
                startedAt = now,
                status = InvocationStatus.SUCCESS,
                error = "a".repeat(700_000),
            )
            val newer = InvocationRecord(
                id = "newer",
                startedAt = now + 86_400_000L,
                status = InvocationStatus.SUCCESS,
                error = "b".repeat(700_000),
            )
            invStore.finish(older)
            invStore.finish(newer)
            assertEquals(2, invStore.savedCount.value)

            invConfig = invConfig.copy(invocationLimitMB = 1)
            invStore.prune(Instant.ofEpochMilli(now + 86_400_000L))
            assertEquals(1, invStore.savedCount.value)
            assertNull(invStore.detail("older"))
            assertNotNull(invStore.detail("newer"))

            // Finishing an oversized record above invocationLimitMB must not linger in visible/detail.
            val oversized = InvocationRecord(
                id = "oversized",
                startedAt = now + 86_400_000L + 1_000L,
                status = InvocationStatus.SUCCESS,
                error = "c".repeat(1_200_000),
            )
            invStore.finish(oversized)
            assertEquals(1, invStore.savedCount.value)
            assertNull(invStore.detail("oversized"))
            assertFalse("oversized" in invStore.visible.value)

            val logSettings = GatewayConfig(retainLogs = true, logDays = 7, logLimitMB = 8)
            val seededLaunch = now - 60_000L
            logDir.resolve("$seededLaunch-000000000001.jsonl").writeText(
                gatewayJson.encodeToString(RuntimeLog(1, Instant.now().toString(), LogLevel.INFO, "Seed", "ok")) +
                    "\n{\"id\":2,\"torn\":\n"
            )
            val logs = RuntimeLogStore(logDir, { logSettings }, scope)
            repeat(15) { idx -> logs.log("Test", "entry $idx") }
            withTimeout(5_000) { logs.savedCount.first { it == 16L } }
            assertTrue(logs.savedBytes.value > 0L)

            val reopenedScope = CoroutineScope(coroutineContext + Job())
            try {
                val reopened = RuntimeLogStore(logDir, { logSettings }, reopenedScope)
                withTimeout(5_000) { reopened.savedCount.first { it == 16L } }
                reopened.clear(all = true)
                assertEquals(0L, reopened.savedCount.value)
                assertEquals(0L, reopened.savedBytes.value)
            } finally {
                reopenedScope.coroutineContext[Job]?.cancelAndJoin()
            }
        } finally {
            scope.coroutineContext[Job]?.cancelAndJoin()
            invDir.deleteRecursively()
            logDir.deleteRecursively()
        }
    }
}
