package com.gggateway.windows.runtime

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.AccountTier
import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.GoogleNativeErrorDetails
import com.gggateway.gateway.InvocationStore
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.PlaygroundClient
import com.gggateway.gateway.RawTrafficStore
import com.gggateway.gateway.RuntimeLogStore
import com.gggateway.gateway.WindowsDirectoryRefreshResult
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaPageMetadata
import com.gggateway.windows.signing.WindowsAccountSignerChannels
import com.gggateway.windows.signing.ProcessWindowsSignerChannel
import com.gggateway.windows.signing.RequestAwareWindowsSigner
import com.gggateway.windows.signing.WindowsSessionMaterialStore
import com.gggateway.windows.signing.WindowsSessionMaterialProvider
import com.gggateway.windows.signing.WindowsSessionMaterialSnapshot
import com.gggateway.windows.signing.WindowsPersistentSessionProvider
import com.gggateway.windows.signing.WindowsSignerBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Contains no cookie values, site keys, full email address or authentication headers. */
internal data class WindowsAccountSummary(
    val id: String,
    val label: String,
    val maskedEmail: String,
    val tier: AccountTier,
    val modelCount: Int?,
    val directory: WindowsDirectoryRefreshResult,
) {
    val directoryLoaded: Boolean get() = directory.loaded
    override fun toString(): String = "WindowsAccountSummary(redacted)"
}

internal class WindowsRuntimeException(message: String) : Exception(message)

internal data class WindowsAccountMaintenanceStatus(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val cycles: Long = 0,
    val rotationsSucceeded: Long = 0,
    val cookiesChanged: Long = 0,
    val sessionsRenewed: Long = 0,
    val skippedNoSeed: Long = 0,
    val failures: Long = 0,
)

private const val COOKIE_ROTATION_INTERVAL = 7 * 60_000L
private const val ACCOUNT_MAINTENANCE_INTERVAL = 60_000L

internal data class WindowsRuntimeBinding(val port: Int, val signer: Path)

