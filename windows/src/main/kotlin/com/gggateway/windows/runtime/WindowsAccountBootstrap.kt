package com.gggateway.windows.runtime

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.CookieImport
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import com.gggateway.gateway.SessionMaterial
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaFailure
import com.gggateway.gateway.WaaNetworkClient
import com.gggateway.gateway.WaaPageMetadata
import com.gggateway.gateway.GoogleNativeErrorDetails
import com.gggateway.gateway.googleNativeErrorDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal const val BROWSER_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:152.0) Gecko/20100101 Firefox/152.0"

internal data class WindowsBootstrappedAccount(val account: Account, val material: WindowsStoredMaterial) {
    override fun toString(): String = "WindowsBootstrappedAccount(redacted)"
}

internal class WindowsAccountBootstrapException(
    message: String,
    val code: String = "ACCOUNT_MATERIAL_INVALID",
    val status: Int = 400,
    val googleError: GoogleNativeErrorDetails? = null,
) : Exception(message)

/** Keep only response metadata from the last account-page hop, never its query, headers or HTML. */
internal class WindowsAccountPageClient(private val http: OkHttpClient, private val pageOrigin: String = Playground.ORIGIN) {
    suspend fun fetch(authUser: Int, userAgent: String, bridge: WaaCookieBridge): WaaPageMetadata {
        var httpStatus: Int? = null
        var redirect: String? = null
        val client = http.newBuilder().addInterceptor { chain ->
            httpStatus = null
            redirect = null
            val response = chain.proceed(chain.request())
            httpStatus = response.code
            if (response.isRedirect) {
                redirect = response.header("Location")?.let(response.request.url::resolve)?.let { url ->
                    if (url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty()) {
                        when {
                            url.host == "accounts.google.com" -> "https://accounts.google.com/"
                            url.host == "ai.google.dev" && url.encodedPath.trimEnd('/') == "/gemini-api/docs/available-regions" ->
                                "https://ai.google.dev/gemini-api/docs/available-regions"
                            url.host == "aistudio.google.com" && url.encodedPath.trimEnd('/') == "/available-regions" ->
                                "https://aistudio.google.com/available-regions"
                            else -> null
                        }
                    } else null
                }
            }
            response
        }.build()
        try {
            return WaaNetworkClient(client, pageOrigin).fetchPageMetadata(authUser, userAgent, bridge)
        } catch (failure: WaaFailure) {
            val target = redirect
            val classified = when {
                target != null && target != "https://accounts.google.com/" -> WindowsAccountBootstrapException(
                    "Google 将账号页面转到了地区说明页。", "ACCOUNT_REGION_UNSUPPORTED", 403)
                failure is WaaFailure.RegionUnsupported && (httpStatus ?: 0) in 300..399 && target == null ->
                    WindowsAccountBootstrapException("Google 账号页面跳转未完成。", "ACCOUNT_PAGE_REDIRECT", 502)
                else -> pageMetadataFailure(failure)
            }
            val original = googleNativeErrorDetails(httpStatus, classified.googleError?.status,
                classified.googleError?.message, classified.status, redirectTarget = target)
            throw WindowsAccountBootstrapException(classified.message.orEmpty(), classified.code, classified.status, original)
        }
    }
}

