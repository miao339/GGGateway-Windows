package com.gggateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil

class PlaygroundClient(
    private val state: GatewayState,
    private val signer: AccountSigner,
    private val logs: RuntimeLogStore,
    private val captures: RawTrafficStore,
    private val rpcBase: String = Playground.RPC,
    private val onRegionPaused: (suspend (String) -> Unit)? = null,
    private val socketFactory: SocketFactory? = null,
) {
    private val connectionPool = ConnectionPool()
    internal val http = OkHttpClient.Builder().connectionPool(connectionPool).cookieJar(CookieJar.NO_COOKIES)
        .apply { socketFactory?.let(::socketFactory) }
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

    suspend fun refresh(id: String, allowDisabled: Boolean = false): Boolean {
        if (!enabled || state.snapshot.regionPause != null) return false
        val account = state.account(id)?.takeIf {
            it.signedIn && (allowDisabled || it.enabled) && signer.supportsAccount(it) && !signer.isEditing(id)
        } ?: return false
        try {
            val session = signer.material(account)
            val tier = fetchAccountTier(account, session, allowDisabled = allowDisabled)
            if (tier != AccountTier.UNKNOWN) state.updateAccount(id, account.revision) {
                if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(tier = tier, loginRequired = false) else it
            }
            val models = Catalog.parse(control(account, session, "ListModels", allowDisabled = allowDisabled))
            state.updateAccount(id, account.revision) {
                if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(models = models) else it
            }
            logs.log("Upstream", "[${account.label}] 已载入 ${models.size} 个文本模型")
            return true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (error is AccountUnavailable || error is RegionPaused || currentAccount(account, allowDisabled) == null) return false
            if (error is UpstreamFailure && error.kind == UpstreamFailureKind.VERIFICATION) {
                state.updateAccount(id, account.revision) {
                    if ((allowDisabled || it.enabled) && !signer.isEditing(id)) it.copy(verification = error.message) else it
                }
            }
            logs.log("Upstream", "[${account.label}] 模型目录加载失败：${error.message}", LogLevel.WARN)
            return false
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
            if (error is AccountUnavailable || error is RegionPaused || currentAccount(account, allowDisabled = true) == null) {
                return AccountTier.UNKNOWN
            }
            if (error is UpstreamFailure && error.kind == UpstreamFailureKind.VERIFICATION) {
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
    } catch (error: UpstreamFailure) {
        if (error.kind == UpstreamFailureKind.VERIFICATION) throw error
        AccountTier.UNKNOWN
    } catch (error: Exception) {
        if (error is CancellationException || error is RegionPaused) throw error
        AccountTier.UNKNOWN
    }

    private suspend fun resolveTierIfUnknown(account: Account, session: SessionMaterial) {
        val current = currentAccount(account) ?: return
        if (current.tier != AccountTier.UNKNOWN) return
        val tier = fetchAccountTier(account, session)
        if (tier != AccountTier.UNKNOWN) {
            state.updateAccount(account.id, account.revision) {
                if (it.enabled && !signer.isEditing(account.id)) it.copy(tier = tier, loginRequired = false) else it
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
        val started = System.nanoTime()
        return exchange(
            account,
            session,
            method,
            "[]",
            metadataClient,
            allowDisabled = allowDisabled,
            requireEnabled = requireEnabled,
        ) { call, response ->
            val raw = response.body?.byteStream()?.use { readBounded(it, 8 * 1024 * 1024) }.orEmpty()
            val durationMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
            if (state.snapshot.config.saveCaptures) captures.save(CapturedTraffic(CaptureSummary(
                id = UUID.randomUUID().toString(), category = CaptureCategory.CONTROL, method = "POST",
                clientPath = "/\$rpc/MakerSuiteService/$method", protocolKind = ApiProtocol.DEBUG.label,
                model = method, accountLabel = account.label, httpStatus = response.code, durationMs = durationMs),
                clientRequestBody = "[]", upstreamRawResponse = raw, clientRawResponse = raw))
            requireSuccess(call, response, raw)
            acceptCookies(account, method, response, allowDisabled = allowDisabled, allowOffline = !requireEnabled)
            raw
        }
    }

    internal suspend fun generate(
        spec: ModelSpec, wire: JsonArray, catalog: Catalog, trace: InvocationTrace, capture: RequestCapture?,
        emit: suspend (GenerationChunk) -> Unit,
    ) {
        ensureEnabled()
        trace.enableQuotaTracking()
        val settings = state.snapshot.config
        val model = spec.model.name
        val unsupported = state.snapshot.accounts.filterNot(signer::supportsAccount).mapTo(HashSet()) { it.id }
        val candidates = state.candidates(catalog, model, excluding = { it in unsupported || signer.isEditing(it) })
        val catalogEntry = catalog.entries.firstOrNull { it.model.name == model }
        fun eligible(account: Account): Boolean = currentAccount(account)?.let {
            it.available && it.cooldown(model) == null && catalogEntry.accepts(it, catalog.usesDefaults)
        } == true
        if (candidates.isEmpty()) throw unavailable(catalog, catalogEntry, model)
        val digest = WireEncoder.contentDigest(wire)
        val promptSample = WireEncoder.promptSample(wire)
        var last: GatewayFailure? = null
        var retries = if (settings.autoRetry) settings.retryCount else 0
        for (candidate in candidates) {
            val account = candidate.takeIf(::eligible) ?: continue
            trace.select(account, settings.routing)
            val continuation = OutputContinuation.create(spec.model, wire)
            var responseId: String? = null
            var cachedProof: String? = null
            var refreshed = false
            var reload = false
            var attempt = 0
            while (true) {
                ensureEnabled()
                val continuingAtStart = continuation != null && continuation.number > 1
                if (!eligible(account)) {
                    if (continuingAtStart) throw GatewayFailure(503, "账号状态已变更，本次调用已停止。")
                    break
                }
                var roundProduced = false
                attempt++
                try {
                    val proof = if (continuingAtStart && cachedProof != null && !reload) {
                        cachedProof!!
                    } else {
                        val begin = System.nanoTime()
                        val signed = signer.sign(account, digest, reload, promptSample)
                        trace.signed((System.nanoTime() - begin) / 1_000_000L)
                        resolveTierIfUnknown(account, signed.session)
                        cachedProof = signed.proof
                        signed.proof
                    }
                    var earlyUsage: Usage? = null
                    do {
                        ensureEnabled()
                        if (!eligible(account)) throw AccountUnavailable()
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
                            exchange(account, material, "GenerateContent", body.toString(), http, { eligible(account) }) { call, response ->
                                if (!response.isSuccessful) {
                                    val error = response.body?.byteStream()?.use { readBounded(it, 1024 * 1024) }.orEmpty()
                                    raw?.append(error)
                                    requireSuccess(call, response, error)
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
                                WireDecoder().consume(raw?.wrap(stream) ?: stream) { original ->
                                    ensureCallActive(call, account)
                                    val chunk = round.process(original)
                                    val hasGrounding = chunk.grounding?.items?.any { it.items.any { field -> field.present != null } } == true
                                    if (!roundProduced && !chunk.hasOutput && !hasGrounding) {
                                        chunk.usage?.let { earlyUsage = earlyUsage?.merge(it) ?: it }
                                    } else {
                                        val outgoing = chunk.copy(usage = chunk.usage ?: earlyUsage)
                                        earlyUsage = null
                                        if (outgoing.hasOutput || hasGrounding) roundProduced = true
                                        trace.observe(outgoing)
                                        capture?.upstreamChunk(outgoing.gemini())
                                        emit(outgoing)
                                    }
                                }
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
                                trace.observe(terminal)
                                emit(terminal)
                            }
                            break
                        }
                        continuation?.advance(next, round.cumulativeUsage)
                        roundProduced = false
                        refreshed = false
                        reload = false
                        earlyUsage = null
                    } while (true)
                    currentCoroutineContext().ensureActive()
                    ensureEnabled()
                    if (currentAccount(account) == null) throw AccountUnavailable()
                    state.updateAccount(account.id, account.revision, persist = false) {
                        if (it.enabled && !signer.isEditing(account.id)) it.copy(successes = saturatingIncrement(it.successes)) else it
                    }
                    return
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (error is ClientDisconnected || error is RegionPaused) throw error
                    ensureEnabled()
                    val continuingOutput = continuation != null && continuation.number > 1
                    if (error is AccountUnavailable || currentAccount(account) == null) {
                        if (roundProduced || continuingOutput) throw GatewayFailure(503, "账号状态已变更，本次调用已停止。")
                        break
                    }
                    val failure = error as? GatewayFailure ?: classifyUpstreamTransportFailure(error, hadOutput = roundProduced)
                    if (failure is UpstreamFailure && failure.kind == UpstreamFailureKind.REGION) {
                        pauseForRegion()
                    }
                    last = failure
                    logs.log("Upstream", "[${account.label}] HTTP ${failure.status} ${failure.message}", LogLevel.WARN)
                    val isTransient404 = failure is UpstreamFailure && failure.status == 404 && failure.kind == UpstreamFailureKind.HIGH_DEMAND
                    if (failure.status == 400 || (failure.status == 404 && !isTransient404)) throw failure
                    val authenticationFailure = failure.status == 401 || failure is AuthRequiredFailure ||
                        (failure is UpstreamFailure && failure.kind == UpstreamFailureKind.AUTH)
                    if (!roundProduced && !refreshed && authenticationFailure) {
                        refreshed = true
                        reload = true
                        trace.retry("刷新登录态")
                        continue
                    }
                    if (!roundProduced && retries > 0 && failure is UpstreamFailure && failure.kind in setOf(UpstreamFailureKind.TEMPORARY_LIMIT, UpstreamFailureKind.HIGH_DEMAND)) {
                        delay(settings.retryIntervalMs.toLong())
                        if (!eligible(account)) {
                            if (continuingOutput) throw failure
                            break
                        }
                        retries--
                        reload = false
                        trace.retry("HTTP ${failure.status}")
                        continue
                    }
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
                    val newCooldown = (failure as? UpstreamFailure)?.cooldown(model)
                    val newVerification = when {
                        failure is VerificationRequiredFailure -> failure.message
                        failure is UpstreamFailure && failure.kind == UpstreamFailureKind.VERIFICATION -> failure.message
                        else -> null
                    }
                    val marksLoginRequired = (failure.status == 401 || failure is AuthRequiredFailure) && refreshed
                    val durableStateChanged = marksLoginRequired || newVerification != null || newCooldown != null
                    state.updateAccount(account.id, account.revision, persist = durableStateChanged) { current ->
                        if (!current.enabled || signer.isEditing(account.id)) return@updateAccount current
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
                    if (roundProduced || continuingOutput) throw failure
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

    private suspend fun pauseForRegion(excludingCall: Call? = null): Nothing {
        val message = Playground.REGION_PAUSE_NOTICE
        state.update { it.copy(regionPause = message) }
        withContext(NonCancellable + cleanupDispatcher) {
            active.keys.filterNot { it == excludingCall }.forEach { runCatching { it.cancel() } }
            http.connectionPool.evictAll()
        }
        onRegionPaused?.invoke(message)
        logs.log("Upstream", message, LogLevel.ERROR)
        throw RegionPaused(message)
    }

    private suspend fun requireSuccess(call: Call, response: Response, body: String) {
        if (response.isSuccessful) return
        val failure = UpstreamFailure(response.code, body)
        if (failure.kind == UpstreamFailureKind.REGION) {
            pauseForRegion(excludingCall = call)
        }
        throw failure
    }

    private fun ensureEnabled(requireEnabled: Boolean = true) {
        if (requireEnabled && !enabled) throw GatewayFailure(503, "本地服务已停止。")
        state.snapshot.regionPause?.let { throw RegionPaused(it) }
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
                error !is GatewayFailure && error !is RegionPaused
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
