package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.buffer
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CloudflareTunnelTest {
    @Test fun parsesRawTokenAndServiceInstallCommand() {
        val secretBytes = ByteArray(32) { (it + 1).toByte() }
        val tunnelId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val json = """{"a":"acc-tag-123","t":"$tunnelId","s":"${Base64.getEncoder().encodeToString(secretBytes)}"}"""
        val rawToken = Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray())

        val parsedDirect = CloudflareTunnelToken.parse(rawToken)
        assertEquals("acc-tag-123", parsedDirect.accountTag)
        assertEquals(tunnelId, parsedDirect.tunnelId)
        assertTrue(secretBytes.contentEquals(parsedDirect.tunnelSecret))
        assertEquals(16, parsedDirect.tunnelIdBytes.size)

        val fromCmd = CloudflareTunnelToken.parse("cloudflared.exe service install $rawToken")
        assertEquals(parsedDirect, fromCmd)

        val fromFlag = CloudflareTunnelToken.parse("cloudflared tunnel run --token $rawToken")
        assertEquals(parsedDirect, fromFlag)

        assertFailsWith<IllegalArgumentException> { CloudflareTunnelToken.parse("not-a-token") }
    }

    @Test fun serializesAndDeserializesHeadersAndExtractsConfigHostnames() {
        val headers = listOf(
            "Content-Type" to "text/event-stream; charset=utf-8",
            "Access-Control-Allow-Origin" to "https://example.github.io",
            "cf-int-internal" to "skip-me",
            ":status" to "200",
        )
        val encoded = CloudflareHeaderCodec.serializeResponseHeaders(headers)
        assertTrue("cf-int-internal" !in encoded)
        val decoded = CloudflareHeaderCodec.deserializeHeaders(encoded)
        assertEquals(
            listOf(
                "Content-Type" to "text/event-stream; charset=utf-8",
                "Access-Control-Allow-Origin" to "https://example.github.io",
            ),
            decoded,
        )

        val cfg = """{"version":3,"config":{"ingress":[{"hostname":"gg.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}"""
        assertEquals(listOf("gg.example.com"), CloudflareHeaderCodec.extractHostnamesFromConfig(cfg))
    }

    @Test fun capnpFramesBuildValidBootstrapRegisterUnregisterAndFinish() {
        val secretBytes = ByteArray(32) { 0x42 }
        val token = CloudflareTunnelToken(
            accountTag = "account-abc",
            tunnelId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
            tunnelSecret = secretBytes,
        )
        val boot = CloudflareCapnpRpc.encodeBootstrap(0)
        assertTrue(boot.size >= 8 && boot.size % 8 == 0)
        val reg = CloudflareCapnpRpc.encodeRegisterConnection(
            questionId = 1,
            bootstrapQuestionId = 0,
            token = token,
            clientId = ByteArray(16) { 7 },
        )
        assertTrue(reg.size >= 64 && reg.size % 8 == 0)
        val unreg = CloudflareCapnpRpc.encodeUnregisterConnection(questionId = 2, importedCapId = 0)
        assertTrue(unreg.size >= 32 && unreg.size % 8 == 0)
        val finishKeep = CloudflareCapnpRpc.encodeFinish(questionId = 0, releaseResultCaps = false)
        assertTrue(finishKeep.size >= 16 && finishKeep.size % 8 == 0)
        // Verify bit 32 is 1 when releaseResultCaps == false (default is true in rpc.capnp)
        // Header(8) + RootPtr(8) + MsgStruct(16) + FinishStruct(8): Finish data starts at byte 32, byte 36 holds flags.
        assertEquals(1, finishKeep[36].toInt() and 1)

        val finishRelease = CloudflareCapnpRpc.encodeFinish(questionId = 1, releaseResultCaps = true)
        assertEquals(0, finishRelease[36].toInt() and 1)
    }

    @Test fun cloudflareOriginCaContextInitializesCleanly() {
        val (ctx, tm) = CloudflareEdgeTls.createSslContext()
        assertNotNull(ctx)
        assertTrue(tm.acceptedIssuers.any { "CloudFlare" in it.subjectX500Principal.name })
    }

    @Test fun redactsCloudflareTunnelTokenAndNormalizesConfig() {
        val secretBytes = ByteArray(32) { (it + 3).toByte() }
        val tunnelId = UUID.fromString("11111111-2222-3333-4444-555555555555")
        val json = """{"a":"acc-tag-999","t":"$tunnelId","s":"${Base64.getEncoder().encodeToString(secretBytes)}"}"""
        val rawToken = Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray())

        val sanitizedCmd = DiagnosticRedaction.sanitize("failed: cloudflared service install $rawToken")
        assertFalse(rawToken in sanitizedCmd, "Token must be redacted in command logs: $sanitizedCmd")
        val sanitizedRaw = DiagnosticRedaction.sanitize("token=$rawToken!")
        assertFalse(rawToken in sanitizedRaw, "Raw eyJh token must be redacted: $sanitizedRaw")

        val normalizedValid = GatewayConfig(
            cloudflareTunnelEnabled = true,
            cloudflareTunnelToken = "cloudflared tunnel run --token $rawToken",
        ).normalized()
        assertTrue(normalizedValid.cloudflareTunnelEnabled)
        assertEquals(rawToken, normalizedValid.cloudflareTunnelToken)

        val normalizedInvalid = GatewayConfig(
            cloudflareTunnelEnabled = true,
            cloudflareTunnelToken = "not-a-valid-token",
        ).normalized()
        assertFalse(normalizedInvalid.cloudflareTunnelEnabled)

        val redactedMarker = DiagnosticRedaction.sanitize("${LocalGateway.TUNNEL_ORIGIN_HEADER}: deadbeef12345678")
        assertFalse("deadbeef12345678" in redactedMarker, "Internal tunnel marker header must be redacted: $redactedMarker")
    }

    @Test fun ingressConfigParsingMatchingAndVersionAck() {
        val validV1 = """
            {
              "version": 1,
              "config": {
                "ingress": [
                  {"hostname": "api.example.com", "path": "^/v1/", "service": "http://127.0.0.1:18080"},
                  {"hostname": "*.sub.example.com", "service": "http://localhost:18080"},
                  {"hostname": "hello.example.com", "service": "hello_world"},
                  {"service": "http_status:404"}
                ],
                "warp-routing": {"enabled": false}
              }
            }
        """.trimIndent()
        val parsed = CloudflareIngressConfig.parse(validV1)
        assertEquals(listOf("api.example.com", "*.sub.example.com"), parsed.forwardHostnames)
        assertEquals(CloudflareIngressAction.ForwardLocal(18080), parsed.match("api.example.com:443", "/v1/chat/completions?foo=1"))
        assertEquals(CloudflareIngressAction.ForwardLocal(18080), parsed.match("api.example.com", "/%761/chat/completions"))
        assertEquals(CloudflareIngressAction.ForwardLocal(18080), parsed.match("api.example.com", "/v1%2Fchat+plus"))
        assertEquals(CloudflareIngressAction.ForwardLocal(18080), parsed.match("api.example.com", "/other/../v1/./chat"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("api.example.com", "//v1/chat/completions"))
        assertEquals("//v1//chat", CloudflareIngressConfig.extractMatchPath("//v1//chat?x=1"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("api.example.com", "/v1/../admin"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("api.example.com", "/v1/%2e%2e/admin"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("api.example.com", "/admin"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("api.example.com", "/%61dmin"))
        assertEquals("/a+b/c%ZZ", CloudflareIngressConfig.extractMatchPath("/a+b/c%ZZ?x=1"))
        assertEquals(CloudflareIngressAction.ForwardLocal(18080), parsed.match("a.sub.example.com", "/anything"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("sub.example.com", "/anything"))
        assertEquals(CloudflareIngressAction.HelloWorld, parsed.match("hello.example.com", "/"))
        assertEquals(CloudflareIngressAction.HttpStatus(404), parsed.match("other.example.com", "/v1/models"))

        val client = CloudflareTunnelClient(localPortProvider = { 18080 })
        val ack1 = client.applyRemoteConfig(validV1)
        assertEquals("""{"lastAppliedVersion":1}""", ack1)
        assertEquals(listOf("api.example.com", "*.sub.example.com"), client.status.value.hostnames)

        // Unsupported service (non-loopback / https / ssh / warp-routing / access) MUST NOT advance version or clear hostnames
        val unsupportedV2 = """{"version":2,"config":{"ingress":[{"hostname":"bad.example.com","service":"https://10.0.0.5:8443"},{"service":"http_status:404"}]}}"""
        val ack2 = client.applyRemoteConfig(unsupportedV2)
        assertContains(ack2, """"lastAppliedVersion":1""")
        assertContains(ack2, """"err":""")
        assertEquals(listOf("api.example.com", "*.sub.example.com"), client.status.value.hostnames)

        val unsupportedWarp = """{"version":3,"config":{"ingress":[{"service":"http_status:404"}],"warp-routing":{"enabled":true}}}"""
        val ackWarp = client.applyRemoteConfig(unsupportedWarp)
        assertContains(ackWarp, """"lastAppliedVersion":1""")
        assertContains(ackWarp, """"err":""")

        val unsupportedAccess = """{"version":4,"config":{"ingress":[{"hostname":"a.example.com","service":"http://127.0.0.1:18080","originRequest":{"access":{"required":true}}},{"service":"http_status:404"}]}}"""
        val ackAccess = client.applyRemoteConfig(unsupportedAccess)
        assertContains(ackAccess, """"lastAppliedVersion":1""")
        assertContains(ackAccess, """"err":""")

        val unsupportedTopAccess = """{"version":5,"config":{"originRequest":{"access":{"required":true}},"ingress":[{"hostname":"a.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}"""
        val ackTopAccess = client.applyRemoteConfig(unsupportedTopAccess)
        assertContains(ackTopAccess, """"lastAppliedVersion":1""")
        assertContains(ackTopAccess, """"err":""")

        // Deleting the last hostname produces a valid catch-all-only config and MUST clear stale hostnames in status
        val deletedAllV6 = """{"version":6,"config":{"ingress":[{"service":"http_status:404"}],"warp-routing":{"enabled":false}}}"""
        val ack6 = client.applyRemoteConfig(deletedAllV6)
        assertEquals("""{"lastAppliedVersion":6}""", ack6)
        assertEquals(emptyList(), client.status.value.hostnames)
    }

    @Test fun releasingRequestBodyDropsBufferAndReleasesBudgetExactlyOnce() {
        // 1. Normal writeTo releases buffer and budget exactly once on exit
        var releaseCount = 0
        val payload = "hello-tunnel-body".toByteArray()
        val body = CloudflareTunnelClient.ReleasingRequestBody(
            mediaType = "text/plain".toMediaType(),
            initialBuffer = payload,
            length = payload.size,
            onRelease = { releaseCount++ },
        )
        assertFalse(body.isReleased)
        assertEquals(0, releaseCount)
        val sink = okio.Buffer()
        body.writeTo(sink)
        assertEquals("hello-tunnel-body", sink.readUtf8())
        assertTrue(body.isReleased, "ReleasingRequestBody must drop byte[] reference immediately after writeTo")
        assertEquals(1, releaseCount)
        assertFalse(body.releaseIfNotWriting())
        assertEquals(1, releaseCount)

        // 2. Cancel BEFORE writeTo starts immediately releases buffer & prevents later writeTo
        var preCancelCount = 0
        val preCancelBody = CloudflareTunnelClient.ReleasingRequestBody(
            mediaType = "text/plain".toMediaType(),
            initialBuffer = payload,
            length = payload.size,
            onRelease = { preCancelCount++ },
        )
        assertTrue(preCancelBody.releaseIfNotWriting())
        assertTrue(preCancelBody.isReleased)
        assertEquals(1, preCancelCount)
        assertFailsWith<java.io.IOException> { preCancelBody.writeTo(okio.Buffer()) }
        assertEquals(1, preCancelCount)

        // 3. Cancel DURING active sink.write() MUST NOT return budget until writeTo() finally completes
        val inFlightReleases = java.util.concurrent.atomic.AtomicInteger(0)
        val enteredWrite = CountDownLatch(1)
        val allowWriteAbort = CountDownLatch(1)
        val inFlightBody = CloudflareTunnelClient.ReleasingRequestBody(
            mediaType = "text/plain".toMediaType(),
            initialBuffer = payload,
            length = payload.size,
            onRelease = { inFlightReleases.incrementAndGet() },
        )
        val blockingSink = object : okio.Sink {
            override fun write(source: okio.Buffer, byteCount: Long) {
                enteredWrite.countDown()
                assertTrue(allowWriteAbort.await(5, TimeUnit.SECONDS))
                throw java.io.IOException("simulated cancel abort")
            }
            override fun flush() = Unit
            override fun timeout(): okio.Timeout = okio.Timeout.NONE
            override fun close() = Unit
        }.buffer()
        val writerThread = Thread {
            runCatching { inFlightBody.writeTo(blockingSink) }
        }
        writerThread.start()
        assertTrue(enteredWrite.await(5, TimeUnit.SECONDS), "Writer thread did not enter sink.write")

        // Concurrent cancel while writeTo() still holds local byte[] MUST NOT release budget yet!
        assertFalse(inFlightBody.releaseIfNotWriting(), "Cancel during active writeTo must defer release to writeTo finally")
        assertFalse(inFlightBody.isReleased)
        assertEquals(0, inFlightReleases.get())

        // Once sink.write aborts and writeTo() exits finally, buffer is dropped and budget is released exactly once
        allowWriteAbort.countDown()
        writerThread.join(5_000)
        assertTrue(inFlightBody.isReleased)
        assertEquals(1, inFlightReleases.get())
    }

    @Test fun earlyTunnelAuthAcceptsValidKeysAndRejectsUnauthorized() {
        val key = "gemini-SecretKey12345"
        assertTrue(CloudflareTunnelClient.isAuthorizedTunnelRequest("OPTIONS", "/v1/chat/completions", emptyList(), key))
        assertFalse(CloudflareTunnelClient.isAuthorizedTunnelRequest("POST", "/v1/chat/completions", emptyList(), key))
        assertFalse(CloudflareTunnelClient.isAuthorizedTunnelRequest("POST", "/v1/chat/completions", listOf("Authorization" to "Bearer wrong"), key))
        assertTrue(CloudflareTunnelClient.isAuthorizedTunnelRequest("POST", "/v1/chat/completions", listOf("Authorization" to "Bearer $key"), key))
        assertTrue(CloudflareTunnelClient.isAuthorizedTunnelRequest("POST", "/v1/chat/completions", listOf("x-api-key" to key), key))
        assertTrue(CloudflareTunnelClient.isAuthorizedTunnelRequest("POST", "/v1beta/models/x:streamGenerateContent", listOf("x-goog-api-key" to key), key))
        assertTrue(CloudflareTunnelClient.isAuthorizedTunnelRequest("GET", "/v1beta/models?alt=sse&key=$key", emptyList(), key))
        assertFalse(CloudflareTunnelClient.isAuthorizedTunnelRequest("GET", "/v1beta/models?key=nope", emptyList(), key))
    }

    @Test fun localGatewayEmitsSseKeepaliveCommentWhileStreamIsIdle() = runBlocking {
        val root = Files.createTempDirectory("sse-keepalive-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val remote = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        remote.createContext("/") { ex ->
            when (ex.requestURI.path) {
                "/GetAiStudioBenefitTier" -> {
                    val b = "[0]".toByteArray()
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                "/ListModels" -> {
                    val b = wireList(wireList(wire(0 to value("models/gemini-4-neon"), 3 to value("Neon"), 6 to value(65_536),
                        7 to wireList(value("generateContent")), 64 to wireList(value(1))))).toString().toByteArray()
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                else -> {
                    ex.sendResponseHeaders(200, 0)
                    ex.responseBody.use { out ->
                        val f1 = frame("part1", null).toString()
                        val f2 = frame("part2", 1, Usage(5, 2, 0, 0, 0, 7)).toString()
                        out.write(")]}'\n[[$f1,".toByteArray())
                        out.flush()
                        Thread.sleep(450)
                        out.write("$f2]]".toByteArray())
                        out.flush()
                    }
                }
            }
        }
        remote.start()
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false)
        val state = GatewayState(GatewayPreferences(config, listOf(Account(label = "acc", signedIn = true)))) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val signer = object : AccountSigner {
            override fun isEditing(accountId: String) = false
            override suspend fun material(account: Account) = SessionMaterial("SAPISID=x", "", 0, "UA", "key")
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String) =
                SignedRequest("!proof", material(account))
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
        }
        val upstream = PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:${remote.address.port}")
        val gateway = LocalGateway(state, upstream, invocations, logs, captures, sseKeepaliveIntervalMs = 120L)
        try {
            gateway.start()
            val actualPort = assertNotNull(gateway.boundPort)
            val http = OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()
            val req = Request.Builder()
                .url("http://127.0.0.1:$actualPort/v1/chat/completions")
                .header("Authorization", "Bearer ${config.apiKey}")
                .post("""{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""".toRequestBody("application/json".toMediaType()))
                .build()
            val rawSse = http.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            assertContains(rawSse, ": keepalive\n\n")
            assertContains(rawSse, "part1")
            assertContains(rawSse, "part2")
            assertContains(rawSse, "data: [DONE]")
        } finally {
            gateway.stop()
            remote.stop(0)
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun localGatewayPreHeaderKeepaliveAndConfigToggleBehaveCorrectly() = runBlocking {
        val root = Files.createTempDirectory("sse-preheader-keepalive-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mode = java.util.concurrent.atomic.AtomicReference("delayed_ok")
        val allowUpstreamFinish = CountDownLatch(1)
        val remote = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        remote.createContext("/") { ex ->
            when (ex.requestURI.path) {
                "/GetAiStudioBenefitTier" -> {
                    val b = "[0]".toByteArray()
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                "/ListModels" -> {
                    val b = wireList(wireList(wire(0 to value("models/gemini-4-neon"), 3 to value("Neon"), 6 to value(65_536),
                        7 to wireList(value("generateContent")), 64 to wireList(value(1))))).toString().toByteArray()
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                else -> when (mode.get()) {
                    "delayed_ok" -> {
                        if (!allowUpstreamFinish.await(5, TimeUnit.SECONDS)) {
                            ex.sendResponseHeaders(504, 0)
                            ex.responseBody.close()
                            return@createContext
                        }
                        ex.sendResponseHeaders(200, 0)
                        ex.responseBody.use { out ->
                            val f1 = frame("delayed-hello", 1, Usage(5, 2, 0, 0, 0, 7)).toString()
                            out.write(")]}'\n[[$f1]]".toByteArray())
                            out.flush()
                        }
                    }
                    "fast_error" -> {
                        Thread.sleep(40)
                        val body = """[3,"fast boom"]""".toByteArray()
                        ex.sendResponseHeaders(400, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                    "slow_error" -> {
                        Thread.sleep(500)
                        val body = """[3,"slow boom"]""".toByteArray()
                        ex.sendResponseHeaders(400, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                    "slow_empty" -> {
                        Thread.sleep(500)
                        ex.sendResponseHeaders(200, 0)
                        ex.responseBody.use { it.write(")]}'\n[]".toByteArray()) }
                    }
                    "slow_split_off" -> {
                        Thread.sleep(320)
                        ex.sendResponseHeaders(200, 0)
                        ex.responseBody.use { out ->
                            val f1 = frame("off-part1", null).toString()
                            val f2 = frame("off-part2", 1, Usage(5, 2, 0, 0, 0, 7)).toString()
                            out.write(")]}'\n[[$f1,".toByteArray())
                            out.flush()
                            Thread.sleep(260)
                            out.write("$f2]]".toByteArray())
                            out.flush()
                        }
                    }
                }
            }
        }
        remote.start()
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false, sseKeepalive = true)
        val state = GatewayState(GatewayPreferences(config, listOf(Account(label = "acc", signedIn = true)))) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val signer = object : AccountSigner {
            override fun isEditing(accountId: String) = false
            override suspend fun material(account: Account) = SessionMaterial("SAPISID=x", "", 0, "UA", "key")
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String) =
                SignedRequest("!proof", material(account))
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
        }
        val upstream = PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:${remote.address.port}")
        val gateway = LocalGateway(
            state, upstream, invocations, logs, captures,
            sseKeepaliveIntervalMs = 120L,
            ssePreHeaderKeepaliveMs = 250L,
        )
        try {
            gateway.start()
            val actualPort = assertNotNull(gateway.boundPort)
            val http = OkHttpClient.Builder().readTimeout(15, TimeUnit.SECONDS).build()
            fun sseRequest(tunnelToken: String? = null) = Request.Builder()
                .url("http://127.0.0.1:$actualPort/v1/chat/completions")
                .header("Authorization", "Bearer ${config.apiKey}")
                .apply { if (tunnelToken != null) header(LocalGateway.TUNNEL_ORIGIN_HEADER, tunnelToken) }
                .post("""{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""".toRequestBody("application/json".toMediaType()))
                .build()

            // 0. Local/LAN direct request (no tunnel token or spoofed token) MUST NOT commit 200 early even past 250ms
            mode.set("slow_error")
            http.newCall(sseRequest(tunnelToken = null)).execute().use { resp ->
                assertEquals(400, resp.code, "Direct local request must preserve raw HTTP 400 past pre-header threshold")
                assertContains(resp.body?.string().orEmpty(), "slow boom")
            }
            http.newCall(sseRequest(tunnelToken = "spoofed-wrong-token")).execute().use { resp ->
                assertEquals(400, resp.code, "Spoofed tunnel marker header must be ignored and preserve raw HTTP 400")
                assertContains(resp.body?.string().orEmpty(), "slow boom")
            }

            // 1. Tunnel request: pre-header timeout (250ms) MUST commit 200 + >=2 ": keepalive" lines BEFORE upstream sends headers
            mode.set("delayed_ok")
            var keepaliveSeenBeforeUpstream = 0
            val delayedBody = StringBuilder()
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(200, resp.code)
                val reader = resp.body!!.charStream().buffered()
                while (true) {
                    val line = reader.readLine() ?: break
                    delayedBody.append(line).append('\n')
                    if (line == ": keepalive" && allowUpstreamFinish.count > 0) {
                        keepaliveSeenBeforeUpstream++
                        if (keepaliveSeenBeforeUpstream >= 2) {
                            allowUpstreamFinish.countDown()
                        }
                    }
                }
            }
            val delayedText = delayedBody.toString()
            assertTrue(
                keepaliveSeenBeforeUpstream >= 2,
                "Expected >=2 keepalive comments flushed BEFORE upstream unblocked, got $keepaliveSeenBeforeUpstream:\n$delayedText",
            )
            assertContains(delayedText, "delayed-hello")
            assertContains(delayedText, "data: [DONE]")

            // 2. Tunnel fast error (< 250ms) MUST still return real HTTP error status (NOT early 200)
            mode.set("fast_error")
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(400, resp.code, "Fast error before pre-header threshold must keep real HTTP 400 status")
                assertContains(resp.body?.string().orEmpty(), "fast boom")
            }

            // 3. Tunnel slow error (> 250ms) after early 200 emits SSE error event and records real error status
            mode.set("slow_error")
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                assertContains(body, ": keepalive\n\n")
                assertContains(body, "slow boom")
                assertContains(body, "data: [DONE]")
            }
            val lastSlowErr = withTimeout(2_000) {
                invocations.visible.first { map ->
                    map.values.maxByOrNull { it.startedAt }?.status != InvocationStatus.ACTIVE
                }
            }.values.maxByOrNull { it.startedAt }
            assertEquals(InvocationStatus.ERROR, lastSlowErr?.status)
            assertEquals(400, lastSlowErr?.httpStatus)

            // 4. Tunnel slow empty upstream (> 250ms) after early 200 emits SSE 502 error and records 502 ERROR
            mode.set("slow_empty")
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                assertContains(body, ": keepalive\n\n")
                assertContains(body, "上游在返回完整生成结果前结束了响应")
                assertContains(body, "data: [DONE]")
            }
            val lastSlowEmpty = withTimeout(2_000) {
                invocations.visible.first { map ->
                    map.values.maxByOrNull { it.startedAt }?.status != InvocationStatus.ACTIVE
                }
            }.values.maxByOrNull { it.startedAt }
            assertEquals(InvocationStatus.ERROR, lastSlowEmpty?.status)
            assertEquals(502, lastSlowEmpty?.httpStatus)

            // 5. Disabling tunnelPreHeaderKeepalive disables early 200 for tunnel while keeping mid-stream sseKeepalive ON
            state.update { it.copy(config = it.config.copy(tunnelPreHeaderKeepalive = false, sseKeepalive = true)) }
            mode.set("slow_error")
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(400, resp.code, "When tunnelPreHeaderKeepalive=false, slow error must return raw HTTP 400")
                assertContains(resp.body?.string().orEmpty(), "slow boom")
            }
            mode.set("slow_split_off")
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                assertContains(body, ": keepalive\n\n")
                assertContains(body, "off-part1")
                assertContains(body, "off-part2")
            }

            // 6. Enabling tunnelPreHeaderKeepalive=true while sseKeepalive=false MUST emit pre-header keepalive
            // BEFORE first real chunk, then STOP emitting keepalive comments during subsequent mid-stream idle!
            state.update { it.copy(config = it.config.copy(tunnelPreHeaderKeepalive = true, sseKeepalive = false)) }
            mode.set("slow_split_off") // waits 320ms (>250ms preHeader) -> emits off-part1 -> pauses 260ms (>120ms midStream) -> emits off-part2
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                val firstPartIdx = body.indexOf("off-part1")
                val secondPartIdx = body.indexOf("off-part2")
                assertTrue(firstPartIdx > 0 && secondPartIdx > firstPartIdx, "Expected both parts in SSE body:\n$body")
                val beforeFirst = body.substring(0, firstPartIdx)
                val betweenParts = body.substring(firstPartIdx, secondPartIdx)
                assertContains(beforeFirst, ": keepalive\n\n", message = "Expected pre-header keepalive before off-part1:\n$body")
                assertFalse(": keepalive" in betweenParts, "When sseKeepalive=false, no mid-stream keepalive should fire after first real chunk:\n$body")
            }

            // 7. Disabling both switches turns off BOTH pre-header early 200 and mid-stream comments
            state.update { it.copy(config = it.config.copy(sseKeepalive = false, tunnelPreHeaderKeepalive = false)) }
            mode.set("slow_split_off")
            http.newCall(sseRequest(tunnelToken = gateway.tunnelOriginToken)).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = resp.body?.string().orEmpty()
                assertFalse(": keepalive" in body, "When both switches are false, no keepalive comments should be emitted:\n$body")
                assertContains(body, "off-part1")
                assertContains(body, "off-part2")
                assertContains(body, "data: [DONE]")
            }
        } finally {
            gateway.stop()
            remote.stop(0)
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun liveNamedTunnelEndToEndIfTokenProvided() = runBlocking {
        val rawToken = System.getenv("CF_TUNNEL_LIVE_TEST_TOKEN")?.trim().orEmpty()
        if (rawToken.isEmpty()) return@runBlocking
        val runLongKeepaliveTest = System.getenv("CF_TUNNEL_TEST_SSE_TIMEOUT") == "1"

        val localServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val localPort = localServer.address.port
        val cancelObserved = CountDownLatch(1)
        val unauthOriginHits = java.util.concurrent.atomic.AtomicInteger(0)
        val testApiKey = "test-secret-key"
        val trustedMarker = "live-trusted-tunnel-marker"

        localServer.createContext("/v1/models") { ex ->
            val host = ex.requestHeaders.getFirst("Host").orEmpty()
            val auth = ex.requestHeaders.getFirst("Authorization").orEmpty()
            val marker = ex.requestHeaders.getFirst(LocalGateway.TUNNEL_ORIGIN_HEADER).orEmpty()
            val body = """{"ok":true,"host":"$host","auth":"$auth","marker":"$marker"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.responseHeaders.add("Access-Control-Allow-Origin", ex.requestHeaders.getFirst("Origin") ?: "*")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        localServer.createContext("/v1/unauth-probe") { ex ->
            unauthOriginHits.incrementAndGet()
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }
        localServer.createContext("/v1/chat/completions") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.responseHeaders.add("Cache-Control", "no-cache")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { out ->
                for (i in 1..4) {
                    out.write("data: {\"chunk\":$i}\n\n".toByteArray())
                    out.flush()
                    Thread.sleep(250)
                }
                out.write("data: [DONE]\n\n".toByteArray())
                out.flush()
            }
        }
        localServer.createContext("/v1/cancel-test") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.sendResponseHeaders(200, 0)
            try {
                ex.responseBody.use { out ->
                    out.write("data: {\"started\":true}\n\n".toByteArray())
                    out.flush()
                    for (i in 1..60) {
                        Thread.sleep(200)
                        out.write("data: {\"tick\":$i}\n\n".toByteArray())
                        out.flush()
                    }
                }
            } catch (_: Exception) {
                cancelObserved.countDown()
            }
        }
        localServer.createContext("/v1/keepalive-140s") { ex ->
            ex.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            ex.responseHeaders.add("Cache-Control", "no-cache")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { out ->
                out.write("data: {\"stage\":\"before_idle\"}\n\n".toByteArray())
                out.flush()
                // Stay silent of real data events for 140 seconds (past Cloudflare 100s & 125s 524 limits),
                // sending ONLY standard SSE comment lines every 25s.
                repeat(5) { idx ->
                    Thread.sleep(25_000)
                    out.write(": keepalive-${idx + 1}\n\n".toByteArray())
                    out.flush()
                }
                Thread.sleep(15_000)
                out.write("data: {\"stage\":\"after_140s_comments\"}\n\n".toByteArray())
                out.write("data: [DONE]\n\n".toByteArray())
                out.flush()
            }
        }
        localServer.start()

        val client = CloudflareTunnelClient(
            localPortProvider = { localPort },
            apiKeyProvider = { testApiKey },
            tunnelOriginToken = trustedMarker,
            enforceIngressPort = false,
            onDebug = { println("TUNNEL_DEBUG: $it") },
        )
        try {
            client.start(rawToken)
            val connected = withTimeout(25_000) {
                client.status.first {
                    it.phase == CloudflareTunnelPhase.CONNECTED || it.phase == CloudflareTunnelPhase.FAILED
                }
            }
            assertEquals(CloudflareTunnelPhase.CONNECTED, connected.phase, "Tunnel failed: ${connected.error}")
            assertTrue(connected.location.isNotBlank(), "Expected Cloudflare colo location")
            println("LIVE_TUNNEL_CONNECTED: colo=${connected.location} uuid=${connected.connectionId}")

            val withHosts = withTimeout(10_000) {
                client.status.first { it.hostnames.isNotEmpty() }
            }
            val hostname = withHosts.hostnames.first()
            println("LIVE_TUNNEL_HOSTNAME: https://$hostname")
            delay(1_500)

            val http = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(200, TimeUnit.SECONDS)
                .callTimeout(210, TimeUnit.SECONDS)
                .build()

            // 0. Unauthenticated POST MUST be rejected 401 at tunnel layer BEFORE hitting origin or buffering body
            val unauthReq = Request.Builder()
                .url("https://$hostname/v1/unauth-probe")
                .header("Origin", "https://example.github.io")
                .post(ByteArray(256 * 1024) { 0x41 }.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            http.newCall(unauthReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                println("LIVE_UNAUTH_REJECT: status=${resp.code} acao=${resp.header("Access-Control-Allow-Origin")} body=$text")
                assertEquals(401, resp.code)
                assertEquals("https://example.github.io", resp.header("Access-Control-Allow-Origin"))
                assertEquals(0, unauthOriginHits.get(), "Unauthenticated request must not reach local origin")
                assertEquals(0L, client.currentBufferedBytes, "Rejected request must leave 0 buffered bytes")
            }

            // 1. Standard JSON + CORS + Host rewrite + Authorization passthrough + trusted marker injection
            val getReq = Request.Builder()
                .url("https://$hostname/v1/models")
                .header("Authorization", "Bearer $testApiKey")
                .header("Origin", "https://example.github.io")
                .header(LocalGateway.TUNNEL_ORIGIN_HEADER, "spoofed-external-marker")
                .get()
                .build()
            http.newCall(getReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                println("LIVE_HTTP_GET: status=${resp.code} acao=${resp.header("Access-Control-Allow-Origin")} body=$text")
                assertEquals(200, resp.code, "Unexpected status: $text")
                assertContains(text, "\"host\":\"127.0.0.1:$localPort\"")
                assertContains(text, "\"auth\":\"Bearer $testApiKey\"")
                assertContains(text, "\"marker\":\"$trustedMarker\"")
                assertEquals("https://example.github.io", resp.header("Access-Control-Allow-Origin"))
            }

            // 2. Real SSE streaming chunk-by-chunk delivery
            val sseReq = Request.Builder()
                .url("https://$hostname/v1/chat/completions")
                .header("Authorization", "Bearer $testApiKey")
                .post("""{"stream":true}""".toRequestBody("application/json".toMediaType()))
                .build()
            val timestamps = mutableListOf<Long>()
            val sseLines = mutableListOf<String>()
            http.newCall(sseReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertContains(resp.header("Content-Type").orEmpty(), "text/event-stream")
                val reader = resp.body!!.charStream().buffered()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data: ")) {
                        timestamps.add(System.currentTimeMillis())
                        sseLines.add(line)
                    }
                }
            }
            val spreadMs = (timestamps.lastOrNull() ?: 0L) - (timestamps.firstOrNull() ?: 0L)
            println("LIVE_SSE_STREAM: events=${sseLines.size} spreadMs=$spreadMs lines=$sseLines")
            assertEquals(5, sseLines.size)
            assertTrue(spreadMs >= 400, "Expected incremental streaming, got spreadMs=$spreadMs")
            assertEquals(0L, client.currentBufferedBytes, "Request body buffer budget must be released after stream")

            // 3. Client disconnect cancellation (RST_STREAM -> local origin aborted)
            val cancelCall = http.newCall(
                Request.Builder()
                    .url("https://$hostname/v1/cancel-test")
                    .header("Authorization", "Bearer $testApiKey")
                    .post("""{"cancel":true}""".toRequestBody("application/json".toMediaType()))
                    .build(),
            )
            cancelCall.execute().use { resp ->
                assertEquals(200, resp.code)
                val firstLine = resp.body!!.charStream().buffered().readLine()
                println("LIVE_CANCEL_FIRST_LINE: $firstLine")
                cancelCall.cancel()
            }
            val cancelledOnOrigin = cancelObserved.await(6, TimeUnit.SECONDS)
            println("LIVE_CANCEL_PROPAGATED_TO_ORIGIN: $cancelledOnOrigin")
            assertTrue(cancelledOnOrigin, "Expected RST_STREAM from Cloudflare to cancel local origin stream")

            // 4. Empirical 140s Cloudflare 524 vs SSE comment keepalive test
            if (runLongKeepaliveTest) {
                val startMs = System.currentTimeMillis()
                val keepReq = Request.Builder()
                    .url("https://$hostname/v1/keepalive-140s")
                    .header("Authorization", "Bearer $testApiKey")
                    .post("""{"keepalive":true}""".toRequestBody("application/json".toMediaType()))
                    .build()
                val receivedComments = mutableListOf<String>()
                val receivedData = mutableListOf<String>()
                var keepStatus = 0
                http.newCall(keepReq).execute().use { resp ->
                    keepStatus = resp.code
                    val reader = resp.body!!.charStream().buffered()
                    while (true) {
                        val line = reader.readLine() ?: break
                        val elapsed = (System.currentTimeMillis() - startMs) / 1000
                        if (line.startsWith(":")) {
                            receivedComments.add("${elapsed}s:$line")
                            println("LIVE_140S_COMMENT @ ${elapsed}s: $line")
                        } else if (line.startsWith("data: ")) {
                            receivedData.add("${elapsed}s:$line")
                            println("LIVE_140S_DATA @ ${elapsed}s: $line")
                        }
                    }
                }
                val totalSec = (System.currentTimeMillis() - startMs) / 1000
                println("LIVE_140S_RESULT: status=$keepStatus totalSec=${totalSec}s comments=${receivedComments.size} data=${receivedData.size}")
                assertEquals(200, keepStatus)
                assertEquals(5, receivedComments.size, "Expected all 5 SSE keepalive comments to pass through Cloudflare")
                assertEquals(3, receivedData.size, "Expected before_idle + after_140s_comments + [DONE] without Cloudflare 524!")
            }
        } finally {
            client.stop()
            localServer.stop(0)
        }
    }

    @Test fun rejectedAndUnmappedStreamsStillCreditHttp2FlowControlWindow() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val group = io.netty.channel.nio.NioEventLoopGroup(1)
        val client = CloudflareTunnelClient(
            localPortProvider = { 18080 },
            apiKeyProvider = { "gemini-expected-key" },
            tunnelOriginToken = "trusted-origin-token",
            logs = null,
            enforceIngressPort = false,
        )
        client.applyRemoteConfig("""{"config":{"ingress":[{"hostname":"tunnel.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}""")
        val channel = io.netty.channel.embedded.EmbeddedChannel(client.createFrameRouterForTest(scope, group))
        try {
            fun stubStream(id: Int) = object : io.netty.handler.codec.http2.Http2FrameStream {
                override fun id(): Int = id
                override fun state(): io.netty.handler.codec.http2.Http2Stream.State =
                    io.netty.handler.codec.http2.Http2Stream.State.HALF_CLOSED_LOCAL
            }

            // 1. Unauthenticated POST is rejected immediately with 401 (no RST_STREAM),
            //    and every subsequent discarded DATA frame must emit a WINDOW_UPDATE crediting flow control.
            val stream3 = stubStream(3)
            val unauthHeaders = io.netty.handler.codec.http2.DefaultHttp2Headers().apply {
                method("POST")
                path("/v1/chat/completions")
                authority("tunnel.example.com")
            }
            channel.writeInbound(io.netty.handler.codec.http2.DefaultHttp2HeadersFrame(unauthHeaders, false).stream(stream3))
            val respHead = assertNotNull(channel.readOutbound<io.netty.handler.codec.http2.Http2HeadersFrame>())
            assertEquals("401", respHead.headers().status().toString())
            val respBody = assertNotNull(channel.readOutbound<io.netty.handler.codec.http2.Http2DataFrame>())
            assertTrue(respBody.isEndStream)
            respBody.release()
            assertNull(channel.readOutbound<Any>(), "Must not emit RST_STREAM after 401 response")

            var creditedBytes = 0
            for (i in 0 until 8) {
                val payload = io.netty.buffer.Unpooled.wrappedBuffer(ByteArray(16 * 1024) { 0x41 })
                channel.writeInbound(
                    io.netty.handler.codec.http2.DefaultHttp2DataFrame(payload, i == 7).stream(stream3),
                )
                val wu = assertNotNull(
                    channel.readOutbound<io.netty.handler.codec.http2.Http2WindowUpdateFrame>(),
                    "Expected WINDOW_UPDATE for discarded DATA frame #$i",
                )
                assertEquals(3, wu.stream().id())
                assertEquals(16 * 1024, wu.windowSizeIncrement())
                creditedBytes += wu.windowSizeIncrement()
            }
            assertEquals(128 * 1024, creditedBytes)
            assertEquals(0L, client.currentBufferedBytes)

            // 2. Unmapped stream (e.g. 501 WebSocket rejection) receiving pipelined DATA must also credit flow control.
            val stream5 = stubStream(5)
            val wsHeaders = io.netty.handler.codec.http2.DefaultHttp2Headers().apply {
                method("GET")
                path("/ws")
                set(CloudflareHeaderCodec.INTERNAL_UPGRADE_HEADER, CloudflareHeaderCodec.WEBSOCKET_UPGRADE)
            }
            channel.writeInbound(io.netty.handler.codec.http2.DefaultHttp2HeadersFrame(wsHeaders, false).stream(stream5))
            val wsResp = assertNotNull(channel.readOutbound<io.netty.handler.codec.http2.Http2HeadersFrame>())
            assertEquals("501", wsResp.headers().status().toString())

            channel.writeInbound(
                io.netty.handler.codec.http2.DefaultHttp2DataFrame(
                    io.netty.buffer.Unpooled.wrappedBuffer(ByteArray(4096) { 0x42 }),
                    true,
                ).stream(stream5),
            )
            val wsWu = assertNotNull(channel.readOutbound<io.netty.handler.codec.http2.Http2WindowUpdateFrame>())
            assertEquals(5, wsWu.stream().id())
            assertEquals(4096, wsWu.windowSizeIncrement())
        } finally {
            channel.finishAndReleaseAll()
            group.shutdownGracefully().syncUninterruptibly()
            scope.cancel()
        }
    }

    @Test fun orderAddressesPrefersIpv4AheadOfIpv6() {
        val v6a = java.net.InetAddress.getByName("2606:4700:a0::8")
        val v6b = java.net.InetAddress.getByName("2606:4700:a0::2")
        val v4a = java.net.InetAddress.getByName("198.41.192.77")
        val v4b = java.net.InetAddress.getByName("198.41.192.7")
        val ordered = CloudflareTunnelClient.orderAddressesPreferringIpv4(listOf(v6a, v6b, v4a, v4b, v4a))
        assertEquals(listOf(v4a, v4b, v6a, v6b), ordered)
    }

    @Test fun aggregatesMultiConnectionTunnelStatusAndClampsConfigConnections() {
        assertEquals(1, GatewayConfig(cloudflareTunnelConnections = 0).normalized().cloudflareTunnelConnections)
        assertEquals(4, GatewayConfig(cloudflareTunnelConnections = 9).normalized().cloudflareTunnelConnections)
        assertEquals(1, GatewayConfig().cloudflareTunnelConnections)

        val partial = CloudflareTunnelClient.aggregateSlotStates(
            slots = mapOf(
                0 to CloudflareTunnelClient.SlotState(CloudflareTunnelPhase.CONNECTED, location = "nrt10", connectionId = "c0", connectedSinceMs = 100L),
                1 to CloudflareTunnelClient.SlotState(CloudflareTunnelPhase.RECONNECTING, error = "reconnecting"),
                2 to CloudflareTunnelClient.SlotState(CloudflareTunnelPhase.CONNECTED, location = "fra18", connectionId = "c2", connectedSinceMs = 200L),
                3 to CloudflareTunnelClient.SlotState(CloudflareTunnelPhase.CONNECTED, location = "nrt10", connectionId = "c3", connectedSinceMs = 150L),
            ),
            targetConnections = 4,
            hostnames = listOf("tunnel.example.com"),
        )
        assertEquals(CloudflareTunnelPhase.CONNECTED, partial.phase)
        assertEquals(3, partial.activeConnections)
        assertEquals(4, partial.targetConnections)
        assertEquals("nrt10, fra18", partial.location)
        assertEquals(100L, partial.connectedSinceMs)
        assertNull(partial.error)

        val allFailed = CloudflareTunnelClient.aggregateSlotStates(
            slots = mapOf(
                0 to CloudflareTunnelClient.SlotState(CloudflareTunnelPhase.FAILED, error = "bad token"),
                1 to CloudflareTunnelClient.SlotState(CloudflareTunnelPhase.FAILED, error = "bad token"),
            ),
            targetConnections = 2,
            hostnames = emptyList(),
        )
        assertEquals(CloudflareTunnelPhase.FAILED, allFailed.phase)
        assertEquals("bad token", allFailed.error)
        assertEquals(0, allFailed.activeConnections)
    }

    @Test fun perHostIpRotationCoversAllEvenSizedAddresses() {
        val endpoints = listOf(
            TunnelEdgeEndpoint("region1.v2.argotunnel.com", 7844),
            TunnelEdgeEndpoint("region2.v2.argotunnel.com", 7844),
        )
        val hostAttempts = HashMap<String, Int>()
        val visited = LinkedHashMap<String, MutableList<Int>>()
        for (attempt in 0 until 8) {
            val (endpoint, ipIndex) = CloudflareTunnelClient.selectEndpointAndIpIndex(
                endpoints = endpoints,
                connIndex = 0,
                attempt = attempt,
                hostAttempts = hostAttempts,
            )
            visited.getOrPut(endpoint.host) { mutableListOf() }.add(ipIndex % 4)
        }
        assertEquals(listOf(0, 1, 2, 3), visited["region1.v2.argotunnel.com"]?.toList())
        assertEquals(listOf(0, 1, 2, 3), visited["region2.v2.argotunnel.com"]?.toList())
    }

    @Test fun staleGenerationConfigRejectedAndStopCancelsPendingDiscovery() = runBlocking {
        val discoveryStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val client = CloudflareTunnelClient(
            localPortProvider = { 18080 },
            edgeDiscoveryOverride = {
                discoveryStarted.complete(Unit)
                kotlinx.coroutines.delay(10_000L)
                emptyList()
            },
        )
        val rawToken = Base64.getEncoder().encodeToString(
            """{"a":"acct","t":"${UUID.randomUUID()}","s":"c2VjcmV0"}""".toByteArray(),
        )
        client.start(rawToken, connectionCount = 1)
        kotlinx.coroutines.withTimeout(2_000L) { discoveryStarted.await() }

        // A stale session from generation 0 pushing v99 must NOT poison generation 1.
        val staleReply = client.applyRemoteConfig(
            """{"version":99,"config":{"ingress":[{"hostname":"old.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}""",
            generation = 0L,
        )
        assertTrue(staleReply.contains("err"))
        assertNull(client.currentIngressConfig())

        // Generation 1 pushing a lower version (v2) must still be accepted.
        val freshReply = client.applyRemoteConfig(
            """{"version":2,"config":{"ingress":[{"hostname":"new.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}""",
            generation = 1L,
        )
        assertTrue(freshReply.contains("\"lastAppliedVersion\":2"))
        assertEquals(listOf("new.example.com"), client.currentIngressConfig()?.forwardHostnames)

        // Stopping during a 10s edge discovery must cancel discovery immediately instead of blocking.
        val stopElapsedMs = kotlin.system.measureTimeMillis { client.stop() }
        assertTrue(stopElapsedMs < 2_000L, "stop() took ${stopElapsedMs}ms while edge discovery was pending")
        assertEquals(CloudflareTunnelPhase.STOPPED, client.status.value.phase)
    }

    @Test fun edgeAddressSelectionAvoidsInUseAndExcludedIpsAndDetectsEdupconn() {
        val ips = listOf("198.41.200.13", "198.41.200.23", "198.41.200.33", "198.41.200.43")
            .map { java.net.InetAddress.getByName(it) }
        val chosen = CloudflareTunnelClient.selectEdgeAddress(
            candidates = ips,
            startIndex = 0,
            inUseAddresses = setOf("198.41.200.13"),
            excludedAddresses = setOf("198.41.200.23"),
        )
        assertEquals("198.41.200.33", chosen?.hostAddress)

        // When primary has only in-use/excluded IPs, cross-endpoint selection picks a fresh unused+non-excluded IP from fallback
        // instead of re-selecting an excluded IP from primary.
        val fallbackRegionIps = listOf("198.41.192.7", "198.41.192.27").map { java.net.InetAddress.getByName(it) }
        val crossEndpointFresh = CloudflareTunnelClient.selectEdgeAddress(
            candidates = ips,
            fallbackCandidates = fallbackRegionIps,
            startIndex = 0,
            inUseAddresses = setOf("198.41.200.13", "198.41.200.23"),
            excludedAddresses = setOf("198.41.200.33", "198.41.200.43"),
        )
        assertEquals("198.41.192.7", crossEndpointFresh?.hostAddress)

        // When all endpoints' remaining unused IPs are excluded, fall back to an unused IP before colliding with in-use slots.
        val fallbackUnused = CloudflareTunnelClient.selectEdgeAddress(
            candidates = ips,
            startIndex = 0,
            inUseAddresses = setOf("198.41.200.13", "198.41.200.23"),
            excludedAddresses = setOf("198.41.200.33", "198.41.200.43"),
        )
        assertEquals("198.41.200.33", fallbackUnused?.hostAddress)

        assertTrue(CloudflareTunnelClient.isDuplicateConnectionCause("EDUPCONN"))
        assertTrue(CloudflareTunnelClient.isDuplicateConnectionCause("Duplicate connection"))
        assertTrue(CloudflareTunnelClient.isDuplicateConnectionCause("already connected to edge"))
        assertFalse(CloudflareTunnelClient.isDuplicateConnectionCause("Invalid tunnel credentials"))

        // Effective connection count caps to distinct available edge IPs when fewer than requested.
        val twoIpEndpoint = listOf(TunnelEdgeEndpoint("region1.v2.argotunnel.com", 7844, ips.take(2)))
        assertEquals(2, CloudflareTunnelClient.effectiveConnectionCount(4, twoIpEndpoint))
        assertEquals(4, CloudflareTunnelClient.effectiveConnectionCount(4, listOf(TunnelEdgeEndpoint("region1.v2.argotunnel.com", 7844))))
    }

    @Test fun ingressCatchAllAndOriginRequestValidationMatchesCloudflared() {
        // Last catch-all rule with hostname "*" is valid per cloudflared, and disableChunkedEncoding=true + connectTimeout apply cleanly.
        // Official cloudflared JSON numeric connectTimeout is in whole seconds (e.g. 180 -> 180_000 ms, never silently clamped to 120s),
        // and explicit rule connectTimeout: 0 overrides top-level (0 = no extra dial timeout).
        val starCatchAll = CloudflareIngressConfig.parse(
            """{"version":1,"config":{"originRequest":{"connectTimeout":"15s"},"ingress":[{"hostname":"api.example.com","service":"http://127.0.0.1:18080","originRequest":{"httpHostHeader":"","noTLSVerify":false,"disableChunkedEncoding":true,"connectTimeout":180}},{"hostname":"zero.example.com","service":"http://127.0.0.1:18080","originRequest":{"connectTimeout":0}},{"hostname":"*","service":"http_status:404"}]}}""",
        )
        assertEquals(listOf("api.example.com", "zero.example.com"), starCatchAll.forwardHostnames)
        assertEquals(CloudflareIngressAction.HttpStatus(404), starCatchAll.match("other.example.com", "/"))
        assertEquals(180_000L, starCatchAll.matchRuleCanonicalEncodedPath("api.example.com", "/").connectTimeoutMs)
        assertEquals(0L, starCatchAll.matchRuleCanonicalEncodedPath("zero.example.com", "/").connectTimeoutMs)
        assertEquals(15_000L, starCatchAll.matchRuleCanonicalEncodedPath("other.example.com", "/").connectTimeoutMs)
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":5,"config":{"ingress":[{"hostname":"api.example.com","service":"http://127.0.0.1:18080","originRequest":{"connectTimeout":"-5s"}},{"service":"http_status:404"}]}}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":6,"config":{"ingress":[{"hostname":"api.example.com","service":"http://127.0.0.1:18080","originRequest":{"connectTimeout":"999999999999999999999h"}},{"service":"http_status:404"}]}}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":7,"config":{"ingress":[{"hostname":"api.example.com","service":"http://127.0.0.1:18080","originRequest":{"connectTimeout":999999999999}},{"service":"http_status:404"}]}}""",
            )
        }

        // Middle catch-all rule must be rejected.
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":2,"config":{"ingress":[{"hostname":"*","service":"http_status:404"},{"hostname":"api.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":2,"config":{"ingress":[{"service":"http_status:404"},{"hostname":"api.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}""",
            )
        }

        // Unsupported active originRequest parameters must be rejected rather than silently acknowledged.
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":3,"config":{"ingress":[{"hostname":"api.example.com","service":"http://127.0.0.1:18080","originRequest":{"httpHostHeader":"internal.local"}},{"service":"http_status:404"}]}}""",
            )
        }
        assertFailsWith<IllegalArgumentException> {
            CloudflareIngressConfig.parse(
                """{"version":4,"config":{"originRequest":{"http2Origin":true},"ingress":[{"hostname":"api.example.com","service":"http://127.0.0.1:18080"},{"service":"http_status:404"}]}}""",
            )
        }
    }

    @Test fun trailingHeadersDoNotOverwriteInitialRequestAndNonEndStreamTrailerRejected() = runBlocking {
        val received = kotlinx.coroutines.CompletableDeferred<Pair<String, String>>()
        val localServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        localServer.createContext("/") { ex ->
            val body = ex.requestBody.readBytes().decodeToString()
            received.complete("${ex.requestMethod} ${ex.requestURI.rawPath}" to body)
            val reply = """{"ok":true}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, reply.size.toLong())
            ex.responseBody.use { it.write(reply) }
        }
        localServer.start()
        val localPort = localServer.address.port

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val group = io.netty.channel.nio.NioEventLoopGroup(1)
        val client = CloudflareTunnelClient(
            localPortProvider = { localPort },
            apiKeyProvider = { "gemini-expected-key" },
            tunnelOriginToken = "trusted-origin-token",
            logs = null,
            enforceIngressPort = false,
        )
        client.applyRemoteConfig("""{"config":{"ingress":[{"hostname":"tunnel.example.com","service":"http://127.0.0.1:$localPort"},{"service":"http_status:404"}]}}""")
        val channel = io.netty.channel.embedded.EmbeddedChannel(client.createFrameRouterForTest(scope, group))
        try {
            fun stubStream(id: Int) = object : io.netty.handler.codec.http2.Http2FrameStream {
                override fun id(): Int = id
                override fun state(): io.netty.handler.codec.http2.Http2Stream.State =
                    io.netty.handler.codec.http2.Http2Stream.State.OPEN
            }

            // 1. Valid POST + DATA + trailing HEADERS (endStream=true) preserves original POST /v1/chat/completions & body.
            val stream3 = stubStream(3)
            val initHeaders = io.netty.handler.codec.http2.DefaultHttp2Headers().apply {
                method("POST")
                path("/v1/chat/completions")
                authority("tunnel.example.com")
                set("authorization", "Bearer gemini-expected-key")
                set("content-type", "application/json")
            }
            channel.writeInbound(io.netty.handler.codec.http2.DefaultHttp2HeadersFrame(initHeaders, false).stream(stream3))
            channel.writeInbound(
                io.netty.handler.codec.http2.DefaultHttp2DataFrame(
                    io.netty.buffer.Unpooled.wrappedBuffer("""{"hello":"world"}""".toByteArray()),
                    false,
                ).stream(stream3),
            )
            val trailers = io.netty.handler.codec.http2.DefaultHttp2Headers().apply {
                set("x-trailer-checksum", "abc123")
            }
            channel.writeInbound(io.netty.handler.codec.http2.DefaultHttp2HeadersFrame(trailers, true).stream(stream3))

            val (methodAndPath, forwardedBody) = kotlinx.coroutines.withTimeout(5_000L) { received.await() }
            assertEquals("POST /v1/chat/completions", methodAndPath)
            assertEquals("""{"hello":"world"}""", forwardedBody)

            // 2. Malformed trailing HEADERS without endStream=true must be rejected with 400.
            val stream5 = stubStream(5)
            channel.writeInbound(io.netty.handler.codec.http2.DefaultHttp2HeadersFrame(initHeaders, false).stream(stream5))
            channel.writeInbound(io.netty.handler.codec.http2.DefaultHttp2HeadersFrame(trailers, false).stream(stream5))
            var badTrailerResp: io.netty.handler.codec.http2.Http2HeadersFrame? = null
            while (true) {
                val frame = channel.readOutbound<Any>() ?: break
                if (frame is io.netty.handler.codec.http2.Http2HeadersFrame && frame.stream()?.id() == 5) {
                    badTrailerResp = frame
                    break
                }
                io.netty.util.ReferenceCountUtil.release(frame)
            }
            assertEquals("400", assertNotNull(badTrailerResp).headers().status().toString())
        } finally {
            channel.finishAndReleaseAll()
            group.shutdownGracefully().syncUninterruptibly()
            scope.cancel()
            localServer.stop(0)
        }
    }

    @Test fun triggerReconnectDuringPendingDialKeepsRetryLoopAlive() = runBlocking {
        // Inject controlled pending ChannelPromises so we deterministically cancel an active pending
        // ChannelFuture (producing Netty's CancellationException) and verify the retry loop continues.
        val attempts = java.util.concurrent.atomic.AtomicInteger(0)
        val firstPromiseReady = kotlinx.coroutines.CompletableDeferred<io.netty.channel.DefaultChannelPromise>()
        val secondAttemptReached = kotlinx.coroutines.CompletableDeferred<Unit>()
        val seenReconnectReason = java.util.concurrent.atomic.AtomicBoolean(false)
        val embeddedChannels = mutableListOf<io.netty.channel.embedded.EmbeddedChannel>()
        val client = CloudflareTunnelClient(
            localPortProvider = { 18080 },
            edgeDiscoveryOverride = {
                listOf(TunnelEdgeEndpoint("127.0.0.1", 7844, listOf(java.net.InetAddress.getByName("127.0.0.1"))))
            },
            connectFutureOverride = {
                val ch = io.netty.channel.embedded.EmbeddedChannel()
                synchronized(embeddedChannels) { embeddedChannels.add(ch) }
                val n = attempts.incrementAndGet()
                val promise = object : io.netty.channel.DefaultChannelPromise(ch) {
                    override fun addListener(
                        listener: io.netty.util.concurrent.GenericFutureListener<out io.netty.util.concurrent.Future<in Void>>,
                    ): io.netty.channel.ChannelPromise {
                        val result = super.addListener(listener)
                        if (n == 1) firstPromiseReady.complete(this)
                        return result
                    }
                }
                if (n >= 2) secondAttemptReached.complete(Unit)
                promise
            },
            onDebug = { msg ->
                if ("检测到网络切换，正在重连" in msg) seenReconnectReason.set(true)
            },
        )
        val rawToken = Base64.getEncoder().encodeToString(
            """{"a":"acct","t":"${UUID.randomUUID()}","s":"c2VjcmV0"}""".toByteArray(),
        )
        try {
            client.start(rawToken, connectionCount = 1)
            val firstPromise = kotlinx.coroutines.withTimeout(3_000L) { firstPromiseReady.await() }
            assertFalse(firstPromise.isDone, "First dial promise must still be pending before triggerReconnect()")

            client.triggerReconnect()
            assertTrue(firstPromise.isCancelled, "triggerReconnect() must cancel the pending ChannelFuture")

            kotlinx.coroutines.withTimeout(4_000L) { secondAttemptReached.await() }
            assertTrue(seenReconnectReason.get(), "Expected reconnect retryable outcome after ChannelFuture cancellation")
            assertTrue(attempts.get() >= 2, "Expected retry loop to launch a second dial attempt")
        } finally {
            client.stop()
            synchronized(embeddedChannels) { embeddedChannels.forEach { runCatching { it.finishAndReleaseAll() } } }
        }
    }
}