/** The sole injected operation is metadata fetching; this class cannot accept terms or mint proofs. */
internal class WindowsAccountBootstrap(
    private val fetchPageMetadata: suspend (authUser: Int, userAgent: String, cookieBridge: WaaCookieBridge) -> WaaPageMetadata,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val sessionLifetimeMillis: Long = 12L * 60 * 60 * 1_000,
    private val observePage: suspend (Int?, GoogleNativeErrorDetails?, String) -> Unit = { _, _, _ -> },
) {
    init { bootstrapCheck(sessionLifetimeMillis > 0) }

    suspend fun initialize(
        cookieText: String, authUser: Int = 0, label: String = "账号",
    ): WindowsBootstrappedAccount {
        bootstrapCheck(authUser >= 0 && label.isNotBlank() && label.none(Char::isISOControl))
        val now = nowMillis()
        bootstrapCheck(now >= 0)
        val imported = try { CookieImport.parse(cookieText, now / 1_000) } catch (_: Exception) {
            throw WindowsAccountBootstrapException("本地保存的 Google 登录 Cookie 无法解析或已过期，请重新导出并导入账号。",
                "ACCOUNT_COOKIES_INVALID")
        }
        return checkStoredCookies(imported, authUser, label)
    }

    suspend fun checkStoredCookies(
        imported: List<CookieSeed>, authUser: Int, label: String,
    ): WindowsBootstrappedAccount {
        if (!hasUpstreamLogin(imported, authUser, nowMillis())) {
            throw WindowsAccountBootstrapException("本地缺少有效的 Google 登录 Cookie，请重新导出并导入账号。",
                "ACCOUNT_COOKIES_INVALID")
        }
        val bridge = LocalCookieBridge(imported)
        try {
            currentCoroutineContext().ensureActive()
            val metadata = try { fetchPageMetadata(authUser, BROWSER_USER_AGENT, bridge) } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val classified = failure as? WindowsAccountBootstrapException ?: pageMetadataFailure(failure)
                observePage(classified.googleError?.httpStatus, classified.googleError,
                    "账号页面检查失败（" + classified.code + "）。" + classified.message.orEmpty())
                throw classified
            }
            observePage(200, null, "Google 返回账号页面，已交给本地检查登录信息。")
            currentCoroutineContext().ensureActive()
            val selected = metadata.authUser
            val finalUrl = metadata.finalUrl.toHttpUrlOrNull()
            bootstrapCheck(selected != null && selected >= 0 && windowsHeaderValue(metadata.apiKey))
            bootstrapCheck(finalUrl != null && finalUrl.isHttps && finalUrl.host == "aistudio.google.com" &&
                finalUrl.port == 443 && finalUrl.username.isEmpty() && finalUrl.password.isEmpty())
            bootstrapCheck(metadata.email.none(Char::isISOControl))
            val actualAuthUser = selected!!
            val cookies = bridge.finish()
            bootstrapCheck(hasUpstreamLogin(cookies, actualAuthUser, nowMillis()))
            val completedAt = nowMillis()
            bootstrapCheck(completedAt >= 0 && completedAt <= Long.MAX_VALUE - sessionLifetimeMillis)
            val account = Account(label = label, signedIn = true, email = metadata.email, authUser = actualAuthUser,
                cookieSource = AccountCookieSource.JAR, storedCookies = cookies)
            val material = WindowsStoredMaterial(account.id, account.revision, completedAt + sessionLifetimeMillis,
                BROWSER_USER_AGENT, metadata.apiKey.trim())
            currentCoroutineContext().ensureActive()
            return WindowsBootstrappedAccount(account, material)
        } finally {
            bridge.close()
        }
    }

    private class LocalCookieBridge(initial: List<CookieSeed>) : WaaCookieBridge {
        private val lock = Any()
        private var cookies = initial.toList()
        private var closed = false

        override suspend fun cookiesFor(url: String): String {
            currentCoroutineContext().ensureActive()
            return synchronized(lock) {
                bootstrapCheck(!closed)
                val target = url.toHttpUrlOrNull()
                if (target == null || !target.isHttps) "" else AccountCookieJar.header(cookies, url)
            }
        }

        override suspend fun acceptSetCookies(url: String, headers: List<String>) {
            val context = currentCoroutineContext()
            synchronized(lock) {
                bootstrapCheck(!closed)
                val next = AccountCookieJar.accept(cookies, url, headers.toList())
                context.ensureActive()
                cookies = next
            }
        }

        fun finish(): List<CookieSeed> = synchronized(lock) {
            bootstrapCheck(!closed)
            closed = true
            cookies.toList()
        }

        fun close() = synchronized(lock) { closed = true }
        override fun toString(): String = "WindowsBootstrapCookieBridge(redacted)"
    }

    override fun toString(): String = "WindowsAccountBootstrap(redacted)"
}

