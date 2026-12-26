package com.gggateway.gateway

// Windows overlay of GGGateway d057b32eb87d740a045237dd8344ddee93be9a20.
// The vendored original is unchanged and excluded from this Windows compilation.
import com.gggateway.windows.signing.RequestAwareAccountSigner
import com.gggateway.windows.runtime.WindowsDiagnosticOperation
import com.gggateway.windows.runtime.windowsThinkingControl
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
    fun thinkingControl(control: String) {}
    fun continuing(round: Int) {}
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
    // A rejection of a generation is not a login-page verdict. Keep only a transient
    // notice for that account revision. Never refresh, replay or fail over on this signal.
    private val generationAuthIssues = ConcurrentHashMap<String, String>()
    internal fun generationAuthFailed(account: Account): Boolean = generationAuthIssues[account.id] == account.revision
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
        generationAuthIssues.remove(account)
        val toCancel = ArrayList<Call>()
        active.forEach { (call, request) ->
            if (request.accountId == account) {
                request.accountCancelled = true
                toCancel.add(call)
            }
        }
        cancelCallsOffMain(toCancel)
    }

    internal fun catalog(): Catalog {
        val merged = Catalog.merge(state.snapshot.accounts.filter { signer.supportsAccount(it) && !signer.isEditing(it.id) })
        // Never resurrect retired IDs from the frozen vendor fallback. Live rows remain authoritative.
        return if (!merged.usesDefaults) merged else merged.copy(entries = merged.entries.filterNot {
            it.model.name == "gemini-4-argon"
        })
    }

    private val refreshLock = Mutex()
    private var lastRefresh = emptyList<Boolean>()
    private var refreshedAt: Long? = null

    suspend fun refreshAll(force: Boolean = true): List<Boolean> = refreshLock.withLock {
        val now = System.nanoTime()
        val interval = TimeUnit.SECONDS.toNanos(if (force) 2L else 300L)
        if (refreshedAt?.let { now - it < interval } == true) return@withLock lastRefresh
        lastRefresh = refreshEnabledAccounts()
        refreshedAt = System.nanoTime()
        lastRefresh
    }

    private suspend fun refreshEnabledAccounts() = coroutineScope {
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
                if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(tier = tier) else it
            }
            val models = Catalog.parse(control(account, session, "ListModels", allowDisabled = allowDisabled))
            check(models.isNotEmpty()) { "未识别到文本模型，保留上次目录。" }
            state.updateAccount(id, account.revision) {
                if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(models = models) else it
            }
            if (currentAccount(account, allowDisabled)?.models != models)
                return WindowsDirectoryRefreshResult(false, "账号状态已变化，目录刷新未完成。")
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
                    if (!signer.isEditing(id)) it.copy(tier = tier) else it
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

    private suspend fun resolveTierIfUnknown(account: Account, session: SessionMaterial) {
        val current = currentAccount(account) ?: return
        if (current.tier != AccountTier.UNKNOWN) return
        val tier = fetchAccountTier(account, session)
        if (tier != AccountTier.UNKNOWN) {
            state.updateAccount(account.id, account.revision) {
                if (it.enabled && !signer.isEditing(account.id)) it.copy(tier = tier) else it
            }
        }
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
        val observer = currentCoroutineContext()[WindowsGenerationObservation]?.observer
        if (state.snapshot.regionPause != null) {
            recordUpstreamDiagnostic(WindowsDiagnosticOperation.LocalPause, null, null,
                "模型生成请求在本地被地区暂停拦截；未向 Google 发送请求（networkRequestSent=false）。")
            val paused = previousRegionPause()
            paused.original?.let { observer?.googleError(it) }
            throw paused
        }
        ensureEnabled()
        trace.enableQuotaTracking()
        val settings = state.snapshot.config
        val model = spec.model.name
        val unsupported = state.snapshot.accounts.filterNot(signer::supportsAccount).mapTo(HashSet()) { it.id }
        val candidates = state.candidates(catalog, model,
            excluding = { it in unsupported || signer.isEditing(it) || sessionExpired(it) })
        val catalogEntry = catalog.entries.firstOrNull { it.model.name == model }
        fun eligibleAccount(account: Account): Account? = currentAccount(account)?.takeIf {
            it.available && !sessionExpired(it.id) && it.cooldown(model) == null && catalogEntry.accepts(it, catalog.usesDefaults)
        }
        if (candidates.isEmpty()) throw unavailable(catalog, catalogEntry, model)
        val digest = WireEncoder.contentDigest(wire)
        val promptSample = WireEncoder.promptSample(wire)
        var last: GatewayFailure? = null
        for (candidate in candidates) withAccountGeneration(candidate.id) {
            var account = eligibleAccount(candidate) ?: return@withAccountGeneration
            val continuation = OutputContinuation.create(spec.model, wire)
            var responseId: String? = null
            var cachedProof: String? = null
            var reload = false
            var attempt = 0
            var submissionStarted = false
            while (true) {
                ensureEnabled()
                val continuingAtStart = continuation != null && continuation.number > 1
                if (eligibleAccount(account) == null) {
                    if (continuingAtStart) throw GatewayFailure(503, "账号状态已变更，本次调用已停止。")
                    break
                }
                var roundProduced = false
                var upstreamHttpStatus: Int? = null
                attempt++
                try {
                    if (!submissionStarted && account.tier == AccountTier.UNKNOWN) {
                        resolveTierIfUnknown(account, signer.material(account))
                        account = eligibleAccount(account) ?: return@withAccountGeneration
                        val minimumTier = (account.models?.firstOrNull { it.name == model } ?: catalogEntry?.model)?.minimumTier
                        if (account.tier == AccountTier.UNKNOWN &&
                            (minimumTier == AccountTier.PRO || minimumTier == AccountTier.ULTRA)) {
                            if (last == null) last = GatewayFailure(503, "暂时无法确认账号满足此模型的套餐要求。")
                            return@withAccountGeneration
                        }
                    }
                    trace.select(account, settings.routing)
                    val proof = if (continuingAtStart && cachedProof != null && !reload) {
                        cachedProof!!
                    } else {
                        val begin = System.nanoTime()
                        val signed = if (signer is RequestAwareAccountSigner) {
                            signer.signForRequest(account, model, wire, digest, reload, promptSample)
                        } else {
                            signer.sign(account, digest, reload, promptSample)
                        }
                        trace.signed((System.nanoTime() - begin) / 1_000_000L)
                        cachedProof = signed.proof
                        signed.proof
                    }
                    var earlyUsage: Usage? = null
                    do {
                        ensureEnabled()
                        if (eligibleAccount(account) == null) throw AccountUnavailable()
                        val request = (continuation?.request(wire) ?: wire).toMutableList()
                        request.setSlot(WireEncoder.PROOF, JsonPrimitive(proof))
                        if (continuation != null && continuation.number > 1) trace.continued(continuation.number, continuation.roundLimit)
                        val raw = capture?.let { CaptureBuffer() }
                        val round = OutputRound(continuation, responseId)
                        try {
                            val material = signer.material(account)
                            val body = JsonArray(request)
                            logs.log(
                                "Upstream",
                                "发起第 $attempt 次上游请求 account=[${account.label}] model=$model proofLen=${proof.length} sampleLen=${promptSample.length}",
                                LogLevel.DEBUG,
                            )
                            // Conservative boundary: once exchange begins, submission may have occurred.
                            observer?.thinkingControl(windowsThinkingControl(body))
                            if (continuation != null && continuation.number > 1) observer?.continuing(continuation.number)
                            submissionStarted = true
                            exchange(account, material, "GenerateContent", body.toString(), http, { eligibleAccount(account) != null }) { call, response ->
                                upstreamHttpStatus = response.code
                                observer?.response(account.id, model, continuation?.number ?: 1, response.code)
                                if (!response.isSuccessful) {
                                    val error = response.body?.byteStream()?.use { readBounded(observer?.wrap(it) ?: it, 1024 * 1024) }.orEmpty()
                                    raw?.append(error)
                                    requireSuccess(call, response, error, observer)
                                }
                                if ((continuation?.number ?: 1) == 1) {
                                    val liveAcc = state.account(account.id) ?: account
                                    trace.recordUpstreamCallAccepted(account.id, model, liveAcc.label, liveAcc.tier)
                                }
                                acceptCookies(account, "GenerateContent", response)
                                val tier = AccountTier.fromHeader(response.header("x-google-ai-studio-user-tier"))
                                if (tier != AccountTier.UNKNOWN) state.updateAccount(account.id, account.revision) {
                                    if (it.enabled && !signer.isEditing(account.id)) it.copy(tier = tier) else it
                                }
                                val stream = response.body?.byteStream() ?: throw GatewayFailure(502, "上游响应为空。")
                                // Drain the round before deciding whether a later frame supplied a continuation checkpoint.
                                val capturedSource = raw?.wrap(stream) ?: stream
                                WireDecoder().consume(observer?.wrap(capturedSource) ?: capturedSource) { original ->
                                    ensureCallActive(call, account)
                                    observer?.chunk(original)
                                    val chunk = round.process(original)
                                    val hasGrounding = chunk.grounding?.items?.any { it.items.any { field -> field.present != null } } == true
                                    if (!roundProduced && !chunk.hasOutput && !hasGrounding) {
                                        chunk.usage?.let { earlyUsage = earlyUsage?.merge(it) ?: it }
                                    } else {
                                        val outgoing = chunk.copy(usage = chunk.usage ?: earlyUsage)
                                        earlyUsage = null
                                        if (outgoing.hasOutput || hasGrounding) roundProduced = true
                                        observer?.delivered(outgoing)
                                        trace.observe(outgoing)
                                        capture?.upstreamChunk(outgoing.gemini())
                                        emit(outgoing)
                                    }
                                }
                                observer?.localNote("Google HTTP 200 原始响应已由本地协议解析，并交付本轮已解析内容；本轮没有错误重试。")
                            }
                        } finally {
                            if (raw != null) capture.round(continuation?.number ?: 1, JsonArray(request), raw)
                        }
                        responseId = round.responseId
                        val next = round.next()
                        if (next == null) {
                            round.lengthFinish()?.let { tail ->
                                roundProduced = true
                                val terminal = tail.copy(usage = tail.usage ?: earlyUsage)
                                observer?.delivered(terminal)
                                trace.observe(terminal)
                                emit(terminal)
                            }
                            break
                        }
                        continuation?.advance(next, round.cumulativeUsage)
                        roundProduced = false
                        reload = false
                        earlyUsage = null
                    } while (true)
                    currentCoroutineContext().ensureActive()
                    ensureEnabled()
                    if (currentAccount(account) == null) throw AccountUnavailable()
                    state.updateAccount(account.id, account.revision, persist = false) {
                        generationAuthIssues.remove(it.id, it.revision)
                        if (it.enabled && !signer.isEditing(account.id)) it.copy(successes = saturatingIncrement(it.successes)) else it
                    }
                    return
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error is ClientDisconnected) throw error
                    if (error is WindowsRegionPause) {
                        error.original?.let { observer?.googleError(it) }
                        throw error
                    }
                    ensureEnabled()
                    val continuingOutput = continuation != null && continuation.number > 1
                    if (error is AccountUnavailable || currentAccount(account) == null) {
                        val detail = if (submissionStarted)
                            "账号状态在提交后变更，本次调用已停止；上游是否完成未知，未自动重发。"
                        else "账号状态已变更，本次调用已停止。"
                        throw GatewayFailure(503, detail)
                    }
                    val failure = (error as? WindowsGoogleFailure)?.upstream ?: error as? GatewayFailure
                        ?: classifyUpstreamTransportFailure(error, hadOutput = roundProduced)
                    val googleFailure = failure as? UpstreamFailure
                    val original = (error as? WindowsGoogleFailure)?.original
                        ?: googleFailure?.let { googleNativeErrorDetails(upstreamHttpStatus, it.rpcStatus, it.nativeMessage, it.status) }
                    val delivery = if (googleFailure != null && original != null) WindowsGoogleFailure(googleFailure, original) else failure
                    original?.let { observer?.googleError(it) }
                    observer?.localNote(if (googleFailure != null)
                        "网关将上游错误分类为 ${googleFailure.kind}，本地状态码 ${googleFailure.status}。"
                    else "Google 请求未得到可用完整响应；本地记录为 ${failure.status}，没有把不确定状态当作可安全重发。")
                    if (failure is UpstreamFailure && failure.kind == UpstreamFailureKind.REGION) {
                        pauseForRegion(upstreamError = original)
                    }
                    last = delivery
                    logs.log("Upstream", "[${account.label}] HTTP ${delivery.status} ${delivery.message}", LogLevel.WARN)
                    val isTransient404 = failure is UpstreamFailure && failure.status == 404 && failure.kind == UpstreamFailureKind.HIGH_DEMAND
                    if (failure.status == 400 || (failure.status == 404 && !isTransient404)) throw delivery
                    // Windows never regenerates on authentication refresh, ambiguous transport failure
                    // or high demand. Only an explicit generation 429 can select another credential.
                    if (failure is UpstreamFailure && failure.kind == UpstreamFailureKind.DAILY_LIMIT) {
                        val liveAcc = state.account(account.id) ?: account
                        trace.recordDailyQuotaHit(
                            accountId = account.id,
                            upstreamModel = model,
                            hitRequests = failure.hitsDailyRequestLimit(model),
                            hitTokens = failure.hitsDailyTokenLimit(model),
                            accountLabel = liveAcc.label,
                            tier = liveAcc.tier,
                        )
                    }
                    val newCooldown = (failure as? UpstreamFailure)?.let {
                        val now = System.currentTimeMillis()
                        it.cooldown(model, now) ?: if (submissionStarted && it.status == 429 && it.kind == UpstreamFailureKind.TEMPORARY_LIMIT) {
                            Cooldown(now + 60_000L, "请求过快 (HTTP 429)")
                        } else null
                    }
                    val newVerification = when {
                        failure is VerificationRequiredFailure -> failure.message
                        failure is UpstreamFailure && failure.kind == UpstreamFailureKind.VERIFICATION -> failure.message
                        else -> null
                    }
                    val generation401 = submissionStarted && upstreamHttpStatus != null &&
                        googleFailure != null && failure.status == 401
                    val marksLoginRequired = !generation401 && (failure.status == 401 || failure is AuthRequiredFailure)
                    val durableStateChanged = marksLoginRequired || newVerification != null || newCooldown != null
                    state.updateAccount(account.id, account.revision, persist = durableStateChanged) { current ->
                        if (!current.enabled || signer.isEditing(account.id)) return@updateAccount current
                        if (generation401) generationAuthIssues[current.id] = current.revision
                        var result = current.copy(failures = saturatingIncrement(current.failures))
                        if (marksLoginRequired) result = result.copy(loginRequired = true)
                        if (newVerification != null) result = result.copy(verification = newVerification)
                        if (newCooldown != null) {
                            val existing = result.cooldowns[model]
                            if (existing == null || existing.until < newCooldown.until) {
                                result = result.copy(cooldowns = result.cooldowns + (model to newCooldown))
                            }
                        }
                        result
                    }
                    // A tier probe can establish ineligibility before any generation was sent.
                    if (!submissionStarted && account.tier == AccountTier.UNKNOWN &&
                        failure is UpstreamFailure && failure.kind == UpstreamFailureKind.VERIFICATION) break
                    if (!submissionStarted || failure !is UpstreamFailure || failure.status != 429 ||
                        roundProduced || continuingOutput) throw delivery
                    observer?.localNote("Google 返回明确 HTTP 429，且本轮没有输出；本地已记录冷却并将尝试同模型的下一可用账号，不会改用其他模型。")
                    break
                }
            }
        }
        ensureEnabled()
        throw last ?: unavailable(catalog, catalogEntry, model)
    }

    private fun unavailable(catalog: Catalog, entry: CatalogEntry?, model: String): GatewayFailure {
        val configured = state.snapshot.accounts.filter { it.enabled && it.signedIn }
        val accounts = configured.filter(signer::supportsAccount)
        if (accounts.isEmpty() && configured.isNotEmpty()) {
            return GatewayFailure(503, "当前系统 WebView 无法读取已保存账号的登录状态，请重新登录或导入 Cookie。")
        }
        val relevant = accounts.filter { entry.accepts(it, catalog.usesDefaults) }
        val usable = relevant.filterNot { signer.isEditing(it.id) }
        val retryAt = usable.filter { it.available }.mapNotNull { it.cooldown(model)?.until }.minOrNull()
        if (retryAt != null) return GatewayFailure(429, "账号暂时受限，请稍后重试。", retryAfter = ceil((retryAt - System.currentTimeMillis()) / 1000.0).toLong().coerceAtLeast(1))
        val required = entry?.model?.minimumTier.takeIf { relevant.isEmpty() && accounts.isNotEmpty() }
        if (required == AccountTier.UNKNOWN) return GatewayFailure(403, "暂时无法识别此模型的账号等级要求。")
        if (required != null) return GatewayFailure(403, "此模型需要 ${required.label} 账号。")
        val verification = usable.firstNotNullOfOrNull { it.verification }
        if (verification != null) return GatewayFailure(403, verification)
        if (usable.any { it.loginRequired }) return GatewayFailure(401, "认证失败，请重新登录 Google 账号。")
        if (accounts.isNotEmpty()) return GatewayFailure(503, "此模型暂无可用账号。")
        return GatewayFailure(401, "请先添加并登录 Google 账号。")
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

    private fun saturatingIncrement(value: Int): Int = if (value < Int.MAX_VALUE) value + 1 else Int.MAX_VALUE

    private suspend fun <T> exchange(account: Account, session: SessionMaterial, endpoint: String, wire: String,
        client: OkHttpClient, canUse: () -> Boolean = { true }, allowDisabled: Boolean = false,
        requireEnabled: Boolean = true, process: suspend (Call, Response) -> T): T = withContext(Dispatchers.IO) {
        ensureEnabled(requireEnabled)
        val latestAccount = currentAccount(account, allowDisabled) ?: throw AccountUnavailable()
        if (!canUse()) throw AccountUnavailable()
        val isGeneration = endpoint == "GenerateContent"
        val request = Request.Builder().url("$rpcBase/$endpoint")
            .post(wire.toRequestBody("application/json+protobuf".toMediaType())).apply {
                session.headers(accountTier = latestAccount.tier, includeTier = isGeneration)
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
