package com.gggateway.gateway

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalGatewayTest {
    @Test fun uptimeIsClearedWhenServiceStopsAndRecreatedOnRestart() = runBlocking {
        fixture(emptyList()) { service ->
            val firstStart = assertNotNull(service.gateway.runningSince.value)
            service.gateway.start()
            assertEquals(firstStart, service.gateway.runningSince.value)
            service.gateway.stop()
            assertEquals(GatewayPhase.STOPPED, service.gateway.phase.value)
            assertEquals(null, service.gateway.runningSince.value)
            service.gateway.start()
            assertEquals(GatewayPhase.RUNNING, service.gateway.phase.value)
            assertTrue(assertNotNull(service.gateway.runningSince.value) >= firstStart)
        }
    }

    @Test fun openAiAndGeminiShareHttpAndCaptureTheRealResponse() = runBlocking {
        val profiles = listOf(Account(label = "fixture", signedIn = true))
        fixture(profiles) { service ->
            val openAi = service.request("/v1/chat/completions", """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""")
            assertEquals(200, openAi.statusCode())
            assertContains(openAi.body(), "fixture output")
            assertContains(openAi.body(), "[DONE]")
            assertEquals(1, Regex("\"choices\":\\[\\]").findAll(openAi.body()).count())

            val native = service.request("/v1beta/models/pg-gemini-4-neon:streamGenerateContent", """{"contents":[{"parts":[{"text":"hi"}]}]}""")
            assertEquals(200, native.statusCode())
            assertTrue(native.body().startsWith("["))
            assertContains(native.body(), "fixture output")
            assertContains(native.body(), "usageMetadata")

            val geminiSync = service.request("/v1beta/models/pg-gemini-4-neon:generateContent?alt=sse", """{"contents":[{"parts":[{"text":"hi"}]}]}""")
            assertEquals("fixture output", parseJson(geminiSync.body())["candidates"].at(0)["content"]["parts"].at(0)["text"].text)
            assertTrue(service.upstreamRequests.get() >= 3)
            withTimeout(5000) { service.invocations.revision.first { it >= 3L } }
            assertTrue(service.captures.summaries.value.any { it.clientPath.contains("streamGenerateContent") })
            val records = service.invocations.query(0)
            val nativeRecord = records.single { it.protocol == ApiProtocol.GEMINI && it.stream }
            assertEquals(native.body(), service.captures.detail(assertNotNull(nativeRecord.captureId))?.clientRawResponse)
            assertEquals("no", openAi.headers().firstValue("X-Accel-Buffering").orElse(""))
            assertEquals("stop", records.single { it.protocol == ApiProtocol.OPENAI }.clientFinishReason)
            val syncRecord = records.single { it.protocol == ApiProtocol.GEMINI && !it.stream }
            assertEquals("STOP", syncRecord.clientFinishReason)
            assertNotNull(syncRecord.ttftMs)
        }
    }

    @Test fun localKeyAndCrossOriginRulesProtectLocalEndpoints() = runBlocking {
        fixture(emptyList()) { service ->
            val lists = service.request("/v1beta/models")
            assertEquals(200, lists.statusCode())
            assertContains(lists.body(), "models/pg-gemini-4-neon")
            assertEquals(200, service.request("/v1/models").statusCode())
            assertTrue(service.captures.summaries.value.none { it.clientPath.endsWith("/models") })
            assertEquals(200, service.request("/v1beta/models", bearer = "placeholder").statusCode())
            assertEquals(401, service.request("/v1/models", key = null, origin = "https://example.com").statusCode())
            assertEquals(200, service.request("/v1/models", origin = "https://example.com").statusCode())
            assertEquals(401, service.request("/health", key = null).statusCode())
            assertEquals(404, service.request("/health").statusCode())
            assertEquals(404, service.request("/").statusCode())
            assertEquals(204, service.request("/v1/models", method = "OPTIONS", origin = "http://127.0.0.1:${service.port}").statusCode())
            assertEquals(204, service.request("/v1/models", method = "OPTIONS", origin = "https://example.com").statusCode())
            val pnaPreflight = service.request(
                "/v1/models",
                method = "OPTIONS",
                origin = "https://example.github.io",
                extraHeaders = mapOf("Access-Control-Request-Private-Network" to "true"),
            )
            assertEquals(204, pnaPreflight.statusCode())
            assertEquals("https://example.github.io", pnaPreflight.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            assertEquals("true", pnaPreflight.headers().firstValue("Access-Control-Allow-Private-Network").orElse(""))
            val sameOriginPna = service.request(
                "/v1/models",
                method = "OPTIONS",
                origin = "http://127.0.0.1:${service.port}",
                extraHeaders = mapOf("Access-Control-Request-Private-Network" to "true"),
            )
            assertEquals(204, sameOriginPna.statusCode())
            assertTrue(sameOriginPna.headers().firstValue("Access-Control-Allow-Private-Network").isEmpty)
            val nullPreflight = service.request("/v1/models", method = "OPTIONS", origin = "null")
            assertEquals(204, nullPreflight.statusCode())
            assertEquals("null", nullPreflight.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            val nullAuthorized = service.request("/v1/models", origin = "null")
            assertEquals(200, nullAuthorized.statusCode())
            assertEquals("null", nullAuthorized.headers().firstValue("Access-Control-Allow-Origin").orElse(""))
            assertEquals(401, service.request("/v1/models", key = null, origin = "null").statusCode())
            assertEquals(403, service.request("/v1/models", origin = "file:///tmp/test.html").statusCode())
            val missing = service.request("/v1/chat/completions", key = null)
            assertEquals(401, missing.statusCode())
            assertContains(missing.body(), "authentication_error")
            assertEquals(401, service.request("/__debug/logs", key = null).statusCode())
            assertEquals(404, service.request("/__debug/logs").statusCode())
            assertEquals(404, service.request("/__debug/captures").statusCode())
            assertEquals(403, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}"))
        }
    }

    @Test fun lanAccessAllowsPrivateLanHostsAndStillBlocksPublicDomains() = runBlocking {
        assertTrue(isPrivateLanIPv4("192.168.1.23"))
        assertTrue(isPrivateLanIPv4("10.0.0.5"))
        assertTrue(isPrivateLanIPv4("172.20.10.1"))
        assertTrue(isPrivateLanIPv4("169.254.1.2"))
        assertTrue(isPrivateLanIPv4("100.64.1.2"))
        assertTrue(!isPrivateLanIPv4("8.8.8.8"))
        assertTrue(!isPrivateLanIPv4("172.32.0.1"))
        assertTrue(!isPrivateLanIPv4("100.128.0.1"))
        assertTrue(!isPrivateLanIPv4("010.0.0.1"))
        assertTrue(!isPrivateLanIPv4("evil.test"))

        fixture(emptyList(), settings = { it.copy(allowLan = true, ipv6Loopback = true) }) { service ->
            assertEquals(200, service.request("/v1/models").statusCode())
            assertEquals(200, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}"))
            assertEquals(200, service.requestStatusWithHost("/v1/models", "172.20.10.1:${service.port}"))
            assertEquals(200, service.requestStatusWithHost("/v1/models", "[::1]:${service.port}", connectHost = "::1"))
            assertEquals(401, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}", includeKey = false))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "evil.test:${service.port}"))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "8.8.8.8:${service.port}"))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port + 1}"))
        }

        fixture(emptyList(), settings = { it.copy(allowLan = true, ipv6Loopback = false) }) { service ->
            assertEquals(200, service.request("/v1/models").statusCode())
            assertEquals(200, service.requestStatusWithHost("/v1/models", "192.168.1.23:${service.port}"))
            assertEquals(403, service.requestStatusWithHost("/v1/models", "[::1]:${service.port}"))
            val ipv6ByLiteral = runCatching { service.requestStatusWithHost("/v1/models", "[::1]:${service.port}", connectHost = "::1") }.getOrNull()
            assertTrue(ipv6ByLiteral == null || ipv6ByLiteral == 403)
            val ipv6ByLocalhost = runCatching { service.requestStatusWithHost("/v1/models", "localhost:${service.port}", connectHost = "::1") }.getOrNull()
            assertTrue(ipv6ByLocalhost == null || ipv6ByLocalhost == 403)
        }
    }

    @Test fun occupiedLanPortFailsStartupWithoutAnUncaughtException() = runBlocking {
        fixture(emptyList(), settings = { it.copy(allowLan = true) }) { service ->
            service.gateway.stop()
            val uncaught = AtomicReference<Throwable>()
            val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { _, error -> uncaught.compareAndSet(null, error) }
            try {
                ServerSocket().use { occupied ->
                    occupied.bind(InetSocketAddress("127.0.0.1", 0))
                    val conflictPort = occupied.localPort
                    service.state.update { it.copy(config = it.config.copy(port = conflictPort)) }
                    assertFailsWith<BindException> { service.gateway.start() }
                }
                assertNull(uncaught.get())
                assertEquals(GatewayPhase.STOPPED, service.gateway.phase.value)
                assertNull(service.gateway.boundPort)
                service.gateway.start()
                assertEquals(200, service.request("/v1/models").statusCode())
            } finally {
                Thread.setDefaultUncaughtExceptionHandler(previousHandler)
            }
            assertNull(uncaught.get())
        }
    }

    @Test fun generationSendsPaidTierHeaderAndResolvesUnknownTierOnFirstCall() = runBlocking {
        val account = Account(label = "fixture", signedIn = true)
        val sentTier = AtomicReference<String?>()
        val benefitReply = AtomicReference(200 to "[0]")
        fixture(
            listOf(account),
            benefitTierReply = { benefitReply.get() },
            onGenerationTierHeader = sentTier::set,
        ) { service ->
            val expectedHeaders = listOf(
                AccountTier.PRO to "TIER1",
                AccountTier.ULTRA to "TIER2",
                AccountTier.FREE to null,
            )
            for ((tier, expected) in expectedHeaders) {
                service.state.updateAccount(account.id) { it.copy(tier = tier) }
                assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
                assertEquals(expected, sentTier.get(), "Generation header for ${tier.name}")
            }

            // Newly signed-in account with UNKNOWN tier resolves BenefitTier before its first GenerateContent call.
            benefitReply.set(200 to "[1]")
            service.state.updateAccount(account.id) { it.copy(tier = AccountTier.UNKNOWN) }
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals("TIER1", sentTier.get())
            assertEquals(AccountTier.PRO, service.state.account(account.id)?.tier)

            // If BenefitTier lookup fails transiently, UNKNOWN sends no g1-tier header.
            benefitReply.set(503 to "unavailable")
            service.state.updateAccount(account.id) { it.copy(tier = AccountTier.UNKNOWN) }
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            assertNull(sentTier.get())
        }
    }

    @Test fun capturePreviewTruncatesWhileDetailPreservesFullLargeClientBody() = runBlocking {
        fixture(listOf(Account(label = "fixture", signedIn = true))) { service ->
            val image = "abcd".repeat(300_000)
            val body = """{"contents":[{"parts":[{"text":"图🙂\nneeds \"escaping\""},{"inlineData":{"mimeType":"image/png","data":"$image"}}]}]}"""
            val result = service.request("/v1beta/models/pg-gemini-4-neon:generateContent", body)
            assertEquals(200, result.statusCode())
            withTimeout(5000) { service.invocations.revision.first { it >= 1L } }
            val id = assertNotNull(service.invocations.query(0).single().captureId)
            val preview = assertNotNull(service.captures.preview(id))
            assertTrue(preview.clientRequestTruncated)
            assertEquals(body.take(24_000), preview.traffic.clientRequestBody)
            val detail = assertNotNull(service.captures.detail(id))
            assertEquals(id, detail.summary.id)
            assertEquals(body, detail.clientRequestBody)
        }
    }

    @Test fun rejectsUnsupportedExpectAndAmbiguousFramingBeforeReadingBody() = runBlocking {
        fixture(emptyList()) { service ->
            val path = "/v1/chat/completions"
            assertEquals(417, service.requestStatus(path, listOf("Expect: fixture", "Content-Length: 12")))
            assertEquals(400, service.requestStatus(path, listOf("Content-Length: -1")))
            assertEquals(400, service.requestStatus(path, listOf("Content-Length: 1", "Content-Length: 1")))
            assertEquals(400, service.requestStatus(path, listOf("Transfer-Encoding: chunked", "Content-Length: 0"), "0\r\n\r\n"))
            assertEquals(400, service.requestStatus(path, listOf("Transfer-Encoding: chunked", "Transfer-Encoding: chunked"), "0\r\n\r\n"))
            assertEquals(431, service.requestStatus(path, List(11) { "X-Fixture-$it: ${"a".repeat(6500)}" }))
            assertEquals(0, service.upstreamRequests.get())
        }
    }

    @Test fun changingApiKeyImmediatelyRejectsPreviousKey() = runBlocking {
        fixture(emptyList()) { service ->
            assertEquals(200, service.request("/v1beta/models").statusCode())
            service.state.update { it.copy(config = it.config.copy(apiKey = LocalApiKey.generate())) }
            assertEquals(401, service.request("/v1beta/models").statusCode())
        }
    }

    @Test fun malformedNativeRequestKeepsDeliveryAndEmptyGroundingDoesNotCommitSuccess() = runBlocking {
        val frames = batch(wire(0 to wireList(wire(7 to wireList()))))
        fixture(listOf(Account(signedIn = true, label = "fixture")), generationReply = { 200 to frames }) { service ->
            val path = "/v1beta/models/pg-gemini-4-neon:streamGenerateContent?alt=sse"
            assertEquals(400, service.request(path, "{").statusCode())
            assertEquals(502, service.request(path, """{"contents":[{"parts":[{"text":"hi"}]}]}""").statusCode())
            withTimeout(5_000) { service.invocations.revision.first { it >= 2 } }
            val records = service.invocations.query(0)
            assertTrue(records.all { it.delivery == Delivery.SSE.label })
            assertEquals("INVALID_ARGUMENT", records.single { it.httpStatus == 400 }.errorStatus)
            assertEquals("UNAVAILABLE", records.single { it.httpStatus == 502 }.errorStatus)
        }
    }

    @Test fun retryBudgetIsSharedAcrossAccounts() = runBlocking {
        val accounts = listOf(Account(signedIn = true, label = "a"), Account(signedIn = true, label = "b"))
        fixture(accounts, settings = { it.copy(autoRetry = true, retryCount = 1, retryIntervalMs = 0) },
            generationReply = { 429 to """{"error":{"message":"Request limit per minute"}}""" }) { service ->
            assertEquals(429, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(3, service.upstreamRequests.get())
            withTimeout(5_000) { service.invocations.revision.first { it > 0 } }
            assertEquals(1, service.invocations.query(0).single().retryCount)
        }
    }

    @Test fun permission403DoesNotRequireReloginWhile401DoesAndRegionPauseStays403() = runBlocking {
        val account = Account(signedIn = true, label = "fixture")
        fixture(listOf(account), generationReply = { 403 to """{"error":{"message":"The caller does not have permission"}}""" }) { service ->
            assertEquals(403, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(2, service.upstreamRequests.get())
            assertFalse(service.state.account(account.id)?.loginRequired == true)
            assertTrue(service.state.account(account.id)?.available == true)
        }
        val first = Account(signedIn = true, label = "first")
        val second = Account(signedIn = true, label = "second")
        fixture(listOf(first, second), generationReply = { cookie ->
            if (cookie.contains("fixture-first")) {
                403 to """{"error":{"message":"The caller does not have permission"}}"""
            } else {
                200 to batch(frame("fallback ok", 1, Usage(10, 4, 0, 0, 0, 14)))
            }
        }) { service ->
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(3, service.upstreamRequests.get())
            assertFalse(service.state.account(first.id)?.loginRequired == true)
        }
        fixture(listOf(account), generationReply = { 401 to """{"error":{"message":"Invalid authentication credentials."}}""" }) { service ->
            assertEquals(401, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(2, service.upstreamRequests.get())
            assertTrue(service.state.account(account.id)?.loginRequired == true)
        }
        fixture(listOf(account), generationReply = { 400 to """{"error":{"message":"User location is not supported for the API use."}}""" }) { service ->
            assertEquals(403, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(403, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(1, service.upstreamRequests.get())
        }
    }

    @Test fun lowTierCooldownDoesNotMaskTierRequirement() = runBlocking {
        val account = Account(signedIn = true, label = "fixture")
        fixture(listOf(account)) { service ->
            service.state.updateAccount(account.id) {
                it.copy(models = null, cooldowns = mapOf("" to Cooldown(System.currentTimeMillis() + 60_000)))
            }
            val reply = service.request("/v1/chat/completions", chat.replace("neon", "carbon"))
            assertEquals(403, reply.statusCode())
            assertContains(reply.body(), "Ultra")
            assertEquals(0, service.upstreamRequests.get())
        }
    }

    @Test fun disablingActiveAccountSwitchesWithoutChargingItAFailure() = runBlocking {
        val first = Account(label = "first", signedIn = true)
        val second = Account(label = "second", signedIn = true)
        val upstreamStarted = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        fixture(listOf(first, second), generationReply = { cookie ->
            if (cookie.contains("fixture-first")) {
                upstreamStarted.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                502 to "Fixture first account ended"
            } else 200 to batch(frame("second account", 1))
        }) { service ->
            val pending = async(Dispatchers.IO) { service.request("/v1/chat/completions", chat) }
            try {
                withTimeout(5_000) { upstreamStarted.await() }
                service.state.updateAccount(first.id) { it.copy(enabled = false) }
                service.gateway.upstream.cancelAccount(first.id)
            } finally {
                release.countDown()
            }
            val reply = pending.await()
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), "second account")
            assertEquals(0, service.state.account(first.id)?.failures)
            assertEquals(1, service.state.account(second.id)?.successes)
        }
    }

    @Test fun editingAccountIsSkippedAndNonStreamHoldsPowerDuringSigning() = runBlocking {
        val editing = Account(label = "editing", signedIn = true)
        val usable = Account(label = "usable", signedIn = true)
        val leases = AtomicInteger()
        fixture(listOf(editing, usable),
            isEditing = { it == editing.id },
            power = StreamPower {
                leases.incrementAndGet()
                AutoCloseable { leases.decrementAndGet() }
            },
            beforeSign = { assertEquals(1, leases.get()) }) { service ->
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            withTimeout(5_000) { service.invocations.revision.first { it > 0 } }
            assertEquals(0, leases.get())
            assertEquals(1, service.upstreamRequests.get())
            assertEquals(0, service.state.account(editing.id)?.successes)
            assertEquals(1, service.state.account(usable.id)?.successes)
        }
    }

    @Test fun accountSwitchAndContinuationKeepOneOpenAiCompletion() = runBlocking {
        val profiles = listOf(Account(label = "limited", signedIn = true), Account(label = "ok", signedIn = true))
        fixture(profiles, continueGeneration = true) { service ->
            val content = """{"model":"pg-gemini-4-neon","max_tokens":70000,"messages":[{"role":"user","content":"hi"}],"stream":true}"""
            val response = service.request("/v1/chat/completions", content)
            assertEquals(200, response.statusCode())
            assertContains(response.body(), "first round")
            assertContains(response.body(), "second round")
            assertEquals(1, Regex("\"finish_reason\":\"stop\"").findAll(response.body()).count())
            assertEquals(1, Regex("\"choices\":\\[\\]").findAll(response.body()).count())
            assertEquals(3, service.upstreamRequests.get())
            withTimeout(5000) { service.invocations.revision.first { it > 0L } }
            val record = service.invocations.query(0).first { it.status == InvocationStatus.SUCCESS }
            assertEquals("ok", record.accountLabel)
            assertEquals(1, record.continued)
            assertEquals(1, record.switchCount)
            val capture = service.captures.detail(record.captureId!!)
            assertEquals(listOf(1, 2), capture?.upstreamRounds?.map { it.number })
            assertContains(capture!!.upstreamRounds.first().rawResponse, "first round")
        }
    }

    @Test fun stoppingServiceFinishesStreamingProducerBeforePublishing503() = runBlocking {
        val signing = CompletableDeferred<Unit>()
        val producerStopped = CompletableDeferred<Unit>()
        fixture(listOf(Account(label = "fixture", signedIn = true)), beforeSign = {
            signing.complete(Unit)
            try { awaitCancellation() } finally { producerStopped.complete(Unit) }
        }) { service ->
            Socket("127.0.0.1", service.port).use { peer ->
                service.sendChat(peer, stream = true)
                withTimeout(5_000) { signing.await() }
                service.gateway.stop()
                val records = withTimeout(5_000) {
                    service.invocations.visible.first { it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE } }
                }
                assertTrue(producerStopped.isCompleted)
                val record = records.values.single()
                assertEquals(503, record.httpStatus)
                assertEquals(InvocationStatus.ERROR, record.status)
            }
        }
    }

    @Test fun streamDeliversFullTextWhenCaptureIsTruncated() = runBlocking {
        val output = "中文🙂".repeat(85_000)
        fixture(listOf(Account(label = "fixture", signedIn = true)), generationOutput = output) { service ->
            val reply = service.request("/v1/chat/completions",
                """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""")
            assertEquals(200, reply.statusCode())
            assertContains(reply.body(), output)
            withTimeout(5_000) { service.invocations.revision.first { it > 0 } }
            val id = service.invocations.visible.value.values.single().captureId!!
            val capture = service.captures.detail(id)!!
            assertTrue(capture.clientRawResponse.endsWith(TRUNCATION))
            assertTrue(capture.clientRawResponse.toByteArray().size <= CAPTURE_FIELD_LIMIT)
            assertTrue(capture.clientChunks.all { it.toByteArray().size <= CAPTURE_CHUNK_LIMIT })
        }
    }

    @Test fun nonStreamingPeerDisconnectIsRecordedAs499() = runBlocking {
        fixture(listOf(Account(label = "fixture", signedIn = true)), generationOutput = "a".repeat(8 * 1024 * 1024)) { service ->
            Socket().use { peer ->
                peer.receiveBufferSize = 4096
                peer.soTimeout = 5_000
                peer.connect(InetSocketAddress("127.0.0.1", service.port))
                service.sendChat(peer, stream = false)
                // Wait for an actual response and then close while the body is still being written.
                assertContains(peer.getInputStream().bufferedReader().readLine(), " 200 ")
                assertEquals(InvocationStatus.ACTIVE, service.invocations.visible.value.values.single().status)
                peer.setSoLinger(true, 0)
            }
            val records = withTimeout(5_000) {
                service.invocations.visible.first { it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE } }
            }
            val record = records.values.single()
            assertEquals(499, record.httpStatus, record.error)
            assertEquals(InvocationStatus.CANCELLED, record.status)
        }
    }

    @Test fun corsWildcardHeadersDuplicateOriginAndContinuationRound2RetryAndCooldownGuard() = runBlocking {
        val account = Account(label = "fixture", signedIn = true)
        val roundCalls = AtomicInteger()
        fixture(
            listOf(account),
            settings = { it.copy(autoRetry = true, retryCount = 1, retryIntervalMs = 0) },
            generationReply = {
                when (roundCalls.incrementAndGet()) {
                    1 -> 200 to batch(
                        frame("part1-", 22, Usage(10, 3, 1, 0, 0, 14)),
                        frame(null, null, checkpoint = "cp-2"),
                    )
                    2 -> 503 to """{"error":{"message":"This model is currently experiencing high demand."}}"""
                    else -> 200 to batch(frame("part2", 1, Usage(14, 7, 1, 0, 0, 22)))
                }
            },
        ) { service ->
            val preflight = service.request("/v1/chat/completions", method = "OPTIONS", origin = "https://example.com")
            assertEquals(204, preflight.statusCode())
            assertEquals("*, Authorization", preflight.headers().firstValue("Access-Control-Allow-Headers").orElse(""))
            assertEquals(
                400,
                service.requestStatus(
                    "/v1/chat/completions",
                    listOf("Origin: http://127.0.0.1:${service.port}", "Origin: http://localhost:${service.port}", "Content-Length: 2"),
                    "{}",
                ),
            )

            // Continuation Round 2 retries transient 503 highDemand without repeating Round 1, and replaces failed Round 2 capture.
            val continuedBody = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"max_tokens":100000}"""
            val continued = service.request("/v1/chat/completions", continuedBody)
            assertEquals(200, continued.statusCode(), continued.body())
            assertEquals("part1-part2", parseJson(continued.body())["choices"].at(0)["message"]["content"].text)
            assertEquals(3, roundCalls.get())
            withTimeout(5_000) { service.invocations.revision.first { it >= 1L } }
            val captureId = assertNotNull(service.invocations.query(0).first { it.httpStatus == 200 }.captureId)
            val savedRounds = assertNotNull(service.captures.detail(captureId)).upstreamRounds
            assertEquals(listOf(1, 2), savedRounds.map { it.number })
            assertContains(savedRounds[1].rawResponse, "part2")
            assertFalse("high demand" in savedRounds[1].rawResponse)
        }

        // First-call BenefitTier Set-Cookie and concurrent cookie rotation during Round 1 retry are both used immediately.
        val cookieAcc = Account(label = "cookie", signedIn = true)
        val seenCookies = mutableListOf<String>()
        val retryTurn = AtomicInteger()
        val benefitCalls = AtomicInteger()
        fixture(
            listOf(cookieAcc),
            settings = { it.copy(autoRetry = true, retryCount = 1, retryIntervalMs = 0) },
            benefitTierSetCookie = { "SIDCC=from-benefit-${benefitCalls.incrementAndGet()}; Path=/" },
            benefitTierReply = { 200 to "[1]" },
            generationReply = { cookieHeader ->
                seenCookies += cookieHeader
                if (retryTurn.incrementAndGet() == 1) {
                    503 to """{"error":{"message":"This model is currently experiencing high demand."}}"""
                } else {
                    200 to batch(frame("ok", 1, Usage(5, 2, 0, 0, 0, 7)))
                }
            },
            onAfterFirstGenerationAttempt = { updateCookie ->
                updateCookie(cookieAcc.id, "SIDCC=from-concurrent; Path=/")
            },
        ) { service ->
            assertEquals(1, benefitCalls.get())
            seenCookies.clear()
            retryTurn.set(0)
            service.state.updateAccount(cookieAcc.id) { it.copy(tier = AccountTier.UNKNOWN) }
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(2, benefitCalls.get())
            assertEquals(2, seenCookies.size)
            assertContains(seenCookies[0], "SIDCC=from-benefit-2")
            assertFalse("SIDCC=from-benefit-1" in seenCookies[0])
            assertContains(seenCookies[1], "SIDCC=from-concurrent")
        }

        // Short 5xx cooldown does not overwrite an existing longer daily-quota cooldown.
        val longUntil = System.currentTimeMillis() + 3_600_000L
        val preCooled = Account(label = "fixture", signedIn = true)
        val stateHolder = AtomicReference<GatewayState?>()
        fixture(
            listOf(preCooled),
            generationReply = {
                runBlocking {
                    stateHolder.get()?.updateAccount(preCooled.id) {
                        it.copy(cooldowns = mapOf("gemini-4-neon" to Cooldown(longUntil, "日请求额度已用尽")))
                    }
                }
                500 to """{"error":{"message":"Internal upstream error"}}"""
            },
        ) { service ->
            stateHolder.set(service.state)
            assertEquals(500, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(longUntil, service.state.account(preCooled.id)?.cooldowns?.get("gemini-4-neon")?.until)
        }
    }

    @Test fun clientDisconnectCancelsHangingUpstreamBeforeFirstByteMidStreamAndPreservesIncompleteBody400() = runBlocking {
        // 1) Clean TCP FIN before upstream emits first byte cancels immediately (both streaming and non-streaming).
        for (stream in listOf(false, true)) {
            val upstreamStarted = CompletableDeferred<Unit>()
            val releaseUpstream = CountDownLatch(1)
            val account = Account(label = "cancel-$stream", signedIn = true)
            try {
                fixture(
                    listOf(account),
                    onGenerationExchange = { exchange ->
                        upstreamStarted.complete(Unit)
                        releaseUpstream.await(10, TimeUnit.SECONDS)
                        val bytes = batch(frame("late", 1, Usage(5, 2, 0, 0, 0, 7))).toByteArray()
                        runCatching {
                            exchange.sendResponseHeaders(200, bytes.size.toLong())
                            exchange.responseBody.use { it.write(bytes) }
                        }
                        true
                    },
                ) { service ->
                    Socket("127.0.0.1", service.port).use { peer ->
                        peer.soTimeout = 5_000
                        service.sendChat(peer, stream = stream)
                        withTimeout(5_000) { upstreamStarted.await() }
                        // Normal close() sends clean TCP FIN (not SO_LINGER RST).
                    }
                    // Must cancel and settle as 499 BEFORE releaseUpstream is released.
                    val settled = withTimeout(2_000) {
                        service.invocations.visible.first {
                            it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE }
                        }
                    }
                    val record = settled.values.single()
                    assertEquals(499, record.httpStatus, "stream=$stream error=${record.error}")
                    assertEquals(InvocationStatus.CANCELLED, record.status)
                    releaseUpstream.countDown()
                }
            } finally {
                releaseUpstream.countDown()
            }
        }

        // 2) Clean TCP FIN between streaming Chunk 1 and Chunk 2 cancels immediately during silent pause.
        val releaseChunk2 = CountDownLatch(1)
        val streamAccount = Account(label = "midstream", signedIn = true)
        try {
            fixture(
                listOf(streamAccount),
                onGenerationExchange = { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    runCatching {
                        val out = exchange.responseBody
                        // Emit partial JSON stream array without closing brackets so WireDecoder yields Chunk 1 and waits.
                        val firstFrame = ")]}'\n[[" + frame("first-chunk", null, Usage(5, 2, 0, 0, 0, 7)).toString() + ","
                        out.write(firstFrame.toByteArray())
                        out.flush()
                        releaseChunk2.await(10, TimeUnit.SECONDS)
                        out.write((frame("second-chunk", 1, Usage(5, 4, 0, 0, 0, 9)).toString() + "]]").toByteArray())
                        out.flush()
                        out.close()
                    }
                    true
                },
            ) { service ->
                Socket("127.0.0.1", service.port).use { peer ->
                    peer.soTimeout = 5_000
                    service.sendChat(peer, stream = true)
                    val reader = peer.getInputStream().bufferedReader()
                    var sawFirst = false
                    while (!sawFirst) {
                        val line = reader.readLine() ?: break
                        if ("first-chunk" in line) sawFirst = true
                    }
                    assertTrue(sawFirst, "Expected first SSE chunk before closing socket")
                    assertEquals(InvocationStatus.ACTIVE, service.invocations.visible.value.values.single().status)
                    // Normal close() sends clean TCP FIN while upstream is paused before Chunk 2.
                }
                val settled = withTimeout(2_000) {
                    service.invocations.visible.first {
                        it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE }
                    }
                }
                val record = settled.values.single()
                assertEquals(499, record.httpStatus, record.error)
                assertEquals(InvocationStatus.CANCELLED, record.status)
                releaseChunk2.countDown()
            }
        } finally {
            releaseChunk2.countDown()
        }

        // 3) Truncated request body with half-close still returns 400 Incomplete request body (not 499).
        fixture(listOf(Account(label = "truncated", signedIn = true))) { service ->
            Socket("127.0.0.1", service.port).use { peer ->
                peer.soTimeout = 5_000
                service.sendRaw(peer, "POST", "/v1/chat/completions", listOf("Content-Length: 100", "Connection: close"), "{\"model\":")
                peer.shutdownOutput()
                val statusLine = peer.getInputStream().bufferedReader().readLine().orEmpty()
                assertContains(statusLine, " 400 ")
            }
            val settled = withTimeout(2_000) {
                service.invocations.visible.first {
                    it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE }
                }
            }
            assertEquals(400, settled.values.single().httpStatus)
        }
    }

    @Test fun streamingClientCloseAfterTerminalFrameStillCompletesAs200() = runBlocking {
        // 1) OpenAI SSE keep-alive client sends TCP RST right after finish_reason:"stop" (before usage/[DONE]/0\r\n\r\n).
        fixture(listOf(Account(label = "openai-stop-rst", signedIn = true)), generationOutput = "ok") { service ->
            val body = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}"""
            Socket("127.0.0.1", service.port).use { peer ->
                peer.soTimeout = 5_000
                service.sendRaw(
                    peer,
                    "POST",
                    "/v1/chat/completions",
                    listOf("Content-Type: application/json", "Content-Length: ${body.length}", "Connection: keep-alive"),
                    body,
                )
                val reader = peer.getInputStream().bufferedReader()
                var sawStop = false
                while (!sawStop) {
                    val line = reader.readLine() ?: break
                    if ("\"finish_reason\":\"stop\"" in line) sawStop = true
                }
                assertTrue(sawStop, "Expected finish_reason stop frame")
                peer.setSoLinger(true, 0)
            }
            val settled = withTimeout(2_000) {
                service.invocations.visible.first {
                    it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE }
                }
            }
            val record = settled.values.single()
            assertEquals(200, record.httpStatus, "Unexpected error=${record.error}")
            assertEquals(InvocationStatus.SUCCESS, record.status)
            assertEquals("stop", record.clientFinishReason)
        }

        // 2) OpenAI SSE client closes right after data: [DONE] without draining chunked 0\r\n\r\n.
        fixture(listOf(Account(label = "openai-done-close", signedIn = true)), generationOutput = "ok") { service ->
            Socket("127.0.0.1", service.port).use { peer ->
                peer.soTimeout = 5_000
                service.sendChat(peer, stream = true)
                val reader = peer.getInputStream().bufferedReader()
                var sawDone = false
                while (!sawDone) {
                    val line = reader.readLine() ?: break
                    if (line == "data: [DONE]") sawDone = true
                }
                assertTrue(sawDone, "Expected [DONE] frame")
            }
            val settled = withTimeout(2_000) {
                service.invocations.visible.first {
                    it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE }
                }
            }
            val record = settled.values.single()
            assertEquals(200, record.httpStatus, "Unexpected error=${record.error}")
            assertEquals(InvocationStatus.SUCCESS, record.status)
        }

        // 3) Gemini SSE client closes right after finishReason:"STOP" while upstream hangs before EOF:
        //    must cancel hanging upstream immediately AND still settle as 200 SUCCESS.
        val releaseUpstreamEof = CountDownLatch(1)
        try {
            fixture(
                listOf(Account(label = "gemini-stop-close", signedIn = true)),
                onGenerationExchange = { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    runCatching {
                        val out = exchange.responseBody
                        val terminalFrame = ")]}'\n[[" + frame("short reply", 1, Usage(5, 3, 0, 0, 0, 8)).toString()
                        out.write(terminalFrame.toByteArray())
                        out.flush()
                        releaseUpstreamEof.await(10, TimeUnit.SECONDS)
                        out.write("]]".toByteArray())
                        out.flush()
                        out.close()
                    }
                    true
                },
            ) { service ->
                val body = """{"contents":[{"role":"user","parts":[{"text":"hi"}]}]}"""
                Socket("127.0.0.1", service.port).use { peer ->
                    peer.soTimeout = 5_000
                    service.sendRaw(
                        peer,
                        "POST",
                        "/v1beta/models/pg-gemini-4-neon:streamGenerateContent?alt=sse",
                        listOf("Content-Type: application/json", "Content-Length: ${body.length}", "Connection: close"),
                        body,
                    )
                    val reader = peer.getInputStream().bufferedReader()
                    var sawStop = false
                    while (!sawStop) {
                        val line = reader.readLine() ?: break
                        if ("\"finishReason\":\"STOP\"" in line) sawStop = true
                    }
                    assertTrue(sawStop, "Expected Gemini finishReason STOP frame")
                }
                // Must settle BEFORE releaseUpstreamEof is released (proving hanging upstream was cancelled).
                val settled = withTimeout(2_000) {
                    service.invocations.visible.first {
                        it.isNotEmpty() && it.values.none { row -> row.status == InvocationStatus.ACTIVE }
                    }
                }
                val record = settled.values.single()
                assertEquals(200, record.httpStatus, "Unexpected error=${record.error}")
                assertEquals(InvocationStatus.SUCCESS, record.status)
                assertEquals("STOP", record.clientFinishReason)
                releaseUpstreamEof.countDown()
            }
        } finally {
            releaseUpstreamEof.countDown()
        }
    }

    @Test fun probeTierDetectsAndPersistsAccountTierWhileGatewayStopped() = runBlocking {
        val account = Account(label = "offline-pro", signedIn = true, tier = AccountTier.UNKNOWN, loginRequired = true)
        var editing = false
        val tierCalls = AtomicInteger()
        fixture(
            listOf(account),
            isEditing = { editing },
            benefitTierReply = {
                tierCalls.incrementAndGet()
                200 to "[1]"
            },
        ) { service ->
            service.gateway.stop()
            assertFalse(service.gateway.upstream.enabled)
            service.state.updateAccount(account.id) { it.copy(tier = AccountTier.UNKNOWN, loginRequired = true) }
            tierCalls.set(0)

            // Skips while credentials are being edited.
            editing = true
            assertEquals(AccountTier.UNKNOWN, service.gateway.upstream.probeTier(account.id))
            assertEquals(0, tierCalls.get())
            editing = false

            // Detects and persists tier while gateway is stopped.
            assertEquals(AccountTier.PRO, service.gateway.upstream.probeTier(account.id))
            assertEquals(1, tierCalls.get())
            val updated = service.state.account(account.id)
            assertEquals(AccountTier.PRO, updated?.tier)
            assertEquals(false, updated?.loginRequired)
        }
    }

    @Test fun compatibleRoutesRewritesCommonClientPathsAndSwitchesLive() = runBlocking {
        assertTrue(GatewayConfig().compatibleRoutes)
        val geminiBody = """{"contents":[{"parts":[{"text":"hi"}]}]}"""
        fixture(listOf(Account(label = "fixture", signedIn = true))) { service ->
            // OpenAI & Gemini model lists with missing/duplicated prefixes and extra slashes.
            for (path in listOf("/models", "/v1/v1/models", "/v1/models/models", "/v1beta/v1/models", "/v1beta/models/v1/models", "/api/v1/models/", "//v1//models//")) {
                val resp = service.request(path)
                assertEquals(200, resp.statusCode(), "Expected 200 for OpenAI list $path")
                assertContains(resp.body(), "\"object\":\"list\"", message = "Expected OpenAI list payload for $path")
            }
            for (path in listOf("/v1beta/v1beta/models", "/v1beta/models/models", "/v1/v1beta/models", "/v1/v1beta/models/models", "/api/v1beta/models/", "//v1beta//models/")) {
                val resp = service.request(path)
                assertEquals(200, resp.statusCode(), "Expected 200 for Gemini list $path")
                assertContains(resp.body(), "models/pg-gemini-4-neon", message = "Expected Gemini list payload for $path")
            }

            // OpenAI & Gemini chat endpoints with non-standard prefixes and extra slashes.
            for (path in listOf("/chat/completions", "/v1/v1/chat/completions", "/v1/chat/completions/chat/completions", "//v1//chat/completions/")) {
                val resp = service.request(path, chat)
                assertEquals(200, resp.statusCode(), "Expected 200 for OpenAI chat $path")
                assertContains(resp.body(), "fixture output")
            }
            for (path in listOf(
                "/v1/v1beta/models/pg-gemini-4-neon:generateContent",
                "/v1beta/v1beta/models/pg-gemini-4-neon:streamGenerateContent?alt=sse",
                "/v1/v1/models/pg-gemini-4-neon:generateContent",
                "/models/pg-gemini-4-neon:generateContent",
                "//v1beta//models/pg-gemini-4-neon:generateContent/",
            )) {
                val resp = service.request(path, geminiBody)
                assertEquals(200, resp.statusCode(), "Expected 200 for Gemini chat $path")
                assertContains(resp.body(), "fixture output")
            }

            // Rewritten Gemini paths still format auth errors using Gemini error schema.
            val badKey = service.request("/v1/v1beta/models/pg-gemini-4-neon:generateContent", geminiBody, key = null)
            assertEquals(401, badKey.statusCode())
            assertContains(badKey.body(), "\"UNAUTHENTICATED\"")

            // Original client path is preserved in invocation records.
            withTimeout(5000) { service.invocations.revision.first { it >= 9L } }
            val recordedPaths = service.invocations.query(0).map { it.path }.toSet()
            assertTrue("/v1/v1/chat/completions" in recordedPaths)
            assertTrue("/v1/v1beta/models/pg-gemini-4-neon:generateContent" in recordedPaths)

            // Unrecognized or malformed routes remain 404 even when compatibleRoutes is enabled.
            for (path in listOf(
                "/mymodels", "/mychat/completions", "/v1/chat/completions/extra",
                "/v1beta/models/:generateContent", "/v1beta/models/a:b:generateContent",
                "/v1beta/models/a/b:generateContent", "/foo/pg-gemini-4-neon:generateContent",
            )) {
                assertEquals(404, service.request(path, geminiBody).statusCode(), "Expected 404 for $path")
            }
            assertEquals(404, service.request("/v1/v1/models", chat).statusCode())
            assertEquals(404, service.request("/v1/v1/chat/completions").statusCode())

            // Turning off compatibleRoutes takes effect live without restarting the gateway.
            service.state.update { it.copy(config = it.config.copy(compatibleRoutes = false)) }
            for (path in listOf("/models", "/v1/v1/models", "/v1/v1beta/models", "//v1/models")) {
                assertEquals(404, service.request(path).statusCode(), "Expected strict 404 for GET $path")
            }
            for (path in listOf(
                "/chat/completions", "/v1/v1/chat/completions", "//v1/chat/completions",
                "/v1/v1beta/models/pg-gemini-4-neon:generateContent", "/models/pg-gemini-4-neon:generateContent",
            )) {
                assertEquals(404, service.request(path, chat).statusCode(), "Expected strict 404 for POST $path")
            }
            assertEquals(200, service.request("/v1/models").statusCode())
            assertEquals(200, service.request("/v1beta/models").statusCode())
            assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
            assertEquals(200, service.request("/v1beta/models/pg-gemini-4-neon:generateContent", geminiBody).statusCode())
            assertEquals(200, service.request("/v1/models/pg-gemini-4-neon:streamGenerateContent", geminiBody).statusCode())
        }
    }

    @Test fun upstreamClientConfiguresLongWriteTimeoutAndShortMetadataTimeouts() = runBlocking {
        fixture(emptyList()) { service ->
            val upstream = service.gateway.upstream
            assertEquals(15_000, upstream.http.connectTimeoutMillis)
            assertEquals(300_000, upstream.http.writeTimeoutMillis)
            assertEquals(1_800_000, upstream.http.readTimeoutMillis)
            assertEquals(1_800_000, upstream.http.callTimeoutMillis)
            assertEquals(30_000, upstream.http.pingIntervalMillis)
            assertEquals(12_000, upstream.metadataClient.writeTimeoutMillis)
            assertEquals(12_000, upstream.metadataClient.readTimeoutMillis)
            assertEquals(12_000, upstream.metadataClient.callTimeoutMillis)
        }
    }

    @Test fun upstreamTransportFailureEvictsIdlePooledConnectionsBeforeFailover() = runBlocking {
        val root = Files.createTempDirectory("android-gateway-pool-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val executor = Executors.newCachedThreadPool()
        val remote = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        remote.executor = executor
        val warmArrived = CountDownLatch(2)
        val mode = AtomicReference("warm")
        val idleBeforeSecondSign = AtomicInteger(-1)
        lateinit var upstream: PlaygroundClient

        remote.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val cookie = exchange.requestHeaders.getFirst("Cookie").orEmpty()
            when {
                exchange.requestURI.path == "/GetAiStudioBenefitTier" -> {
                    val bytes = "[1]".toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                exchange.requestURI.path == "/ListModels" -> {
                    val bytes = wireList(wireList(wire(0 to value("models/gemini-4-neon"), 3 to value("Neon"), 6 to value(65_536),
                        7 to wireList(value("generateContent")), 64 to wireList(value(1), value(91)), 85 to value(1_048_576)))).toString().toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                mode.get() == "warm" -> {
                    warmArrived.countDown()
                    warmArrived.await(5, TimeUnit.SECONDS)
                    val bytes = batch(frame("warm", 1, Usage(5, 1, 1, 0, 0, 6))).toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                mode.get() == "http400" -> {
                    val bytes = """{"error":{"message":"bad request"}}""".toByteArray()
                    exchange.sendResponseHeaders(400, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                mode.get() == "transport-failover" && cookie.contains("first") -> {
                    // Announce a 100-byte body then close immediately so OkHttp fails with an upstream transport EOF.
                    exchange.sendResponseHeaders(200, 100L)
                    exchange.close()
                }
                else -> {
                    val bytes = batch(frame("recovered output", 1, Usage(5, 2, 1, 0, 0, 7))).toByteArray()
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
        }
        remote.start()

        val first = Account(id = "acct-first", label = "first", signedIn = true, tier = AccountTier.PRO)
        val second = Account(id = "acct-second", label = "second", signedIn = true, tier = AccountTier.PRO)
        val port = ServerSocket(0).use { it.localPort }
        val config = GatewayConfig(port = port, ipv6Loopback = false, routing = RoutingStrategy.STICKY, autoRetry = false)
        val state = GatewayState(GatewayPreferences(config, listOf(first, second))) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val signer = object : AccountSigner {
            override suspend fun material(account: Account) =
                SessionMaterial("SAPISID=fixture-${account.label}", "", 0, "FixtureBrowser/1.0", "fixture-key")
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String): SignedRequest {
                if (mode.get() == "transport-failover" && account.id == second.id) {
                    idleBeforeSecondSign.set(upstream.http.connectionPool.idleConnectionCount())
                }
                return SignedRequest("!fixture-proof", material(account))
            }
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) = Unit
        }
        upstream = PlaygroundClient(state, signer, logs, captures, "http://127.0.0.1:${remote.address.port}")
        val gateway = LocalGateway(state, upstream, invocations, logs, captures)
        try {
            gateway.start()
            upstream.refreshAll()
            upstream.http.connectionPool.evictAll()
            val boundPort = assertNotNull(gateway.boundPort)
            val httpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
            fun postChat(): HttpResponse<String> {
                val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$boundPort/v1/chat/completions"))
                    .timeout(Duration.ofSeconds(15))
                    .header("x-api-key", config.apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(chat))
                    .build()
                return httpClient.send(req, HttpResponse.BodyHandlers.ofString())
            }

            // Warm two concurrent keep-alive connections into PlaygroundClient's connection pool.
            val w1 = async(Dispatchers.IO) { postChat() }
            val w2 = async(Dispatchers.IO) { postChat() }
            assertEquals(200, w1.await().statusCode())
            assertEquals(200, w2.await().statusCode())
            assertEquals(2, upstream.http.connectionPool.idleConnectionCount())

            // Application-level HTTP errors (GatewayFailure) must not evict healthy pooled connections.
            mode.set("http400")
            assertEquals(400, postChat().statusCode())
            assertEquals(2, upstream.http.connectionPool.idleConnectionCount())

            // Transport failures must evict idle pooled connections before failing over to the next account.
            mode.set("transport-failover")
            val recovered = postChat()
            assertEquals(200, recovered.statusCode())
            assertContains(recovered.body(), "recovered output")
            assertEquals(0, idleBeforeSecondSign.get())
            assertEquals(1, upstream.http.connectionPool.idleConnectionCount())
        } finally {
            gateway.stop()
            remote.stop(0)
            executor.shutdownNow()
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun http200RpcStatusTrailerHighDemandRetriesAndReports503AfterPartialOutput() = runBlocking {
        val account = Account(label = "primary", signedIn = true, tier = AccountTier.PRO)
        val attempt = AtomicInteger(0)
        fixture(
            accounts = listOf(account),
            benefitTierReply = { 200 to "[1]" },
            settings = { it.copy(autoRetry = true, retryCount = 1, retryIntervalMs = 10) },
            generationReply = {
                when (attempt.incrementAndGet()) {
                    1 -> 200 to """[[],[14,"This model is currently experiencing high demand. Spikes in demand are usually temporary. Please try again later.",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"]]]]"""
                    2 -> 200 to batch(frame("retried ok", 1, Usage(5, 2, 7, 0, 0, 7)))
                    else -> 200 to """[[[[[[[[null,"thinking...",null,null,null,null,null,null,null,null,null,null,1]],"model"]]],null,[10,null,12,null,null,null,null,null,null,2],null,null,null,null,"v1_mid"]],[14,"This model is currently experiencing high demand. Spikes in demand are usually temporary. Please try again later.",[["type.googleapis.com/google.internal.alkali.applications.makersuite.v1.GeminiApiErrorDetails"]]]]"""
                }
            },
        ) { service ->
            val recovered = service.request("/v1/chat/completions", chat)
            assertEquals(200, recovered.statusCode())
            assertContains(recovered.body(), "retried ok")
            assertEquals(2, attempt.get())
            assertNull(service.state.account(account.id)?.cooldown("gemini-4-neon"))

            val midStream = service.request(
                "/v1/chat/completions",
                """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":true}""",
            )
            assertEquals(200, midStream.statusCode())
            assertContains(midStream.body(), "thinking...")
            assertContains(midStream.body(), "high demand")
            assertFalse(midStream.body().contains("无效的 MakerSuite 数据流"))
            assertNull(service.state.account(account.id)?.cooldown("gemini-4-neon"))
        }
    }

    @Test fun rejectsExcessivelyNestedArrayRequestWith400AndSanitizesLoneSurrogates() = runBlocking {
        val account = Account(label = "primary", signedIn = true, tier = AccountTier.PRO)
        fixture(
            accounts = listOf(account),
            benefitTierReply = { 200 to "[1]" },
            generationReply = { 200 to batch(frame("ok", 1, Usage(5, 2, 7, 0, 0, 7))) },
        ) { service ->
            val deepArrayBody = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"extra":""" +
                "[".repeat(5_000) + "1" + "]".repeat(5_000) + "}"
            val tooDeep = service.request("/v1/chat/completions", deepArrayBody)
            assertEquals(400, tooDeep.statusCode())
            assertContains(tooDeep.body(), "nesting depth")

            val loneSurrogateBody = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi \ude08 ${"[".repeat(500)}"}]}"""
            val sanitized = service.request("/v1/chat/completions", loneSurrogateBody)
            assertEquals(200, sanitized.statusCode())
        }
    }

    private class Fixture(val key: String, val upstreamRequests: AtomicInteger, val invocations: InvocationStore,
        val captures: RawTrafficStore, val gateway: LocalGateway, val state: GatewayState) {
        val port: Int get() = gateway.boundPort ?: state.snapshot.config.port
        val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
        fun sendChat(peer: Socket, stream: Boolean) {
            val body = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}],"stream":$stream}"""
            val request = listOf("POST /v1/chat/completions HTTP/1.1", "Host: 127.0.0.1:$port", "X-API-Key: $key",
                "Content-Type: application/json", "Content-Length: ${body.length}", "Connection: close", "", body).joinToString("\r\n")
            peer.getOutputStream().write(request.toByteArray())
            peer.getOutputStream().flush()
        }

        fun request(path: String, json: String? = null, key: String? = this.key, origin: String? = null,
            bearer: String? = null, method: String = "GET", extraHeaders: Map<String, String> = emptyMap()): HttpResponse<String> {
            val builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(15))
            key?.let { builder.header("x-api-key", it) }
            origin?.let { builder.header("Origin", it) }
            bearer?.let { builder.header("Authorization", "Bearer $it") }
            extraHeaders.forEach { (k, v) -> builder.header(k, v) }
            if (json != null) builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json))
            else if (method != "GET") builder.method(method, HttpRequest.BodyPublishers.noBody())
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        }

        fun sendRaw(peer: Socket, method: String, path: String, headers: List<String>, body: String = "") {
            val request = (listOf("$method $path HTTP/1.1", "Host: 127.0.0.1:$port", "X-API-Key: $key") +
                headers + listOf("", body)).joinToString("\r\n")
            peer.getOutputStream().write(request.toByteArray())
            peer.getOutputStream().flush()
        }

        fun requestStatus(path: String, headers: List<String>, body: String = "") = Socket("127.0.0.1", port).use { peer ->
            peer.soTimeout = 5_000
            sendRaw(peer, "POST", path, headers + "Connection: close", body)
            peer.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1)?.toIntOrNull()
        }

        fun requestStatusWithHost(
            path: String,
            hostHeader: String,
            includeKey: Boolean = true,
            connectHost: String = "127.0.0.1",
        ) = Socket(connectHost, port).use { peer ->
            peer.soTimeout = 5_000
            val lines = buildList {
                add("GET $path HTTP/1.1")
                add("Host: $hostHeader")
                if (includeKey) add("X-API-Key: $key")
                add("Connection: close")
                add("")
                add("")
            }
            peer.getOutputStream().write(lines.joinToString("\r\n").toByteArray())
            peer.getOutputStream().flush()
            peer.getInputStream().bufferedReader().readLine()?.split(' ')?.getOrNull(1)?.toIntOrNull()
        }
    }

    private suspend fun fixture(accounts: List<Account>, continueGeneration: Boolean = false, generationOutput: String = "fixture output",
        beforeSign: suspend () -> Unit = {}, settings: (GatewayConfig) -> GatewayConfig = { it },
        isEditing: (String) -> Boolean = { false }, power: StreamPower = StreamPower { AutoCloseable {} },
        benefitTierReply: () -> Pair<Int, String> = { 200 to "[0]" },
        benefitTierSetCookie: () -> String? = { null },
        onAfterFirstGenerationAttempt: (((String, String) -> Unit) -> Unit)? = null,
        onGenerationExchange: ((com.sun.net.httpserver.HttpExchange) -> Boolean)? = null,
        generationReply: ((String) -> Pair<Int, String>)? = null, onGenerationTierHeader: (String?) -> Unit = {},
        upstreamSocketFactory: SocketFactory? = null,
        test: suspend (Fixture) -> Unit) {
        val root = Files.createTempDirectory("android-gateway-test").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val port = ServerSocket(0).use { it.localPort }
        val remote = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = AtomicInteger()
        val dynamicCookies = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun setDynamicCookie(accountId: String, setCookieHeader: String) {
            val pair = setCookieHeader.substringBefore(';').trim()
            if (pair.isNotEmpty()) dynamicCookies[accountId] = pair
        }
        remote.createContext("/") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            if (exchange.requestURI.path != "/GetAiStudioBenefitTier" && exchange.requestURI.path != "/ListModels" && onGenerationExchange != null) {
                calls.incrementAndGet()
                if (onGenerationExchange(exchange)) return@createContext
            }
            val (code, response) = when (exchange.requestURI.path) {
                "/GetAiStudioBenefitTier" -> {
                    benefitTierSetCookie()?.let { exchange.responseHeaders.add("Set-Cookie", it) }
                    benefitTierReply()
                }
                "/ListModels" -> 200 to wireList(wireList(wire(0 to value("models/gemini-4-neon"), 3 to value("Neon"), 6 to value(65_536),
                    7 to wireList(value("generateContent")), 64 to wireList(value(1), value(91)), 85 to value(1_048_576)))).toString()
                else -> {
                    val callNum = calls.incrementAndGet()
                    onGenerationTierHeader(exchange.requestHeaders.getFirst("x-aistudio-g1-tier"))
                    val reply = generationReply?.invoke(exchange.requestHeaders.getFirst("Cookie").orEmpty()) ?: when {
                        exchange.requestHeaders.getFirst("Cookie")?.contains("limited") == true ->
                            429 to """{"error":{"message":"You've reached your usage limit for this model (resets in 10 hours)."}}"""
                        continueGeneration && parseJson(request).at(16).text == null ->
                            200 to batch(frame("first round", 22, Usage(13, 3, 2, 1, 0, 17)), frame(null, null, checkpoint = "fixture-checkpoint"))
                        continueGeneration -> 200 to batch(frame("second round", 1, Usage(18, 4, 3, 1, 0, 23)))
                        else -> 200 to batch(frame(generationOutput, 1, Usage(13, 4, 2, 1, 0, 18)))
                    }
                    if (callNum >= 1) onAfterFirstGenerationAttempt?.invoke(::setDynamicCookie)
                    reply
                }
            }
            val bytes = response.toByteArray()
            exchange.sendResponseHeaders(code, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        remote.start()
        val config = settings(GatewayConfig(port = port, ipv6Loopback = false, saveCaptures = true))
        val state = GatewayState(GatewayPreferences(config, accounts)) {}
        val logs = RuntimeLogStore(root.resolve("logs"), { state.snapshot.config }, scope)
        val captures = RawTrafficStore(root.resolve("captures")) { state.snapshot.config }
        val invocations = InvocationStore(root.resolve("invocations")) { state.snapshot.config }
        val signer = object : AccountSigner {
            override fun isEditing(accountId: String): Boolean = isEditing.invoke(accountId)
            override suspend fun material(account: Account): SessionMaterial {
                val extra = dynamicCookies[account.id]?.let { "; $it" }.orEmpty()
                return SessionMaterial("SAPISID=fixture-${account.label}$extra", "", 0, "FixtureBrowser/1.0", "fixture-key")
            }
            override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String): SignedRequest {
                beforeSign()
                return SignedRequest("!fixture-proof", material(account))
            }
            override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) {
                headers.lastOrNull()?.let { setDynamicCookie(account.id, it) }
            }
        }
        val upstream = PlaygroundClient(
            state,
            signer,
            logs,
            captures,
            "http://127.0.0.1:${remote.address.port}",
            socketFactory = upstreamSocketFactory,
        )
        val gateway = LocalGateway(state, upstream, invocations, logs, captures, power)
        try {
            for (attempt in 1..5) {
                try {
                    gateway.start()
                    break
                } catch (error: BindException) {
                    if (attempt == 5) throw error
                    val freshPort = ServerSocket(0).use { it.localPort }
                    state.update { it.copy(config = it.config.copy(port = freshPort)) }
                }
            }
            test(Fixture(config.apiKey, calls, invocations, captures, gateway, state))
        } finally {
            gateway.stop()
            remote.stop(0)
            scope.cancel()
            root.deleteRecursively()
        }
    }

    @Test fun stoppingGatewayAndCancellingCallsFromMainThreadNeverClosesSocketsOnMainThread() = runBlocking {
        val mainThreadRef = AtomicReference<Thread>()
        val mainExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "simulated-main").also { mainThreadRef.set(it) }
        }
        val simulatedMain = mainExecutor.asCoroutineDispatcher()
        val closedOffMainCount = AtomicInteger(0)
        val mainThreadCloseViolation = AtomicReference<Throwable?>(null)

        val guardedFactory = object : SocketFactory() {
            private fun wrap(): Socket = object : Socket() {
                override fun close() {
                    if (Thread.currentThread() === mainThreadRef.get()) {
                        val violation = AssertionError("Simulated NetworkOnMainThreadException: socket.close() invoked on simulated-main")
                        mainThreadCloseViolation.compareAndSet(null, violation)
                        throw violation
                    }
                    closedOffMainCount.incrementAndGet()
                    super.close()
                }
            }

            override fun createSocket(): Socket = wrap()
            override fun createSocket(host: String?, port: Int): Socket =
                wrap().apply { connect(InetSocketAddress(host, port)) }
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                wrap().apply { bind(InetSocketAddress(localHost, localPort)); connect(InetSocketAddress(host, port)) }
            override fun createSocket(host: InetAddress?, port: Int): Socket =
                wrap().apply { connect(InetSocketAddress(host, port)) }
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                wrap().apply { bind(InetSocketAddress(localAddress, localPort)); connect(InetSocketAddress(address, port)) }
        }

        try {
            val account = Account(label = "main-guard", signedIn = true)
            val blockUpstream = AtomicInteger(0)
            val upstreamBlocked = CompletableDeferred<Unit>()
            val releaseBlocked = CountDownLatch(1)
            fixture(
                listOf(account),
                upstreamSocketFactory = guardedFactory,
                generationReply = {
                    if (blockUpstream.get() == 1) {
                        upstreamBlocked.complete(Unit)
                        releaseBlocked.await(5, TimeUnit.SECONDS)
                        200 to batch(frame("late", 1))
                    } else {
                        200 to batch(frame("ok", 1))
                    }
                },
            ) { service ->
                // 1. Make one request so OkHttp keeps a live pooled connection to upstream.
                assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
                assertTrue(service.gateway.upstream.http.connectionPool.connectionCount() >= 1)

                // 2. Calling cancelAllForRegion() from the simulated main thread must close sockets off-main.
                withContext(simulatedMain) {
                    service.gateway.upstream.cancelAllForRegion()
                }
                assertNull(mainThreadCloseViolation.get())
                assertTrue(closedOffMainCount.get() >= 1)

                // 3. Calling cancelAccount() from the simulated main thread while a call is in-flight must close sockets off-main.
                blockUpstream.set(1)
                val inflight = async(Dispatchers.IO) { service.request("/v1/chat/completions", chat) }
                try {
                    withTimeout(5_000) { upstreamBlocked.await() }
                    withContext(simulatedMain) {
                        service.gateway.upstream.cancelAccount(account.id)
                    }
                } finally {
                    blockUpstream.set(0)
                    releaseBlocked.countDown()
                }
                runCatching { withTimeout(5_000) { inflight.await() } }
                assertNull(mainThreadCloseViolation.get())

                // 4. Re-populate the connection pool, then stop the gateway from simulated main thread
                // (matching GatewayService.shutDown() on Dispatchers.Main.immediate).
                assertEquals(200, service.request("/v1/chat/completions", chat).statusCode())
                assertTrue(service.gateway.upstream.http.connectionPool.connectionCount() >= 1)
                val closesBeforeStop = closedOffMainCount.get()
                withContext(simulatedMain) {
                    service.gateway.stop()
                }
                assertNull(mainThreadCloseViolation.get())
                assertTrue(closedOffMainCount.get() > closesBeforeStop)
            }
        } finally {
            simulatedMain.close()
            mainExecutor.shutdownNow()
        }
    }

    @Test fun stoppingGatewaySucceedsPromptlyEvenWhenDefaultIoDispatcherIsFullySaturated() = runBlocking {
        val ioParallelism = System.getProperty("kotlinx.coroutines.io.parallelism")?.toIntOrNull()
            ?: maxOf(64, Runtime.getRuntime().availableProcessors())
        val blockerCount = (ioParallelism - 1).coerceAtLeast(0)
        val blockersReady = CountDownLatch(blockerCount)
        val releaseBlockers = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val firstChunkDelivered = CompletableDeferred<Unit>()
        val clientExecutor = Executors.newSingleThreadExecutor { Thread(it, "test-sse-client") }
        val clientDispatcher = clientExecutor.asCoroutineDispatcher()
        val account = Account(label = "saturated-io", signedIn = true)
        val streamChat = """{"model":"pg-gemini-4-neon","stream":true,"messages":[{"role":"user","content":"hi"}]}"""

        try {
            fixture(
                listOf(account),
                onGenerationExchange = { exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    val out = exchange.responseBody
                    out.write((")]}'\n[[" + frame("first", null) + ",").toByteArray())
                    out.flush()
                    // Hold the HTTP stream open so PlaygroundClient.exchange() stays blocked in source.read()
                    // occupying 1 slot of Dispatchers.IO.
                    releaseServer.await(15, TimeUnit.SECONDS)
                    runCatching { out.close() }
                    true
                },
            ) { service ->
                val streamJob = async(clientDispatcher) {
                    runCatching {
                        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${service.port}/v1/chat/completions"))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer ${service.key}")
                            .POST(HttpRequest.BodyPublishers.ofString(streamChat))
                            .build()
                        val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
                        resp.body().bufferedReader().use { reader ->
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.contains("first")) {
                                    firstChunkDelivered.complete(Unit)
                                }
                            }
                        }
                    }
                }
                val blockers = mutableListOf<kotlinx.coroutines.Job>()
                var ioProbeJob: kotlinx.coroutines.Job? = null
                try {
                    // Wait until the upstream reader is actively blocked in source.read() on Dispatchers.IO.
                    withTimeout(5_000) { firstChunkDelivered.await() }

                    // Occupy every remaining slot of plain Dispatchers.IO so Dispatchers.IO is 100% saturated.
                    repeat(blockerCount) {
                        blockers += launch(Dispatchers.IO) {
                            blockersReady.countDown()
                            releaseBlockers.await(15, TimeUnit.SECONDS)
                        }
                    }
                    assertTrue(blockersReady.await(5, TimeUnit.SECONDS), "Dispatchers.IO blockers failed to start")

                    // Verify plain Dispatchers.IO is genuinely saturated right now.
                    val ioProbe = CompletableDeferred<Unit>()
                    ioProbeJob = launch(Dispatchers.IO) { ioProbe.complete(Unit) }
                    delay(80)
                    assertFalse(ioProbe.isCompleted, "Plain Dispatchers.IO should be fully saturated before stop()")

                    // Stop the gateway; cleanupDispatcher must bypass saturated Dispatchers.IO,
                    // cancel/close the upstream socket, and free the blocked reader's Dispatchers.IO slot.
                    withTimeout(3_000) { service.gateway.stop() }
                    withTimeout(3_000) { streamJob.await() }
                    withTimeout(2_000) { ioProbe.await() }
                } finally {
                    releaseBlockers.countDown()
                    releaseServer.countDown()
                    ioProbeJob?.cancel()
                    blockers.forEach { it.cancel() }
                    streamJob.cancel()
                }
            }
        } finally {
            clientDispatcher.close()
            clientExecutor.shutdownNow()
        }
    }

    private val chat = """{"model":"pg-gemini-4-neon","messages":[{"role":"user","content":"hi"}]}"""
}
