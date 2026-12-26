package com.gggateway.windows.runtime

import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.CookieImport
import com.gggateway.gateway.CookieSeed
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val GOOGLE_ACCOUNTS_ORIGIN = "https://accounts.google.com"
internal const val WINDOWS_COOKIE_ROTATION_URL = "$GOOGLE_ACCOUNTS_ORIGIN/RotateCookies"

private val rotationSeedNames = setOf(
    "LSID", "__Host-1PLSID", "__Host-3PLSID", "__Secure-1PSIDTS", "__Secure-3PSIDTS",
)
private val rotationCookieNames = rotationSeedNames + setOf(
    "SID", "HSID", "SSID", "APISID", "SAPISID", "SIDCC",
    "__Secure-1PSID", "__Secure-3PSID", "__Secure-1PAPISID", "__Secure-3PAPISID",
    "__Secure-1PSIDCC", "__Secure-3PSIDCC", "__Host-GAPS", "ACCOUNT_CHOOSER",
)

internal fun rotationCookieHeader(cookies: List<CookieSeed>, nowMillis: Long): String? =
    AccountCookieJar.header(cookies.filter { it.name in rotationCookieNames },
        WINDOWS_COOKIE_ROTATION_URL, nowMillis / 1_000).takeIf { header ->
        CookieImport.parseHeader(header).any { (name, _) -> name in rotationSeedNames }
    }

/** Coarse status for the local dashboard. Never expose cookie names, values or URLs. */
internal fun rotationReadiness(cookies: List<CookieSeed>, nowMillis: Long): String = when {
    cookies.none { it.name in rotationSeedNames } -> "missing"
    cookies.none { it.name in rotationSeedNames && (it.expires == null || it.expires > nowMillis / 1_000) } -> "expired"
    rotationCookieHeader(cookies, nowMillis) == null -> "scope"
    else -> "ready"
}

internal sealed interface WindowsCookieRotationResult {
    data object Skipped : WindowsCookieRotationResult
    data class Updated(val headers: List<String>) : WindowsCookieRotationResult {
        override fun toString() = "WindowsCookieRotationResult.Updated(redacted)"
    }
    data class Rejected(val status: Int) : WindowsCookieRotationResult
}

internal class WindowsCookieRotator(
    http: OkHttpClient,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val client = http.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    suspend fun rotate(cookies: List<CookieSeed>): WindowsCookieRotationResult {
        val scopedHeader = rotationCookieHeader(cookies, nowMillis()) ?: return WindowsCookieRotationResult.Skipped
        val request = Request.Builder()
            .url(WINDOWS_COOKIE_ROTATION_URL)
            .header("Cookie", scopedHeader)
            .header("User-Agent", BROWSER_USER_AGENT)
            .header("Origin", GOOGLE_ACCOUNTS_ORIGIN)
            .header("Referer", "$GOOGLE_ACCOUNTS_ORIGIN/RotateCookiesPage")
            .post(RotationBody)
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Transport failures may contain details from the proxy or the upstream server.
                    continuation.resumeWithException(IOException("Google Cookie renewal request failed"))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use {
                        if (it.code == 200) WindowsCookieRotationResult.Updated(it.headers("Set-Cookie"))
                        else WindowsCookieRotationResult.Rejected(it.code)
                    }
                    continuation.resume(result)
                }
            })
        }
    }

    private object RotationBody : RequestBody() {
        private val payload = "[null,\"-1234567890\",0]".toRequestBody("application/json".toMediaType())

        override fun contentType() = payload.contentType()
        override fun contentLength() = payload.contentLength()
        override fun writeTo(sink: BufferedSink) = payload.writeTo(sink)

        // OkHttp can repeat certain HTTP responses even with retryOnConnectionFailure disabled.
        override fun isOneShot() = true
    }
}
