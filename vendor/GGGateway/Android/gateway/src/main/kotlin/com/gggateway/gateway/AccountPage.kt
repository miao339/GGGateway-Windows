// Windows preview modifications by miao339, 2026-12-10. See NOTICE.md and LICENSE.
package com.gggateway.gateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WaaPageMetadata(
    val apiKey: String,
    val email: String,
    val authUser: Int?,
    val finalUrl: String,
)

sealed class WaaFailure(message: String) : Exception(message) {
    class NotSignedIn : WaaFailure("该账号尚未登录 Google AI Studio，请先网页登录或导入 Cookie。")
    class AuthRequired(message: String, val upstreamHttpStatus: Int? = null, val upstreamStatus: String? = null, val nativeMessage: String? = null) : WaaFailure(message)
    class VerificationRequired(message: String, val upstreamHttpStatus: Int? = null, val upstreamStatus: String? = null, val nativeMessage: String? = null) : WaaFailure(message)
    class RegionUnsupported(message: String, val upstreamHttpStatus: Int? = null, val upstreamStatus: String? = null, val nativeMessage: String? = null) : WaaFailure(message)
    class HttpFailure(val endpoint: String, val statusCode: Int, detail: String, val upstreamStatus: String? = null, val nativeMessage: String? = null) :
        WaaFailure("$endpoint 返回 HTTP $statusCode：$detail")
}

object AccountPageParser {
    private val apiKeyRegex = Regex(""""WIu0Nc":"([^"]{10,256})"""")
    private val emailRegex = Regex(""""oPEP7c":"([^"@\s]+@[^"\s]+)"""")
    private val authUserJsonRegex = Regex(""""QrtxK":(?:"(\d+)"|(\d+))""")
    private val authUserPathRegex = Regex("""^/u/(\d+)(?:/|$)""")

    fun extractPageMetadata(html: String, finalUrl: String = Playground.chatUrl(0)): WaaPageMetadata {
        val apiKey = apiKeyRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
        val rawEmail = emailRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
        val email = if (rawEmail.isNotEmpty() && rawEmail.length <= 160 && !rawEmail.endsWith(".gserviceaccount.com")) rawEmail else ""
        val htmlMatch = authUserJsonRegex.find(html)
        val htmlIndex = htmlMatch?.let { m ->
            (m.groupValues.getOrNull(1)?.takeIf(String::isNotEmpty) ?: m.groupValues.getOrNull(2)?.takeIf(String::isNotEmpty))
                ?.toIntOrNull()?.takeIf { it >= 0 }
        }
        val urlIndex = authUserInUrl(finalUrl)
        return WaaPageMetadata(
            apiKey = apiKey,
            email = email,
            authUser = htmlIndex ?: urlIndex,
            finalUrl = finalUrl,
        )
    }

    fun authUserInUrl(url: String): Int? {
        val path = url.toHttpUrlOrNull()?.encodedPath ?: return null
        authUserPathRegex.find(path)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it >= 0 }?.let { return it }
        if (path == "/prompts" || path.startsWith("/prompts/")) return 0
        return null
    }

    fun isGoogleAccountsHost(host: String): Boolean {
        val lower = host.lowercase(Locale.ROOT)
        if (lower == "accounts.google.com") return true
        if (!lower.startsWith("accounts.google.")) return false
        val suffix = lower.removePrefix("accounts.google.")
        val parts = suffix.split('.')
        if (parts.size !in 1..2) return false
        return parts.all { part -> part.length in 2..3 && part.all { it in 'a'..'z' } }
    }

}

interface WaaCookieBridge {
    suspend fun cookiesFor(url: String): String
    suspend fun acceptSetCookies(url: String, headers: List<String>)
}

class AccountPageReader(
    private val client: OkHttpClient = defaultHttpClient,
    private val pageOrigin: String = Playground.ORIGIN,
) {
    private val allowedPageHost: String = pageOrigin.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT) ?: "aistudio.google.com"

    suspend fun fetchPageMetadata(
        authUser: Int,
        userAgent: String,
        cookieBridge: WaaCookieBridge,
    ): WaaPageMetadata {
        val accountPrefix = if (authUser > 0) "/u/$authUser" else ""
        var targetUrl = "$pageOrigin$accountPrefix/prompts/new_chat?temporary=true&model=${Playground.BOOTSTRAP_MODEL}"
        val acceptLanguage = Locale.getDefault().toLanguageTag()

        repeat(5) {
            currentCoroutineContext().ensureActive()
            val cookieHeader = cookieBridge.cookiesFor(targetUrl)
            val request = Request.Builder()
                .url(targetUrl)
                .get()
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", acceptLanguage)
                .header("User-Agent", userAgent.ifBlank { BrowserUserAgent.FALLBACK })
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "none")
                .apply {
                    if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader)
                }
                .build()

            val (code, headers, body) = execute(request, timeoutSeconds = 15, maxBytes = 8 * 1024 * 1024)
            val setCookies = headers.values("Set-Cookie")
            if (setCookies.isNotEmpty()) {
                cookieBridge.acceptSetCookies(targetUrl, setCookies)
            }

            if (code in 300..399) {
                val location = headers["Location"]
                val currentHttpUrl = targetUrl.toHttpUrlOrNull()
                val nextUrl = if (location != null && currentHttpUrl != null) currentHttpUrl.resolve(location) else null
                if (nextUrl != null) {
                    val host = nextUrl.host.lowercase(Locale.ROOT)
                    if (AccountPageParser.isGoogleAccountsHost(host)) {
                        throw WaaFailure.AuthRequired("当前账号登录已失效，请重新登录 Google 账号。")
                    }
                    if (host == allowedPageHost && nextUrl.encodedPath.contains("/available-regions")) {
                        throw WaaFailure.RegionUnsupported(Playground.REGION_PAUSE_NOTICE)
                    }
                    if (host != allowedPageHost) {
                        throw WaaFailure.HttpFailure("AI Studio 页面", code, "跳转到未支持域名：$host")
                    }
                    targetUrl = nextUrl.toString()
                    return@repeat
                }
            }

            if (code != 200) {
                val parsedFailure = UpstreamFailure(code, body.toString(Charsets.UTF_8))
                throw WaaFailure.HttpFailure("AI Studio 页面", code, "无法加载页面元数据",
                    upstreamStatus = parsedFailure.rpcStatus, nativeMessage = parsedFailure.nativeMessage)
            }
            return AccountPageParser.extractPageMetadata(body.toString(Charsets.UTF_8), finalUrl = targetUrl)
        }
        throw WaaFailure.HttpFailure("AI Studio 页面", 310, "重定向次数过多")
    }

    private suspend fun execute(
        request: Request,
        timeoutSeconds: Long,
        maxBytes: Int,
    ): Triple<Int, okhttp3.Headers, ByteArray> {
        val scoped = client.newBuilder().callTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
        val call = scoped.newCall(request)
        val response = suspendCancellableCoroutine<Response> { continuation ->
            continuation.invokeOnCancellation { cancelCallOffMain(call) }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, value, _ -> closeResponseOffMain(value) }
                }
            })
        }
        return withContext(Dispatchers.IO) {
            response.use { res ->
                val bytes = res.body?.byteStream()?.use { stream ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        val allowed = minOf(read, maxBytes - total)
                        if (allowed > 0) {
                            out.write(buffer, 0, allowed)
                            total += allowed
                        }
                        if (total >= maxBytes) break
                    }
                    out.toByteArray()
                } ?: ByteArray(0)
                Triple(res.code, res.headers, bytes)
            }
        }
    }

    companion object {
        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}
