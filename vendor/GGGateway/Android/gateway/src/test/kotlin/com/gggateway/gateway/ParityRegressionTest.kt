package com.gggateway.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParityRegressionTest {
    @Test fun allHistoryIncludesPreviousQuotaDaysAndFiltersAccounts() = runBlocking {
        withDirectory { dir ->
            val config = GatewayConfig(invocationDays = 7)
            val store = InvocationStore(dir) { config }
            val now = Instant.now()
            val previousDay = QuotaDay.start(now).minusMillis(1)
            val earlier = InvocationRecord(startedAt = previousDay.toEpochMilli(), accountId = "a", status = InvocationStatus.ERROR)
            val today = InvocationRecord(startedAt = now.toEpochMilli(), accountId = "b", status = InvocationStatus.SUCCESS)
            store.finish(earlier)
            store.finish(today)
            val reopened = InvocationStore(dir) { config }
            reopened.prune()
            assertEquals(listOf(today.id, earlier.id), reopened.query(0).map { it.id })
            assertEquals(earlier.id, reopened.query(0, accountId = "a").single().id)
            assertEquals(today.id, reopened.query(QuotaDay.start(now).toEpochMilli()).single().id)
            assertTrue(reopened.savedBytes.value > 0)
        }
    }

    @Test fun clearRemovesCompletedHistoryWhileAnActiveCallCanFinishLater() = runBlocking {
        withDirectory { dir ->
            val config = GatewayConfig()
            val store = InvocationStore(dir) { config }
            val completed = InvocationRecord(status = InvocationStatus.SUCCESS)
            val active = InvocationRecord(status = InvocationStatus.ACTIVE)
            store.finish(completed)
            store.publish(active)
            val allowFinish = CompletableDeferred<Unit>()
            val pendingFinish = async(Dispatchers.Default) {
                allowFinish.await()
                store.finish(active.copy(status = InvocationStatus.SUCCESS, outputTokens = 10))
            }
            try {
                store.clearCompleted()
                assertEquals(0L, store.savedBytes.value)
                assertEquals(listOf(active.id), store.query(0).map { it.id })
                assertNull(store.detail(completed.id))
            } finally {
                allowFinish.complete(Unit)
            }
            pendingFinish.await()
            assertEquals(active.id, store.recent().single().id)
            assertEquals(10L, InvocationStore(dir) { config }.detail(active.id)?.outputTokens)
        }
    }

    @Test fun disabledInvocationRetentionKeepsOnlyTheInMemoryRecord() = runBlocking {
        withDirectory { dir ->
            val config = GatewayConfig(retainInvocations = false)
            val store = InvocationStore(dir) { config }
            val row = InvocationRecord(status = InvocationStatus.SUCCESS)
            store.finish(row)
            assertEquals(row.id, store.query(0).single().id)
            assertEquals(0L, store.savedBytes.value)
            assertTrue(InvocationStore(dir) { config }.query(0).isEmpty())
        }
    }

    @Test fun settingsReloadAndAnOverlappingEditAreSerialized() = runBlocking {
        val existing = GatewayPreferences(config = GatewayConfig(apiKey = "existing-fixture"))
        val recovered = existing.copy(config = existing.config.copy(apiKey = "recovered-fixture"))
        val written = mutableListOf<GatewayPreferences>()
        val state = GatewayState(existing) { written.add(it) }
        val reading = CompletableDeferred<Unit>()
        val finishReading = CompletableDeferred<GatewayPreferences>()
        val reload = async(start = CoroutineStart.UNDISPATCHED) {
            state.reloadFromStorage {
                reading.complete(Unit)
                finishReading.await()
            }
        }
        try {
            reading.await()
            val edit = async(start = CoroutineStart.UNDISPATCHED) {
                state.update { it.copy(config = it.config.copy(port = 19081)) }
            }
            assertFalse(edit.isCompleted)
            assertEquals(existing, state.snapshot)
            finishReading.complete(recovered)
            reload.await()
            edit.await()
            assertEquals("recovered-fixture", state.snapshot.config.apiKey)
            assertEquals(19081, state.snapshot.config.port)
            assertEquals(listOf(state.snapshot), written)
        } finally {
            finishReading.complete(recovered)
        }
    }

    @Test fun failedSettingsReloadLeavesOldStateWritable() = runBlocking {
        val initial = GatewayPreferences(config = GatewayConfig(apiKey = "fixture"))
        val state = GatewayState(initial) {}
        assertFailsWith<IOException> { state.reloadFromStorage { throw IOException("unavailable") } }
        assertEquals(initial, state.snapshot)
        state.update { it.copy(config = it.config.copy(port = 19080)) }
        assertEquals(19080, state.snapshot.config.port)
        assertEquals("fixture", state.snapshot.config.apiKey)
    }

    @Test fun visitingLogsExportsAStableCompleteBatchDuringConcurrentWrites() = runBlocking {
        withDirectory { dir ->
            val job = SupervisorJob()
            val config = GatewayConfig()
            val store = RuntimeLogStore(dir, { config }, CoroutineScope(Dispatchers.IO + job))
            try {
                coroutineScope {
                    (0 until 4).map { worker ->
                        async(Dispatchers.Default) { repeat(175) { store.log("Fixture", "$worker-$it") } }
                    }.awaitAll()
                }
                assertEquals(600, store.latest.value.size)
                val ids = mutableListOf<Long>()
                assertTrue(store.visit(null) { row ->
                    ids.add(row.id)
                    if (ids.size == 1) store.log("Fixture", "appended during export")
                    true
                })
                assertEquals((1L..700L).toList(), ids)
                val next = mutableListOf<Long>()
                assertTrue(store.visit(null) { next.add(it.id); true })
                assertEquals((1L..701L).toList(), next)
                var visited = 0
                assertFalse(store.visit(null) { ++visited < 3 })
                assertEquals(3, visited)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun visitingArchivedLogsSkipsTornAndRepeatedLines() = runBlocking {
        withDirectory { dir ->
            val job = SupervisorJob()
            val archivedLaunch = System.currentTimeMillis() - 60_000
            val first = RuntimeLog(1, Instant.now().toString(), LogLevel.INFO, "History", "first")
            val second = first.copy(id = 2, message = "second")
            val third = first.copy(id = 3, message = "third")
            val firstFile = dir.resolve("$archivedLaunch-000000000001.jsonl")
            firstFile.writeText(listOf(gatewayJson.encodeToString(second), "{torn", gatewayJson.encodeToString(first), "").joinToString("\n"))
            dir.resolve("$archivedLaunch-000000000002.jsonl").writeText(
                listOf(second, third).joinToString("\n", postfix = "\n") { gatewayJson.encodeToString(it) })
            try {
                val settings = GatewayConfig()
                val store = RuntimeLogStore(dir, { settings }, CoroutineScope(Dispatchers.IO + job))
                store.log("Current", "separate launch")
                val rows = mutableListOf<RuntimeLog>()
                assertTrue(store.visit(archivedLaunch) { rows.add(it); true })
                assertEquals(listOf(first, second, third), rows)
                store.clear(archivedLaunch)
                assertTrue(store.launches().none { it.id == archivedLaunch })
                assertEquals("separate launch", store.page(null).single().message)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun oversizeCaptureDoesNotEvictExistingRequests() = runBlocking {
        withDirectory { dir ->
            val config = GatewayConfig(saveCaptures = true, captureLimitMB = 1)
            val store = RawTrafficStore(dir) { config }
            val id = UUID.randomUUID().toString()
            val capture = CapturedTraffic(CaptureSummary(id, createdAt = Instant.now().toString()), clientRequestBody = "saved")
            assertEquals(id, store.save(capture))
            val tooLarge = capture.copy(summary = CaptureSummary(UUID.randomUUID().toString()), clientRequestBody = "x".repeat(1024 * 1024))
            assertNull(store.save(tooLarge))
            assertEquals("saved", store.detail(id)?.clientRequestBody)
            assertEquals(listOf(id), store.summaries.value.map { it.id })
            store.clear()
            assertNull(store.detail(id))
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun missingContinuationCheckpointRemainsAnError() {
        val model = CatalogModel("gemini-4-neon", outputLimit = 65_536, continuationLimit = 1_048_576)
        val continuation = assertNotNull(OutputContinuation.create(model, JsonArray(emptyList())))
        val round = OutputRound(continuation, null)
        val chunk = round.process(GenerationChunk(finish = "CONTINUATION"))
        assertNull(chunk.finish)
        assertEquals(502, assertFailsWith<GatewayFailure> { round.next() }.status)
        continuation.advance("fixture-checkpoint", Usage(output = 500))
        val next = continuation.request(JsonArray(emptyList()))
        assertEquals(65_536L, next[WireEncoder.CONFIG][WireEncoder.MAX_TOKENS].long)
        assertEquals("fixture-checkpoint", next[WireEncoder.CHECKPOINT].text)
        assertEquals(1, next[WireEncoder.CONFIG][WireEncoder.CONTINUE_OUTPUT].integer)
    }

    @Test fun openAiNullMaxCompletionTokensFallsBackToLegacyLimit() {
        val model = CatalogModel("gemini-4-neon")
        val request = parseJson("""
            {"messages":[{"role":"user","content":"test"}],"max_completion_tokens":null,"max_tokens":8192}
        """) as JsonObject
        val output = RequestConversion.gemini(ApiProtocol.OPENAI, request, ModelSpec(model.name, model), ThoughtSignatures())
        assertEquals(8192, WireEncoder.encode(output, model.name)[WireEncoder.CONFIG][WireEncoder.MAX_TOKENS].integer)
    }

    @Test fun openAiToolCallWithoutExplicitFinishPreservesItsSignature() = runBlocking {
        val model = CatalogModel("gemini-4-neon")
        val cache = ThoughtSignatures()
        val conversion = ResponseConversion(ApiProtocol.OPENAI, ModelSpec(model.name, model), true, false, false, false, cache)
        val call = objectOf("name" to value("lookup"), "id" to value("call_fixture"), "args" to objectOf("term" to value("fixture")))
        val frames = mutableListOf<OutputEvent>()
        conversion.accept(GenerationChunk(parts = listOf(objectOf("functionCall" to call, "thoughtSignature" to value("fixture-signature"))))) {
            frames.add(it)
        }
        conversion.finish { frames.add(it) }
        assertEquals(listOf("tool_calls"), frames.mapNotNull { it.body["choices"][0]["finish_reason"].text })
        assertNull(cache.get(model.name, "call_fixture"))
        conversion.commitSignatures()
        assertEquals("fixture-signature", cache.get(model.name, "call_fixture"))
        assertNull(cache.get("gemini-4-carbon", "call_fixture"))
    }

    private suspend fun <T> withDirectory(test: suspend (File) -> T): T {
        val directory = Files.createTempDirectory("gateway-parity-test").toFile()
        return try { test(directory) } finally { directory.deleteRecursively() }
    }
}
