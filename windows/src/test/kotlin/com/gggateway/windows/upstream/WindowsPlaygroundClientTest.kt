package com.gggateway.windows.upstream

import com.gggateway.gateway.*
import com.gggateway.windows.runtime.WindowsArmedReplay
import com.gggateway.windows.runtime.WindowsGatewayHooks
import com.gggateway.windows.runtime.WindowsResultRecord
import com.gggateway.windows.runtime.WindowsResultStore
import com.gggateway.windows.runtime.WindowsDiagnosticOperation
import com.gggateway.windows.signing.RequestAwareWindowsSigner
import com.gggateway.windows.signing.WindowsSessionMaterialStore
import com.gggateway.windows.signing.WindowsSignerBridge
import com.gggateway.windows.signing.WindowsSignerChannel
import com.gggateway.windows.signing.WindowsSignerProtocolException
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Only synthetic material and loopback RPC. No real signer or Google request is used. */
class WindowsPlaygroundClientTest {
    @Test fun monitorReportsControlsMatchingActualLoopbackRequests(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ -> respond(exchange, 200, batch(frame("synthetic success", 1))) }
            val observed = CopyOnWriteArrayList<String>()
            val observer = object : WindowsGenerationObserver {
                override fun thinkingControl(control: String) { observed += control }
            }
            service.generate(HYDROGEN, thinking = "high", observer = observer)
            service.generate(HYDROGEN, observer = observer)
            service.generate(HYDROGEN, thinking = "low", observer = observer)
            assertEquals(listOf("HIGH", "DEFAULT", "LOW"), observed.toList())
            assertEquals(listOf(3, null, 1), service.received.map { it.body[WireEncoder.CONFIG][16][3].integer })
        }
    }

    @Test fun explicit429UsesTheNextEligibleCredentialForTheSameModel(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, received ->
                if (received.accountId == "A") respond(exchange, 429, rateLimit)
                else respond(exchange, 200, batch(frame("synthetic success", 1)))
            }
            val output = service.generate()
            assertEquals(listOf("A", "B"), service.received.map { it.accountId })
            assertEquals(listOf(ARGON, ARGON), service.received.map { it.model })
            assertEquals(2, service.signRequests.size)
            assertTrue(output.any { it.parts.any { part -> part["text"].text == "synthetic success" } })
        }
    }

    @Test fun rpcResourceExhaustedAlsoAllowsBoundedSameModelSwitch(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, received ->
                val body = if (received.accountId == "A") "[[],[8,\"synthetic resource exhausted\"]]"
                else batch(frame("synthetic success", 1))
                respond(exchange, 200, body)
            }
            service.generate()
            assertEquals(listOf("A", "B"), service.received.map { it.accountId })
            assertEquals(setOf(ARGON), service.received.map { it.model }.toSet())
        }
    }

    @Test fun exhausting429CandidatesDoesNotRetryAnyCredential(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ -> respond(exchange, 429, rateLimit) }
            assertEquals(429, assertFailsWith<GatewayFailure> { service.generate() }.status)
            assertEquals(listOf("A", "B"), service.received.map { it.accountId })
            assertEquals(2, service.signRequests.size)
        }
    }

    @Test fun highDemand503DoesNotRegenerateEvenWhenOldAutoRetryIsEnabled(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ -> respond(exchange, 503,
                """{"error":{"message":"This model is currently experiencing high demand. Please try again later."}}""") }
            val failure = assertFailsWith<GatewayFailure> { service.generate() }
            val error = windowsClientError(ApiProtocol.OPENAI, failure)["error"]
            assertEquals(503, error["http_status"].integer)
            assertEquals("google_high_demand", error["code"].text)
            assertEquals(listOf("A"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun regionPausePersistsNativeGoogleErrorSeparatelyForCurrentAndPausedRequests(): Unit = runBlocking {
        fixture { service ->
            val googleMessage = "User location is not supported for the API use."
            service.reply = { exchange, _ -> respond(exchange, 403,
                """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"$googleMessage"}}""") }
            val observed = mutableListOf<GoogleNativeErrorDetails>()
            val observer = object : WindowsGenerationObserver {
                override fun googleError(error: GoogleNativeErrorDetails) { observed += error }
            }
            val failure = assertFailsWith<GatewayFailure> { service.generate(observer = observer) }
            assertEquals(403, failure.status)
            assertEquals(Playground.REGION_PAUSE_NOTICE, failure.message)
            assertEquals(GoogleNativeErrorDetails(403, "PERMISSION_DENIED", googleMessage, 403), observed.single())
            val error = windowsClientError(ApiProtocol.OPENAI, failure)["error"]
            assertEquals(403, error["http_status"].integer)
            assertEquals(googleMessage + "\n" + failure.message, error["message"].text)
            assertEquals("google_region_unsupported", error["code"].text)
            assertEquals(googleMessage, error["googleError"]["message"].text)
            assertEquals("current", error["googleError"]["source"].text)
            val paused = assertFailsWith<GatewayFailure> { service.generate(observer = observer) }
            assertEquals(PREVIOUS_REGION_PAUSE, paused.message)
            val blocked = windowsClientError(ApiProtocol.OPENAI, paused)["error"]
            assertEquals("local_region_paused", blocked["code"].text)
            assertTrue(blocked["message"].text.orEmpty().startsWith("上次触发暂停的 Google 原文："))
            assertEquals("previous", windowsClientError(ApiProtocol.GEMINI, paused)["error"]["googleError"]["source"].text)
            assertEquals("previous", observed.last().source)
            assertEquals(1, service.received.size)
        }
    }

    @Test fun regionResumeWaitsForAnInFlightGoogleRegionErrorToBeSaved(): Unit = runBlocking {
        fixture { service ->
            val errorPersistEntered = CompletableDeferred<Unit>()
            val releaseErrorPersist = CompletableDeferred<Unit>()
            service.client.configureRegionGoogleErrorPersistence(null) {
                errorPersistEntered.complete(Unit)
                releaseErrorPersist.await()
            }
            service.reply = { exchange, _ -> respond(exchange, 403,
                """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"User location is not supported for the API use."}}""") }

            val generation = async {
                assertFailsWith<GatewayFailure> { service.generate() }
            }
            errorPersistEntered.await()
            val resumeStarted = CompletableDeferred<Unit>()
            val resume = async {
                resumeStarted.complete(Unit)
                service.client.resumeRegionCalls()
            }
            resumeStarted.await()
            assertFalse(resume.isCompleted)

            releaseErrorPersist.complete(Unit)
            generation.await()
            assertTrue(resume.await())
            assertEquals(null, service.state.snapshot.regionPause)
        }
    }

    @Test fun modelDirectoryControlCallsKeepGoogleResponseAndLocalClassificationSeparate(): Unit = runBlocking {
        fixture { service ->
            val diagnostics = mutableListOf<Triple<WindowsDiagnosticOperation, Int?, Pair<String?, String>>>()
            service.client.configureUpstreamDiagnosticCapture { operation, status, body, note ->
                diagnostics += Triple(operation, status, body to note)
            }
            val original = """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"synthetic directory denied"}}"""
            service.listModelsResponse = 403 to original

            val result = service.client.refreshDetailed("A")

            assertFalse(result.loaded)
            assertEquals(listOf(WindowsDiagnosticOperation.GetAiStudioBenefitTier, WindowsDiagnosticOperation.ListModels),
                diagnostics.map { it.first })
            val listFailure = diagnostics.last()
            assertEquals(403, listFailure.second)
            assertEquals(original, listFailure.third.first)
            assertTrue(listFailure.third.second.contains("本地分类"))
            assertTrue(listFailure.third.second.contains("未发起模型生成"))
        }
    }

    @Test fun rpcWrappedRegionErrorKeepsHttp200SeparateFromLocal403(): Unit = runBlocking {
        fixture { service ->
            val googleMessage = "User location is not supported for the API use."
            service.reply = { exchange, _ -> respond(exchange, 200, """[7,"$googleMessage"]""") }
            val observed = mutableListOf<GoogleNativeErrorDetails>()
            val observer = object : WindowsGenerationObserver {
                override fun googleError(error: GoogleNativeErrorDetails) { observed += error }
            }
            val failure = assertFailsWith<GatewayFailure> { service.generate(observer = observer) }
            assertEquals(403, failure.status)
            assertEquals(Playground.REGION_PAUSE_NOTICE, failure.message)
            assertEquals(GoogleNativeErrorDetails(200, "PERMISSION_DENIED", googleMessage, 403), observed.single())
        }
    }

    @Test fun directoryRpcErrorKeepsTransportStatusAndNeverBecomesAnEmptyCatalog(): Unit = runBlocking {
        fixture { service ->
            val original = "User location is not supported for the API use."
            service.listModelsResponse = 200 to """[,[9,"$original"]]"""
            val fresh = service.client.refreshDetailed("A")
            assertFalse(fresh.loaded)
            assertEquals(GoogleNativeErrorDetails(200, "FAILED_PRECONDITION", original, 400), fresh.googleError)
            val count = service.metadataPaths.size
            val blocked = service.client.refreshDetailed("A")
            assertFalse(blocked.loaded)
            assertEquals("previous", blocked.googleError?.source)
            assertEquals(count, service.metadataPaths.size)
            assertEquals(null, controlPayloadError("GetAiStudioBenefitTier", """[2,"paid tier"]"""))
            assertEquals(null, controlPayloadError("ListModels", """[[["models/test","region not supported"]]]"""))
        }
    }

    @Test fun nonRegionRpcErrorReachesBothApiFormatsWithItsRealHttpStatus(): Unit = runBlocking {
        fixture { service ->
            val original = "Synthetic backend failure"
            service.reply = { exchange, _ -> respond(exchange, 200, """[13,"$original"]""") }
            val error = assertFailsWith<GatewayFailure> { service.generate() }
            for (protocol in listOf(ApiProtocol.OPENAI, ApiProtocol.GEMINI)) {
                val result = windowsClientError(protocol, error)["error"]
                assertEquals(original, result["message"].text)
                assertEquals(200, result["googleError"]["httpStatus"].integer)
                assertEquals("INTERNAL", result["googleError"]["status"].text)
                assertEquals(original, result["googleError"]["message"].text)
                assertEquals(500, result["googleError"]["localStatus"].integer)
            }
            assertEquals(null, service.state.snapshot.regionPause)
        }
    }
    @Test fun authenticationFailureDoesNotRefreshAndGenerateAgain(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ -> respond(exchange, 401,
                """{"error":{"message":"synthetic unauthenticated"}}""") }
            assertEquals(401, assertFailsWith<GatewayFailure> { service.generate() }.status)
            assertEquals(listOf("A"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
            assertTrue(service.metadataPaths.isEmpty())
            val a = service.state.account("A")!!
            assertTrue(service.client.generationAuthFailed(a))
            assertTrue(a.available)
            assertFalse(a.loginRequired)
            assertFalse(service.client.generationAuthFailed(service.state.account("B")!!))
            assertFalse(service.client.generationAuthFailed(a.copy(revision = "new-revision")))
            assertTrue(service.client.refresh("A"))
            assertTrue(service.client.generationAuthFailed(service.state.account("A")!!))
            assertEquals(1, service.received.size)
            service.reply = { exchange, _ -> respond(exchange, 200, batch(frame("synthetic success", 1))) }
            service.generate()
            assertEquals(listOf("A", "A"), service.received.map { it.accountId })
            assertFalse(service.client.generationAuthFailed(service.state.account("A")!!))
        }
    }

    @Test fun directoryAndTierSuccessDoNotClearConfirmedLoginFailure(): Unit = runBlocking {
        fixture { service ->
            service.state.updateAccount("A") { it.copy(loginRequired = true) }
            service.client.probeTier("A")
            assertTrue(service.state.account("A")!!.loginRequired)
            service.client.refresh("A")
            assertTrue(service.state.account("A")!!.loginRequired)
            assertFalse(service.client.generationAuthFailed(service.state.account("A")!!))
            assertTrue(service.received.isEmpty())
        }
    }

    @Test fun disconnectedBodyDoesNotFallThroughToAnotherCredential(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ ->
                exchange.sendResponseHeaders(200, 100L)
                exchange.close()
            }
            assertEquals(502, assertFailsWith<GatewayFailure> { service.generate() }.status)
            assertEquals(listOf("A"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun parseableButUnfinishedResponseDoesNotFallThrough(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ -> respond(exchange, 200, batch(frame(null, null))) }
            assertEquals(502, assertFailsWith<GatewayFailure> { service.generate() }.status)
            assertEquals(listOf("A"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun signerFailureStopsBeforeAnyGenerationOrSecondCredential(): Unit = runBlocking {
        fixture { service ->
            service.failSigning = true
            assertEquals(502, assertFailsWith<GatewayFailure> { service.generate() }.status)
            assertTrue(service.received.isEmpty())
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun a429AfterPartialOutputDoesNotSwitchCredentials(): Unit = runBlocking {
        fixture { service ->
            val partial = frame("synthetic partial output", null)
            service.reply = { exchange, _ -> respond(exchange, 200,
                wireList(JsonArray(listOf(partial)), wireList(value(8), value("synthetic resource exhausted"))).toString()) }
            val emitted = mutableListOf<GenerationChunk>()
            val failure = assertFailsWith<GatewayFailure> { service.generate(onChunk = { emitted += it }) }
            val error = windowsClientError(ApiProtocol.OPENAI, failure)["error"]
            assertEquals(429, error["http_status"].integer)
            assertEquals("google_resource_exhausted", error["code"].text)
            assertEquals("RESOURCE_EXHAUSTED", error["upstream_status"].text)
            assertTrue(emitted.any { it.parts.isNotEmpty() })
            assertEquals(listOf("A"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun accountChangeAfterSubmissionDoesNotSendAnotherGeneration(): Unit = runBlocking {
        fixture { service ->
            service.reply = { exchange, _ ->
                runBlocking { service.state.updateAccount("A", revision = "revision-A") { it.copy(enabled = false) } }
                respond(exchange, 200, batch(frame("synthetic late result", 1)))
            }
            assertEquals(503, assertFailsWith<GatewayFailure> { service.generate() }.status)
            assertEquals(listOf("A"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun knownFreeCredentialIsSkippedBeforeSigningAProModel(): Unit = runBlocking {
        fixture(accounts = listOf(account("A", AccountTier.FREE), account("B", AccountTier.PRO))) { service ->
            service.generate()
            assertEquals(listOf("B"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
            assertEquals(ARGON, service.signRequests.single()["params"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        }
    }

    @Test fun unresolvedOrIneligibleTierDoesNotSignOrBlockTheNextAccount(): Unit = runBlocking {
        fixture(listOf("A", "B", "C").map { account(it, AccountTier.UNKNOWN) }) { service ->
            service.tierCodes = mapOf("A" to 0, "B" to 99, "C" to 2)
            service.generate()
            assertEquals(listOf("A", "B", "C"), service.tierProbes)
            assertEquals(listOf("C"), service.received.map { it.accountId })
            assertEquals(AccountTier.FREE, service.state.account("A")?.tier)
            assertEquals(AccountTier.UNKNOWN, service.state.account("B")?.tier)
            val params = service.signRequests.single()["params"]!!.jsonObject
            assertEquals("TIER2", params["g1Tier"]!!.jsonPrimitive.content)
        }
    }

    @Test fun concurrentModelsAndTemporary429KeepIndependentAccountModelPairs(): Unit = runBlocking {
        val membership = account("A", AccountTier.ULTRA, listOf(argon.copy(minimumTier = AccountTier.ULTRA), hydrogen))
        val accounts = listOf("B", "C").map { account(it, AccountTier.FREE, listOf(hydrogen)) } + membership
        fixture(accounts) { service ->
            val argonStarted = CompletableDeferred<Unit>()
            val releaseArgon = CountDownLatch(1)
            val limitC = AtomicBoolean(false)
            val limitMemberHydrogen = AtomicBoolean(false)
            service.reply = { exchange, request ->
                when {
                    request.model == ARGON -> {
                        argonStarted.complete(Unit)
                        check(releaseArgon.await(15, TimeUnit.SECONDS)) { "test did not release original 4A request" }
                        respond(exchange, 200, batch(frame("synthetic argon", 1)))
                    }
                    request.accountId == "B" || request.accountId == "C" && limitC.get() ||
                        request.accountId == "A" && limitMemberHydrogen.get() ->
                        respond(exchange, 429, """{"error":{"message":"Too many requests per minute."}}""")
                    else -> respond(exchange, 200, batch(frame("synthetic hydrogen", 1)))
                }
            }
            val original = async { service.generate(ARGON) }
            try {
                withTimeout(10_000) {
                    argonStarted.await()
                    assertEquals(409, assertFailsWith<GatewayFailure> {
                        service.client.changeIdleAccount("A") { error("active account must not be changed") }
                    }.status)
                    assertTrue(service.generate(HYDROGEN, thinking = "high").isNotEmpty())
                    val hydrogenAttempts = service.received.filter { it.model == HYDROGEN }
                    assertEquals(listOf("B", "C"), hydrogenAttempts.map { it.accountId })
                    assertEquals(hydrogenAttempts.first().body, hydrogenAttempts.last().body)
                    assertEquals(3, hydrogenAttempts.last().body[WireEncoder.CONFIG][16][3].integer)

                    limitC.set(true)
                    assertTrue(service.generate(HYDROGEN, thinking = "low").isNotEmpty())
                    assertEquals(listOf("B", "C", "C", "A"),
                        service.received.filter { it.model == HYDROGEN }.map { it.accountId })
                    assertFalse(original.isCompleted)

                    limitMemberHydrogen.set(true)
                    assertEquals(429, assertFailsWith<GatewayFailure> { service.generate(HYDROGEN) }.status)
                    assertNotNull(service.state.account("A")?.cooldown(HYDROGEN))
                    assertEquals(null, service.state.account("A")?.cooldown(ARGON))
                    assertEquals(listOf("B", "C", "C", "A", "A"),
                        service.received.filter { it.model == HYDROGEN }.map { it.accountId })
                }
            } finally { releaseArgon.countDown() }
            assertTrue(original.await().isNotEmpty())
            assertTrue(service.generate(ARGON).isNotEmpty())
            assertEquals(listOf("A", "A"), service.received.filter { it.model == ARGON }.map { it.accountId })
        }
    }

    @Test fun expiredLocalMaterialIsSkippedBeforeSigningAnotherEligibleAccount(): Unit = runBlocking {
        fixture(expired = setOf("A")) { service ->
            service.generate()
            assertEquals(listOf("B"), service.received.map { it.accountId })
            assertEquals(1, service.signRequests.size)
        }
    }

    @Test fun localChatWindowUsesFirstTransportLossAndAnInclusiveMonotonicBoundary() {
        val now = AtomicLong(30_000L)
        val before = LocalChatPeer(now.get(), now::get)
        val edge = LocalChatPeer(now.get(), now::get)
        val after = LocalChatPeer(now.get(), now::get)
        val preparing = LocalChatPeer(now.get(), now::get)
        listOf(before, edge, after).forEach { it.beginGeneration() }
        now.set(34_999L); assertFalse(before.disconnect())
        now.set(35_000L); assertFalse(edge.disconnect())
        now.set(35_001L); assertTrue(after.disconnect())
        assertFalse(before.disconnect()); assertFalse(edge.disconnect())
        assertFalse(preparing.disconnect())
        assertFailsWith<kotlinx.coroutines.CancellationException> { preparing.beginGeneration() }
        assertTrue(after.detached)
        assertFalse(after.acceptsWriteLoss(IllegalStateException("not a transport error")))
    }

    private class ArchiveProbe(val store: WindowsResultStore) : WindowsGatewayHooks {
        lateinit var generation: kotlinx.coroutines.Job
        private lateinit var writer: WindowsResultStore.Writer
        val finished = CompletableDeferred<WindowsResultRecord>()
        override suspend fun route(call: io.ktor.server.application.ApplicationCall) = false
        override suspend fun begin(id: String, protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): kotlin.coroutines.CoroutineContext {
            writer = store.begin(id, protocol, request, spec)
            generation = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!
            return WindowsGenerationObservation(writer)
        }
        override suspend fun finish(record: InvocationRecord, code: Int, error: String?) {
            check(finished.complete(writer.finish(record.status, code, error)))
        }
    }

    /** A real loopback client closes against CIO while the single synthetic RPC is blocked. */
    private suspend fun exerciseChatClose(
        ageMs: Long, stream: Boolean, buffered: Boolean = false, afterFrame: Boolean = false,
        truncated: Boolean = false, stop: Boolean = false, manual: Boolean = false, keepConnected: Boolean = false,
    ) = fixture { service ->
        val root = Files.createTempDirectory("ggw-peer-archive-")
        val now = AtomicLong(100_000L)
        val observed = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val clock = { now.get().also { if (it > 100_000L) observed.countDown() } }
        val probe = ArchiveProbe(WindowsResultStore(root))
        val model = (if (buffered) "假流式-" else "") + "pg-" + ARGON
        service.reply = { exchange, _ ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { output ->
                output.write((")]}'\n[[" + frame("synthetic-first", null) + ",").toByteArray())
                output.flush()
                arrived.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                if (!truncated) {
                    repeat(45) { output.write((frame("more", null).toString() + ",").toByteArray()) }
                    output.write((frame("synthetic-tail", 1).toString() + "]]").toByteArray())
                }
            }
        }
        try {
            service.withGateway(clock, probe) { port, key ->
                val body = """{"model":"$model","stream":$stream,"messages":[{"role":"user","content":"synthetic"}]}""".toByteArray()
                java.net.Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = 6000
                    val header = "POST /v1/chat/completions HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
                        "Authorization: Bearer $key\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n"
                    socket.getOutputStream().apply { write(header.toByteArray()); write(body); flush() }
                    assertTrue(arrived.await(6, TimeUnit.SECONDS), "local provider did not receive the request")
                    if (afterFrame) {
                        val reader = socket.getInputStream().bufferedReader()
                        val marker = if (buffered) ": keepalive" else "synthetic-first"
                        while (true) if (assertNotNull(reader.readLine()).contains(marker)) break
                    }
                    now.set(100_000L + ageMs)
                    if (keepConnected) {
                        check(manual)
                        probe.generation.cancel(com.gggateway.windows.runtime.ManualGenerationStop())
                        withTimeout(4_000L) { probe.finished.await() }
                    }
                }
                if (keepConnected) return@withGateway
                assertTrue(observed.await(5, TimeUnit.SECONDS), "peer close was not detected")
                if (ageMs > 5_000L) {
                    assertFalse(probe.finished.isCompleted)
                    if (manual) probe.generation.cancel(com.gggateway.windows.runtime.ManualGenerationStop())
                    else if (!stop) release.countDown()
                }
                if (!stop) withTimeout(7_000L) { probe.finished.await() }
            }
            val record = withTimeout(3_000L) { probe.finished.await() }
            assertEquals(1, service.received.size)
            val replay = WindowsArmedReplay(probe.store::read, probe.store::requireReplayable)
            if (manual) {
                assertFalse(record.complete)
                assertEquals(499,record.httpStatus)
                assertEquals(com.gggateway.windows.runtime.MANUAL_STOP_REASON,record.warning)
                assertEquals(1L,release.count)
            } else if (ageMs <= 5_000L || truncated || stop) {
                assertFalse(record.complete)
                assertTrue(record.status != InvocationStatus.SUCCESS.name)
                if (ageMs <= 5_000L) assertEquals(499, record.httpStatus)
                assertFailsWith<GatewayFailure> { replay.arm(record.id) }
            } else {
                assertTrue(record.complete, record.warning ?: record.status)
                assertEquals(200, record.httpStatus)
                replay.arm(record.id)
                val restored = assertNotNull(replay.claim(model)).record
                assertTrue(restored.native.toString().contains("synthetic-tail"))
                assertEquals(null, replay.claim(model))
                assertEquals(1, service.received.size)
            }
        } finally {
            release.countDown()
            probe.store.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun manualStopDuringLiveStream(): Unit = runBlocking { exerciseChatClose(6_000, true, afterFrame = true, manual = true, keepConnected = true) }
    @Test fun manualStopDuringLiveBufferedStream(): Unit = runBlocking { exerciseChatClose(6_000, true, buffered = true, afterFrame = true, manual = true, keepConnected = true) }
    @Test fun manualStopReachesDetachedStream(): Unit = runBlocking { exerciseChatClose(5_001, true, afterFrame = true, manual = true) }
    @Test fun manualStopReachesDetachedBufferedStream(): Unit = runBlocking { exerciseChatClose(5_001, true, buffered = true, afterFrame = true, manual = true) }
    @Test fun manualStopBeforeAnyUpstreamResponse(): Unit = runBlocking {
        fixture { service ->
            val root = Files.createTempDirectory("gg-stop-before-response-")
            val probe = ArchiveProbe(WindowsResultStore(root))
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            service.reply = { exchange, _ ->
                reached.countDown()
                release.await(12,TimeUnit.SECONDS)
                exchange.close()
            }
            try {
                service.withGateway(hooks = probe) { port,key ->
                    val req = java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:$port/v1/chat/completions"))
                        .header("Authorization","Bearer $key").header("Content-Type","application/json")
                        .POST(java.net.http.HttpRequest.BodyPublishers.ofString("""{"model":"pg-$ARGON","messages":[{"role":"user","content":"synthetic"}]}""")).build()
                    val future = java.net.http.HttpClient.newHttpClient().sendAsync(req,java.net.http.HttpResponse.BodyHandlers.ofString())
                    assertTrue(reached.await(5,TimeUnit.SECONDS))
                    probe.generation.cancel(com.gggateway.windows.runtime.ManualGenerationStop())
                    assertEquals(499,future.get(5,TimeUnit.SECONDS).statusCode())
                    val record = withTimeout(3000) { probe.finished.await() }
                    assertEquals(com.gggateway.windows.runtime.MANUAL_STOP_REASON,record.warning)
                    assertEquals(1,service.received.size)
                }
            } finally { release.countDown(); probe.store.close(); root.toFile().deleteRecursively() }
        }
    }

    @Test fun localChatCloseEarlyCancelsOne(): Unit = runBlocking { exerciseChatClose(4_999, false) }
    @Test fun localChatCloseAtFiveSecondsCancelsStream(): Unit = runBlocking { exerciseChatClose(5_000, true, afterFrame = true) }
    @Test fun localChatCloseLatePreservesOne(): Unit = runBlocking { exerciseChatClose(5_001, false) }
    @Test fun localChatCloseLatePreservesDirectStream(): Unit = runBlocking { exerciseChatClose(5_001, true, afterFrame = true) }
    @Test fun localChatCloseLatePreservesBufferedStream(): Unit = runBlocking { exerciseChatClose(5_001, true, buffered = true, afterFrame = true) }
    @Test fun localChatCloseDoesNotPromoteFailedGeneration(): Unit = runBlocking { exerciseChatClose(5_001, true, truncated = true) }
    @Test fun localChatCloseDoesNotOutliveGatewayStop(): Unit = runBlocking { exerciseChatClose(5_001, false, stop = true) }

    @Test fun fakeSseBuffersOutputAndSendsThinkingSuffixToTheSameGoogleModel(): Unit = runBlocking {
        fixture { service ->
            val firstWritten = CountDownLatch(1)
            val releaseTail = CountDownLatch(1)
            service.reply = { exchange, _ ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { stream ->
                    stream.write((")]}'\n[[" + frame("synthetic-first", null) + ",").toByteArray())
                    stream.flush()
                    firstWritten.countDown()
                    check(releaseTail.await(8, TimeUnit.SECONDS))
                    stream.write((frame("synthetic-tail", 1).toString() + "]]").toByteArray())
                }
            }
            try {
                service.withGateway { port, key ->
                    val model = "假流式-$ARGON-high"
                    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/chat/completions"))
                        .timeout(Duration.ofSeconds(12))
                        .header("Authorization", "Bearer $key")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"model":"$model","stream":true,
                            "messages":[{"role":"user","content":"synthetic"}]}"""))
                        .build()
                    withContext(Dispatchers.IO) {
                        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream())
                        assertEquals(200, response.statusCode())
                        response.body().bufferedReader().use { reader ->
                            assertTrue(firstWritten.await(5, TimeUnit.SECONDS))
                            assertEquals(": keepalive", reader.readLine())
                            assertEquals("", reader.readLine())
                            assertEquals(": keepalive", reader.readLine())
                            releaseTail.countDown()
                            val content = reader.readText()
                            assertTrue(content.contains("synthetic-first"))
                            assertTrue(content.contains("synthetic-tail"))
                            assertTrue(content.contains("data: [DONE]"))
                        }
                    }
                    val sent = service.received.single()
                    assertEquals(ARGON, sent.model)
                    assertEquals(3, sent.body[WireEncoder.CONFIG][16][3].integer)
                }
            } finally { releaseTail.countDown() }
        }
    }

    @Test fun concurrentRequestsCarryTheirOwnModelContentsAndSelectedAccount(): Unit = runBlocking {
        val accounts = listOf(account("A", models = listOf(argon)), account("B", models = listOf(hydrogen)))
        fixture(accounts) { service ->
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            service.beforeSignReply = { request ->
                if (request["params"]!!.jsonObject["model"]!!.jsonPrimitive.content == ARGON) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                }
            }
            val first = async { service.generate(ARGON) }
            withTimeout(5_000) { firstEntered.await() }
            try { service.generate(HYDROGEN) } finally { releaseFirst.complete(Unit) }
            first.await()
            assertEquals(setOf("A", "B"), service.received.map { it.accountId }.toSet())
            assertEquals(setOf(ARGON, HYDROGEN), service.received.map { it.model }.toSet())
            val byModel = service.signRequests.associateBy { it["params"]!!.jsonObject["model"]!!.jsonPrimitive.content }
            for ((model, id) in listOf(ARGON to "A", HYDROGEN to "B")) {
                val request = assertNotNull(byModel[model])["params"]!!.jsonObject
                assertEquals("SAPISID=synthetic-" + id, request["cookies"]!!.jsonPrimitive.content)
                assertEquals(service.wire(model)[1], request["wireContents"])
                assertEquals(WireEncoder.contentDigest(service.wire(model)), request["digest"]!!.jsonPrimitive.content)
            }
            assertEquals(2, service.signRequests.map { it["id"] }.toSet().size)
            assertFailsWith<WindowsSignerProtocolException> {
                service.signer.sign(accounts.first(), "a".repeat(64), false, "synthetic no scope")
            }
            assertEquals(2, service.signRequests.size)
        }
    }

    @Test fun signingRejectsTheWrongModelOrMissingContentsBeforeIpc(): Unit = runBlocking {
        fixture { service ->
            assertFailsWith<WindowsSignerProtocolException> {
                service.signer.signForRequest(service.accounts.first(), HYDROGEN, service.wire(ARGON), "a".repeat(64), false, "")
            }
            assertFailsWith<WindowsSignerProtocolException> {
                service.signer.signForRequest(service.accounts.first(), ARGON, wireList(value("models/" + ARGON)), "a".repeat(64), false, "")
            }
            assertTrue(service.signRequests.isEmpty())
            assertTrue(service.received.isEmpty())
        }
    }

    @Test fun aValidCheckpointRetainsTheOriginalProtocolContinuation(): Unit = runBlocking {
        val continued = argon.copy(outputLimit = 65_536, continuationLimit = 65_536)
        fixture(accounts = listOf(account("A", models = listOf(continued)), account("B", models = listOf(continued)))) { service ->
            service.reply = { exchange, received ->
                val body = if (received.body.at(16).text == null)
                    batch(frame("synthetic round one", 22), frame(null, null, checkpoint = "synthetic-checkpoint"))
                else batch(frame("synthetic round two", 1))
                respond(exchange, 200, body)
            }
            val observed = mutableListOf<GenerationChunk>()
            val raw = ByteArrayOutputStream()
            val observation = WindowsGenerationObservation(object : WindowsGenerationObserver {
                override fun wrap(source: InputStream): InputStream = object : FilterInputStream(source) {
                    override fun read(): Int = super.read().also { if (it >= 0) raw.write(it) }
                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                        super.read(bytes, offset, length).also { if (it > 0) raw.write(bytes, offset, it) }
                }
                override suspend fun chunk(original: GenerationChunk) { observed += original }
            })
            val output = withContext(observation) { service.generate() }
            assertEquals(listOf("A", "A"), service.received.map { it.accountId })
            assertEquals("synthetic-checkpoint", service.received.last().body.at(16).text)
            assertEquals(1, service.signRequests.size)
            assertTrue(observed.any { it.finish == "CONTINUATION" })
            assertTrue(observed.any { it.checkpoint == "synthetic-checkpoint" })
            assertFalse(output.any { it.finish == "CONTINUATION" })
            assertTrue(raw.toString(Charsets.UTF_8).contains("synthetic round one"))
            assertTrue(raw.toString(Charsets.UTF_8).contains("synthetic round two"))
        }
    }

    @Test fun refreshReplacesRetiredModelsAndKeepsDirectoryOnFailure(): Unit = runBlocking {
        fixture(accounts = listOf(account("A"), account("B").copy(enabled = false))) { service ->
            service.listModelsResponse = 200 to wireList(wireList(wire(
                0 to value("models/gemini-helium"), 7 to wireList(value("generateContent")),
                64 to wireList(value(1), value(52)),
            ))).toString()
            assertEquals(listOf(true), service.client.refreshAll())
            assertEquals(listOf(true), service.client.refreshAll(force = false))
            assertEquals(listOf("/GetAiStudioBenefitTier", "/ListModels"), service.metadataPaths.toList())
            assertEquals(listOf("gemini-helium"), service.client.catalog().models.map { it.name })
            service.listModelsResponse = 200 to "[[]]"
            assertFalse(service.client.refresh("A"))
            assertEquals(listOf("gemini-helium"), service.client.catalog().models.map { it.name })
            assertTrue(service.received.isEmpty() && service.signRequests.isEmpty())
        }
    }

    @Test fun refreshExplicitlyAllowsDisabledRegisteredMaterial(): Unit = runBlocking {
        fixture(accounts = listOf(account("A").copy(enabled = false))) { service ->
            assertTrue(service.client.refresh("A", allowDisabled = true))
            assertEquals(listOf("/GetAiStudioBenefitTier", "/ListModels"), service.metadataPaths.toList())
            assertTrue(service.received.isEmpty())
            assertTrue(service.signRequests.isEmpty())
        }
    }

    @Test fun modelDirectoryRefreshReturnsGoogleNativeErrorSeparately(): Unit = runBlocking {
        fixture { service ->
            val original = "User location is not supported for the API use."
            service.listModelsResponse = 403 to """{"error":{"code":403,"status":"PERMISSION_DENIED","message":"$original"}}"""
            val result = service.client.refreshDetailed("A")
            assertFalse(result.loaded)
            assertEquals(Playground.REGION_PAUSE_NOTICE, result.message)
            assertEquals(GoogleNativeErrorDetails(403, "PERMISSION_DENIED", original, 403), result.googleError)
            assertTrue(service.received.isEmpty())
        }
    }

    @Test fun cancellingAnAcceptedSilentRequestDoesNotChooseTheNextCredential(): Unit = runBlocking {
        fixture { service ->
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            service.reply = { exchange, _ ->
                exchange.sendResponseHeaders(200, 0)
                arrived.countDown()
                release.await(5, TimeUnit.SECONDS)
                exchange.close()
            }
            try {
                assertFailsWith<TimeoutCancellationException> {
                    withTimeout(500) { service.generate() }
                }
                assertTrue(arrived.await(1, TimeUnit.SECONDS))
                assertEquals(listOf("A"), service.received.map { it.accountId })
                assertEquals(1, service.signRequests.size)
            } finally { release.countDown() }
        }
    }

    private data class ReceivedGeneration(val accountId: String, val model: String, val body: JsonArray)

    private class Fixture(val accounts: List<Account>, expired: Set<String>) {
        private val root = Files.createTempDirectory("gggateway-windows-rpc-test-").toFile()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val executor = Executors.newCachedThreadPool()
        private val remote = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val received = CopyOnWriteArrayList<ReceivedGeneration>()
        val metadataPaths = CopyOnWriteArrayList<String>()
        val signRequests = CopyOnWriteArrayList<JsonObject>()
        val tierProbes = CopyOnWriteArrayList<String>()
        @Volatile var tierCodes: Map<String, Int> = emptyMap()
        @Volatile var listModelsResponse: Pair<Int, String>? = null
        var reply: (HttpExchange, ReceivedGeneration) -> Unit = { exchange, _ -> respond(exchange, 200, batch(frame("synthetic success", 1))) }
        var failSigning = false
        var beforeSignReply: suspend (JsonObject) -> Unit = {}
        val state = GatewayState(GatewayPreferences(
            // Old upstream switches must not weaken the Windows no-regeneration policy.
            GatewayConfig(autoRetry = true, retryCount = 5, retryIntervalMs = 0, retainLogs = false, retainInvocations = false), accounts,
        )) {}
        private val store = WindowsSessionMaterialStore { 1 }.apply {
            for (account in accounts) register(account, if (account.id in expired) 1 else 1_000_000,
                listOf(CookieSeed("SAPISID", "synthetic-" + account.id, ".google.com")),
                "synthetic-agent", "synthetic-site-key")
        }
        private val channel = object : WindowsSignerChannel {
            private val sequence = AtomicLong()
            override fun nextRequestId(): Long = sequence.incrementAndGet()
            override suspend fun exchange(request: JsonObject): JsonObject {
                signRequests += request
                beforeSignReply(request)
                return buildJsonObject {
                    put("id", request["id"]!!)
                    put("ok", !failSigning)
                    if (!failSigning) {
                        put("proof", "!synthetic-proof-never-valid-for-network")
                        put("digest", request["params"]!!.jsonObject["digest"]!!)
                    }
                }
            }
            override fun abandon(requestId: Long) = Unit
        }
        val signer = RequestAwareWindowsSigner(WindowsSignerBridge(channel, store, nowMillis = { 0 }))
        private val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        private val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        private val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val client = PlaygroundClient(state, signer, logs, captures,
            "http://127.0.0.1:" + remote.address.port, explicitProxy = Proxy.NO_PROXY,
            sessionExpired = { store.isExpired(it) == true })

        init {
            remote.executor = executor
            remote.createContext("/") { exchange ->
                val raw = exchange.requestBody.bufferedReader().use { it.readText() }
                when (exchange.requestURI.path) {
                    "/GetAiStudioBenefitTier" -> {
                        metadataPaths += exchange.requestURI.path
                        val id = testAccountId(exchange)
                        tierProbes += id
                        respond(exchange, 200, "[" + (tierCodes[id] ?: 1) + "]")
                    }
                    "/ListModels" -> {
                        metadataPaths += exchange.requestURI.path
                        val override = listModelsResponse
                        if (override != null) respond(exchange, override.first, override.second)
                        else respond(exchange, 200, wireList(wireList(wire(
                            0 to value("models/" + ARGON), 3 to value("synthetic argon"),
                            7 to wireList(value("generateContent")), 64 to wireList(value(1), value(52)),
                        ))).toString())
                    }
                    "/GenerateContent" -> {
                        val body = parseJson(raw) as JsonArray
                        val generation = ReceivedGeneration(testAccountId(exchange), body[0].jsonPrimitive.content.removePrefix("models/"), body)
                        received += generation
                        reply(exchange, generation)
                    }
                    else -> respond(exchange, 404, "synthetic unsupported endpoint")
                }
            }
            remote.start()
            client.enable()
        }

        private fun testAccountId(exchange: HttpExchange): String {
            val cookie = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            return accounts.firstOrNull { cookie == "SAPISID=synthetic-" + it.id }?.id ?: "UNKNOWN"
        }

        fun wire(model: String, thinking: String? = null): JsonArray {
            val body = buildJsonObject {
                put("contents", parseJson(
                    """[{"role":"user","parts":[{"text":"synthetic prompt for MODEL"}]}]""".replace("MODEL", model)))
                thinking?.let { level -> put("generationConfig", buildJsonObject {
                    put("thinkingConfig", buildJsonObject { put("thinkingLevel", level) })
                }) }
            }
            return WireEncoder.encode(body, model)
        }

        suspend fun generate(model: String = ARGON, thinking: String? = null, onChunk: (GenerationChunk) -> Unit = {}, observer: WindowsGenerationObserver? = null): List<GenerationChunk> {
            val catalog = client.catalog()
            val spec = assertNotNull(catalog.resolve("pg-" + model + (thinking?.let { "-" + it } ?: "")))
            val output = mutableListOf<GenerationChunk>()
            val trace = InvocationTrace(invocations, InvocationRecord(path = "/synthetic-test", protocol = ApiProtocol.OPENAI, model = model))
            if (observer == null) {
                client.generate(spec, wire(model, spec.thinking), catalog, trace, null) { output += it; onChunk(it) }
            } else {
                withContext(WindowsGenerationObservation(observer)) {
                    client.generate(spec, wire(model, spec.thinking), catalog, trace, null) { output += it; onChunk(it) }
                }
            }
            return output
        }

        suspend fun withGateway(
            clock: () -> Long = { System.nanoTime() / 1_000_000L }, hooks: WindowsGatewayHooks? = null,
            test: suspend (Int, String) -> Unit,
        ) {
            val port = ServerSocket(0).use { it.localPort }
            state.update { it.copy(config = it.config.copy(port = port, ipv6Loopback = false)) }
            val gateway = LocalGateway(state, client, invocations, logs, captures, elapsedTime = clock,
                sseKeepaliveIntervalMs = 40, windowsHooks = hooks)
            try {
                gateway.start()
                test(port, state.snapshot.config.apiKey)
            } finally { gateway.stop() }
        }

        suspend fun close() {
            client.stop()
            client.http.dispatcher.executorService.shutdownNow()
            remote.stop(0)
            executor.shutdownNow()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    private suspend fun fixture(
        accounts: List<Account> = listOf(account("A"), account("B")),
        expired: Set<String> = emptySet(),
        test: suspend (Fixture) -> Unit,
    ) {
        val service = Fixture(accounts, expired)
        try { test(service) } finally { service.close() }
    }

    private companion object {
        const val ARGON = "gemini-4-argon"
        const val HYDROGEN = "gemini-4-hydrogen"
        val argon = CatalogModel(ARGON, minimumTier = AccountTier.PRO)
        val hydrogen = CatalogModel(HYDROGEN)
        const val rateLimit = """{"error":{"message":"You've reached your usage limit for this model (resets in 10 hours)."}}"""
        fun account(id: String, tier: AccountTier = AccountTier.PRO, models: List<CatalogModel> = listOf(argon, hydrogen)) =
            Account(id = id, label = id, signedIn = true, tier = tier, revision = "revision-" + id, models = models)
        fun respond(exchange: HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
    }
}