internal fun hasUpstreamLogin(cookies: List<CookieSeed>, authUser: Int, nowMillis: Long): Boolean {
    val upstream = AccountCookieJar.header(cookies, Playground.RPC, nowMillis / 1_000)
    return SessionMaterial(upstream, "", authUser, BROWSER_USER_AGENT, "").hasLogin
}

private fun bootstrapCheck(condition: Boolean) {
    if (!condition) throw WindowsAccountBootstrapException("账号材料或 Google 页面信息不完整，请检查 Cookie 和账号序号。")
}

/** Fixed messages only: upstream exceptions can contain account material, URLs or response bodies. */
private fun pageMetadataFailure(failure: Exception): WindowsAccountBootstrapException = when (failure) {
    is WaaFailure.AuthRequired -> WindowsAccountBootstrapException(
        "Google 登录已失效，请重新登录并导入 Cookie。", "ACCOUNT_LOGIN_REQUIRED", 401,
        googleNativeErrorDetails(failure.upstreamHttpStatus, failure.upstreamStatus, failure.nativeMessage, 401))
    is WaaFailure.NotSignedIn -> WindowsAccountBootstrapException(
        "Google 登录已失效，请重新登录并导入 Cookie。", "ACCOUNT_LOGIN_REQUIRED", 401)
    is WaaFailure.VerificationRequired -> WindowsAccountBootstrapException(
        "Google 要求验证。请在已登录对应账号的浏览器打开 https://aistudio.google.com/verify-account ，完成后回到账号列表点「已验证，刷新」。新账号请重新导入。", "ACCOUNT_VERIFICATION_REQUIRED", 403,
        googleNativeErrorDetails(failure.upstreamHttpStatus, failure.upstreamStatus, failure.nativeMessage, 403))
    is WaaFailure.RegionUnsupported -> WindowsAccountBootstrapException(
        "Google 暂不允许当前网络地区访问 AI Studio，请检查代理出口。", "ACCOUNT_REGION_UNSUPPORTED", 403,
        googleNativeErrorDetails(failure.upstreamHttpStatus, failure.upstreamStatus, failure.nativeMessage, 403))
    is WaaFailure.HttpFailure -> WindowsAccountBootstrapException(
        "Google 账号页面返回 HTTP " + failure.statusCode + "，账号刷新未完成。", "ACCOUNT_PAGE_HTTP_ERROR", 502,
        googleNativeErrorDetails(failure.statusCode, failure.upstreamStatus, failure.nativeMessage, 502))
    is ConnectException -> WindowsAccountBootstrapException(
        "无法连接配置的网络代理或 Google，请检查代理入口。", "ACCOUNT_CONNECTION_FAILED", 502)
    is UnknownHostException -> WindowsAccountBootstrapException(
        "无法解析 Google 或代理的地址，请检查网络。", "ACCOUNT_DNS_FAILED", 502)
    is SocketTimeoutException -> WindowsAccountBootstrapException(
        "读取 Google 账号页面超时，请检查代理网络后再刷新。", "ACCOUNT_PAGE_TIMEOUT", 504)
    is SSLException -> WindowsAccountBootstrapException(
        "连接 Google 时 TLS 校验失败，请检查代理连接。", "ACCOUNT_TLS_FAILED", 502)
    is IOException -> WindowsAccountBootstrapException(
        "读取 Google 账号页面时网络中断，账号刷新未完成。", "ACCOUNT_PAGE_IO_ERROR", 502)
    else -> WindowsAccountBootstrapException(
        "Google 账号页面信息无法读取或解析，账号刷新未完成。", "ACCOUNT_PAGE_METADATA_INVALID", 502)
}
