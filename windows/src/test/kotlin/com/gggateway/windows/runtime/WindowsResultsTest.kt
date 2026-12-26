package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Temporary directories and invented raw bytes only; no models, sockets, accounts or real archive. */
class WindowsResultsTest {
    @Test fun unchangedSystemMessagesKeepStableContentAcrossConversions() {
        val model = ModelSpec(MODEL, CatalogModel("synthetic-model"))
        fun converted(user: String, system: String = "fixed instructions"): JsonObject {
            val input = buildJsonObject {
                put("messages", buildJsonArray {
                    add(buildJsonObject { put("role", "system"); put("content", system) })
                    add(buildJsonObject { put("role", "user"); put("content", user) })
                })
            }
            return RequestConversion.gemini(ApiProtocol.OPENAI, input, model, ThoughtSignatures())
        }
        val first = converted("one")
        assertEquals(WireEncoder.encode(first, model.model.name), WireEncoder.encode(converted("one"), model.model.name))
        assertNotNull(first["systemInstruction"])
        assertEquals(first["systemInstruction"], converted("two")["systemInstruction"])
        assertTrue(first["systemInstruction"] != converted("two", "updated instructions")["systemInstruction"])
    }

    @Test fun rawUpstreamRoundsKeepTheirOwnLocalHandlingNotesInTheVisibleDetail(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val id = UUID.randomUUID().toString()
            val writer = store.begin(id, ApiProtocol.OPENAI,
                buildJsonObject { put("model", "synthetic-model") },
                ModelSpec("synthetic-model", CatalogModel("synthetic-model")))
            writer.response("synthetic-account", "gemini-synthetic", 1, 429)
            writer.localNote("Google 返回 HTTP 429；本地冷却后切换到同模型的下一账号。")
            writer.wrap(ByteArrayInputStream("{\"error\":{\"message\":\"synthetic 429\"}}".toByteArray())).use { it.readBytes() }
            writer.finish(InvocationStatus.ERROR, 429, "synthetic failure")

            val detail = store.detail(store.read(id))
            val response = detail["upstreamResponses"]!!.jsonArray.single().jsonObject
            assertEquals(429, response["httpStatus"]!!.jsonPrimitive.int)
            assertEquals("synthetic-account", response["accountId"]!!.jsonPrimitive.content)
            assertEquals("Google 返回 HTTP 429；本地冷却后切换到同模型的下一账号。", response["localNote"]!!.jsonPrimitive.content)
            assertEquals("{\"error\":{\"message\":\"synthetic 429\"}}", store.export(store.read(id))["rawRounds"]!!.jsonArray.single().jsonPrimitive.content)
            store.close()
        }
    }

    @Test fun savesMoreThan512KiBWithoutLosingNativeToolsSignaturesOrJson(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val text = "合成".repeat(180_000)
            val tool = parseJson("""{"functionCall":{"id":"synthetic-call","name":"synthetic_tool","args":{"nested":{"number":1},"jsonText":"{\"ok\":true}"}},"thoughtSignature":"synthetic-tool-signature","unknownNativeField":{"keep":true}}""") as JsonObject
            val thought = objectOf("text" to value("synthetic thought"), "thought" to value(true), "thoughtSignature" to value("synthetic-thought-signature"))
            val chunk = GenerationChunk(listOf(objectOf("text" to value(text)), thought, tool), "STOP", responseId = "synthetic-response")
            val raw = ("synthetic-raw-" + text).toByteArray(Charsets.UTF_8)
            assertTrue(raw.size > 512 * 1024)
            val record = save(store, chunks = listOf(chunk), raw = raw)
            val read = store.read(record.id)
            assertTrue(read.complete)
            assertEquals(record, read)
            assertEquals(raw.size.toLong(), read.rawArchives.single().size)
            assertTrue(read.rawArchives.single().eof)
            assertEquals("synthetic-account", read.rawArchives.single().response?.accountId)
            assertEquals(raw.toList(), Files.readAllBytes(root.resolve(record.id).resolve("raw-1.bin")).toList())
            val views = WindowsResultStore.views(read.native)
            assertEquals(text, views["text"].text)
            assertEquals("synthetic thought", views["thought"].text)
            assertEquals(tool, views["tools"]!!.jsonArray.single())
            assertEquals(chunk.gemini(), read.nativeChunks.single()["response"])
            assertEquals(raw.toString(Charsets.UTF_8), store.export(read)["rawRounds"]!!.jsonArray.single().jsonPrimitive.content)
            assertTrue(store.detail(read)["replayable"].boolean == true)
        }
    }

    @Test fun nativeGoogleErrorPersistsSeparatelyFromTheLocalWarning(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val id = UUID.randomUUID().toString()
            val writer = store.begin(id, ApiProtocol.OPENAI, request, ModelSpec(MODEL, CatalogModel("synthetic-model")))
            writer.googleError(GoogleNativeErrorDetails(403, "PERMISSION_DENIED", "synthetic native Google text", 403))
            writer.finish(InvocationStatus.ERROR, 403, "synthetic local supplement")
            val detail = store.detail(store.read(id))
            assertEquals(403, detail["googleError"]["httpStatus"].integer)
            assertEquals("PERMISSION_DENIED", detail["googleError"]["status"].text)
            assertEquals("synthetic native Google text", detail["googleError"]["message"].text)
            assertEquals("synthetic local supplement", detail["warning"].text)
        }
    }
    @Test fun oldRecordsOmitTimingAndNewTimingSurvivesReloadWithoutChangingReplay(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val legacy = save(store)
            assertFalse(Files.readString(root.resolve(legacy.id).resolve("result.json")).contains("\"timing\""))
            val timed = save(store, chunks = listOf(success.copy(usage = Usage(output = 80))), timing = WindowsResultTiming(2_000, 500, 17.5))
            val restored = WindowsResultStore(root)
            assertNull(restored.read(legacy.id).timing)
            assertEquals(WindowsResultTiming(2_000, 500, 17.5), restored.read(timed.id).timing)
            restored.requireReplayable(legacy)
            restored.requireReplayable(timed)
            val withoutTiming = restored.detail(legacy)
            assertNull(withoutTiming["durationMs"])
            assertNull(withoutTiming["tokensPerSecond"])
            val details = restored.detail(timed)
            assertEquals(2_000L, details["durationMs"].long)
            assertEquals(500L, details["firstOutputMs"].long)
            assertEquals(80000.0 / 1500, details["tokensPerSecond"]!!.jsonPrimitive.double)
            assertEquals("average", details["rateKind"].text)
        }
    }

    @Test fun tokenUsageKeepsHiddenThoughtCountsAndLabelsAverageRates(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val chunk = success.copy(usage = Usage(input = 350, output = 80, cached = 210, thoughts = 20, total = 450))
            val measured = save(store, chunks = listOf(chunk), timing = WindowsResultTiming(2_000, 500, responseMs = 400))
            val average = save(store, chunks = listOf(chunk), timing = WindowsResultTiming(2_000, 500))
            val noUsage = save(store, timing = WindowsResultTiming(2_000, 500))
            val historical = save(store, chunks = listOf(chunk))
            val measuredRow = store.detail(measured)
            assertEquals(62.5, measuredRow["tokensPerSecond"]!!.jsonPrimitive.double)
            assertEquals("average", measuredRow["rateKind"].text)
            val averageRow = store.detail(average)
            assertEquals(450L, averageRow["totalTokens"].long)
            assertEquals(350L, averageRow["inputTokens"].long)
            assertEquals(210L, averageRow["cacheTokens"].long)
            assertNull(store.detail(noUsage)["cacheTokens"])
            assertNull(store.detail(noUsage)["inputTokens"])
            assertEquals(80L, averageRow["outputTokens"].long)
            assertEquals(20L, averageRow["thoughtTokens"].long)
            assertEquals(0, averageRow["thoughtChars"].integer)
            assertEquals("", WindowsResultStore.views(average.native)["thought"].text)
            assertEquals(100000.0 / 1500, averageRow["tokensPerSecond"]!!.jsonPrimitive.double)
            assertEquals("average", averageRow["rateKind"].text)
            assertNull(store.detail(noUsage)["totalTokens"])
            assertNull(store.detail(noUsage)["tokensPerSecond"])
            assertNull(store.detail(noUsage)["rateKind"])
            assertNull(store.detail(noUsage)["thoughtTokens"])
            assertNull(store.detail(historical)["tokensPerSecond"])
        }
    }


    @Test fun preparedTicketRequiresTheExactResultChatTurnAndWholeRequest(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val record = save(store)
            val ledger = WindowsReplayLedger(store::requireReplayable)
            val ticket = ledger.prepare(record, OPERATION, scope, request)
            assertEquals(64, ticket.length)
            assertFailsWith<GatewayFailure> { ledger.claim(record, OPERATION, changed(scope, "chatId", value("other-chat")), request, ticket) }
            assertFailsWith<GatewayFailure> { ledger.claim(record, OPERATION, changed(scope, "turnId", value("other-turn")), request, ticket) }
            assertFailsWith<GatewayFailure> { ledger.claim(record, OPERATION, scope, changed(request, "temperature", value(0.5)), ticket) }
            assertFailsWith<GatewayFailure> { ledger.claim(record, OPERATION, scope, request, "0".repeat(64)) }
            val other = save(store)
            assertFailsWith<GatewayFailure> { ledger.claim(other, OPERATION, scope, request, ticket) }
            // Wrong attempts do not consume the valid binding.
            ledger.claim(record, OPERATION, scope, JsonObject(request.entries.reversed().associate { it.toPair() }), ticket)
            assertFailsWith<GatewayFailure> { ledger.claim(record, OPERATION, scope, request, ticket) }
            assertFailsWith<GatewayFailure> { ledger.prepare(record, OPERATION, scope, request) }
        }
    }

    @Test fun missingDamagedOrIncompleteResultsCannotBePreparedOrClaimed(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val ledger = WindowsReplayLedger(store::requireReplayable)
            val partial = save(store, status = InvocationStatus.ERROR, code = 502, error = "synthetic upstream disconnected")
            assertFalse(partial.complete)
            assertFailsWith<GatewayFailure> { ledger.prepare(partial, OPERATION, scope, request) }
            val valid = save(store)
            assertFailsWith<GatewayFailure> { ledger.prepare(valid.copy(id = UUID.randomUUID().toString()), OPERATION, scope, request) }
            assertFailsWith<GatewayFailure> { WindowsReplayLedger().prepare(valid, OPERATION, scope, request) }
            assertFailsWith<GatewayFailure> { ledger.claim(valid, OPERATION, scope, request, "0".repeat(64)) }
            val ticket = ledger.prepare(valid, OPERATION, scope, request)
            Files.delete(root.resolve(valid.id).resolve("result.json"))
            assertFailsWith<GatewayFailure> { ledger.claim(valid, OPERATION, scope, request, ticket) }
        }
    }

    @Test fun missingOrSameLengthModifiedRawFailsEveryReplayEntryPoint(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val record = save(store)
            val ledger = WindowsReplayLedger(store::requireReplayable)
            val ticket = ledger.prepare(record, OPERATION, scope, request)
            val raw = root.resolve(record.id).resolve("raw-1.bin")
            val original = Files.readAllBytes(raw)
            val changed = original.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            Files.write(raw, changed)
            assertEquals(409, assertFailsWith<GatewayFailure> { store.read(record.id) }.status)
            assertFailsWith<GatewayFailure> { store.detail(record) }
            assertFailsWith<GatewayFailure> { store.export(record) }
            assertFailsWith<GatewayFailure> { ledger.claim(record, OPERATION, scope, request, ticket) }
            assertFalse(store.list().single()["replayable"].boolean == true)
            Files.write(raw, original)
            ledger.claim(record, OPERATION, scope, request, ticket)
            Files.delete(raw)
            assertFailsWith<GatewayFailure> { store.read(record.id) }
            assertFalse(store.list().single()["replayable"].boolean == true)
        }
    }

    @Test fun recordIdentityStatusAndTerminalAreValidatedAlongsideRawHashes(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val record = save(store)
            val target = root.resolve(record.id).resolve("result.json")
            val badRecords = listOf(
                record.copy(id = UUID.randomUUID().toString()),
                record.copy(status = InvocationStatus.ERROR.name),
                record.copy(httpStatus = 502),
                record.copy(native = GenerationChunk(parts = listOf(objectOf("text" to value("synthetic unfinished")))).gemini()),
                record.copy(rawArchives = emptyList()),
            )
            for (bad in badRecords) {
                Files.writeString(target, Json.encodeToString(bad))
                assertFailsWith<GatewayFailure> { store.read(record.id) }
                assertFalse(store.list().single()["replayable"].boolean == true)
            }
        }
    }

    @Test fun safetyFinishAndBlockedFeedbackKeepTheSamePrecedenceAsNormalConversion(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val safety = GenerationChunk(parts = listOf(objectOf("text" to value("synthetic partial"))), finish = "SAFETY", finishMessage = "synthetic safety message")
            val laterStop = GenerationChunk(finish = "STOP", finishMessage = "synthetic ordinary stop")
            val record = save(store, chunks = listOf(safety, laterStop))
            assertTrue(record.complete)
            assertEquals("SAFETY", record.native["candidates"][0]["finishReason"].text)
            assertEquals("synthetic safety message", record.native["candidates"][0]["finishMessage"].text)
            val blocked = GenerationChunk(feedback = objectOf("blockReason" to value("SAFETY"), "blockReasonMessage" to value("synthetic prompt blocked")))
            val ordinary = GenerationChunk(feedback = objectOf("blockReason" to value("BLOCK_REASON_UNSPECIFIED")))
            val feedback = save(store, chunks = listOf(blocked, ordinary))
            assertTrue(feedback.complete)
            assertEquals("SAFETY", feedback.native["promptFeedback"]["blockReason"].text)
            assertEquals("synthetic prompt blocked", feedback.native["promptFeedback"]["blockReasonMessage"].text)
        }
    }

    @Test fun rawCloseFailureProducesAnExplicitNonReplayableFailureManifest(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root, openRaw = { path ->
                object : FilterOutputStream(Files.newOutputStream(path)) {
                    override fun close() { super.close(); throw IOException("synthetic-secret-close-payload") }
                }
            })
            val writer = begin(store)
            writer.wrap(ByteArrayInputStream(RAW)).readBytes() // finish owns the still-open archive handle.
            writer.chunk(success)
            writer.delivered(success)
            val record = writer.finish(InvocationStatus.SUCCESS, 200, null)
            assertFalse(record.complete)
            assertFalse(record.warning.orEmpty().contains("synthetic-secret"))
            assertTrue(Files.exists(root.resolve(record.id).resolve("archive-failure.json")))
            assertFalse(store.read(record.id).complete)
            assertFailsWith<GatewayFailure> { WindowsReplayLedger(store::requireReplayable).prepare(record, OPERATION, scope, request) }
        }
    }

    @Test fun rawWriteFailureNeverBecomesCompleteEvenIfCallerFinishesWith200(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root, openRaw = { path ->
                object : FilterOutputStream(Files.newOutputStream(path)) {
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        out.write(bytes, offset, minOf(1, length))
                        throw IOException("synthetic-secret-write-payload")
                    }
                }
            })
            val writer = begin(store)
            assertEquals(507, assertFailsWith<GatewayFailure> { writer.wrap(ByteArrayInputStream(RAW)).readBytes() }.status)
            writer.chunk(success); writer.delivered(success)
            val record = writer.finish(InvocationStatus.SUCCESS, 200, null)
            assertFalse(record.complete)
            assertFalse(record.warning.orEmpty().contains("synthetic-secret"))
            assertTrue(Files.exists(root.resolve(record.id).resolve("archive-failure.json")))
            assertFalse(store.list().single()["replayable"].boolean == true)
        }
    }

    @Test fun finalJsonQuotaOrPublicationFailureLeavesASmallFailureManifest(): Unit = runBlocking {
        temporary { root ->
            val quotaRoot = root.resolve("quota")
            val quota = WindowsResultStore(quotaRoot, maxBytes = 2_048)
            val largeRequest = changed(request, "syntheticExtra", value("x".repeat(4_096)))
            val oversized = save(quota, suppliedRequest = largeRequest)
            assertFalse(oversized.complete)
            assertEquals("ARCHIVE_FAILED", oversized.status)
            assertTrue(Files.size(quotaRoot.resolve(oversized.id).resolve("archive-failure.json")) < 2_048)
            assertFalse(quota.read(oversized.id).complete)
            val publishRoot = root.resolve("publish")
            val publication = WindowsResultStore(publishRoot, publish = { target, bytes ->
                Files.write(target, bytes)
                if (target.fileName.toString() == "result.json") throw IOException("synthetic-after-write-failure")
            })
            val failed = save(publication)
            assertFalse(failed.complete)
            // Even if a publisher wrote a complete-looking result before failing, the failure marker wins.
            assertFalse(publication.read(failed.id).complete)
            assertFalse(publication.list().single()["replayable"].boolean == true)
        }
    }

    @Test fun expiryCapacityAndWrongAttemptsAreCheckedBeforeTicketConsumption(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val record = save(store)
            var now = 100L
            val ledger = WindowsReplayLedger(store::requireReplayable, nowMillis = { now }, ttlMillis = 10, capacity = 1)
            val ticket = ledger.prepare(record, OPERATION, scope, request)
            repeat(3) {
                assertEquals(503, assertFailsWith<GatewayFailure> { ledger.prepare(record, "synthetic-other-operation", scope, request) }.status)
            }
            ledger.claim(record, OPERATION, scope, request, ticket)
            val expiring = WindowsReplayLedger(store::requireReplayable, nowMillis = { now }, ttlMillis = 10)
            val expiredTicket = expiring.prepare(record, OPERATION, scope, request)
            now = 110
            assertEquals(409, assertFailsWith<GatewayFailure> { expiring.claim(record, OPERATION, scope, request, expiredTicket) }.status)
            assertFailsWith<GatewayFailure> { expiring.prepare(record, OPERATION, scope, request) }
        }
    }

    @Test fun preparationRejectsGroupUnknownPurposeAndChangedToolOrJsonContract(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val record = save(store)
            val ledger = WindowsReplayLedger(store::requireReplayable)
            for (badScope in listOf(changed(scope, "groupId", value("synthetic-group")), changed(scope, "groupId", JsonPrimitive(false)),
                changed(scope, "turnId", JsonNull), changed(scope, "purpose", value("normal")))) {
                assertFailsWith<GatewayFailure> { ledger.prepare(record, OPERATION, badScope, request) }
            }
            assertFailsWith<GatewayFailure> { ledger.prepare(record, OPERATION, scope, request, "continue") }
            for (changedRequest in listOf(changed(request, "model", value("pg-other-model")), changed(request, "tools", JsonArray(emptyList())),
                changed(request, "response_format", objectOf("type" to value("json_object"))))) {
                assertFailsWith<GatewayFailure> { ledger.prepare(record, OPERATION, scope, changedRequest) }
            }
            val normalScope = changed(scope, "purpose", value("normal"))
            val ticket = ledger.prepare(record, OPERATION, normalScope, request, "normal")
            ledger.claim(record, OPERATION, normalScope, request, ticket)
        }
    }

    @Test fun cancellationAndQuotaFailuresKeepFragmentsNonReplayable(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root.resolve("cancelled"))
            val writer = begin(store)
            writer.wrap(ByteArrayInputStream(RAW)).use { it.readBytes() }
            writer.chunk(success)
            val cancelled = Job().also { it.cancel() }
            assertFailsWith<CancellationException> { withContext(cancelled) { writer.delivered(success) } }
            val partial = writer.finish(InvocationStatus.CANCELLED, 499, "synthetic cancellation")
            assertFalse(partial.complete)
            val quota = WindowsResultStore(root.resolve("quota"), maxBytes = 128)
            val limited = begin(quota)
            // Local archive limits do not interrupt the already-started upstream delivery.
            assertEquals(256, limited.wrap(ByteArrayInputStream(ByteArray(256))).use { it.readBytes() }.size)
            val failed = limited.finish(InvocationStatus.ERROR, 507, "synthetic quota")
            assertFalse(failed.complete)
            assertFalse(quota.read(failed.id).complete)
        }
    }

    @Test fun eachRawFileKeepsItsExplicitAttemptMetadataWithoutCredentials(): Unit = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root)
            val writer = begin(store)
            writer.response("synthetic-A", "synthetic-model", 1, 429)
            writer.wrap(ByteArrayInputStream("synthetic limit".toByteArray())).use { it.readBytes() }
            writer.response("synthetic-B", "synthetic-model", 1, 200)
            writer.wrap(ByteArrayInputStream(RAW)).use { it.readBytes() }
            writer.chunk(success); writer.delivered(success)
            val record = writer.finish(InvocationStatus.SUCCESS, 200, null)
            assertTrue(record.complete)
            assertEquals(listOf(429, 200), record.rawArchives.map { it.response?.httpStatus })
            assertEquals(listOf("synthetic-A", "synthetic-B"), record.rawArchives.map { it.response?.accountId })
            store.requireReplayable(record)
        }
    }

    private suspend fun save(
        store: WindowsResultStore, suppliedRequest: JsonObject = request, chunks: List<GenerationChunk> = listOf(success),
        raw: ByteArray = RAW, status: InvocationStatus = InvocationStatus.SUCCESS, code: Int = 200, error: String? = null,
        timing: WindowsResultTiming? = null,
    ): WindowsResultRecord {
        val writer = begin(store, suppliedRequest)
        writer.response("synthetic-account", "synthetic-model", 1, 200)
        writer.wrap(ByteArrayInputStream(raw)).use { it.readBytes() }
        for (chunk in chunks) { writer.chunk(chunk); writer.delivered(chunk) }
        return writer.finish(status, code, error, timing)
    }

    private fun begin(store: WindowsResultStore, suppliedRequest: JsonObject = request) =
        store.begin(UUID.randomUUID().toString(), ApiProtocol.OPENAI, suppliedRequest, ModelSpec(MODEL, CatalogModel("synthetic-model")))

    private suspend fun temporary(block: suspend (Path) -> Unit) {
        val root = Files.createTempDirectory("gg-windows-results-test-")
        try { block(root) } finally { root.toFile().deleteRecursively() }
    }

    private fun changed(original: JsonObject, key: String, value: JsonElement?) =
        JsonObject(original + (key to (value ?: JsonNull)))

    private companion object {
        const val MODEL = "pg-synthetic-model"
        const val OPERATION = "synthetic-operation-0001"
        val RAW = "synthetic raw successful response".toByteArray(Charsets.UTF_8)
        val request = parseJson("""{"model":"pg-synthetic-model","messages":[{"role":"user","content":"synthetic request"}],"stream":true,"tools":[{"type":"function","function":{"name":"synthetic_tool","parameters":{"type":"object"}}}],"response_format":{"type":"text"}}""") as JsonObject
        val scope = parseJson("""{"chatId":"synthetic-chat","characterAvatar":"synthetic.png","turnId":"synthetic-turn","groupId":null}""") as JsonObject
        val success = GenerationChunk(parts = listOf(objectOf("text" to value("synthetic response"))), finish = "STOP", responseId = "synthetic-id")
    }
}
