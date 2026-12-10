package com.gggateway.windows.runtime

import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.GoogleNativeErrorDetails
import com.gggateway.gateway.Playground
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaFailure
import com.gggateway.gateway.WaaPageMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import okhttp3.OkHttpClient
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal const val EXPECTED_FIREFOX_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:152.0) Gecko/20100101 Firefox/152.0"

class WindowsAccountBootstrapTest {
    private val cookies = """
        {"cookies":[
          {"name":"SAPISID","value":"invented-secret-cookie","domain":".google.com"},
          {"name":"SID","value":"invented-studio-only","domain":"aistudio.google.com","hostOnly":true},
          {"name":"LOCAL","value":"invented-two-only","domain":"aistudio.google.com","hostOnly":true,"path":"/u/2"},
          {"name":"LOCAL","value":"invented-three-only","domain":"aistudio.google.com","hostOnly":true,"path":"/u/3"},
          {"name":"UP","value":"invented-rpc-only","domain":"alkalimakersuite-pa.clients6.google.com","hostOnly":true,"path":"/${'$'}rpc"}
        ]}
    """.trimIndent()
    private fun metadata(authUser: Int = 3) = WaaPageMetadata("invented-secret-api-key", "invented@example.invalid",
        authUser, Playground.chatUrl(authUser))

    @Test fun initializationUsesInjectedMetadataAndPreservesScopedOrderedCookieUpdates(): Unit = runBlocking {
        var calls = 0
        var retainedBridge: WaaCookieBridge? = null
        val bootstrap = WindowsAccountBootstrap(fetchPageMetadata = { requested, agent, bridge ->
            calls++
            retainedBridge = bridge
            assertEquals(2, requested)
            assertEquals(EXPECTED_FIREFOX_USER_AGENT, agent)
            val studio = bridge.cookiesFor(Playground.chatUrl(2))
            assertTrue(studio.contains("LOCAL=invented-two-only"))
            assertFalse(studio.contains("invented-three-only"))
            assertFalse(studio.contains("invented-rpc-only"))
            val upstream = bridge.cookiesFor(Playground.RPC)
            assertTrue(upstream.contains("UP=invented-rpc-only"))
            assertFalse(upstream.contains("invented-studio-only"))
            assertEquals("", bridge.cookiesFor("https://google.com.example.invalid/"))
            assertEquals("", bridge.cookiesFor("http://aistudio.google.com/"))
            bridge.acceptSetCookies(Playground.chatUrl(2), listOf(
                "TOKEN=first; Path=/u/2; Secure", "TOKEN=last; Path=/u/2; Secure",
                "SID=synthetic-refreshed; Path=/; Secure",
                "DROP=discard; Path=/; Secure", "DROP=; Path=/; Max-Age=0; Secure",
            ))
            metadata()
        }, nowMillis = { 1_000 }, sessionLifetimeMillis = 10_000)
        val result = bootstrap.initialize(cookies, authUser = 2, label = "虚构账号")
        assertEquals(1, calls)
        assertTrue(result.account.signedIn)
        assertEquals(3, result.account.authUser)
        assertEquals(AccountCookieSource.JAR, result.account.cookieSource)
        assertEquals("虚构账号", result.account.label)
        assertEquals(result.account.id, result.material.accountId)
        assertEquals(result.account.revision, result.material.revision)
        assertEquals(11_000L, result.material.expiresAtEpochMillis)
        assertEquals(EXPECTED_FIREFOX_USER_AGENT, result.material.userAgent)
        assertEquals("invented-secret-api-key", result.material.apiKey)
        assertTrue(result.account.storedCookies.any { it.name == "TOKEN" && it.content == "last" && it.path == "/u/2" })
        assertTrue(result.account.storedCookies.any { it.name == "SID" && it.content == "synthetic-refreshed" && it.domain == "aistudio.google.com" })
        assertFalse(result.account.storedCookies.any { it.name == "DROP" })
        assertFailsWith<WindowsAccountBootstrapException> { retainedBridge!!.cookiesFor(Playground.ORIGIN) }
    }

    @Test fun independentInitializationsDoNotShareCookieState(): Unit = runBlocking {
        var calls = 0
        val bootstrap = WindowsAccountBootstrap(fetchPageMetadata = { _, _, bridge ->
            if (calls++ == 0) bridge.acceptSetCookies(Playground.ORIGIN, listOf("ONLY=first-account; Secure"))
            else assertFalse(bridge.cookiesFor(Playground.ORIGIN).contains("ONLY="))
            metadata()
        }, nowMillis = { 0 })
        val first = bootstrap.initialize(cookies)
        val second = bootstrap.initialize(cookies)
        assertTrue(first.account.id != second.account.id)
        assertTrue(first.account.storedCookies.any { it.name == "ONLY" })
        assertFalse(second.account.storedCookies.any { it.name == "ONLY" })
    }

    @Test fun missingAuthUserInvalidMetadataAndUnscopedLoginFailClosed(): Unit = runBlocking {
        val invalid = listOf(
            metadata().copy(authUser = null), metadata().copy(authUser = -1),
            metadata().copy(apiKey = ""), metadata().copy(apiKey = "bad\r\nkey"),
            metadata().copy(finalUrl = "https://accounts.google.com/ServiceLogin"),
            metadata().copy(finalUrl = "http://aistudio.google.com/"),
        )
        for (page in invalid) {
            val bootstrap = WindowsAccountBootstrap({ _, _, _ -> page }, nowMillis = { 0 })
            assertFailsWith<WindowsAccountBootstrapException> { bootstrap.initialize(cookies) }
        }
        val studioOnly = """[{"name":"SAPISID","value":"invented-only-studio","domain":"aistudio.google.com","hostOnly":true}]"""
        val bootstrap = WindowsAccountBootstrap({ _, _, _ -> metadata() }, nowMillis = { 0 })
        assertFailsWith<WindowsAccountBootstrapException> { bootstrap.initialize(studioOnly) }
    }

