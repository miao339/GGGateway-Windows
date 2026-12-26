package com.gggateway.windows.runtime

import com.gggateway.gateway.CookieSeed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsCookieRotationTest {
    private val seed = CookieSeed("LSID", "test-seed", "accounts.google.com")

    @Test
    fun readinessDistinguishesMissingExpiredAndWrongScopeWithoutNetwork() {
        assertEquals("missing", rotationReadiness(emptyList(), 10_000))
        assertEquals("expired", rotationReadiness(listOf(seed.copy(expires = 10)), 10_000))
        assertEquals("scope", rotationReadiness(listOf(seed.copy(domain = "aistudio.google.com")), 10_000))
        assertEquals("ready", rotationReadiness(listOf(seed), 10_000))
    }

    @Test
    fun sendsOnlyLiveCookiesInScopeAndReturnsUpdates() = runBlocking {
        lateinit var sent: Request
        val update = "__Secure-1PSIDTS=test-response; Domain=.google.com; Path=/; Secure"
        val http = mockClient { chain ->
            sent = chain.request()
            response(sent, 200, update)
        }

        val result = WindowsCookieRotator(http) { 10_000L }.rotate(
            listOf(
                seed,
                CookieSeed("SAPISID", "test-login", ".google.com"),
                CookieSeed("SID", "wrong-host", "aistudio.google.com"),
                CookieSeed("HSID", "wrong-path", ".google.com", path = "/other"),
                CookieSeed("SSID", "expired", ".google.com", expires = 10),
                CookieSeed("NID", "unrelated", ".google.com"),
                CookieSeed("SIDCC", "outside-google", "example.test"),
            ),
        )

        assertEquals(WINDOWS_COOKIE_ROTATION_URL, sent.url.toString())
        assertEquals("POST", sent.method)
        assertEquals(BROWSER_USER_AGENT, sent.header("User-Agent"))
        assertEquals("LSID=test-seed; SAPISID=test-login", sent.header("Cookie"))
        assertTrue(sent.body?.isOneShot() == true)
        assertEquals(listOf(update), assertIs<WindowsCookieRotationResult.Updated>(result).headers)
        assertEquals("WindowsCookieRotationResult.Updated(redacted)", result.toString())
    }

    @Test
    fun ignoresUnavailableSeedsBeforeContactingUpstream() = runBlocking {
        val http = mockClient { error("A Cookie without a valid rotation seed must not be sent") }
        val result = WindowsCookieRotator(http) { 10_000L }.rotate(
            listOf(
                seed.copy(expires = 10),
                seed.copy(domain = "aistudio.google.com"),
                seed.copy(path = "/other"),
                CookieSeed("SAPISID", "test-login", ".google.com"),
            ),
        )
        assertEquals(WindowsCookieRotationResult.Skipped, result)
    }

    @Test
    fun rejectsResponsesWithoutPassingThroughTheirCookies() = runBlocking {
        for (status in listOf(302, 401, 429, 503)) {
            val http = mockClient { chain -> response(chain.request(), status, "SID=test-rejected") }
            assertEquals(
                WindowsCookieRotationResult.Rejected(status),
                WindowsCookieRotator(http).rotate(listOf(seed)),
            )
        }
        val http = mockClient { chain -> response(chain.request(), 200) }
        assertEquals(WindowsCookieRotationResult.Updated(emptyList()), WindowsCookieRotator(http).rotate(listOf(seed)))
    }

    @Test
    fun redactsTransportErrorsAndCancelsTheRequest() = runBlocking {
        val errorHttp = mockClient { throw IOException("test-secret-from-proxy") }
        val failure = assertFailsWith<IOException> { WindowsCookieRotator(errorHttp).rotate(listOf(seed)) }
        assertEquals("Google Cookie renewal request failed", failure.message)
        // Coroutine stack recovery can add a copy of the redacted exception as a cause.
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.take(8)
            .all { it.message == "Google Cookie renewal request failed" })

        val pending = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val http = mockClient { chain ->
            pending.complete(chain.call())
            release.await(5, TimeUnit.SECONDS)
            response(chain.request(), 200)
        }
        val job = launch { WindowsCookieRotator(http).rotate(listOf(seed)) }
        try {
            val call = withTimeout(5_000) { pending.await() }
            job.cancelAndJoin()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
        }
    }

    private fun mockClient(interceptor: Interceptor): OkHttpClient = OkHttpClient.Builder()
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                error("Renewal tests do not use the network")
        })
        .addInterceptor(interceptor)
        .build()

    private fun response(request: Request, status: Int, update: String? = null): Response =
        Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message("Synthetic response")
            .body("".toResponseBody())
            .apply {
                update?.let { addHeader("Set-Cookie", it) }
                if (status == 302) addHeader("Location", "https://example.test/")
                if (status == 503) addHeader("Retry-After", "0")
            }
            .build()
}
