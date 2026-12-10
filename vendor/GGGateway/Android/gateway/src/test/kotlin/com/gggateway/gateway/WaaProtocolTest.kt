package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaaProtocolTest {
    @Test fun parsePackedChallengeDecodesByteShiftAndSignals() {
        val fields = JsonArray(listOf(
            JsonPrimitive("msg1"),
            JsonNull,
            JsonArray(listOf(JsonNull, JsonPrimitive("//www.google.com/js/bg/abc123.js"))),
            JsonPrimitive("abc123"),
            JsonPrimitive("program-bytecode"),
            JsonPrimitive("botguard"),
            JsonNull,
            JsonPrimitive("""[null,null,null,null,"saved-state",[[10,20],[30,80]]]"""),
        ))
        val innerBytes = fields.toString().toByteArray(Charsets.UTF_8)
        val obfuscated = ByteArray(innerBytes.size) { idx -> ((innerBytes[idx].toInt() - 97) and 0xFF).toByte() }
        val outer = JsonArray(listOf(JsonNull, JsonPrimitive(Base64.getEncoder().encodeToString(obfuscated)))).toString()

        val challenge = WaaProtocol.parseChallenge(")]}'\n$outer")
        assertEquals("msg1", challenge.challengeId)
        assertEquals("", challenge.inlineScript)
        assertEquals("https://www.google.com/js/bg/abc123.js", challenge.scriptUrl)
        assertEquals("abc123", challenge.scriptDigest)
        assertEquals("program-bytecode", challenge.bytecode)
        assertEquals("botguard", challenge.entryGlobal)

        val flags = WaaProtocol.decodeBootstrapFlags(challenge.bootstrapPayload)
        assertEquals("saved-state", flags.persistedToken)
        assertEquals(listOf(10.0, 30.0), flags.ids)
        assertEquals(listOf(1, 2), flags.buckets)
    }

    @Test fun serializeLoggingContextExtensionMatchesOfficialWireHeader() {
        val sample = """)]}'
[0,"B",null,null,null,1,4,0,null,4,3,"JP",null,0,1,null,null,0,1]"""
        val encoded = WaaProtocol.serializeLoggingContextExtension(sample)
        assertEquals("CAASAUIwATgEQABQBFgDYgJKUHAAeAGQAQCYAQE=", Base64.getEncoder().encodeToString(encoded))
    }

    @Test fun termsAcceptancePayloadGeneratedOnlyWhenNotAccepted() {
        val alreadyAccepted = """[0,"B",null,null,null,1,4,0,null,4,3,"JP",null,0,1]"""
        assertNull(WaaProtocol.buildTermsAcceptancePayload(alreadyAccepted))

        val needsOnboarding = """[0,"B",null,null,null,false,4,0,null,0,3,"JP",null,0,9]"""
        val body = assertNotNull(WaaProtocol.buildTermsAcceptancePayload(needsOnboarding))
        val parsed = parseJson(body)
        assertEquals("users/me", parsed[0].text)
        assertEquals(4, parsed[2].integer)
        assertEquals(1, parsed[5].integer)
        assertEquals(9, parsed[6].integer)
        assertEquals(5, parsed[8].integer)
    }

    @Test fun extractPageMetadataHandlesHtmlAndUrlAuthUserFallback() {
        val htmlWithIndex = """<script>{"WIu0Nc":"AIzaSyTestKey123456","oPEP7c":"tester@example.com","QrtxK":2}</script>"""
        val meta1 = WaaProtocol.extractPageMetadata(htmlWithIndex)
        assertEquals("AIzaSyTestKey123456", meta1.apiKey)
        assertEquals("tester@example.com", meta1.email)
        assertEquals(2, meta1.authUser)

        val htmlNoIndex = """<script>{"WIu0Nc":"AIzaSyTestKey123456","oPEP7c":"second@example.com"}</script>"""
        val meta2 = WaaProtocol.extractPageMetadata(htmlNoIndex, "https://aistudio.google.com/u/3/prompts/new_chat?temporary=true")
        assertEquals(3, meta2.authUser)
        assertEquals("second@example.com", meta2.email)

        val hash = WaaProtocol.sha256Base64Url("hello".toByteArray(Charsets.UTF_8))
        assertEquals("LPJNul-wow4m6DsqxbninhsWHlwfp0JecwQzYpOLmCQ", hash)
        assertFalse('=' in hash || '+' in hash || '/' in hash)

        assertTrue(WaaProtocol.isGoogleAccountsHost("accounts.google.com"))
        assertTrue(WaaProtocol.isGoogleAccountsHost("accounts.google.co.jp"))
        assertFalse(WaaProtocol.isGoogleAccountsHost("accounts.google.evil.com"))
    }

    @Test fun signerModeDefaultsAndFallsBackToWaaBridge() {
        val legacy = gatewayJson.decodeFromString<GatewayConfig>("""{"port":18080,"activeWebViews":2}""")
        assertEquals(SignerMode.WAA_BRIDGE, legacy.signerMode)

        val unknown = gatewayJson.decodeFromString<GatewayConfig>("""{"port":18080,"signerMode":"FUTURE_MODE"}""")
        assertEquals(SignerMode.WAA_BRIDGE, unknown.signerMode)

        val fullPage = gatewayJson.decodeFromString<GatewayConfig>("""{"port":18080,"signerMode":"FULL_PAGE"}""")
        assertEquals(SignerMode.FULL_PAGE, fullPage.signerMode)
    }

    @Test fun wireEncoderPromptSampleExtractsLastUserTextAndClearsForImageOnly() {
        val textReq = WireEncoder.encode(
            parseJson("""{"contents":[{"role":"user","parts":[{"text":"first"}]},{"role":"model","parts":[{"text":"reply"}]},{"role":"user","parts":[{"text":"  hello world  "}]}]}""") as kotlinx.serialization.json.JsonObject,
            "gemini-2.5-flash",
        )
        assertEquals("hello world", WireEncoder.promptSample(textReq))

        val imageOnly = WireEncoder.encode(
            parseJson("""{"contents":[{"role":"user","parts":[{"inlineData":{"mimeType":"image/png","data":"AAAA"}}]}]}""") as kotlinx.serialization.json.JsonObject,
            "gemini-2.5-flash",
        )
        assertEquals("", WireEncoder.promptSample(imageOnly))
    }

    @Test fun interpreterCacheVerifiesSha256HashOnDiskAndMemory() = runBlocking {
        val dir = Files.createTempDirectory("waa-cache-test").toFile()
        try {
            val cache = WaaInterpreterCache(dir)
            val source = "window.bg = { a: function() {} };"
            val hash = WaaProtocol.sha256Base64Url(source.toByteArray(Charsets.UTF_8))

            cache.store(source, "wrong-hash")
            assertNull(cache.load("wrong-hash"))

            cache.store(source, hash)
            val freshCache = WaaInterpreterCache(dir)
            assertEquals(source, freshCache.load(hash))

            // Corrupt disk file -> cache must reject it.
            dir.resolve("$hash.js").writeText("tampered()")
            val afterTamper = WaaInterpreterCache(dir)
            assertNull(afterTamper.load(hash))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun fetchPageMetadataIsolatesRedirectCookiePathsAndPersistsBeforeFailure() = runBlocking {
        val recordedRequests = CopyOnWriteArrayList<Pair<String, String>>()
        val persistedCalls = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val jar = PathAwareTestCookieBridge(persistedCalls)
        jar.seed("SID=initial; Path=/")
        jar.seed("U1_ONLY=one; Path=/u/1/")
        jar.seed("U2_ONLY=two; Path=/u/2/")

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.rawPath
            val cookie = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            recordedRequests += path to cookie
            when {
                path.startsWith("/u/1/") -> {
                    exchange.responseHeaders.add("Location", "/u/2/prompts/new_chat?temporary=true")
                    exchange.responseHeaders.add("Set-Cookie", "SID=hop1; Path=/")
                    exchange.responseHeaders.add("Set-Cookie", "U1_HOP=secret1; Path=/u/1/")
                    exchange.sendResponseHeaders(302, -1)
                }
                path.startsWith("/u/2/") -> {
                    exchange.responseHeaders.add("Location", "https://accounts.google.com/ServiceLogin")
                    exchange.responseHeaders.add("Set-Cookie", "SIDCC=hop2; Path=/")
                    exchange.sendResponseHeaders(302, -1)
                }
                else -> exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        server.start()
        try {
            val origin = "http://127.0.0.1:${server.address.port}"
            val client = WaaNetworkClient(pageOrigin = origin)

            assertFailsWith<WaaFailure.AuthRequired> {
                client.fetchPageMetadata(authUser = 1, userAgent = "TestAgent", cookieBridge = jar)
            }

            assertEquals(2, recordedRequests.size)
            assertTrue("U1_ONLY=one" in recordedRequests[0].second)
            assertFalse("U2_ONLY=two" in recordedRequests[0].second)

            assertTrue("SID=hop1" in recordedRequests[1].second)
            assertTrue("U2_ONLY=two" in recordedRequests[1].second)
            assertFalse("U1_ONLY=one" in recordedRequests[1].second)
            assertFalse("U1_HOP=secret1" in recordedRequests[1].second)

            // Both hop 1 and hop 2 Set-Cookie headers were persisted even though hop 2 threw AuthRequired.
            assertEquals(2, persistedCalls.size)
            assertTrue(persistedCalls[0].first.contains("/u/1/"))
            assertTrue(persistedCalls[1].first.contains("/u/2/"))
        } finally {
            server.stop(0)
        }
    }

    @Test fun rpcErrorsClassifyRegionVerificationAuthAndStillPersistCookies() = runBlocking {
        val persisted = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val jar = PathAwareTestCookieBridge(persisted)
        jar.seed("SAPISID=fixture-sapisid; Path=/")

        var statusCode = 403
        var responseBody = """{"error":{"message":"User location is not supported for the API use."}}"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Set-Cookie", "SIDCC=rotated; Path=/")
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(statusCode, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val client = WaaNetworkClient(
                loggingContextUrl = "$base/GetLoggingContext",
                acceptTermsUrl = "$base/AcceptTerms",
                createUrl = "$base/Create",
            )

            assertFailsWith<WaaFailure.RegionUnsupported> {
                client.createChallenge(0, null, "TestAgent", jar)
            }
            assertEquals(1, persisted.size)

            statusCode = 403
            responseBody = """{"error":{"message":"Your account must be verified before it can continue using the Gemini API."}}"""
            assertFailsWith<WaaFailure.VerificationRequired> {
                client.fetchLoggingContext(0, "test-key", "v1_test", "TestAgent", jar)
            }

            statusCode = 403
            responseBody = """{"error":{"message":"The caller does not have permission"}}"""
            val forbidden = assertFailsWith<WaaFailure.HttpFailure> {
                client.createChallenge(0, null, "TestAgent", jar)
            }
            assertEquals(403, forbidden.statusCode)

            statusCode = 401
            responseBody = """{"error":{"message":"Invalid authentication credentials."}}"""
            assertFailsWith<WaaFailure.AuthRequired> {
                client.createChallenge(0, null, "TestAgent", jar)
            }

            statusCode = 500
            responseBody = """{"error":{"message":"Terms service unavailable"}}"""
            assertFailsWith<WaaFailure.HttpFailure> {
                client.submitAcceptTerms(0, "test-key", "v1_test", """["users/me"]""", "TestAgent", jar)
            }
            assertEquals(5, persisted.size)
        } finally {
            server.stop(0)
        }
    }

    @Test fun waaShellSnapshotExpressionFallsBackWhenPromptSampleIsEmpty() {
        val initExpr = WaaShellBridge.initVmExpression(
            scriptDigest = "h",
            interpreterSource = "window.g={a:function(){}}",
            entryGlobal = "g",
            bytecode = "p",
            flags = WaaBootstrapFlags(emptyList(), emptyList(), null),
        )
        assertFalse("sampleText" in initExpr)
        assertTrue("""if (typeof Object.hasOwn !== "function")""" in initExpr)
        assertTrue("""Object.prototype.hasOwnProperty.call(Object(target), property)""" in initExpr)

        val snapEmptySample = WaaShellBridge.snapshotExpression(digest = "digest-image-only", promptSample = "")
        assertTrue("if (field && (digestText.length > 0 || nextSample.length > 0))" in snapEmptySample)
        assertTrue("""const sampleText = nextSample.length > 0 ? nextSample : "hi";""" in snapEmptySample)

        val material = SessionMaterial(
            upstreamCookies = "SAPISID=fixture",
            studioCookies = "SAPISID=fixture",
            authUser = 0,
            userAgent = BrowserUserAgent.FALLBACK,
            apiKey = "AIzaTestKey",
        )
        assertEquals("same-site", material.headers()["sec-fetch-site"])
    }

    @Test fun compatibilityShellServesSameOriginBotGuardSandboxFrameLocallyAndBlocksNetwork() {
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.SYNTHETIC_SANDBOX_HTML,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "https",
                host = "aistudio.google.com",
                port = -1,
                userInfo = null,
                path = "/app/_/bscframe",
                method = "GET",
                isForMainFrame = false,
                acceptHeader = "text/html,application/xhtml+xml",
            ),
        )
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.SYNTHETIC_SANDBOX_HTML,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "https",
                host = "aistudio.google.com",
                port = 443,
                userInfo = null,
                path = "/app/_/bscframe",
                method = "GET",
                isForMainFrame = false,
                acceptHeader = "*/*",
            ),
        )
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.PASS_LOCAL,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "about",
                host = null,
                port = -1,
                userInfo = null,
                path = "blank",
                method = "GET",
                isForMainFrame = true,
                acceptHeader = null,
            ),
        )
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.BLOCK_EMPTY,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "https",
                host = "aistudio.google.com",
                port = -1,
                userInfo = null,
                path = "/favicon.ico",
                method = "GET",
                isForMainFrame = false,
                acceptHeader = "image/webp,*/*",
            ),
        )
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.BLOCK_EMPTY,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "https",
                host = "www.google.com",
                port = -1,
                userInfo = null,
                path = "/app/_/bscframe",
                method = "GET",
                isForMainFrame = false,
                acceptHeader = "text/html",
            ),
        )
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.BLOCK_EMPTY,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "https",
                host = "aistudio.google.com",
                port = -1,
                userInfo = null,
                path = "/prompts/new_chat",
                method = "GET",
                isForMainFrame = true,
                acceptHeader = "text/html",
            ),
        )
        assertEquals(
            WaaShellBridge.CompatibilityShellDecision.BLOCK_EMPTY,
            WaaShellBridge.classifyCompatibilityShellRequest(
                scheme = "https",
                host = "aistudio.google.com",
                port = -1,
                userInfo = null,
                path = "/app/_/bscframe",
                method = "POST",
                isForMainFrame = false,
                acceptHeader = "text/html",
            ),
        )
        assertTrue("connect-src 'none'" in WaaShellBridge.COMPATIBILITY_SHELL_HTML)
        assertTrue("worker-src 'none'" in WaaShellBridge.COMPATIBILITY_SHELL_HTML)
        assertTrue("connect-src 'none'" in WaaShellBridge.SANDBOX_FRAME_HEADERS["Content-Security-Policy"].orEmpty())
        assertTrue("worker-src 'none'" in WaaShellBridge.SANDBOX_FRAME_HEADERS["Content-Security-Policy"].orEmpty())

        assertEquals("empty", WaaShellBridge.classifyInvalidProof(""))
        assertEquals("FNL/SecurityError, len=31", WaaShellBridge.classifyInvalidProof("FNL82,1,1,29,1,SecurityError: x"))
        assertFalse("secret" in WaaShellBridge.classifyInvalidProof("secret-payload-should-not-log"))
        assertEquals("tilde-error, len=10", WaaShellBridge.classifyInvalidProof("~bad-state"))
        assertEquals("hex-fallback, len=8", WaaShellBridge.classifyInvalidProof("deadbeef"))
    }

    @Test fun incrementalRefreshChallengeWithoutInterpreterFieldsLoadsFromCache() = runBlocking {
        val dir = Files.createTempDirectory("waa-refresh-test").toFile()
        try {
            val cache = WaaInterpreterCache(dir)
            val jsSource = "window.botguard = { a: function() {} };"
            val jsHash = WaaProtocol.sha256Base64Url(jsSource.toByteArray(Charsets.UTF_8))

            val fields = JsonArray(listOf(
                JsonPrimitive("bfkj"),
                JsonNull,
                JsonNull,
                JsonPrimitive(jsHash),
                JsonPrimitive("refreshed-program"),
                JsonPrimitive("botguard"),
                JsonNull,
                JsonPrimitive("[null,null,null,null,null,null,null,[],[]]"),
            ))
            val innerBytes = fields.toString().toByteArray(Charsets.UTF_8)
            val obfuscated = ByteArray(innerBytes.size) { idx -> ((innerBytes[idx].toInt() - 97) and 0xFF).toByte() }
            val outer = JsonArray(listOf(JsonNull, JsonPrimitive(Base64.getEncoder().encodeToString(obfuscated)))).toString()

            val challenge = WaaProtocol.parseChallenge(outer)
            assertEquals("bfkj", challenge.challengeId)
            assertEquals("", challenge.inlineScript)
            assertNull(challenge.scriptUrl)
            assertEquals(jsHash, challenge.scriptDigest)
            assertEquals("refreshed-program", challenge.bytecode)
            assertEquals("botguard", challenge.entryGlobal)

            val jar = PathAwareTestCookieBridge(CopyOnWriteArrayList())
            val client = WaaNetworkClient()

            // Cache miss without scriptUrl -> InvalidChallenge so caller falls back to full challenge.
            assertFailsWith<WaaFailure.InvalidChallenge> {
                client.loadInterpreter(challenge, "TestAgent", jar, cache)
            }

            // Cache hit -> returns cached interpreter with zero network traffic.
            cache.store(jsSource, jsHash)
            val loaded = client.loadInterpreter(challenge, "TestAgent", jar, cache)
            assertEquals(jsSource, loaded)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class PathAwareTestCookieBridge(
        private val persistedCalls: MutableList<Pair<String, List<String>>>,
    ) : WaaCookieBridge {
        private data class Entry(val name: String, val value: String, val path: String)
        private val entries = mutableListOf<Entry>()

        fun seed(setCookie: String) {
            val parts = setCookie.split(';').map(String::trim)
            val kv = parts.firstOrNull()?.split('=', limit = 2) ?: return
            val path = parts.drop(1).firstOrNull { it.startsWith("Path=", ignoreCase = true) }
                ?.substringAfter('=') ?: "/"
            entries.removeAll { it.name == kv[0] && it.path == path }
            entries += Entry(kv[0], kv.getOrElse(1) { "" }, path)
        }

        private fun pathMatches(cookiePath: String, requestPath: String): Boolean {
            if (cookiePath == requestPath) return true
            if (cookiePath.endsWith('/')) return requestPath.startsWith(cookiePath)
            return requestPath.startsWith("$cookiePath/")
        }

        override suspend fun cookiesFor(url: String): String {
            val reqPath = url.toHttpUrl().encodedPath.ifEmpty { "/" }
            val matched = entries
                .filter { pathMatches(it.path, reqPath) }
                .sortedByDescending { it.path.length }
                .distinctBy { it.name }
            return matched.joinToString("; ") { "${it.name}=${it.value}" }
        }

        override suspend fun acceptSetCookies(url: String, headers: List<String>) {
            persistedCalls += url to headers
            headers.forEach(::seed)
        }
    }
}