    @Test fun failuresAndDescriptionsHideSuppliedMaterialAndCancellationIsPreserved(): Unit = runBlocking {
        val failed = WindowsAccountBootstrap({ _, _, _ -> error("invented-secret-cookie invented-secret-api-key") })
        val failure = assertFailsWith<WindowsAccountBootstrapException> { failed.initialize(cookies) }
        assertNull(failure.cause)
        assertFalse(failure.toString().contains("invented-secret"))
        val cancelled = WindowsAccountBootstrap({ _, _, _ -> throw CancellationException("invented-cancel") })
        assertFailsWith<CancellationException> { cancelled.initialize(cookies) }
        val success = WindowsAccountBootstrap({ _, _, _ -> metadata() }, nowMillis = { 0 })
        val result = success.initialize(cookies)
        val descriptions = "$success $result ${result.material}"
        assertFalse(descriptions.contains("invented-secret-cookie"))
        assertFalse(descriptions.contains("invented-secret-api-key"))
        assertFalse(descriptions.contains("invented@example.invalid"))
    }

    @Test fun pageFailuresExposeOnlyFixedCodesAndExpiredCookiesNeverReachTheNetwork(): Unit = runBlocking {
        val failures = listOf(
            Triple(WaaFailure.AuthRequired("invented-secret"), "ACCOUNT_LOGIN_REQUIRED", 401),
            Triple(WaaFailure.RegionUnsupported("invented-secret"), "ACCOUNT_REGION_UNSUPPORTED", 403),
            Triple(WaaFailure.HttpFailure("invented-secret", 429, "invented-secret"), "ACCOUNT_PAGE_HTTP_ERROR", 502),
            Triple(ConnectException("invented-secret"), "ACCOUNT_CONNECTION_FAILED", 502),
            Triple(SocketTimeoutException("invented-secret"), "ACCOUNT_PAGE_TIMEOUT", 504),
            Triple(IllegalStateException("invented-secret"), "ACCOUNT_PAGE_METADATA_INVALID", 502),
        )
        for ((reason, code, status) in failures) {
            val bootstrap = WindowsAccountBootstrap({ _, _, _ -> throw reason }, nowMillis = { 0 })
            val failure = assertFailsWith<WindowsAccountBootstrapException> { bootstrap.initialize(cookies) }
            assertEquals(code, failure.code); assertEquals(status, failure.status)
            assertNull(failure.cause); assertFalse(failure.toString().contains("invented-secret"))
        }
        var networkCalls = 0
        val bootstrap = WindowsAccountBootstrap({ _, _, _ -> networkCalls++; metadata() }, nowMillis = { 200_000 })
        val expired = """[{"name":"SAPISID","value":"invented-secret","domain":".google.com","expires":100}]"""
        val failure = assertFailsWith<WindowsAccountBootstrapException> { bootstrap.initialize(expired) }
        assertEquals("ACCOUNT_COOKIES_INVALID", failure.code)
        assertEquals(0, networkCalls)
    }

    @Test fun structuredGooglePageErrorIsPreservedSeparatelyFromTheLocalRefreshMessage(): Unit = runBlocking {
        val original = "User location is not supported for the API use."
        val bootstrap = WindowsAccountBootstrap({ _, _, _ ->
            throw WaaFailure.HttpFailure("AI Studio 页面", 403, "无法加载页面元数据", "PERMISSION_DENIED", original)
        }, nowMillis = { 0 })
        val failure = assertFailsWith<WindowsAccountBootstrapException> { bootstrap.initialize(cookies) }
        assertEquals("Google 账号页面返回 HTTP 403，账号刷新未完成。", failure.message)
        assertEquals(GoogleNativeErrorDetails(403, "PERMISSION_DENIED", original, 502), failure.googleError)
    }

    @Test fun pageRedirectKeepsActualHttpAndOnlyTheAllowlistedDestination(): Unit = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var destination = "https://accounts.google.com/signin?continue=synthetic-private"
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", destination)
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false).build()
        try {
            val page = WindowsAccountPageClient(http, "http://127.0.0.1:" + server.address.port)
            val bootstrap = WindowsAccountBootstrap(page::fetch, nowMillis = { 0 })
            suspend fun failure() = assertFailsWith<WindowsAccountBootstrapException> { bootstrap.initialize(cookies) }
            val login = failure()
            assertEquals("ACCOUNT_LOGIN_REQUIRED", login.code)
            assertEquals(GoogleNativeErrorDetails(302, null, "", 401, redirectTarget = "https://accounts.google.com/"), login.googleError)
            destination = "https://ai.google.dev/gemini-api/docs/available-regions?key=synthetic-private"
            val region = failure()
            assertEquals("ACCOUNT_REGION_UNSUPPORTED", region.code)
            assertEquals(GoogleNativeErrorDetails(302, null, "", 403, redirectTarget = destination.substringBefore('?')), region.googleError)
            destination = "https://ai.google.dev/not-a-region-page?next=/available-regions"
            val other = failure()
            assertEquals("ACCOUNT_PAGE_HTTP_ERROR", other.code)
            assertEquals(GoogleNativeErrorDetails(302, null, "", 502), other.googleError)
        } finally {
            server.stop(0)
            http.connectionPool.evictAll()
            http.dispatcher.executorService.shutdown()
        }
    }
}
