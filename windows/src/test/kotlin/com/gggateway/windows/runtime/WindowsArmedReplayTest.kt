package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.*

class WindowsArmedReplayTest {
    private fun request(model: String = MODEL, stream: Boolean = false) = buildJsonObject {
        put("model", model); put("stream", stream)
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "synthetic input") }) })
    }

    private fun record(id: String = UUID.randomUUID().toString(), model: String = MODEL, savedRequest: JsonObject = request(model)): WindowsResultRecord =
        WindowsResultRecord(id, "2026-12-08T00:00:00Z", model, CatalogModel("gemini-4-argon"), ApiProtocol.OPENAI,
            savedRequest, InvocationStatus.SUCCESS.name, true, native(), listOf(buildJsonObject { put("synthetic", true) }), emptyList())

    @Test fun matchingKeepsThinkingSuffixAndOtherModelsDoNotConsume() {
        val original = record()
        var validated = 0
        val replay = WindowsArmedReplay({ assertEquals(original.id, it); original }, { validated++ })
        assertEquals("armed", replay.arm(original.id)["state"].text)
        assertNull(replay.claim("pg-gemini-4-argon-high"))
        assertNull(replay.claim("pg-gemini-4-hydrogen-low"))
        assertEquals(original, replay.claim("models/gemini-4-argon-low")?.record)
        assertNull(replay.claim(MODEL))
        assertEquals(2, validated)
        assertEquals("idle", replay.status()["state"].text)
    }

    @Test fun cancellationAndReplacementAreExplicit() {
        val first = record()
        val second = record(model = "pg-gemini-4-hydrogen-low")
        val records = mapOf(first.id to first, second.id to second)
        val replay = WindowsArmedReplay({ records.getValue(it) }, {})
        replay.arm(first.id); replay.arm(second.id)
        assertNull(replay.claim(MODEL))
        assertEquals(second, replay.claim(second.model)?.record)
        replay.arm(first.id)
        assertEquals("idle", replay.cancel()["state"].text)
        assertNull(replay.claim(MODEL))
    }

    @Test fun missingChangedOrIncompleteResultsNeverFallThroughAsNewGeneration() {
        val original = record()
        var stored: WindowsResultRecord? = original
        val replay = WindowsArmedReplay({ stored ?: throw GatewayFailure(404, "synthetic missing result") }, {})
        replay.arm(original.id); stored = null
        assertEquals(404, assertFailsWith<GatewayFailure> { replay.claim(MODEL) }.status)
        assertEquals("idle", replay.status()["state"].text)
        stored = original; replay.arm(original.id); stored = original.copy(native = native("changed synthetic text"))
        assertEquals(409, assertFailsWith<GatewayFailure> { replay.claim(MODEL) }.status)
        stored = original.copy(complete = false)
        assertEquals(409, assertFailsWith<GatewayFailure> { replay.arm(original.id) }.status)
    }

    @Test fun concurrentClaimsHaveExactlyOneWinner() {
        val original = record()
        val replay = WindowsArmedReplay({ original }, {})
        replay.arm(original.id)
        val executor = Executors.newFixedThreadPool(8)
        try {
            val winners = executor.invokeAll((1..40).map { Callable { replay.claim(MODEL) != null } }).count { it.get() }
            assertEquals(1, winners)
        } finally { executor.shutdownNow() }
    }

    @Test fun nativeReplayPreservesAllPartsAndMetadataWithZeroCurrentUsage() {
        val original = record()
        val payload = WindowsReplayDelivery.nativePayload(original.native)
        assertEquals(original.native - "usageMetadata", payload - "usageMetadata")
        assertEquals(0L, payload["usageMetadata"]["totalTokenCount"].long)
        assertEquals(91L, original.native["usageMetadata"]["totalTokenCount"].long)
    }

    @Test fun toolAndJsonCompatibilityDoesNotBindConversationOrStreamMode() {
        val original = request()
        for (field in listOf("tools", "tool_choice", "functions", "function_call", "parallel_tool_calls", "response_format", "json_schema")) {
            val changed = JsonObject(original + (field to buildJsonObject { put("synthetic", field) }))
            assertEquals(409, assertFailsWith<GatewayFailure> { requireWindowsReplayRequestCompatible(original, changed) }.status, field)
        }
        val differentConversation = JsonObject(original + mapOf("messages" to buildJsonArray {
            add(buildJsonObject { put("role", "user"); put("content", "different synthetic conversation") })
        }, "stream" to JsonPrimitive(true)))
        requireWindowsReplayRequestCompatible(original, differentConversation)
    }

    @Test fun nativeJsonSchemaAndToolAliasesCompareWithoutBindingOtherGenerationSettings() {
        val saved = buildJsonObject {
            put("generationConfig", buildJsonObject {
                put("responseMimeType", "application/json"); put("responseSchema", buildJsonObject { put("type", "object") }); put("temperature", 1)
            })
            put("toolConfig", buildJsonObject { put("synthetic", true) })
        }
        val same = buildJsonObject {
            put("generation_config", buildJsonObject {
                put("response_mime_type", "application/json"); put("response_schema", buildJsonObject { put("type", "object") }); put("temperature", 0)
            })
            put("tool_config", buildJsonObject { put("synthetic", true) })
        }
        requireWindowsReplayRequestCompatible(saved, same)
        val changed = JsonObject(same + ("generation_config" to buildJsonObject {
            put("response_mime_type", "text/plain"); put("response_schema", buildJsonObject { put("type", "object") })
        }))
        assertEquals(409, assertFailsWith<GatewayFailure> { requireWindowsReplayRequestCompatible(saved, changed) }.status)
    }

    @Test fun multipleOpenAiCandidatesAreRejectedRatherThanSilentlyTakingTheFirst() {
        val original = record()
        val candidate = original.native["candidates"].items.single()
        val multiple = original.copy(native = JsonObject(original.native + ("candidates" to JsonArray(listOf(candidate, candidate)))))
        assertEquals(409, assertFailsWith<GatewayFailure> { WindowsReplayDelivery.requireCompatible(multiple, ApiProtocol.OPENAI, request()) }.status)
        assertEquals(409, assertFailsWith<GatewayFailure> { WindowsReplayDelivery.requireCompatible(original, ApiProtocol.OPENAI, JsonObject(request() + ("n" to JsonPrimitive(2)))) }.status)
        WindowsReplayDelivery.requireCompatible(multiple, ApiProtocol.GEMINI, request())
    }

    private suspend fun seed(store: WindowsResultStore, original: WindowsResultRecord = record()): WindowsResultRecord {
        val writer = store.begin(original.id, original.protocol, original.request, ModelSpec(original.model, original.upstreamModel))
        writer.wrap(ByteArrayInputStream("synthetic complete raw bytes".toByteArray())).use { it.readBytes() }
        val chunk = WindowsReplayDelivery.chunk(original.native).copy(usage = Usage(input = 11, output = 80, total = 91))
        writer.chunk(chunk); writer.delivered(chunk)
        return writer.finish(InvocationStatus.SUCCESS, 200, null)
    }

    private class Fixture(val root: Path, val port: Int, val key: String, val runtime: WindowsRuntime, val store: WindowsResultStore) {
        val client = HttpClient.newHttpClient()
        fun post(path: String, body: JsonObject, management: Boolean = false): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()))
            if (management) builder.header("X-GGW-Management", "1") else builder.header("Authorization", "Bearer $key")
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }
        fun arm(id: String, kinds: JsonElement? = null) = post("/__ggw/replay/arm", buildJsonObject {
            put("resultId", id); kinds?.let { put("kinds", it) }
        }, management = true)
    }

    private fun http(block: suspend (Fixture) -> Unit): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-armed-replay-synthetic-")
        val port = ServerSocket(0).use { it.localPort }
        val initial = WindowsPreferences(config = WindowsRuntimeConfig(port = port, proxyUrl = "http://127.0.0.1:9",
            signerExecutable = root.resolve("not-a-real-signer.exe").toString()))
        WindowsPreferencesStore(root).save(initial)
        val runtime = WindowsRuntime(root)
        val hooks = WindowsManagementHooks(runtime, root)
        try {
            runtime.start(hooks)
            block(Fixture(root, port, initial.gateway.config.apiKey, runtime, hooks.store))
        } finally {
            runtime.close()
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    @Test fun replayProgressTracksOnlyTheMatchingDeliveryAndRequiresACompletedWrite(): Unit = runBlocking {
        val saved = record()
        val replay = WindowsArmedReplay({ saved }, {})
        fun arm(): String = assertNotNull(replay.arm(saved.id)["deliveryId"].text)
        fun outcome(id: String) = replay.progress.value["receipts"][id].text
        val cancelled = arm()
        assertEquals(setOf("oneShot", "state", "resultId", "model"), replay.status().keys)
        replay.cancel()
        assertNull(outcome(cancelled))
        val sending = arm()
        assertFalse(replay.deliverMatching("unrelated-model") { fail("Wrong model") })
        assertEquals(sending, replay.progress.value["deliveryId"].text)
        var next = ""
        replay.deliverMatching(MODEL) {
            assertEquals(sending, replay.progress.value["sending"].items.single()["deliveryId"].text)
            assertNull(outcome(sending))
            next = arm()
            assertNotEquals(sending, next)
            assertEquals(next, replay.progress.value["deliveryId"].text)
            true
        }
        assertEquals("completed", outcome(sending))
        assertEquals(next, replay.progress.value["deliveryId"].text)
        replay.deliverMatching(MODEL) { false }
        assertEquals("failed", outcome(next))
        val aborted = arm()
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            replay.deliverMatching(MODEL) { throw kotlinx.coroutines.CancellationException("local close") }
        }
        assertEquals("cancelled", outcome(aborted))
        val failed = arm()
        assertFailsWith<java.io.IOException> {
            replay.deliverMatching(MODEL) { throw java.io.IOException("synthetic failure") }
        }
        assertEquals("failed", outcome(failed))
        assertTrue(replay.progress.value["sending"].items.isEmpty())
        repeat(18) { arm(); replay.deliverMatching(MODEL) { true } }
        assertEquals(16, replay.progress.value["receipts"]!!.jsonObject.size)
        assertNull(outcome(sending))
        assertEquals(setOf("oneShot", "state"), replay.status().keys)
        assertFalse(replay.progress.value.toString().contains(saved.id))
        assertFalse(replay.progress.value.toString().contains("synthetic"))
    }

    @Test fun managementProgressWakesForReplayAndNeverTreatsConsumedAsSuccess(): Unit = http { fixture ->
        fun progress(after: String? = null): java.util.concurrent.CompletableFuture<HttpResponse<String>> {
            val route = "/__ggw/progress" + (after?.let { "?after=$it" } ?: "")
            return fixture.client.sendAsync(HttpRequest.newBuilder(URI("http://127.0.0.1:${fixture.port}$route"))
                .header("X-GGW-Management", "1").GET().build(), HttpResponse.BodyHandlers.ofString())
        }
        fun read(next: java.util.concurrent.CompletableFuture<HttpResponse<String>>): JsonObject {
            val response = next.get(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(200, response.statusCode())
            for (secret in listOf("synthetic input", "synthetic response", "synthetic thought", "synthetic_tool", fixture.key))
                assertFalse(response.body().contains(secret))
            return Json.parseToJsonElement(response.body()).jsonObject
        }
        val saved = seed(fixture.store)
        for ((stream, n) in listOf(false to 1, true to 1, false to 2)) {
            val before = read(progress())
            val waiting = progress(assertNotNull(before["cursor"].text))
            val arm = fixture.arm(saved.id, if (stream) buildJsonArray { add("text") } else null)
            assertEquals(200, arm.statusCode())
            val id = assertNotNull(Json.parseToJsonElement(arm.body())["deliveryId"].text)
            val armed = read(waiting)
            assertEquals(id, armed["replay"]["deliveryId"].text)
            assertEquals("armed", armed["replay"]["state"].text)
            val sending = progress(assertNotNull(armed["cursor"].text))
            val reply = fixture.post("/v1/chat/completions", JsonObject(request(stream = stream) + ("n" to JsonPrimitive(n))))
            assertEquals(if (n == 1) 200 else 409, reply.statusCode())
            var result = read(sending)
            if (result["replay"]["receipts"][id].text == null) {
                assertEquals(id, result["replay"]["sending"].items.single()["deliveryId"].text)
                result = read(progress(assertNotNull(result["cursor"].text)))
            }
            assertEquals(if (n == 1) "completed" else "failed", result["replay"]["receipts"][id].text)
            assertEquals(0, result["active"].integer)
            assertTrue(result["requests"].items.isEmpty())
            assertTrue(result["replay"]["sending"].items.isEmpty())
            assertEquals("idle", result["replay"]["state"].text)
        }
        assertEquals(1, fixture.store.list().size)
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun inStreamFailureReplaysAllVerifiedTextIncludingThoughtsWithoutEof(): Unit = http { fixture ->
        val error = GoogleNativeErrorDetails(200, "UNAVAILABLE", "busy", 503)
        suspend fun save(text: String, cause: GoogleNativeErrorDetails?): String {
            val rec = record()
            val writer = fixture.store.begin(rec.id, rec.protocol, rec.request, ModelSpec(rec.model, rec.upstreamModel))
            writer.response("test", rec.model, 1, 200)
            val bytes = """[["saved"],[14,"busy"]]""".toByteArray()
            writer.wrap(ByteArrayInputStream(bytes)).use { assertEquals(bytes.size, it.read(ByteArray(bytes.size))) }
            val chunk = GenerationChunk(parts = listOf(
                buildJsonObject { put("text", "private thought"); put("thought", true) },
                buildJsonObject { put("text", text) }
            ))
            writer.chunk(chunk); writer.delivered(chunk)
            if (cause != null) writer.googleError(cause)
            writer.finish(InvocationStatus.ERROR, 503, "busy")
            return rec.id
        }
        val id = save("visible fragment", error)
        val rec = fixture.store.read(id)
        assertFalse(rec.rawArchives.single().eof)
        assertTrue(rec.hasPartialText())
        val onlyThought = save("", error)
        assertTrue(fixture.store.read(onlyThought).hasPartialText())
        assertTrue(fixture.store.read(save("stream reset", null)).hasPartialText())
        assertFalse(rec.copy(status = "ARCHIVE_INVALID").hasPartialText())
        assertFalse(rec.copy(complete = true).hasPartialText())
        assertEquals(409, fixture.arm(id).statusCode())
        fun arm(target: String = id) = fixture.post("/__ggw/replay/arm", buildJsonObject {
            put("resultId", target); put("partialText", true)
        }, management = true)
        assertEquals(200, arm().statusCode())
        val stream = fixture.post("/v1/chat/completions", request(stream = true))
        assertEquals(200, stream.statusCode())
        assertTrue("visible fragment" in stream.body() && "length" in stream.body() && "private thought" in stream.body())
        assertEquals(200, arm(onlyThought).statusCode())
        val thought = fixture.post("/v1/chat/completions", request(stream = true))
        assertTrue("private thought" in thought.body() && "visible fragment" !in thought.body())
        val file = fixture.root.resolve("results/$id/raw-1.bin")
        Files.write(file, ByteArray(Files.size(file).toInt()))
        assertEquals(409, arm().statusCode())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun partial503IsOptInValidatedTextOnlyAndNeverFallsThrough(): Unit = http { fixture ->
        suspend fun save(visible: String): String {
            val rec = record()
            val writer = fixture.store.begin(rec.id, rec.protocol, rec.request, ModelSpec(rec.model, rec.upstreamModel))
            writer.response("test", rec.model, 1, 200)
            writer.wrap(ByteArrayInputStream("synthetic visible round".toByteArray())).use { it.readBytes() }
            val chunk = GenerationChunk(parts = listOf(
                buildJsonObject { put("text", "private reasoning"); put("thought", true) },
                buildJsonObject { put("text", visible); put("thoughtSignature", "private signature") },
                buildJsonObject { put("functionCall", buildJsonObject { put("name", "private tool") }) }
            ))
            writer.chunk(chunk); writer.delivered(chunk)
            writer.response("test", rec.model, 2, 503)
            writer.wrap(ByteArrayInputStream("busy".toByteArray())).use { it.readBytes() }
            writer.finish(InvocationStatus.ERROR, 503, "busy")
            return rec.id
        }
        fun arm(id: String, kind: String = "text") = fixture.post("/__ggw/replay/arm", buildJsonObject {
            put("resultId", id); put("partialText", true); put("kinds", buildJsonArray { add(kind) })
        }, management = true)
        val id = save("visible fragment")
        val original = fixture.store.read(id)
        assertFalse(original.complete)
        assertEquals(true, fixture.store.detail(original)["partialReplayable"].boolean)
        assertEquals(409, fixture.arm(id).statusCode())
        assertEquals(409, arm(id, "tools").statusCode())
        assertEquals(409, arm(save(" ")).statusCode())
        assertEquals(200, arm(id).statusCode())
        val result = fixture.post("/v1/chat/completions", request())
        assertEquals(200, result.statusCode(), result.body())
        assertEquals("true", result.headers().firstValue("X-GGW-Replay-Partial").orElse(""))
        val body = Json.parseToJsonElement(result.body())
        assertEquals("visible fragment", body["choices"][0]["message"]["content"].text)
        assertEquals("length", body["choices"][0]["finish_reason"].text)
        assertFalse(result.body().contains("private"))
        assertEquals(0, body["usage"]["total_tokens"].integer)
        assertEquals(200, arm(id).statusCode())
        val stream = fixture.post("/v1/chat/completions", request(stream = true)).body()
        assertTrue(stream.contains("visible fragment") && stream.contains("[DONE]") && !stream.contains("private"))
        assertEquals(200, arm(id).statusCode())
        val gemini = fixture.post("/v1beta/models/gemini-4-argon-low:generateContent", buildJsonObject {})
        assertEquals("MAX_TOKENS", Json.parseToJsonElement(gemini.body())["candidates"][0]["finishReason"].text)
        assertEquals(original, fixture.store.read(id))
        assertEquals(200, arm(id).statusCode())
        Files.writeString(fixture.root.resolve("results/$id/raw-1.bin"), "changed")
        assertEquals(409, fixture.post("/v1/chat/completions", request()).statusCode())
        assertEquals(409, arm(id).statusCode())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun ordinaryOpenAiRequestClaimsBeforeCatalogOrSignerAndHasZeroUsage(): Unit = http { fixture ->
        val original = seed(fixture.store)
        assertEquals(200, fixture.arm(original.id).statusCode())
        val result = fixture.post("/v1/chat/completions", request())
        assertEquals(200, result.statusCode(), result.body())
        assertEquals("true", result.headers().firstValue("X-GGW-Replay").orElse(""))
        val payload = Json.parseToJsonElement(result.body())
        assertEquals("synthetic response", payload["choices"][0]["message"]["content"].text)
        assertEquals("synthetic thought", payload["choices"][0]["message"]["reasoning_content"].text)
        assertEquals("synthetic_tool", payload["choices"][0]["message"]["tool_calls"][0]["function"]["name"].text)
        assertEquals("https://example.test/source", payload["choices"][0]["message"]["annotations"][0]["url_citation"]["url"].text)
        assertEquals(9, payload["choices"][0]["message"]["annotations"][0]["url_citation"]["end_index"].integer)
        assertEquals(0L, payload["usage"]["total_tokens"].long)
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
        assertNotEquals(200, fixture.post("/v1/chat/completions", request()).statusCode())
    }

    @Test fun oneHistoricalResultCanReplayRepeatedlyInOpenAiSseAndGeminiArrayOrSse(): Unit = http { fixture ->
        val original = seed(fixture.store)
        val newer = seed(fixture.store)
        assertNotEquals(original.id, newer.id)
        assertEquals(200, fixture.arm(original.id).statusCode())
        val stream = fixture.post("/v1/chat/completions", request(stream = true))
        assertEquals(200, stream.statusCode(), stream.body())
        assertEquals(original.id, stream.headers().firstValue("X-GGW-Replay-Result").orElse(""))
        assertTrue(stream.body().endsWith("data: [DONE]\n\n"))
        val frames = stream.body().lineSequence().filter { it.startsWith("data: {") }.map { Json.parseToJsonElement(it.removePrefix("data: ")) }.toList()
        assertTrue(frames.any { it["choices"].items.any { choice -> choice["delta"]["reasoning_content"].text == "synthetic thought" } })
        assertTrue(frames.any { it["choices"].items.any { choice -> choice["delta"]["annotations"][0]["url_citation"]["url"].text == "https://example.test/source" } })
        assertTrue(frames.any { it["usage"]["total_tokens"].long == 0L })
        assertEquals(200, fixture.arm(original.id).statusCode())
        val array = fixture.post("/v1beta/models/gemini-4-argon-low:streamGenerateContent", buildJsonObject {})
        assertEquals(200, array.statusCode(), array.body())
        assertEquals(original.id, array.headers().firstValue("X-GGW-Replay-Result").orElse(""))
        assertEquals(0L, Json.parseToJsonElement(array.body()).jsonArray.single()["usageMetadata"]["totalTokenCount"].long)
        assertEquals(200, fixture.arm(original.id).statusCode())
        val sse = fixture.post("/v1beta/models/gemini-4-argon-low:streamGenerateContent?alt=sse", buildJsonObject {})
        assertEquals(200, sse.statusCode(), sse.body())
        assertEquals(original.id, sse.headers().firstValue("X-GGW-Replay-Result").orElse(""))
        assertTrue(sse.body().startsWith("data: {"))
        assertFalse(sse.body().contains("[DONE]"))
        assertEquals(setOf(original.id, newer.id), fixture.store.list().map { it["id"].text }.toSet())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun unrelatedModelDoesNotConsumeAndDeletedRecordFailsLocally(): Unit = http { fixture ->
        val original = seed(fixture.store)
        assertEquals(200, fixture.arm(original.id).statusCode())
        assertNotEquals(200, fixture.post("/v1/chat/completions", request("pg-synthetic-other-model")).statusCode())
        assertEquals(200, fixture.post("/v1/chat/completions", request()).statusCode())
        assertEquals(200, fixture.arm(original.id).statusCode())
        Files.walk(fixture.root.resolve("results").resolve(original.id)).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        assertEquals(404, fixture.post("/v1/chat/completions", request()).statusCode())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun selectedReplayPreservesPartOrderAcrossBothProtocolsAndLeavesTheArchiveIntact(): Unit = http { fixture ->
        val tail = listOf(
            buildJsonObject { put("thought", true); put("text", "second thought") },
            buildJsonObject { put("text", """{"answer":42}""") },
        )
        val saved = seed(fixture.store, record().copy(native = native(tail = tail)))
        val parts = saved.native["candidates"][0]["content"]["parts"].items
        val expected = listOf(parts[1], parts[2], parts[4])
        val kinds = buildJsonArray { add("tools"); add("text") }
        val base = "/v1beta/models/gemini-4-argon-low:"
        for (route in listOf("generateContent", "streamGenerateContent", "streamGenerateContent?alt=sse")) {
            assertEquals(200, fixture.arm(saved.id, kinds).statusCode())
            val reply = fixture.post(base + route, buildJsonObject {})
            assertEquals(200, reply.statusCode(), reply.body())
            val body = Json.parseToJsonElement(reply.body().removePrefix("data: ").trim())
            val native = if (body is JsonArray) body.single() else body
            val candidate = native["candidates"][0]
            assertEquals(expected, candidate["content"]["parts"].items)
            assertEquals(0, candidate["groundingMetadata"]["groundingSupports"][0]["segment"]["partIndex"].integer)
            assertEquals(0L, native["usageMetadata"]["totalTokenCount"].long)
        }

        assertEquals(200, fixture.arm(saved.id, JsonArray(kinds.reversed())).statusCode())
        val stream = fixture.post("/v1/chat/completions", request(stream = true))
        assertEquals(200, stream.statusCode(), stream.body())
        val deltas = stream.body().lineSequence().filter { it.startsWith("data: {") }
            .mapNotNull { Json.parseToJsonElement(it.removePrefix("data: "))["choices"][0]["delta"] }.toList()
        val output = deltas.mapNotNull { delta ->
            val tool = delta["tool_calls"][0]
            if (tool != null) {
                assertEquals("synthetic-call-id", tool["id"].text)
                assertEquals(parts[2]["functionCall"]["args"], Json.parseToJsonElement(tool["function"]["arguments"].text!!))
                tool["function"]["name"].text
            } else delta["content"].text?.takeIf { it.isNotEmpty() }
        }
        assertEquals(listOf("synthetic response", "synthetic_tool", """{"answer":42}"""), output)
        assertTrue(deltas.none { it["reasoning_content"] != null })

        assertEquals(200, fixture.arm(saved.id, buildJsonArray { add("thought") }).statusCode())
        val ordinary = fixture.post("/v1/chat/completions", request())
        assertEquals(200, ordinary.statusCode(), ordinary.body())
        val message = Json.parseToJsonElement(ordinary.body())["choices"][0]["message"]
        assertEquals("synthetic thoughtsecond thought", message["reasoning_content"].text)
        assertTrue(message["content"].text.isNullOrEmpty())
        assertNull(message["tool_calls"])
        assertEquals(saved, fixture.store.read(saved.id))
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun selectedCitationsStayOnTheSecondTextAfterRemovingATool(): Unit = http { fixture ->
        val tail = listOf(buildJsonObject { put("text", "后界") })
        val saved = seed(fixture.store, record().copy(native = native("前😀", tail, citedPart = 3, citedText = "后界", finishMessage = "synthetic finish")))
        for (stream in listOf(false, true)) {
            assertEquals(200, fixture.arm(saved.id, buildJsonArray { add("text") }).statusCode())
            val reply = fixture.post("/v1/chat/completions", request(stream = stream))
            assertEquals(200, reply.statusCode(), reply.body())
            val messages = if (stream) reply.body().lineSequence().filter { it.startsWith("data: {") }
                .mapNotNull { Json.parseToJsonElement(it.removePrefix("data: "))["choices"][0]["delta"] }.toList()
            else listOf(Json.parseToJsonElement(reply.body())["choices"][0]["message"]!!)
            assertEquals("前😀后界", messages.mapNotNull { it["content"].text }.joinToString(""))
            val citation = messages.flatMap { it["annotations"].items }.single()["url_citation"]
            assertEquals(2, citation["start_index"].integer)
            assertEquals(4, citation["end_index"].integer)

            assertEquals(200, fixture.arm(saved.id, buildJsonArray { add("thought") }).statusCode())
            val thought = fixture.post("/v1/chat/completions", request(stream = stream))
            assertEquals(200, thought.statusCode(), thought.body())
            assertFalse(thought.body().contains("synthetic finish"))
            assertFalse(thought.body().contains("url_citation"))
        }
    }

    @Test fun badSelectionsDoNotReplaceAPendingReplayAndOpenAiCannotSilentlyDropToolResponses(): Unit = http { fixture ->
        val toolResult = buildJsonObject {
            put("functionResponse", buildJsonObject { put("name", "synthetic_tool"); put("response", buildJsonObject { put("ok", true) }) })
        }
        val saved = seed(fixture.store, record().copy(native = native(text = "", tail = listOf(toolResult))))
        val tools = buildJsonArray { add("tools") }
        assertEquals(200, fixture.arm(saved.id, tools).statusCode())
        for (invalid in listOf(JsonNull, JsonPrimitive("text"), buildJsonArray {}, buildJsonArray { add("export") },
            buildJsonArray { add("tools"); add("tools") }, buildJsonArray { add(1) })) {
            assertEquals(400, fixture.arm(saved.id, invalid).statusCode())
        }
        assertEquals(409, fixture.arm(saved.id, buildJsonArray { add("text") }).statusCode())
        val gemini = fixture.post("/v1beta/models/gemini-4-argon-low:generateContent", buildJsonObject {})
        assertEquals(200, gemini.statusCode(), gemini.body())
        val candidate = Json.parseToJsonElement(gemini.body())["candidates"][0]
        assertEquals(listOf(saved.native["candidates"][0]["content"]["parts"][2], toolResult), candidate["content"]["parts"].items)
        assertNull(candidate["groundingMetadata"])
        assertEquals(200, fixture.arm(saved.id, tools).statusCode())
        val rejected = fixture.post("/v1/chat/completions", request(stream = true))
        assertEquals(409, rejected.statusCode(), rejected.body())
        assertNotEquals("true", rejected.headers().firstValue("X-GGW-Replay").orElse(""))
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun missingBlankAndNonStringOpenAiModelsDoNotConsumeTheDefaultModel(): Unit = http { fixture ->
        val defaultModel = "pg-${Playground.BOOTSTRAP_MODEL}"
        val original = seed(fixture.store, record(model = defaultModel))
        assertEquals(200, fixture.arm(original.id).statusCode())
        val withoutModel = request(defaultModel) - "model"
        for (model in listOf<JsonElement?>(null, JsonNull, JsonPrimitive("  "), JsonPrimitive(123), JsonPrimitive(true), buildJsonObject {})) {
            val invalid = JsonObject(if (model == null) withoutModel else withoutModel + ("model" to model))
            assertNotEquals("true", fixture.post("/v1/chat/completions", invalid).headers().firstValue("X-GGW-Replay").orElse(""))
        }
        assertEquals(200, fixture.post("/v1/chat/completions", request(defaultModel)).statusCode())
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun incompatibleSameModelRequestsFailLocallyWithoutGenerating(): Unit = http { fixture ->
        for (field in listOf("tools", "response_format", "generationConfig")) {
            val saved = JsonObject(request() + (field to buildJsonObject {
                if (field == "generationConfig") put("responseSchema", buildJsonObject { put("type", "object") })
                else put("synthetic", true)
            }))
            val original = seed(fixture.store, record(savedRequest = saved))
            assertEquals(200, fixture.arm(original.id).statusCode())
            assertEquals(409, fixture.post("/v1/chat/completions", request()).statusCode(), field)
        }
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    @Test fun multiCandidateOpenAiRequestFailsLocallyBeforeHeadersAreCommitted(): Unit = http { fixture ->
        val original = seed(fixture.store)
        assertEquals(200, fixture.arm(original.id).statusCode())
        val result = fixture.post("/v1/chat/completions", JsonObject(request() + ("n" to JsonPrimitive(2))))
        assertEquals(409, result.statusCode(), result.body())
        assertNotEquals("true", result.headers().firstValue("X-GGW-Replay").orElse(""))
        assertFalse(Files.exists(fixture.root.resolve("signer-state")))
    }

    companion object {
        private const val MODEL = "pg-gemini-4-argon-low"
        private fun native(text: String = "synthetic response", tail: List<JsonObject> = emptyList(),
            citedPart: Int = 1, citedText: String = "synthetic", finishMessage: String? = null) = buildJsonObject {
            put("candidates", buildJsonArray { add(buildJsonObject {
                put("content", buildJsonObject { put("role", "model"); put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", "synthetic thought"); put("thought", true); put("thoughtSignature", "synthetic-thought-signature") })
                    add(buildJsonObject { put("text", text) })
                    add(buildJsonObject { put("functionCall", buildJsonObject {
                        put("name", "synthetic_tool"); put("id", "synthetic-call-id"); put("args", buildJsonObject { put("value", 7) })
                    }); put("thoughtSignature", "synthetic-tool-signature") })
                    tail.forEach { add(it) }
                }) })
                put("finishReason", "STOP"); put("index", 0)
                finishMessage?.let { put("finishMessage", it) }
                put("groundingMetadata", buildJsonObject {
                    put("syntheticMetadata", true)
                    put("groundingChunks", buildJsonArray { add(buildJsonObject { put("web", buildJsonObject {
                        put("uri", "https://example.test/source"); put("title", "Synthetic source")
                    }) }) })
                    put("groundingSupports", buildJsonArray { add(buildJsonObject {
                        put("segment", buildJsonObject {
                            put("partIndex", citedPart); put("startIndex", 0); put("endIndex", citedText.toByteArray().size); put("text", citedText)
                        })
                        put("groundingChunkIndices", buildJsonArray { add(0) })
                    }) })
                })
            }) })
            put("usageMetadata", Usage(input = 11, output = 80, total = 91).json())
            put("responseId", "synthetic-response-id")
        }
    }
}
