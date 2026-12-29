package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import kotlin.test.*

class WindowsDecisionChannelTest {
    private val fakeKey = "AIza" + "x".repeat(35)
    private val payload = parseJson("""{"model":"models/gemini-decision-2","input":"apple",
        "questions":{"q":{"type":"score","instructions":"Fruit?","criteria":["no","maybe","yes"]}},
        "messages":[{"content":"never-forward"}],"stream":true}""") as JsonObject

    private class Fixture {
        val sent = mutableListOf<Request>()
        var code = 200
        var reply = """{"answers":{"q":{"type":"score","score":1.75,"confidence":0.8}},
            "usage":{"total_tokens":16},"debug":"never-return"}"""
        val channel = WindowsDecisionChannel(OkHttpClient.Builder().addInterceptor { chain ->
            sent.add(chain.request())
            Response.Builder().protocol(Protocol.HTTP_1_1).request(chain.request()).code(code)
                .message("mock").body(reply.toResponseBody()).build()
        }.build())
    }

    @Test fun scoringUsesTheOfficialEndpointAndOnlyTheExplicitProjectKey() = runBlocking {
        val f = Fixture()
        try {
            val result = f.channel.score(WindowsDecisionChannel.key(fakeKey, ""), payload)
            assertEquals(1.75, result["answers"]["q"]["score"].number)
            assertEquals(0.8, result["answers"]["q"]["confidence"].number)
            assertEquals(16, result["usage"]["total_tokens"].integer)
            assertFalse(result.toString().contains("never-return"))
            val req = f.sent.single()
            assertEquals("https://generativelanguage.googleapis.com/v1beta/decisions", req.url.toString())
            assertEquals(setOf("x-goog-api-key"), req.headers.names())
            assertEquals(fakeKey, req.header("x-goog-api-key"))
            assertTrue(req.body!!.isOneShot())
            val upstream = parseJson(Buffer().also { req.body!!.writeTo(it) }.readUtf8()) as JsonObject
            assertEquals(setOf("model","input","questions"), upstream.keys)
            assertEquals("gemini-decision-2", upstream["model"].text)
            assertEquals(payload["questions"], upstream["questions"])
        } finally { f.channel.close() }
    }

    @Test fun rejectedBatchesAreNeverRetriedOrPassedToChat() = runBlocking {
        val f = Fixture()
        try {
            f.reply = "sensitive error $fakeKey"
            for (code in listOf(403, 429, 503)) {
                f.code = code
                val error = assertFailsWith<GatewayFailure> { f.channel.score(fakeKey, payload) }
                assertEquals(code, error.status)
                assertFalse(error.message.orEmpty().contains(fakeKey))
            }
            assertEquals(3, f.sent.size)
        } finally { f.channel.close() }
    }

    @Test fun invalidRequestsStayLocal() = runBlocking {
        for (key in listOf(null, "", "test", "sk-local", fakeKey)) {
            assertEquals(401, assertFailsWith<GatewayFailure> { WindowsDecisionChannel.key(key, fakeKey) }.status)
        }
        val f = Fixture()
        try {
            for (bad in listOf(payload + ("model" to JsonPrimitive("gemini-4-carbon")), payload - "input",
                payload + ("questions" to JsonObject(emptyMap())))) {
                assertEquals(400, assertFailsWith<GatewayFailure> { f.channel.score(fakeKey, JsonObject(bad)) }.status)
            }
            assertTrue(f.sent.isEmpty())
        } finally { f.channel.close() }
    }

    @Test fun missingUnexpectedOrInvalidScoresFailTheEntireBatch() = runBlocking {
        val f = Fixture()
        try {
            val question = payload["questions"]["q"]!!
            val two = JsonObject(payload + ("questions" to JsonObject(mapOf("q" to question, "q2" to question))))
            assertEquals(502, assertFailsWith<GatewayFailure> { f.channel.score(fakeKey, two) }.status)
            for (invalid in listOf("{}", "invalid", """{"answers":{"q":{"type":"score","score":3}}}""",
                """{"answers":{"q":{"type":"score","score":1},"extra":{"type":"score","score":1}}}""")) {
                f.reply = invalid
                assertEquals(502, assertFailsWith<GatewayFailure> { f.channel.score(fakeKey, payload) }.status)
            }
        } finally { f.channel.close() }
    }
}
