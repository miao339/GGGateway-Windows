package com.gggateway.gateway

// Windows overlay of GGGateway d057b32eb87d740a045237dd8344ddee93be9a20.
// This build supports account metadata and model-directory reads.
import com.gggateway.windows.runtime.WindowsDiagnosticOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

/** Optional per-request result observation; never changes account routing or retries. */
internal interface WindowsGenerationObserver {
    fun response(accountId: String, upstreamModel: String, round: Int, httpStatus: Int) {}
    fun localNote(note: String) {}
    fun googleError(error: GoogleNativeErrorDetails) {}
    fun wrap(source: InputStream): InputStream = source
    suspend fun chunk(original: GenerationChunk) {}
    suspend fun delivered(chunk: GenerationChunk) {}
}

internal class WindowsGenerationObservation(val observer: WindowsGenerationObserver) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WindowsGenerationObservation>
}

class PlaygroundClient(
    private val state: GatewayState,
    private val signer: AccountSigner,
    private val logs: RuntimeLogStore,
    private val captures: RawTrafficStore,
    private val rpcBase: String = Playground.RPC,
    private val onRegionPaused: (suspend (String) -> Unit)? = null,
    private val socketFactory: SocketFactory? = null,
    private val explicitProxy: Proxy? = null,
    private val sessionExpired: (String) -> Boolean = { false },
) {
    private val connectionPool = ConnectionPool()
    private val regionStateLock = Mutex()
    @Volatile private var lastRegionGoogleError: GoogleNativeErrorDetails? = null
    @Volatile private var persistRegionGoogleError: (suspend (GoogleNativeErrorDetails) -> Unit)? = null
    @Volatile private var upstreamDiagnosticCapture: (suspend (WindowsDiagnosticOperation, Int?, String?, String) -> Unit)? = null

    internal fun configureRegionGoogleErrorPersistence(
        initial: GoogleNativeErrorDetails?, persist: suspend (GoogleNativeErrorDetails) -> Unit,
    ) {
        lastRegionGoogleError = initial
        persistRegionGoogleError = persist
    }

    internal fun configureUpstreamDiagnosticCapture(
        capture: suspend (WindowsDiagnosticOperation, Int?, String?, String) -> Unit,
    ) { upstreamDiagnosticCapture = capture }

    internal suspend fun recordUpstreamDiagnostic(operation: WindowsDiagnosticOperation, httpStatus: Int?, rawResponse: String?, localNote: String) {
        val capture = upstreamDiagnosticCapture ?: return
        try { withContext(NonCancellable + Dispatchers.IO) { capture(operation, httpStatus, rawResponse, localNote) } }
        catch (_: Exception) { runCatching { logs.log("Diagnostics", "上游诊断记录未能保存；不影响请求结果。", LogLevel.WARN) } }
    }

    internal suspend fun resumeRegionCalls(): Boolean = regionStateLock.withLock {
        val wasPaused = state.snapshot.regionPause != null
        state.update { it.copy(regionPause = null) }
        lastRegionGoogleError = null
        wasPaused
    }
    internal val http = OkHttpClient.Builder().connectionPool(connectionPool).cookieJar(CookieJar.NO_COOKIES)
        .apply {
            socketFactory?.let(::socketFactory)
            explicitProxy?.let(::proxy)
        }
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(15, TimeUnit.SECONDS).writeTimeout(300, TimeUnit.SECONDS).readTimeout(1_800, TimeUnit.SECONDS)
        .callTimeout(1_800, TimeUnit.SECONDS).pingInterval(30, TimeUnit.SECONDS)
        .eventListener(object : EventListener() {
            override fun connectionReleased(call: Call, connection: Connection) {
                if (!enabled || state.snapshot.regionPause != null || active[call]?.transportFailed == true) {
                    connectionPool.evictAll()
                }
            }
        }).build()
    internal val metadataClient = http.newBuilder()
        .writeTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()
    private class ActiveCall(val accountId: String) {
        @Volatile var accountCancelled = false
        @Volatile var transportFailed = false
    }

    private class AccountUnavailable : Exception()

    private val active = ConcurrentHashMap<Call, ActiveCall>()
    // A positive count covers the whole generation attempt; zero reserves an idle account for a toggle.
    private val accountWork = ConcurrentHashMap<String, Int>()

    internal suspend fun changeIdleAccount(id: String, change: suspend () -> Unit) {
        if (accountWork.putIfAbsent(id, 0) != null) {
            throw GatewayFailure(409, "此账号正在生成，请等这次请求结束后再操作。")
        }
        try { change() } finally { accountWork.remove(id, 0) }
    }

    private inline fun withAccountGeneration(id: String, work: () -> Unit) {
        if (accountWork.compute(id) { _, count -> if (count == 0) 0 else (count ?: 0) + 1 } == 0) return
        try { work() } finally {
            accountWork.computeIfPresent(id) { _, count -> if (count == 1) null else count - 1 }
        }
    }
    @Volatile var enabled = false
        private set

    fun enable() { enabled = true }
    suspend fun stop() {
        enabled = false
        withContext(NonCancellable + cleanupDispatcher) {
            active.keys.forEach { runCatching { it.cancel() } }
            http.connectionPool.evictAll()
        }
    }

    suspend fun cancelAllForRegion() {
        withContext(NonCancellable + cleanupDispatcher) {
            active.keys.forEach { runCatching { it.cancel() } }
            http.connectionPool.evictAll()
        }
    }

    fun cancelAccount(account: String) {
        val toCancel = ArrayList<Call>()
        active.forEach { (call, request) ->
            if (request.accountId == account) {
                request.accountCancelled = true
                toCancel.add(call)
            }
        }
        cancelCallsOffMain(toCancel)
    }

    internal fun catalog(): Catalog = Catalog.merge(
        state.snapshot.accounts.filter { signer.supportsAccount(it) && !signer.isEditing(it.id) },
    )

    suspend fun refreshAll() = coroutineScope {
        val semaphore = Semaphore(4)
        state.snapshot.accounts.filter { it.enabled && it.signedIn && signer.supportsAccount(it) && !signer.isEditing(it.id) }.map { account ->
            async { semaphore.withPermit { refresh(account.id) } }
        }.awaitAll()
    }

    suspend fun refresh(id: String, allowDisabled: Boolean = false): Boolean = refreshDetailed(id, allowDisabled).loaded

    internal suspend fun refreshDetailed(id: String, allowDisabled: Boolean = false): WindowsDirectoryRefreshResult {
        if (!enabled) return WindowsDirectoryRefreshResult(false, "本地服务已停止，未刷新 Google 模型目录。")
        if (state.snapshot.regionPause != null) {
            recordUpstreamDiagnostic(WindowsDiagnosticOperation.LocalPause, null, null,
                "模型目录刷新在本地被地区暂停拦截；未向 Google 发送请求（networkRequestSent=false）。")
            return WindowsDirectoryRefreshResult(false, PREVIOUS_REGION_PAUSE, lastRegionGoogleError?.copy(source = "previous"))
        }
        val account = state.account(id)?.takeIf {
            it.signedIn && (allowDisabled || it.enabled) && signer.supportsAccount(it) && !signer.isEditing(id)
        } ?: return WindowsDirectoryRefreshResult(false, "账号当前不可用，未刷新 Google 模型目录。")
        try {
            val session = signer.material(account, allowOffline = allowDisabled)
            val tier = fetchAccountTier(account, session, allowDisabled = allowDisabled)
            if (tier != AccountTier.UNKNOWN) state.updateAccount(id, account.revision) {
                if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(tier = tier, loginRequired = false) else it
            }
            val models = Catalog.parse(control(account, session, "ListModels", allowDisabled = allowDisabled))
            state.updateAccount(id, account.revision) {
                if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(models = models) else it
            }
            logs.log("Upstream", "[" + account.label + "] 已载入 " + models.size + " 个文本模型")
            return WindowsDirectoryRefreshResult(true)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is WindowsRegionPause) return WindowsDirectoryRefreshResult(false, error.message, error.original)
            if (error is AccountUnavailable || currentAccount(account, allowDisabled) == null)
                return WindowsDirectoryRefreshResult(false, "账号状态已变化，目录刷新未完成。")
            if (error is WindowsGoogleFailure && error.upstream.kind == UpstreamFailureKind.VERIFICATION) {
                state.updateAccount(id, account.revision) {
                    if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(verification = error.message) else it
                }
            }
            logs.log("Upstream", "[" + account.label + "] 模型目录加载失败：" + error.message, LogLevel.WARN)
            val native = (error as? WindowsGoogleFailure)?.original
            return WindowsDirectoryRefreshResult(false, "账号会话已重新检查，但套餐或模型目录刷新失败；没有调用模型。", native)
        }
    }
    suspend fun probeTier(id: String): AccountTier {
        if (state.snapshot.regionPause != null) return AccountTier.UNKNOWN
        val account = state.account(id)?.takeIf {
            it.signedIn && signer.supportsAccount(it) && !signer.isEditing(id)
        } ?: return AccountTier.UNKNOWN
        return try {
            val session = signer.material(account, allowOffline = true)
            val tier = fetchAccountTier(account, session, allowDisabled = true, requireEnabled = false)
            if (tier != AccountTier.UNKNOWN) {
                state.updateAccount(id, account.revision) {
                    if (!signer.isEditing(id)) it.copy(tier = tier, loginRequired = false) else it
                }
                logs.log("Upstream", "[${account.label}] 检测到等级：${tier.label}")
            }
            tier
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is AccountUnavailable || error is WindowsRegionPause || currentAccount(account, allowDisabled = true) == null) {
                return AccountTier.UNKNOWN
            }
            if (error is WindowsGoogleFailure && error.upstream.kind == UpstreamFailureKind.VERIFICATION) {
                state.updateAccount(id, account.revision) {
                    if (!signer.isEditing(id)) it.copy(verification = error.message) else it
                }
            }
            logs.log("Upstream", "[${account.label}] 账号等级检测失败：${error.message}", LogLevel.WARN)
            AccountTier.UNKNOWN
        }
    }

    private suspend fun fetchAccountTier(
        account: Account,
        session: SessionMaterial,
        allowDisabled: Boolean = false,
        requireEnabled: Boolean = true,
    ): AccountTier = try {
        val result = control(account, session, "GetAiStudioBenefitTier", allowDisabled = allowDisabled, requireEnabled = requireEnabled)
        AccountTier.parseBenefitTier(result)
    } catch (error: WindowsGoogleFailure) {
        if (error.upstream.kind == UpstreamFailureKind.VERIFICATION) throw error
        AccountTier.UNKNOWN
    } catch (error: Exception) {
        if (error is CancellationException || error is WindowsRegionPause) throw error
        AccountTier.UNKNOWN
    }

    private suspend fun control(
        account: Account,
        session: SessionMaterial,
        method: String,
        allowDisabled: Boolean = false,
        requireEnabled: Boolean = true,
    ): String {
        val operation = when (method) {
            "ListModels" -> WindowsDiagnosticOperation.ListModels
            "GetAiStudioBenefitTier" -> WindowsDiagnosticOperation.GetAiStudioBenefitTier
            else -> null
        }
        var status: Int? = null
        var responseBody: String? = null
        var responseTruncated = false
        var note = "Google 控制请求未完成；未发起模型生成或自动重试。"
        try {
            return exchange(account, session, method, "[]", metadataClient,
                allowDisabled = allowDisabled, requireEnabled = requireEnabled) { call, response ->
                status = response.code
                note = "Google HTTP ${response.code} 响应头已收到；本地读取或解析尚未完成。"
                val raw = response.body?.byteStream()?.use { readBounded(it, 8 * 1024 * 1024) }.orEmpty()
                responseBody = raw
                responseTruncated = raw.contains("[内容过长，已截断]")
                try {
                    requireSuccess(call, response, raw, controlMethod = method)
                    acceptCookies(account, method, response, allowDisabled = allowDisabled, allowOffline = !requireEnabled)
                    note = "Google HTTP ${response.code} 响应已交给本地 ${method} 解析；未发起模型生成。"
                    raw
                } catch (failure: Exception) {
                    note = when (failure) {
                        is WindowsGoogleFailure -> "Google HTTP ${response.code} 响应被本地分类为 ${failure.upstream.kind}；控制操作失败，未发起模型生成或自动重试。"
                        is WindowsRegionPause -> "Google 地区错误触发本地暂停；后续上游调用已被本地拦截。"
                        else -> "Google HTTP ${response.code} 响应已收到，但本地控制操作未完成；未发起模型生成。"
                    }
                    throw failure
                }
            }
        } catch (failure: Exception) {
            note = when {
                failure is CancellationException -> "本地控制请求已取消；未自动重发。"
                failure is WindowsRegionPause && status == null -> PREVIOUS_REGION_PAUSE
                status == null -> "尚未收到 Google 响应头；未发起模型生成或自动重试。"
                else -> note
            }
            throw failure
        } finally {
            operation?.let { recordUpstreamDiagnostic(it, status, responseBody,
                if (responseTruncated) "$note Google 原始响应受 8 MiB 读取上限截断。" else note) }
        }
    }

    internal suspend fun generate(
        spec: ModelSpec, wire: JsonArray, catalog: Catalog, trace: InvocationTrace, capture: RequestCapture?,
        emit: suspend (GenerationChunk) -> Unit,
    ) {
        throw GatewayFailure(501, "这个 Windows 测试包支持本地记录回放。新的 Google 生成请求无法执行。", "UNIMPLEMENTED")
    }

    private suspend fun acceptCookies(
        account: Account,
        endpoint: String,
        response: Response,
        allowDisabled: Boolean = false,
        allowOffline: Boolean = false,
    ) {
        val headers = response.headers.values("Set-Cookie")
        if (headers.isNotEmpty() && currentAccount(account, allowDisabled) != null) {
            signer.acceptCookies(account, "$rpcBase/$endpoint", headers, allowOffline = allowOffline)
        }
    }

    private suspend fun pauseForRegion(excludingCall: Call? = null, upstreamError: GoogleNativeErrorDetails? = null): Nothing {
        val message = Playground.REGION_PAUSE_NOTICE
        regionStateLock.withLock {
            upstreamError?.let {
                lastRegionGoogleError = it
                // Persist before the pause snapshot so the next atomic preference save keeps both.
                runCatching { persistRegionGoogleError?.invoke(it) }.onFailure {
                    logs.log("Upstream", "Google 原始错误未能写入本地设置。", LogLevel.WARN)
                }
            }
            state.update { it.copy(regionPause = message) }
        }
        withContext(NonCancellable + cleanupDispatcher) {
            active.keys.filterNot { it == excludingCall }.forEach { runCatching { it.cancel() } }
            http.connectionPool.evictAll()
        }
        onRegionPaused?.invoke(message)
        logs.log("Upstream", message, LogLevel.ERROR)
        throw WindowsRegionPause(upstreamError, previous = false)
    }

    private fun previousRegionPause() = WindowsRegionPause(lastRegionGoogleError?.copy(source = "previous"), previous = true)

    private suspend fun requireSuccess(call: Call, response: Response, body: String,
        observer: WindowsGenerationObserver? = null, controlMethod: String? = null) {
        val failure = if (response.isSuccessful) controlMethod?.let { controlPayloadError(it, body) } ?: return
            else UpstreamFailure(response.code, body)
        val plain = body.trim().takeIf { it.isNotEmpty() && it.length <= 4096 && it.first() !in "<[{)\"" && '<' !in it }
        val nativeError = checkNotNull(googleNativeErrorDetails(response.code, failure.rpcStatus, failure.nativeMessage ?: plain, failure.status))
        observer?.localNote("Google 返回 HTTP ${response.code}；本地分类为 ${failure.kind}${failure.rpcStatus?.let { "（RPC $it）" } ?: ""}。生成错误正文的既有原始归档读取上限为 1 MiB，超限会附截断标记。")
        if (failure.kind == UpstreamFailureKind.REGION) pauseForRegion(excludingCall = call, upstreamError = nativeError)
        throw WindowsGoogleFailure(failure, nativeError)
    }

    private fun ensureEnabled(requireEnabled: Boolean = true) {
        if (requireEnabled && !enabled) throw GatewayFailure(503, "本地服务已停止。")
        if (state.snapshot.regionPause != null) throw previousRegionPause()
    }

    private fun currentAccount(account: Account, allowDisabled: Boolean = false): Account? = state.account(account.id)?.takeIf {
        it.revision == account.revision && (allowDisabled || it.enabled) && it.signedIn && signer.supportsAccount(it) && !signer.isEditing(account.id)
    }

    private fun ensureCallActive(call: Call, account: Account, allowDisabled: Boolean = false, requireEnabled: Boolean = true) {
        ensureEnabled(requireEnabled)
        if (active[call]?.accountCancelled == true || currentAccount(account, allowDisabled) == null) throw AccountUnavailable()
    }


    private suspend fun <T> exchange(account: Account, session: SessionMaterial, endpoint: String, wire: String,
        client: OkHttpClient, canUse: () -> Boolean = { true }, allowDisabled: Boolean = false,
        requireEnabled: Boolean = true, process: suspend (Call, Response) -> T): T = withContext(Dispatchers.IO) {
        ensureEnabled(requireEnabled)
        val latestAccount = currentAccount(account, allowDisabled) ?: throw AccountUnavailable()
        if (!canUse()) throw AccountUnavailable()
        val request = Request.Builder().url("$rpcBase/$endpoint")
            .post(wire.toRequestBody("application/json+protobuf".toMediaType())).apply {
                session.headers(accountTier = latestAccount.tier, includeTier = false)
                    .forEach { (key, value) -> header(key, value) }
            }.build()
        val call = client.newCall(request)
        val activeCall = ActiveCall(account.id)
        active[call] = activeCall
        val watcher = launch(cleanupDispatcher, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                cancelCallOffMain(call)
            }
        }
        try {
            ensureCallActive(call, account, allowDisabled, requireEnabled)
            if (!canUse()) throw AccountUnavailable()
            val response = await(call)
            response.use {
                ensureCallActive(call, account, allowDisabled, requireEnabled)
                process(call, it).also { ensureCallActive(call, account, allowDisabled, requireEnabled) }
            }
        } catch (error: Exception) {
            if (error !is CancellationException && activeCall.accountCancelled) throw AccountUnavailable()
            if (error !is CancellationException && currentCoroutineContext().isActive &&
                error !is ClientDisconnected && error !is AccountUnavailable &&
                error !is GatewayFailure
            ) {
                activeCall.transportFailed = true
            }
            throw error
        } finally {
            withContext(NonCancellable + cleanupDispatcher) {
                runCatching { call.cancel() }
                watcher.cancel()
                active.remove(call)
                if (activeCall.transportFailed || !enabled || state.snapshot.regionPause != null) {
                    connectionPool.evictAll()
                }
            }
        }
    }

    private suspend fun await(call: Call): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancelCallOffMain(call) }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> closeResponseOffMain(value) }
            }
        })
    }
}

internal fun readBounded(source: InputStream, cap: Int): String {
    val buffer = CaptureBuffer(cap)
    val bytes = ByteArray(32 * 1024)
    while (buffer.size < cap) {
        val count = source.read(bytes, 0, minOf(bytes.size, cap - buffer.size))
        if (count < 0) return buffer.text()
        buffer.append(bytes, length = count)
    }
    val extra = source.read()
    if (extra >= 0) buffer.append(byteArrayOf(extra.toByte()))
    return buffer.text()
}

internal class ClientDisconnected(cause: Throwable) : IOException("Client disconnected", cause)