/** Construction only resolves paths. start owns candidate storage, listeners and lazy child lifetime. */
internal class WindowsRuntime(
    root: Path,
    private val metadataFetcher: (suspend (Int, String, WaaCookieBridge) -> WaaPageMetadata)? = null,
    private val directoryRefresh: (suspend (String, Boolean) -> Boolean)? = null,
    private val directoryRefreshOutcome: (suspend (String, Boolean) -> com.gggateway.gateway.WindowsDirectoryRefreshResult)? = null,
    private val rotateCookies: (suspend (List<CookieSeed>) -> WindowsCookieRotationResult)? = null,
    private val maintenanceClock: () -> Long = System::currentTimeMillis,
) {
    val root: Path = root.toAbsolutePath().normalize()
    private val lifecycle = Mutex()
    private val preferencesLock = Mutex()
    private val sessionTransactions = Mutex()
    private val maintenanceLock = Mutex()
    private val preferencesStore = WindowsPreferencesStore(this.root)
    @Volatile private var preferences: WindowsPreferences? = null
    private var started = false
    private var closed = false
    private val pendingImports = ConcurrentHashMap<String, WindowsBootstrappedAccount>()
    private val pendingRenewals = ConcurrentHashMap<String, WindowsSessionMaterialSnapshot>()
    private val rotationRetryAfter = mutableMapOf<Pair<String, String>, Long>()
    private var ownedDataLock: FileLock? = null
    private var ownedScope: CoroutineScope? = null
    private var ownedMaintenance: Job? = null
    private var modelMaintenance: Job? = null
    private var ownedNetworkHttp: OkHttpClient? = null
    private var ownedChannels: WindowsAccountSignerChannels? = null
    private var ownedClient: PlaygroundClient? = null
    private var ownedGateway: LocalGateway? = null
    private var ownedHooks: WindowsGatewayHooks? = null
    private lateinit var bootstrap: WindowsAccountBootstrap
    private lateinit var cookieRotator: WindowsCookieRotator
    @Volatile var accountMaintenance = WindowsAccountMaintenanceStatus()
        private set

    val config: WindowsRuntimeConfig get() = preferences?.config
        ?: throw WindowsRuntimeException("Candidate runtime has not been initialized")

    internal fun regionGoogleErrorForManagement(): GoogleNativeErrorDetails? = preferences?.regionGoogleError
    lateinit var state: GatewayState
        private set
    lateinit var records: InvocationStore
        private set
    lateinit var logs: RuntimeLogStore
        private set
    lateinit var captures: RawTrafficStore
        private set
    lateinit var materialStore: WindowsSessionMaterialStore
        private set
    lateinit var signer: RequestAwareWindowsSigner
        private set
    internal lateinit var sessions: WindowsSessionMaterialProvider
        private set
    lateinit var upstream: PlaygroundClient
        private set
    lateinit var gateway: LocalGateway
        private set

    suspend fun start(
        hooks: WindowsGatewayHooks? = null,
        binding: WindowsRuntimeBinding? = null,
        automaticAccountMaintenance: Boolean = false,
        portableHome: Path? = null,
    ): Unit = lifecycle.withLock {
        if (closed) throw WindowsRuntimeException("Candidate runtime is closed")
        if (started) return@withLock
        try {
            val saved = withContext(Dispatchers.IO) {
                ownedDataLock = acquireDataLock()
                preferencesStore.load()
            }
            ownedHooks = hooks
            val config = when {
                binding != null -> withContext(Dispatchers.IO) {
                    val signer = binding.signer.toAbsolutePath().normalize()
                    if (!Files.isRegularFile(signer)) throw WindowsRuntimeException("GGGateway 签名器未安装。")
                    saved.config.copy(port = binding.port, signerExecutable = signer.toString())
                }
                portableHome != null -> saved.config.forPortableHome(portableHome)
                else -> saved.config
            }
            // Full generation output has one bounded owner: WindowsResultStore.
            // A legitimate upstream deletion may empty one account's jar. Keep that
            // account signed out instead of failing startup for every other account.
            val emptied = saved.gateway.accounts.filter { it.storedCookies.isEmpty() &&
                saved.materials.any { m -> m.accountId == it.id } }.mapTo(hashSetOf()) { it.id }
            val loaded = saved.copy(config = config,
                gateway = saved.gateway.copy(config = saved.gateway.config.copy(port = config.port, saveCaptures = false),
                    accounts = saved.gateway.accounts.map { if (it.id in emptied) it.copy(loginRequired = true) else it }),
                materials = saved.materials.filterNot { it.accountId in emptied },
                regionGoogleError = saved.regionGoogleError.takeIf { saved.gateway.regionPause != null })
            preferences = loaded
            materialStore = WindowsSessionMaterialStore()
            for (material in loaded.materials) {
                val account = loaded.gateway.accounts.single { it.id == material.accountId }
                register(account, material)
            }
            // Persist the generated local API key even when this is the first, empty start.
            withContext(Dispatchers.IO) { preferencesStore.save(loaded) }
            state = GatewayState(loaded.gateway) { snapshot -> persist(snapshot) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { ownedScope = it }
            logs = RuntimeLogStore(root.resolve("logs").toFile(), { state.snapshot.config }, scope)
            records = InvocationStore(root.resolve("invocations").toFile()) { state.snapshot.config }
            captures = RawTrafficStore(root.resolve("captures").toFile()) { state.snapshot.config }
            // 出站代理：auto 用系统代理（TUN 用户回退直连）、direct 直连、manual 用配置地址。
            val outbound = resolveOutboundProxy(loaded.config.resolvedProxyMode(), loaded.config.proxyUrl)
            val explicitProxy = outbound.proxy
            val networkHttp = OkHttpClient.Builder()
                .apply { if (explicitProxy != null) proxy(explicitProxy) }
                .cookieJar(CookieJar.NO_COOKIES)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
                .build().also { ownedNetworkHttp = it }
            val network = WindowsAccountPageClient(networkHttp)
            bootstrap = WindowsAccountBootstrap(metadataFetcher ?: network::fetch, nowMillis = maintenanceClock,
                observePage = { status, original, note ->
                    (hooks as? WindowsUpstreamDiagnosticHook)?.recordAccountPage(status, original, note)
                })
            cookieRotator = WindowsCookieRotator(networkHttp, maintenanceClock)
            /*
             * 签名器自带网络栈，不会读系统代理。它自己在 -proxy 为空时会读
             * AISTUDIO_PROXY / HTTPS_PROXY / HTTP_PROXY / ALL_PROXY，再探测
             * 7890 / 7897 / 10808 / 10809 / 2080 这些常见本地端口。所以：
             *   auto   -> 传解析结果；解析不到就传空串交给它自己探测（TUN 用户探测不到即直连）
             *   manual -> 传配置地址
             *   direct -> 传空串并清掉它的环境变量来源，确保真的直连
             */
            val signerProxyArg = when (loaded.config.resolvedProxyMode()) {
                ProxyMode.MANUAL -> loaded.config.proxyUrl
                ProxyMode.AUTO -> explicitProxy?.let {
                    val address = it.address() as? InetSocketAddress
                    if (address == null) "" else "http://${address.hostString}:${address.port}"
                } ?: ""
                ProxyMode.DIRECT -> ""
            }
            val channels = WindowsAccountSignerChannels(root.resolve("signer-state")) { signerState ->
                ProcessWindowsSignerChannel(
                    listOf(
                        loaded.config.signerExecutable,
                        "-proxy", signerProxyArg,
                        "-state-dir", signerState.toString(),
                    ),
                    directory = root,
                    clearProxyEnv = loaded.config.resolvedProxyMode() == ProxyMode.DIRECT,
                )
            }.also { ownedChannels = it }
            withContext(Dispatchers.IO) { channels.sweep(loaded.gateway.accounts.mapTo(mutableSetOf()) { it.id }) }
            sessions = WindowsPersistentSessionProvider(materialStore, sessionTransactions, ::persistMaterialSnapshot)
            signer = RequestAwareWindowsSigner(WindowsSignerBridge(sessions, channels::channel))
            upstream = PlaygroundClient(state, signer, logs, captures, explicitProxy = explicitProxy,
                sessionExpired = { materialStore.isExpired(it) == true })
                .also {
                    it.configureRegionGoogleErrorPersistence(loaded.regionGoogleError, ::persistRegionGoogleError)
                    (hooks as? WindowsUpstreamDiagnosticHook)?.let { owner -> it.configureUpstreamDiagnosticCapture(owner::recordUpstreamDiagnostic) }
                    ownedClient = it
                }
            gateway = LocalGateway(state, upstream, records, logs, captures, windowsHooks = hooks).also { ownedGateway = it }
            withContext(Dispatchers.IO) { hooks?.start() }
            // LocalGateway refreshes enabled signed-in accounts. Empty accounts produce no upstream I/O.
            gateway.start()
            started = true
            if (automaticAccountMaintenance) {
                accountMaintenance = accountMaintenance.copy(enabled = true)
                modelMaintenance = scope.launch {
                    while (isActive) {
                        delay(30 * 60_000L)
                        if (state.snapshot.regionPause == null) upstream.refreshAll(force = false)
                    }
                }
                ownedMaintenance = scope.launch {
                    delay(5_000)
                    while (isActive) {
                        maintainAccountsOnce()
                        delay(ACCOUNT_MAINTENANCE_INTERVAL)
                    }
                }
            }
        } catch (failure: Throwable) {
            closed = true
            withContext(NonCancellable) { closeOwned() }
            throw failure
        }
    }

    private fun acquireDataLock(): FileLock {
        Files.createDirectories(root)
        val channel = FileChannel.open(root.resolve(".runtime.lock"), CREATE, WRITE)
        try {
            val lock = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            return lock ?: throw WindowsRuntimeException("此数据目录已由另一个 GGGateway 实例使用。")
        } catch (failure: Throwable) {
            runCatching { channel.close() }
            throw failure
        }
    }

    /** Page metadata plus model/tier directory only; it never invokes generation or mints a proof. */
    suspend fun importAccount(
        cookieText: String,
        label: String,
        authUser: Int = 0,
    ): WindowsAccountSummary = lifecycle.withLock {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        val prepared = bootstrap.initialize(cookieText, authUser, label)
        // Validate registration before exposing the import to the state/persistence transaction.
        WindowsSessionMaterialStore().register(prepared.account, prepared.material.expiresAtEpochMillis,
            prepared.account.storedCookies, prepared.material.userAgent, prepared.material.apiKey,
            prepared.material.templateHeaders)
        currentCoroutineContext().ensureActive()
        pendingImports[prepared.account.id] = prepared
        try {
            state.update { snapshot -> snapshot.copy(accounts = snapshot.accounts + prepared.account) }
        } finally {
            pendingImports.remove(prepared.account.id)
        }
        val refreshed = refreshDirectoryResult(prepared.account.id, allowDisabled = false)
        val account = state.account(prepared.account.id)
            ?: throw WindowsRuntimeException("Imported candidate account is unavailable")
        WindowsAccountSummary(account.id, account.label, account.maskedEmail, account.tier,
            account.models?.size, refreshed)
    }

    /** Email is exposed only by an explicit local management action, never status polling. */
    fun accountEmail(id: String): String = state.account(id)?.email
        ?: throw GatewayFailure(404, "账号不存在。")

    /** Preserve login material and let in-progress generations finish before changing admission. */
    suspend fun setAccountEnabled(id: String, enabled: Boolean): Unit = lifecycle.withLock {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        val account = state.account(id) ?: throw GatewayFailure(404, "账号不存在。")
        if (account.enabled == enabled) return@withLock
        upstream.changeIdleAccount(id) {
            sessionTransactions.withLock {
                state.updateAccount(id, account.revision) { it.copy(enabled = enabled) }
            }
        }
    }

    /** Clear only the cooldown the user saw. A newer upstream limit must survive a stale click. */
    suspend fun clearCooldown(id: String, model: String, until: Long): Unit = lifecycle.withLock {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        val account = state.account(id) ?: throw GatewayFailure(404, "账号不存在。")
        upstream.changeIdleAccount(id) {
            sessionTransactions.withLock {
                state.updateAccount(id, account.revision) { current ->
                    val cooldown = current.cooldowns[model] ?: return@updateAccount current
                    if (cooldown.until != until) throw GatewayFailure(409, "冷却时间已更新，请核对后再清除。")
                    val now = System.currentTimeMillis()
                    val remaining = current.cooldowns - model
                    current.copy(cooldowns = remaining, cooldownClearedAt =
                        if (remaining.values.none { it.until > now }) now else current.cooldownClearedAt)
                }
            }
        }
    }

    /** Durable removal precedes material disposal; failed saves leave the existing account intact. */
    suspend fun removeAccount(id: String): Unit = lifecycle.withLock {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        sessionTransactions.withLock {
            if (state.account(id) == null) throw GatewayFailure(404, "账号不存在。")
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                state.update { snapshot -> snapshot.copy(accounts = snapshot.accounts.filterNot { it.id == id }) }
                materialStore.remove(id)
                upstream.cancelAccount(id)
                try {
                    withContext(Dispatchers.IO) { ownedChannels?.forget(id) }
                } catch (_: Exception) {
                    throw GatewayFailure(500, "账号已移除，但签名器工作文件还未清理。重启 GGGateway 后会再次清理。")
                }
            }
        }
    }

    fun clientModelList(protocol: ApiProtocol, query: Map<String, String>): JsonObject =
        WindowsModelSelection.list(upstream.catalog(), preferences?.visibleModels, protocol, query)

    fun modelManagement(): JsonObject = WindowsModelSelection.describe(upstream.catalog(), preferences?.visibleModels)

    suspend fun refreshModels(): JsonObject {
        val results = upstream.refreshAll()
        val loaded = results.count { it }
        val message = when {
            state.snapshot.regionPause != null -> "Google 调用已暂停，请检查上游诊断。"
            results.isEmpty() -> "暂无可刷新的已启用账号。"
            loaded < results.size -> "已同步 $loaded / ${results.size} 个账号。失败的账号保留原目录，请检查上游诊断。"
            else -> "已从 Google 同步 $loaded 个账号的模型目录。"
        }
        return buildJsonObject {
            modelManagement().forEach { (key, value) -> put(key, value) }
            put("refreshMessage", message)
            put("refreshOk", results.isNotEmpty() && loaded == results.size)
        }
    }

    val replayTavernPort: Int? get() = preferences?.replayTavernPort
    val monitorPort: Int? get() = preferences?.monitorPort

    suspend fun saveMonitorPort(port: Int?) = updateManagementPreferences { current ->
        if (port != null && (port !in 1..65_535 || port == current.config.port))
            throw GatewayFailure(400, "请填写酒馆网页的端口，不能使用网关端口。")
        current.copy(monitorPort = port)
    }

    suspend fun saveReplayTavernPort(port: Int?) = updateManagementPreferences { it.copy(replayTavernPort = port) }

    suspend fun saveVisibleModels(ids: List<String>) = updateManagementPreferences { current ->
        val selected = ids.map(WindowsModelSelection::canonicalId).toSet()
        val known = WindowsModelSelection.knownIds(upstream.catalog())
        if (selected.size != ids.size || !known.containsAll(selected))
            throw GatewayFailure(400, "目录可能已更新，请刷新后重新选择 Gemini 文本模型。")
        current.copy(visibleModels = selected.takeUnless { it.isNotEmpty() && it == known })
    }

    private suspend fun updateManagementPreferences(change: (WindowsPreferences) -> WindowsPreferences): Unit = lifecycle.withLock {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        preferencesLock.withLock {
            currentCoroutineContext().ensureActive()
            val current = preferences ?: throw WindowsRuntimeException("Candidate preferences are unavailable")
            val updated = change(current)
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { preferencesStore.save(updated) }
                preferences = updated
            }
        }
    }

    /** Metadata renewal keeps the account identity; no generation, proof or terms operation is used. */
    suspend fun refreshAccount(id: String, verificationCompleted: Boolean = false): Boolean = lifecycle.withLock {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        val (original, source) = sessionTransactions.withLock {
            val account = state.account(id) ?: throw WindowsRuntimeException("Candidate account is unavailable")
            if (account.storedCookies.isEmpty() && account.loginRequired) throw WindowsAccountBootstrapException(
                "本机已没有有效的登录资料，请重新登录。", "ACCOUNT_LOGIN_REQUIRED", 401)
            val material = materialStore.exportSnapshot(id, account.revision)
            currentCoroutineContext().ensureActive()
            materialStore.setStatus(id, account.revision, editing = true)
            account to material
        }
        val refreshedRevision = try {
            // Keep stored scopes intact. An account switch in the browser must not
            // replace the identity behind an existing local account.
            val fetched = bootstrap.checkStoredCookies(source.cookies, source.authUser, original.label)
            if (original.email.isNotBlank() && !original.email.equals(fetched.account.email, ignoreCase = true)) {
                throw WindowsAccountBootstrapException("刷新返回的账号与原账号不一致，已保留原账号资料。",
                    "ACCOUNT_IDENTITY_MISMATCH", 409)
            }
            val replacement = original.copy(revision = fetched.account.revision, signedIn = true,
                email = fetched.account.email, authUser = fetched.account.authUser, tier = AccountTier.UNKNOWN,
                loginRequired = false,
                cookieSource = fetched.account.cookieSource, storedCookies = fetched.account.storedCookies)
            val prepared = WindowsBootstrappedAccount(replacement, fetched.material.copy(accountId = id,
                revision = replacement.revision, templateHeaders = source.templateHeaders,
                lastCookieRotationAt = source.lastCookieRotationAt))
            sessionTransactions.withLock {
                val context = currentCoroutineContext()
                context.ensureActive()
                pendingImports[id] = prepared
                try {
                    state.update { snapshot ->
                        context.ensureActive()
                        val current = snapshot.accounts.singleOrNull { it.id == id && it.revision == original.revision }
                            ?: throw WindowsRuntimeException("Account revision changed during metadata renewal")
                        // The store must still be the revision whose metadata operation was requested.
                        materialStore.exportSnapshot(id, original.revision)
                        snapshot.copy(accounts = snapshot.accounts.map { if (it.id == id) replacement.copy(
                            profileId = current.profileId, label = current.label, enabled = current.enabled,
                            verification = current.verification, cooldowns = current.cooldowns,
                            cooldownClearedAt = current.cooldownClearedAt) else it })
                    }
                } finally { pendingImports.remove(id, prepared) }
            }
            replacement.revision
        } catch (failure: WindowsAccountBootstrapException) {
            if (failure.code in setOf("ACCOUNT_LOGIN_REQUIRED", "ACCOUNT_COOKIES_INVALID")) {
                state.updateAccount(id, original.revision) { it.copy(loginRequired = true) }
            } else if (failure.code == "ACCOUNT_VERIFICATION_REQUIRED") {
                state.updateAccount(id, original.revision) { it.copy(verification = failure.message) }
            }
            throw failure
        } finally {
            withContext(NonCancellable) {
                sessionTransactions.withLock {
                    // A successful replacement already registered a fresh, non-editing revision.
                    if (materialStore.supportsAccount(original)) materialStore.setStatus(id, original.revision, editing = false)
                }
            }
        }
        val result = refreshDirectoryResult(id, allowDisabled = true)
        if (!result.loaded) throw WindowsAccountBootstrapException(
            result.message ?: "账号会话已重新检查，但套餐或模型目录刷新失败；没有调用模型。",
            "ACCOUNT_DIRECTORY_REFRESH_FAILED", result.googleError?.localStatus ?: 502, result.googleError)
        // Listing models cannot establish generation access. Only an explicit user confirmation
        // after a successful refresh admits this account for another attempt.
        if (verificationCompleted && original.verification != null) {
            state.updateAccount(id, refreshedRevision) {
                if (it.verification == original.verification) it.copy(verification = null) else it
            }
        }
        true
    }

    /** Renew credentials independently of model requests and keep the active account revision. */
    internal suspend fun maintainAccountsOnce(): Unit = maintenanceLock.withLock {
        var counts = accountMaintenance.copy(running = true)
        accountMaintenance = counts
        try {
            val accounts = state.snapshot.accounts
            rotationRetryAfter.keys.retainAll(accounts.mapTo(mutableSetOf()) { it.id to it.revision })
            val sources = sessionTransactions.withLock {
                accounts.mapNotNull { account ->
                    val current = state.account(account.id)?.takeIf { it.revision == account.revision && canMaintain(it) }
                        ?: return@mapNotNull null
                    current to materialStore.exportSnapshot(current.id, current.revision)
                }
            }
            val now = maintenanceClock()
            val groups = sources.groupBy { (account, source) ->
                // Only identical Google rotation request headers can share one response. The digest stays in this pass.
                rotationCookieHeader(source.cookies, now)?.let {
                    "session:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()))
                } ?: "account:" + account.id
            }
            for ((key, group) in groups) {
                currentCoroutineContext().ensureActive()
                val currentGroup = sessionTransactions.withLock {
                    group.filter { (_, source) -> maintenanceSourceIsCurrent(source) }
                }
                if (currentGroup.isEmpty()) continue
                val rotation = rotateGroup(key.startsWith("session:"), currentGroup)
                for ((account, source) in currentGroup) {
                    try {
                        counts = maintainAccount(account, source, rotation, counts)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        counts = counts.copy(failures = counts.failures + 1)
                    }
                }
            }
        } finally {
            accountMaintenance = counts.copy(running = false, cycles = counts.cycles + 1)
        }
    }

    private fun canMaintain(account: Account): Boolean = account.available &&
        state.snapshot.regionPause == null && materialStore.supportsAccount(account) && !materialStore.isEditing(account.id)

    private fun maintenanceSourceIsCurrent(source: WindowsSessionMaterialSnapshot): Boolean {
        val account = state.account(source.accountId) ?: return false
        return account.revision == source.revision && canMaintain(account) &&
            materialStore.exportSnapshot(source.accountId, source.revision) == source
    }

    private suspend fun rotateGroup(
        hasSeed: Boolean, group: List<Pair<Account, WindowsSessionMaterialSnapshot>>,
    ): WindowsCookieRotationResult? {
        if (!hasSeed) return WindowsCookieRotationResult.Skipped
        val now = maintenanceClock()
        val lastRotation = group.maxOf { (_, source) -> source.lastCookieRotationAt }
        val retryAfter = group.maxOf { (account, _) -> rotationRetryAfter.getOrDefault(account.id to account.revision, 0L) }
        if (now < retryAfter || lastRotation != 0L && now >= lastRotation && now - lastRotation < COOKIE_ROTATION_INTERVAL)
            return null
        val cookies = group.first().second.cookies
        val rotation = try {
            rotateCookies?.invoke(cookies) ?: cookieRotator.rotate(cookies)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            WindowsCookieRotationResult.Rejected(0)
        }
        val rotationStatus = when (rotation) {
            is WindowsCookieRotationResult.Updated -> 200
            is WindowsCookieRotationResult.Rejected -> rotation.status.takeIf { it in 100..599 }
            WindowsCookieRotationResult.Skipped -> null
        }
        upstream.recordUpstreamDiagnostic(WindowsDiagnosticOperation.CookieRotation, rotationStatus, null, when (rotation) {
            is WindowsCookieRotationResult.Updated -> "Google Cookie 轮换成功；响应包含 Set-Cookie 凭证，正文未保存，Cookie 已交给本地账号材料管理。"
            is WindowsCookieRotationResult.Rejected -> if (rotation.status in 100..599)
                "Google Cookie 轮换返回 HTTP " + rotation.status + "；响应可能包含认证材料，正文未保存。"
            else "Cookie 轮换连接或响应处理失败；上游响应正文未保存。"
            WindowsCookieRotationResult.Skipped -> "当前账号没有可用轮换种子，未向 Google 发送 Cookie 轮换请求。"
        })
        if (rotation is WindowsCookieRotationResult.Rejected && rotation.status == 429) {
            val retryAt = maintenanceClock() + 2 * ACCOUNT_MAINTENANCE_INTERVAL
            group.forEach { (account, _) -> rotationRetryAfter[account.id to account.revision] = retryAt }
        }
        return rotation
    }

    private suspend fun maintainAccount(
        account: Account, source: WindowsSessionMaterialSnapshot, rotation: WindowsCookieRotationResult?,
        counts: WindowsAccountMaintenanceStatus,
    ): WindowsAccountMaintenanceStatus {
        val now = maintenanceClock()
        val metadataDue = source.expiresAtEpochMillis - now <= COOKIE_ROTATION_INTERVAL
        if (rotation == null && !metadataDue) return counts

        var updated = source
        var rotated = false
        var needsLogin = false
        var renewed = false
        var failed = false
        when (rotation) {
            is WindowsCookieRotationResult.Updated -> {
                val cookies = AccountCookieJar.accept(source.cookies, WINDOWS_COOKIE_ROTATION_URL, rotation.headers)
                val completedAt = maintenanceClock()
                if (hasUpstreamLogin(cookies, source.authUser, completedAt)) {
                    updated = source.copy(cookies = cookies, lastCookieRotationAt = completedAt)
                    rotated = true
                } else failed = true
            }
            is WindowsCookieRotationResult.Rejected -> failed = true
            else -> Unit
        }
        if (metadataDue || (rotation as? WindowsCookieRotationResult.Rejected)?.status == 401) {
            if (!sessionTransactions.withLock { maintenanceSourceIsCurrent(source) }) return counts
            try {
                val checked = bootstrap.checkStoredCookies(updated.cookies, source.authUser, account.label)
                val sameOwner = account.email.isBlank() || checked.account.email.isBlank() ||
                    account.email.equals(checked.account.email, ignoreCase = true)
                if (checked.account.authUser == source.authUser && sameOwner) {
                    updated = updated.copy(cookies = checked.account.storedCookies,
                        expiresAtEpochMillis = checked.material.expiresAtEpochMillis, apiKey = checked.material.apiKey)
                    renewed = true
                } else failed = true
            } catch (failure: WindowsAccountBootstrapException) {
                if (failure.code == "ACCOUNT_VERIFICATION_REQUIRED") {
                    sessionTransactions.withLock {
                        if (maintenanceSourceIsCurrent(source)) state.updateAccount(account.id, account.revision) {
                            it.copy(verification = failure.message)
                        }
                    }
                    return counts.copy(failures = counts.failures + 1)
                }
                needsLogin = failure.code in setOf("ACCOUNT_LOGIN_REQUIRED", "ACCOUNT_COOKIES_INVALID")
                failed = true
            }
        }
        if (!commitMaintenance(source, updated, needsLogin)) return counts
        return counts.copy(
            rotationsSucceeded = counts.rotationsSucceeded + if (rotated) 1 else 0,
            cookiesChanged = counts.cookiesChanged + if (updated.cookies != source.cookies) 1 else 0,
            sessionsRenewed = counts.sessionsRenewed + if (renewed) 1 else 0,
            skippedNoSeed = counts.skippedNoSeed + if (rotation == WindowsCookieRotationResult.Skipped) 1 else 0,
            failures = counts.failures + if (failed) 1 else 0,
        )
    }

    private suspend fun commitMaintenance(
        source: WindowsSessionMaterialSnapshot, updated: WindowsSessionMaterialSnapshot, needsLogin: Boolean,
    ): Boolean = sessionTransactions.withLock {
        val id = source.accountId
        if (!maintenanceSourceIsCurrent(source)) return@withLock false

        val context = currentCoroutineContext()
        context.ensureActive()
        if (updated.cookies != source.cookies || needsLogin) {
            try {
                state.updateAccount(id, source.revision) { current ->
                    if (!canMaintain(current)) current else {
                        pendingRenewals[id] = updated
                        current.copy(storedCookies = updated.cookies, loginRequired = needsLogin)
                    }
                }
            } finally { pendingRenewals.remove(id, updated) }
            val current = state.account(id)
            return@withLock current?.revision == source.revision && current.storedCookies == updated.cookies &&
                current.loginRequired == needsLogin && materialStore.exportSnapshot(id, source.revision) == updated
        }
        if (updated == source) return@withLock true

        // Cookie values can be unchanged when only the session deadline or successful rotation time changes.
        // Save before publishing, with the same disk lock as other account and model updates.
        preferencesLock.withLock saveMaterial@ {
            val current = preferences ?: throw WindowsRuntimeException("Candidate preferences are unavailable")
            val saved = current.gateway.accounts.singleOrNull { it.id == id && it.revision == source.revision }
            if (saved == null || !canMaintain(saved)) return@saveMaterial false
            val refreshed = current.copy(materials = current.materials.map { material ->
                if (material.accountId == id) updated.stored() else material
            })
            context.ensureActive()
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { preferencesStore.save(refreshed) }
                materialStore.publishMaintenance(updated)
                preferences = refreshed
            }
            true
        }
    }

    /** Called after a successful mutation, outside the material lock, inside sessionTransactions. */
    internal suspend fun persistMaterialSnapshot(accountId: String, expectedRevision: String) {
        val context = currentCoroutineContext()
        state.update { snapshot ->
            context.ensureActive()
            val account = snapshot.accounts.singleOrNull { it.id == accountId && it.revision == expectedRevision }
                ?: throw WindowsRuntimeException("Account revision changed before material persistence")
            val material = materialStore.exportSnapshot(accountId, expectedRevision)
            val lostLogin = material.cookies != account.storedCookies &&
                !hasUpstreamLogin(material.cookies, material.authUser, maintenanceClock())
            snapshot.copy(accounts = snapshot.accounts.map { if (it.id == accountId)
                account.copy(authUser = material.authUser, storedCookies = material.cookies,
                    loginRequired = account.loginRequired || lostLogin) else it })
        }
        // Header-only changes need a save even when GatewayState's account values are equal.
        // All revision replacements take sessionTransactions; no state lock is acquired below.
        preferencesLock.withLock {
            context.ensureActive()
            val current = preferences ?: throw WindowsRuntimeException("Candidate preferences are unavailable")
            if (state.account(accountId)?.revision != expectedRevision ||
                current.gateway.accounts.none { it.id == accountId && it.revision == expectedRevision })
                throw WindowsRuntimeException("Account revision changed before material persistence")
            val material = materialStore.exportSnapshot(accountId, expectedRevision).stored()
            val updated = current.copy(materials = current.gateway.accounts.mapNotNull { account ->
                if (account.id == accountId) material else current.materials.firstOrNull { it.accountId == account.id }
            })
            if (updated != current) {
                withContext(Dispatchers.IO) { preferencesStore.save(updated) }
                preferences = updated
            }
        }
    }

    private suspend fun persistRegionGoogleError(error: GoogleNativeErrorDetails) = preferencesLock.withLock {
        val current = preferences ?: throw WindowsRuntimeException("Candidate preferences are unavailable")
        if (current.regionGoogleError == error) return@withLock
        val updated = current.copy(regionGoogleError = error)
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { preferencesStore.save(updated) }
            preferences = updated
        }
    }

    /** Clears only the local region block. It never contacts Google or retries a request. */
    suspend fun resumeRegionCalls(): Boolean {
        if (!started || closed) throw WindowsRuntimeException("Candidate runtime is not running")
        return upstream.resumeRegionCalls()
    }

    private suspend fun refreshDirectoryResult(id: String, allowDisabled: Boolean): com.gggateway.gateway.WindowsDirectoryRefreshResult =
        directoryRefreshOutcome?.invoke(id, allowDisabled)
            ?: directoryRefresh?.invoke(id, allowDisabled)?.let { com.gggateway.gateway.WindowsDirectoryRefreshResult(it) }
            ?: upstream.refreshDetailed(id, allowDisabled)

    /** All GatewayState saves take its own state lock before this preferences lock. */
    private suspend fun persist(snapshot: GatewayPreferences) = preferencesLock.withLock {
        // GatewayState publishes only after persistence succeeds, so rejection leaves both views unchanged.
        if (snapshot.config.saveCaptures)
            throw WindowsRuntimeException("Full response captures are disabled; generation records own retained output")
        val current = preferences ?: throw WindowsRuntimeException("Candidate preferences are unavailable")
        val accountRevisions = snapshot.accounts.associate { it.id to it.revision }
        val imports = pendingImports.values.filter { accountRevisions[it.account.id] == it.account.revision }
        val importedMaterials = imports.associateBy { it.account.id }
        val renewals = pendingRenewals.values.filter { material ->
            snapshot.accounts.any { it.id == material.accountId && it.revision == material.revision &&
                it.storedCookies == material.cookies }
        }
        val renewedMaterials = renewals.associateBy { it.accountId }
        val materials = snapshot.accounts.mapNotNull { account ->
            importedMaterials[account.id]?.material ?: renewedMaterials[account.id]?.stored() ?: if (materialStore.supportsAccount(account))
                materialStore.exportSnapshot(account.id, account.revision).stored()
            else current.materials.firstOrNull { it.accountId == account.id && it.revision == account.revision }
        }
        val updated = current.copy(gateway = snapshot, materials = materials,
            regionGoogleError = current.regionGoogleError.takeIf { snapshot.regionPause != null })
        withContext(Dispatchers.IO) { preferencesStore.save(updated) }
        for (imported in imports) register(imported.account, imported.material)
        renewals.forEach(materialStore::publishMaintenance)
        snapshot.accounts.filter(materialStore::supportsAccount).forEach { account ->
            materialStore.setStatus(account.id, account.revision, enabled = account.enabled)
        }
        preferences = updated
        imports.forEach { pendingImports.remove(it.account.id, it) }
        renewals.forEach { pendingRenewals.remove(it.accountId, it) }
    }

    private fun register(account: Account, material: WindowsStoredMaterial) {
        materialStore.register(account, material.expiresAtEpochMillis, account.storedCookies,
            material.userAgent, material.apiKey, material.templateHeaders, lastCookieRotationAt = material.lastCookieRotationAt)
    }

    private fun WindowsSessionMaterialSnapshot.stored() = WindowsStoredMaterial(accountId, revision,
        expiresAtEpochMillis, userAgent, apiKey, templateHeaders, lastCookieRotationAt)

    suspend fun close(): Unit = lifecycle.withLock {
        if (closed) return@withLock
        closed = true
        started = false
        withContext(NonCancellable) { closeOwned() }
    }

    private suspend fun closeOwned() {
        try {
            closeRuntimeResources()
        } finally {
            // Closing the channel releases the lock. Keep the lock file so all contenders use the same file.
            withContext(Dispatchers.IO) {
                ownedDataLock?.let { runCatching { it.channel().close() } }
                ownedDataLock = null
            }
        }
    }

    private suspend fun closeRuntimeResources() {
        modelMaintenance?.cancelAndJoin()
        modelMaintenance = null
        ownedMaintenance?.cancelAndJoin()
        ownedMaintenance = null
        ownedGateway?.let { runCatching { it.stop() } }
        ownedGateway = null
        ownedHooks?.let { runCatching { it.close() } }
        ownedHooks = null
        withContext(Dispatchers.IO) {
            ownedChannels?.let { runCatching { it.close() } }
            ownedChannels = null
            ownedClient?.http?.let { http ->
                http.dispatcher.cancelAll()
                http.connectionPool.evictAll()
                http.dispatcher.executorService.shutdownNow()
            }
            ownedClient = null
            ownedNetworkHttp?.let { http ->
                http.dispatcher.cancelAll()
                http.connectionPool.evictAll()
                http.dispatcher.executorService.shutdownNow()
            }
            ownedNetworkHttp = null
        }
        ownedScope?.coroutineContext?.job?.cancelAndJoin()
        ownedScope = null
    }

    override fun toString(): String = "WindowsRuntime(redacted)"
}
