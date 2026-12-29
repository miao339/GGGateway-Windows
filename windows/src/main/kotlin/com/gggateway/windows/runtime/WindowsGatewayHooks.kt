package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import com.gggateway.windows.signing.WindowsSignerSessionException
import io.ktor.http.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.coroutines.CoroutineContext

// The first accepted upstream call is recorded immediately after successful HTTP headers.
internal fun InvocationRecord.responseDelay(): Long? = quotaAttempts.orEmpty()
    .firstOrNull { it.countedCall && it.startedAt != null }?.startedAt
    ?.let { (it - startedAt).coerceAtLeast(0) }

private fun InvocationRecord.resultTiming(duration: Long) =
    WindowsResultTiming(duration, ttftMs, responseMs = responseDelay())

private const val MAX_LOCAL_API_KEY_LENGTH = 1024
internal const val MANUAL_STOP_REASON = "用户已停止上游生成。"
internal class ManualGenerationStop : CancellationException(MANUAL_STOP_REASON)
private const val MAX_LOCAL_API_KEY_BODY_BYTES = 8192

private fun loopbackHttpOrigins(port: Int): Set<String> {
    val suffix = if (port == 80) "" else ":$port"
    return setOf("http://127.0.0.1$suffix", "http://localhost$suffix", "http://[::1]$suffix")
}

/** Narrow Windows host seam; the vendored core remains unchanged on disk. */
interface WindowsGatewayHooks {
    fun enterWrite(): Boolean = true
    fun leaveWrite() {}
    suspend fun route(call: ApplicationCall): Boolean
    fun modelList(protocol: ApiProtocol, query: Map<String, String>): JsonElement? = null
    suspend fun tryReplay(call: ApplicationCall, protocol: ApiProtocol, request: JsonObject,
        requestedModel: String, stream: Boolean, jsonArray: Boolean): Boolean = false
    fun start() {}
    fun close() {}
    suspend fun begin(id: String, protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): CoroutineContext
    suspend fun finish(record: InvocationRecord, code: Int, error: String?)
}

internal interface WindowsUpstreamDiagnosticHook {
    suspend fun recordUpstreamDiagnostic(operation: WindowsDiagnosticOperation, httpStatus: Int?, rawResponse: String?, localNote: String)
    suspend fun recordAccountPage(httpStatus: Int?, googleError: GoogleNativeErrorDetails?, note: String)
}

internal class WindowsManagementHooks(
    private val runtime: WindowsRuntime,
    root: Path,
    private val portableHome: Path? = null,
    private val requestRestart: () -> Unit = {},
) : WindowsGatewayHooks, WindowsUpstreamDiagnosticHook {
    internal val store = WindowsResultStore(root.resolve("results"))
    private val scoring = lazy {
        val config = runtime.config
        WindowsDecisionChannel(resolveOutboundProxy(config.resolvedProxyMode(), config.proxyUrl).proxy)
    }
    private val replay = WindowsReplayLedger(store::requireReplayable)
    private val armedReplay = WindowsArmedReplay(store::read, store::requireArmedReplayable)
    private data class ActiveGeneration(val writer: WindowsResultStore.Writer,
        val job: Job, val stopKey: String = java.util.UUID.randomUUID().toString(), val stopping: Boolean = false,
        val phase: String? = null, val thoughtsAtTransition: Long = 0, val control: String? = null,
        val round: Int = 1, val roundStart: Long? = null)
    private val active = MutableStateFlow<Map<String, ActiveGeneration>>(emptyMap())
    private val progressWaiters = Semaphore(16)
    private val progressCursor = Regex("[0-9a-f]{64}")
    private val json = Json { ignoreUnknownKeys = false }

    private val updates = lazy {
        val home = portableHome?.let { PortableUpdates.portableHome(it, runtime.config.port) }
        PortableUpdates(home, home?.let(PortableFiles::readVersion).orEmpty(), source = {
            val config = runtime.config
            GitHubReleases(resolveOutboundProxy(config.resolvedProxyMode(), config.proxyUrl).proxy)
        }, busy = {
            val state = armedReplay.progress.value
            active.value.isNotEmpty() || state["state"].text == "armed" || state["sending"].items.isNotEmpty()
        }, restart = requestRestart, rolledBack = System.getProperty("gggateway.updated") == "rollback")
    }

    override fun enterWrite() = updates.value.enter()
    override fun leaveWrite() = updates.value.leave()
    override fun start() { store.startMaintenance() }

    override fun close() {
        if (updates.isInitialized()) updates.value.close()
        if (scoring.isInitialized()) scoring.value.close()
        armedReplay.cancel()
        store.close()
    }

    override suspend fun recordUpstreamDiagnostic(operation: WindowsDiagnosticOperation, httpStatus: Int?, rawResponse: String?, localNote: String) {
        withContext(Dispatchers.IO) { store.diagnostics.save(operation, httpStatus, rawResponse, localNote) }
    }

    override suspend fun recordAccountPage(httpStatus: Int?, googleError: GoogleNativeErrorDetails?, note: String) {
        withContext(Dispatchers.IO) { store.diagnostics.save(WindowsDiagnosticOperation.AccountPage, httpStatus, null, note, googleError) }
    }

    override fun modelList(protocol: ApiProtocol, query: Map<String, String>): JsonElement =
        runtime.clientModelList(protocol, query)

    override suspend fun tryReplay(call: ApplicationCall, protocol: ApiProtocol, request: JsonObject,
        requestedModel: String, stream: Boolean, jsonArray: Boolean): Boolean =
        armedReplay.deliver(call, protocol, request, requestedModel, stream, jsonArray, runtime.gateway.windowsReplaySignatures)

    override suspend fun begin(id: String, protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): CoroutineContext {
        // An unrecognized replay marker can never escape as an ordinary model request.
        if (request.containsKey("ggw_replay")) throw GatewayFailure(409, "请使用指定结果取回入口；未请求上游。")
        val writer = withContext(Dispatchers.IO) { store.begin(id, protocol, request, spec) }
        val generation = ActiveGeneration(writer, currentCoroutineContext().job)
        active.update { current -> check(id !in current); current + (id to generation) }
        return WindowsGenerationObservation(object : WindowsGenerationObserver by writer {
            override fun continuing(round: Int) {
                val now = System.currentTimeMillis()
                active.update { current ->
                    val previous = current[id] ?: return@update current
                    if (round <= previous.round) current else current + (id to previous.copy(
                        round = round, roundStart = now, phase = "continuing"))
                }
            }

            override fun thinkingControl(control: String) {
                writer.thinkingControl(control)
                active.update { current ->
                    val previous = current[id] ?: return@update current
                    if (previous.control == control) current else current + (id to previous.copy(control = control))
                }
            }

            override suspend fun chunk(original: GenerationChunk) {
                writer.chunk(original)
                // Usage is cumulative. Prefer the last content part, even when thought tokens remain positive.
                val part = original.parts.lastOrNull {
                    !it["text"].text.isNullOrEmpty() || it["functionCall"].present != null ||
                        it["inlineData"].present != null || it["fileData"].present != null ||
                        it["executableCode"].present != null || it["codeExecutionResult"].present != null
                }
                val thoughts = original.usage?.thoughts ?: 0L
                val phase = when {
                    part != null -> if (part["thought"].boolean == true) "thinking" else "generating"
                    (original.usage?.output ?: 0L) > 0 -> "generating"
                    thoughts > 0 -> "thinking"
                    else -> return
                }
                // Publish transitions immediately. Regular token updates use the existing throttled trace.
                active.update { current ->
                    val previous = current[id] ?: return@update current
                    if (previous.phase == phase || (part == null && previous.phase == "generating")) current
                    else current + (id to previous.copy(phase = phase,
                        thoughtsAtTransition = maxOf(previous.thoughtsAtTransition, thoughts)))
                }
            }
        })
    }

    override suspend fun finish(record: InvocationRecord, code: Int, error: String?) {
        val id = record.id
        val writer = active.value[id]?.writer ?: return
        try {
            val timing = record.durationMs?.let { record.resultTiming(it) }
            val result = withContext(Dispatchers.IO) { writer.finish(record.status, code, error, timing) }
            if (record.status == InvocationStatus.SUCCESS && !result.complete)
                runtime.logs.log("Archive", "生成已交付，但完整本地保存失败；记录已标为不可取回。", LogLevel.ERROR)
        }
        catch (_: Exception) { runtime.logs.log("Archive", "完整结果保存失败，此条不能作为完整缓存取回。", LogLevel.ERROR) }
        finally { active.update { it - id } }
    }

    // Use a per-generation key, never the model, list position, or an account-wide cancel.
    private fun stopGeneration(input: JsonObject): JsonObject {
        val key = input["key"].text ?: throw GatewayFailure(400, "缺少停止标记。")
        while (true) {
            val before = active.value
            val (id, entry) = before.entries.firstOrNull { it.value.stopKey == key }
                ?: throw GatewayFailure(409, "该请求已结束或已变化。")
            if (entry.stopping) return buildJsonObject { put("stopping", true) }
            if (!entry.job.isActive || runtime.records.visible.value[id]?.status != InvocationStatus.ACTIVE)
                throw GatewayFailure(409, "该请求已经结束。")
            if (!active.compareAndSet(before, before + (id to entry.copy(stopping = true)))) continue
            entry.job.cancel(ManualGenerationStop())
            return buildJsonObject { put("stopping", true) }
        }
    }

    override suspend fun route(call: ApplicationCall): Boolean {
        val path = call.request.path()
        val decision = path.trimEnd('/') in setOf("/v1beta/decisions", "/v1/decisions")
        if (!decision && path != "/" && path != "/health" && !path.startsWith("/__ggw/")) return false
        try {
            val config = runtime.config
            val host = call.request.headers[HttpHeaders.Host].orEmpty().lowercase()
            if (!call.isDirectLoopback() ||
                host !in setOf("127.0.0.1:${config.port}", "localhost:${config.port}", "[::1]:${config.port}"))
                throw GatewayFailure(403, "管理入口仅接受本机地址。")
            val origin = call.request.headers[HttpHeaders.Origin]
            val ownOrigins = loopbackHttpOrigins(config.port)
            val monitor = path == "/__ggw/tavern-monitor" || path == "/__ggw/tavern-monitor/replay" || path == "/__ggw/tavern-monitor/stop"
            val pairedPort = if (monitor || decision) runtime.monitorPort else runtime.replayTavernPort
            val allowedOrigins = ownOrigins + pairedPort?.let(::loopbackHttpOrigins).orEmpty()
            if (origin != null && origin !in allowedOrigins) throw GatewayFailure(403, "此网页来源不允许访问本地结果。")
            if (origin != null) {
                call.response.header(HttpHeaders.AccessControlAllowOrigin, origin)
                call.response.header(HttpHeaders.Vary, "Origin")
                call.response.header(HttpHeaders.AccessControlAllowHeaders, if (decision) "Content-Type, x-goog-api-key, Authorization"
                    else "Authorization, Content-Type, X-GGW-Management")
                call.response.header(HttpHeaders.AccessControlAllowMethods, if (decision) "POST, OPTIONS" else "GET, POST, OPTIONS")
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.response.header("X-Content-Type-Options", "nosniff")
            if (call.request.httpMethod == HttpMethod.Options) {
                call.respondText("", status = HttpStatusCode.NoContent); return true
            }
            if (decision) {
                if (call.request.httpMethod != HttpMethod.Post) throw GatewayFailure(405, "评分仅支持 POST。")
                if (!call.request.contentType().match(ContentType.Application.Json) || call.request.queryParameters.names().isNotEmpty())
                    throw GatewayFailure(400, "评分只接受 JSON，请通过 x-goog-api-key 请求头提供 Gemini API Key。")
                val localKey = runtime.state.snapshot.config.apiKey
                if (localKey.isNotEmpty() && !LocalApiKey.matches(localKey,
                        call.request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)))
                    throw GatewayFailure(401, "网关已启用本地鉴权。请另用 Authorization 提供本地 Key，或在数据库直连 Google 官方评分地址。")
                val key = WindowsDecisionChannel.key(call.request.headers.getAll("x-goog-api-key")?.singleOrNull(), localKey)
                val payload = withTimeoutOrNull(15_000) { body(call, 4 * 1024 * 1024, checkDepth = true) }
                    ?: throw GatewayFailure(408, "读取评分请求超时。")
                send(call, scoring.value.score(key, payload))
                return true
            }
            if (path == "/health") { send(call, buildJsonObject { put("ok", true); put("candidate", true) }); return true }
            // The configured Tavern receives redacted status and scoped single-request actions.
            if (monitor) {
                fun allowed() = origin != null && origin !in ownOrigins &&
                    origin in runtime.monitorPort?.let(::loopbackHttpOrigins).orEmpty()
                if (!allowed()) throw GatewayFailure(403, "仅限已配置的本机酒馆。")
                if (path.endsWith("/replay") || path.endsWith("/stop")) {
                    if (call.request.httpMethod != HttpMethod.Post ||
                        !call.request.contentType().match(ContentType.Application.Json))
                        throw GatewayFailure(403, "仅接受酒馆的 JSON 操作。")
                    val action = body(call, 512)
                    if (!allowed()) throw GatewayFailure(403, "酒馆端口已变更。")
                    if (path.endsWith("/stop")) {
                        send(call, stopGeneration(action))
                        return true
                    }
                    withContext(Dispatchers.IO) { tavernReplay(action) }
                    send(call, tavernMonitor(null))
                    return true
                }
                if (call.request.httpMethod != HttpMethod.Get)
                    throw GatewayFailure(403, "仅允许已配置的本机酒馆读取生成状态。")
                val data = tavernMonitor(call.request.queryParameters["after"])
                if (!allowed()) throw GatewayFailure(403, "酒馆端口已变更。")
                send(call, data)
                return true
            }
            if (path == "/" && call.request.httpMethod == HttpMethod.Get) {
                // A cross-site iframe cannot turn the management page into a credential oracle.
                call.response.header("X-Frame-Options", "DENY")
                call.response.header("Referrer-Policy", "no-referrer")
                val page = javaClass.getResourceAsStream("/windows-management.html")?.use { it.readBytes().toString(Charsets.UTF_8) }
                    ?: throw GatewayFailure(503, "管理页面尚未打包。")
                call.respondText(page, ContentType.Text.Html); return true
            }
            val apiKey = runtime.state.snapshot.config.apiKey
            val token = call.request.headers[HttpHeaders.Authorization]?.removePrefix("Bearer ")
            val bearer = apiKey.isNotEmpty() && LocalApiKey.matches(apiKey, token)
            val fetchSite = call.request.headers["Sec-Fetch-Site"]?.lowercase()
            val management = call.request.headers["X-GGW-Management"] == "1" &&
                (origin == null || origin in ownOrigins) && fetchSite !in setOf("cross-site", "same-site")
            if (!management && !bearer) throw GatewayFailure(401, "需要本地管理页面或正确的 API Key。")
            when {
                path == "/__ggw/status" && call.request.httpMethod == HttpMethod.Get -> send(call, status())
                path == "/__ggw/update" && call.request.httpMethod == HttpMethod.Get && management ->
                    send(call, updates.value.status())
                path in setOf("/__ggw/update/check", "/__ggw/update/install") && management -> {
                    if (origin !in ownOrigins || call.request.httpMethod != HttpMethod.Post ||
                        !call.request.contentType().match(ContentType.Application.Json) || call.request.queryParameters.names().isNotEmpty())
                        throw GatewayFailure(403, "请从本机管理页操作更新。")
                    val input = body(call, 512)
                    if (path.endsWith("/check")) {
                        if (input.isNotEmpty() && input != buildJsonObject { put("manual", true) })
                            throw GatewayFailure(400, "检查参数无效。")
                        send(call, updates.value.check(input.isNotEmpty()))
                    } else {
                        if (input.keys != setOf("version")) throw GatewayFailure(400, "请选择正式版本。")
                        send(call, updates.value.install(input["version"].text.orEmpty()))
                    }
                }
                path == "/__ggw/balance" && call.request.httpMethod == HttpMethod.Get && management ->
                    send(call, WindowsLocalBalance.snapshot(runtime, store))
                path == "/__ggw/region/resume" && call.request.httpMethod == HttpMethod.Post && management -> {
                    if (active.value.isNotEmpty()) throw GatewayFailure(409, "还有生成请求正在运行；结束后再恢复调用。")
                    val resumed = runtime.resumeRegionCalls()
                    send(call, buildJsonObject { put("resumed", resumed); put("networkRequestSent", false) })
                }
                path == "/__ggw/progress/stop" && call.request.httpMethod == HttpMethod.Post && management ->
                    send(call, stopGeneration(body(call, 512)))
                path == "/__ggw/progress" && call.request.httpMethod == HttpMethod.Get && management ->
                    send(call, progress(call.request.queryParameters["after"]))
                path == "/__ggw/replay/arm" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val body = body(call)
                    val selected = withContext(Dispatchers.IO) {
                        armedReplay.arm(body["resultId"].text.orEmpty(), body["kinds"], body["partialText"].boolean == true)
                    }
                    send(call, selected)
                }
                path == "/__ggw/replay/cancel" && call.request.httpMethod == HttpMethod.Post && management ->
                    send(call, armedReplay.cancel())
                path == "/__ggw/models/refresh" && call.request.httpMethod == HttpMethod.Post && management ->
                    send(call, runtime.refreshModels())
                path == "/__ggw/models" && call.request.httpMethod == HttpMethod.Get && management ->
                    send(call, runtime.modelManagement())
                path == "/__ggw/models" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val selected = body(call)["selected"] as? JsonArray
                        ?: throw GatewayFailure(400, "请选择要显示的基础模型。")
                    val ids = selected.map { value ->
                        val id = value as? JsonPrimitive
                        if (id == null || !id.isString) throw GatewayFailure(400, "模型编号必须是文本。")
                        id.content
                    }
                    runtime.saveVisibleModels(ids)
                    send(call, buildJsonObject { put("saved", true) })
                }
                path == "/__ggw/connection" && call.request.httpMethod == HttpMethod.Get && management -> send(call, buildJsonObject {
                    put("baseUrl", "http://127.0.0.1:${config.port}/v1")
                    put("apiKey", apiKey)
                    put("keyRequired", apiKey.isNotEmpty())
                })
                path == "/__ggw/connection/monitor-port" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val value = body(call, 1024)["port"]
                    val port = if (value == JsonNull) null else
                        (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                            ?: throw GatewayFailure(400, "请填写有效的酒馆端口。")
                    runtime.saveMonitorPort(port)
                    send(call, buildJsonObject { put("port", port) })
                }
                path == "/__ggw/connection/replay-port" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val value = body(call, 1024)["port"]
                    val port = if (value == JsonNull) null else
                        (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 1..65_535 }
                            ?: throw GatewayFailure(400, "酒馆端口须为 1 到 65535 的整数，留空可关闭扩展访问。")
                    runtime.saveReplayTavernPort(port)
                    send(call, buildJsonObject { put("port", port) })
                }
                path == "/__ggw/connection/key" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val value = body(call, MAX_LOCAL_API_KEY_BODY_BYTES)["apiKey"] as? JsonPrimitive
                    if (value == null || !value.isString) throw GatewayFailure(400, "API Key 必须是文本。")
                    val nextKey = value.content.trim()
                    if (nextKey.length > MAX_LOCAL_API_KEY_LENGTH || (nextKey.isNotEmpty() && !LocalApiKey.valid(nextKey)))
                        throw GatewayFailure(400, "API Key 最多 ${MAX_LOCAL_API_KEY_LENGTH} 个字符，可用英文字母、数字和英文符号。")
                    runtime.state.update { current -> current.copy(config = current.config.copy(apiKey = nextKey)) }
                    send(call, buildJsonObject {
                        put("saved", true)
                        put("keyRequired", nextKey.isNotEmpty())
                    })
                }
                path == "/__ggw/results" && call.request.httpMethod == HttpMethod.Get -> {
                    val pageValue = call.request.queryParameters["page"]
                    val page = pageValue?.toIntOrNull()
                    if (pageValue != null && (page == null || page < 1)) throw GatewayFailure(400, "页码须为正整数。")
                    val models = call.request.queryParameters.getAll("model").orEmpty().toSet()
                    if (models.any { it.isBlank() }) throw GatewayFailure(400, "筛选型号不能为空。")
                    val value = withContext(Dispatchers.IO) {
                        if (page != null || models.isNotEmpty()) store.page(page ?: 1, models) else JsonArray(store.list())
                    }
                    val measured = if (value is JsonArray) JsonArray(value.map { resultMeasurements(it.jsonObject) })
                        else JsonObject(value.jsonObject + ("records" to JsonArray(value["records"].items.map { resultMeasurements(it.jsonObject) })))
                    send(call, measured)
                }
                path == "/__ggw/results/clear" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val cleared = withContext(Dispatchers.IO) { store.clearAll() }
                    // A pending replay must fail locally if cleared, rather than falling through to generation.
                    send(call, cleared)
                }
                path == "/__ggw/diagnostics" && call.request.httpMethod == HttpMethod.Get && management -> {
                    val pageValue = call.request.queryParameters["page"]
                    val page = pageValue?.toIntOrNull()
                    if (pageValue != null && (page == null || page < 1)) throw GatewayFailure(400, "页码须为正整数。")
                    send(call, store.diagnostics.page(page ?: 1))
                }
                path.startsWith("/__ggw/diagnostics/") && call.request.httpMethod == HttpMethod.Get && management -> {
                    val id = path.removePrefix("/__ggw/diagnostics/")
                    send(call, store.diagnostics.detail(id))
                }
                path.startsWith("/__ggw/results/") && call.request.httpMethod == HttpMethod.Get -> {
                    val tail = path.removePrefix("/__ggw/results/")
                    val exported = tail.endsWith("/export")
                    val id = tail.removeSuffix("/export")
                    val value = withContext(Dispatchers.IO) { val record = store.read(id); if (exported) store.export(record) else store.detail(record) }
                    send(call, if (exported) value else resultMeasurements(value))
                }
                path == "/__ggw/accounts/import" && call.request.httpMethod == HttpMethod.Post && management -> {
                    val body = body(call)
                    val added = runtime.importAccount(body["cookieText"].text.orEmpty(), body["label"].text ?: "账号",
                        body["authUser"].integer ?: 0)
                    send(call, buildJsonObject {
                        put("id", added.id); put("tier", added.tier.label); put("directoryLoaded", added.directoryLoaded)
                        if (!added.directoryLoaded) {
                            put("localNote", "账号已保存，模型目录尚未更新。" + added.directory.message.orEmpty())
                            added.directory.googleError?.let { put("googleError", it.toJson()) }
                        }
                    })
                }
                path.startsWith("/__ggw/accounts/") && path.endsWith("/email") && call.request.httpMethod == HttpMethod.Get && management -> {
                    val id = path.removePrefix("/__ggw/accounts/").removeSuffix("/email")
                    send(call, buildJsonObject { put("email", runtime.accountEmail(id)) })
                }
                path.startsWith("/__ggw/accounts/") && path.endsWith("/enabled") && call.request.httpMethod == HttpMethod.Post && management -> {
                    val id = path.removePrefix("/__ggw/accounts/").removeSuffix("/enabled")
                    val enabled = (body(call)["enabled"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                        ?: throw GatewayFailure(400, "启用状态必须是布尔值。")
                    runtime.setAccountEnabled(id, enabled)
                    val updated = runtime.state.account(id)
                    send(call, buildJsonObject {
                        put("enabled", enabled)
                        put("available", updated != null && accountAvailable(updated, runtime.materialStore.isExpired(id)))
                    })
                }
                path.startsWith("/__ggw/accounts/") && path.endsWith("/clear-cooldown") && call.request.httpMethod == HttpMethod.Post && management -> {
                    val id = path.removePrefix("/__ggw/accounts/").removeSuffix("/clear-cooldown")
                    val payload = body(call, 4096)
                    val model = payload["model"].text ?: throw GatewayFailure(400, "缺少冷却模型。")
                    val until = payload["until"].long ?: throw GatewayFailure(400, "缺少冷却截止时间。")
                    runtime.clearCooldown(id, model, until)
                    send(call, buildJsonObject { put("cleared", true) })
                }
                path.startsWith("/__ggw/accounts/") && path.endsWith("/delete") && call.request.httpMethod == HttpMethod.Post && management -> {
                    val id = path.removePrefix("/__ggw/accounts/").removeSuffix("/delete")
                    runtime.removeAccount(id)
                    send(call, buildJsonObject { put("deleted", true) })
                }
                path.startsWith("/__ggw/accounts/") && path.endsWith("/refresh") && call.request.httpMethod == HttpMethod.Post && management -> {
                    val id = path.removePrefix("/__ggw/accounts/").removeSuffix("/refresh")
                    if (runtime.state.account(id) == null) throw GatewayFailure(404, "账号不存在。")
                    val refreshed = runtime.refreshAccount(id, verificationCompleted = call.request.queryParameters["verified"] == "1")
                    if (!refreshed) throw GatewayFailure(502, "账号会话已重新检查，但套餐或模型目录刷新失败；没有调用模型。")
                    send(call, buildJsonObject {
                        put("refreshed", refreshed)
                        put("verificationRequired", runtime.state.account(id)?.verification != null)
                    })
                }
                path == "/__ggw/replay/prepare" && call.request.httpMethod == HttpMethod.Post && bearer -> {
                    val body = body(call)
                    val record = withContext(Dispatchers.IO) { store.read(body["resultId"].text.orEmpty()) }
                    val request = body["request"] as? JsonObject ?: throw GatewayFailure(400, "缺少本次请求。")
                    val scope = body["scope"] as? JsonObject ?: throw GatewayFailure(400, "缺少聊天回合。")
                    val ticket = replay.prepare(record, body["operationId"].text.orEmpty(), scope, request, body["purpose"].text ?: "regenerate")
                    send(call, buildJsonObject { put("ticket", ticket) })
                }
                path == "/__ggw/replay" && call.request.httpMethod == HttpMethod.Post && bearer -> deliverReplay(call, body(call))
                else -> throw GatewayFailure(404, "不支持的管理操作。")
            }
        } catch (failure: GatewayFailure) {
            if (!call.response.isCommitted) send(call, buildJsonObject { put("error", buildJsonObject { put("message", failure.message) }) }, failure.status)
        } catch (failure: WindowsAccountBootstrapException) {
            if (!call.response.isCommitted) send(call, buildJsonObject { put("error", buildJsonObject {
                put("code", failure.code); put("message", failure.message)
                failure.googleError?.let { put("googleError", it.toJson()) }
            }) }, failure.status)
        } catch (failure: WindowsPreferencesException) {
            if (!call.response.isCommitted) send(call, buildJsonObject { put("error", buildJsonObject {
                put("code", "LOCAL_PREFERENCES_SAVE_FAILED"); put("message", "本地账号配置无法读取或保存，请检查文件占用、目录权限和可用空间。")
            }) }, 500)
        } catch (failure: WindowsSignerSessionException) {
            if (!call.response.isCommitted) send(call, buildJsonObject { put("error", buildJsonObject {
                put("code", "ACCOUNT_SESSION_CHANGED"); put("message", "账号会话材料已变化或不可用，请刷新页面确认当前账号。")
            }) }, 409)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (!call.response.isCommitted) send(call, buildJsonObject { put("error", buildJsonObject { put("message", "本地操作失败，未自动发起或重发模型请求。") }) }, 400)
        }
        return true
    }

    private fun accountAvailable(account: Account, expired: Boolean?): Boolean =
        account.available && runtime.signer.supportsAccount(account) && !runtime.signer.isEditing(account.id) && expired == false

    private fun status(): JsonObject = buildJsonObject {
        put("phase", runtime.gateway.phase.value.name)
        put("baseUrl", "http://127.0.0.1:${runtime.config.port}/v1"); put("proxyUrl", runtime.config.proxyUrl)
        put("replayTavernPort", runtime.replayTavernPort)
        put("monitorPort", runtime.monitorPort)
        put("active", active.value.size)
        put("recordsVersion", store.version)
        put("diagnosticsVersion", store.version)
        put("routing", runtime.state.snapshot.config.routing.name)
        val accountMaintenance = runtime.accountMaintenance
        put("accountMaintenance", buildJsonObject {
            put("enabled", accountMaintenance.enabled); put("running", accountMaintenance.running)
            put("cycles", accountMaintenance.cycles); put("rotationsSucceeded", accountMaintenance.rotationsSucceeded)
            put("cookiesChanged", accountMaintenance.cookiesChanged); put("sessionsRenewed", accountMaintenance.sessionsRenewed)
            put("skippedNoSeed", accountMaintenance.skippedNoSeed); put("failures", accountMaintenance.failures)
        })
        put("replay", armedReplay.status())
        val regionPause = runtime.state.snapshot.regionPause
        if (regionPause == null) put("regionPaused", false) else {
            put("regionPaused", true)
            put("regionPause", regionPause)
            runtime.regionGoogleErrorForManagement()?.let { put("regionGoogleError", it.copy(source = "previous").toJson()) }
        }
        val now = System.currentTimeMillis()
        put("accounts", JsonArray(runtime.state.snapshot.accounts.map { account -> buildJsonObject {
            put("id", account.id); put("label", account.label); put("tier", account.tier.label)
            val expired = runtime.materialStore.isExpired(account.id)
            put("enabled", account.enabled)
            put("available", accountAvailable(account, expired))
            put("editing", runtime.signer.isEditing(account.id))
            put("loginRequired", account.loginRequired)
            if (runtime.upstream.generationAuthFailed(account)) put("generationAuthFailed", true)
            if (account.enabled && account.signedIn && account.available && !runtime.signer.isEditing(account.id) &&
                runtime.signer.supportsAccount(account) && regionPause == null) {
                put("rotationReadiness", rotationReadiness(account.storedCookies, now))
            }
            put("verificationRequired", account.verification != null)
            put("cooldowns", buildJsonArray {
                for ((model, cooldown) in account.cooldowns) if (cooldown.until > now) add(buildJsonObject {
                    put("model", model); put("until", cooldown.until); put("reason", cooldown.reason)
                })
            })
            put("expired", expired?.let(::JsonPrimitive) ?: JsonNull)
        } }))
        put("limitations", JsonArray(listOf("真实签名、原版预设和酒馆取回仍待实际验收。",
            "原始工具参数若由上游整份返回，将如实整份交付。").map(::JsonPrimitive)))
    }

    private suspend fun resultMeasurements(summary: JsonObject): JsonObject {
        if (summary["responseMs"].long != null) return summary
        val id = summary["id"].text ?: return summary
        val trace = runCatching { runtime.records.detail(id) }.getOrNull() ?: return summary
        if (trace.status == InvocationStatus.ACTIVE) return summary
        val duration = trace.durationMs ?: return summary
        return WindowsResultStore.withTiming(summary, trace.resultTiming(duration))
    }

    /** Only measurements and delivery metadata leave this view; prompt and result bodies stay in the archive. */
    private fun progressSnapshot(requests: Map<String, ActiveGeneration>, traces: Map<String, InvocationRecord>, version: String, replayState: JsonObject): JsonObject {
        val ids = requests.keys
        val rows = ids.mapNotNull(traces::get).sortedWith(compareByDescending<InvocationRecord> { it.startedAt }.thenBy { it.id })
            .take(32).map { record -> buildJsonObject {
                put("id", record.id)
                put("model", record.model)
                put("startedAt", record.startedAt)
                val saving = record.status != InvocationStatus.ACTIVE
                val state = requests.getValue(record.id)
                if (!saving && !state.stopping && state.job.isActive) put("stopKey", state.stopKey)
                put("thinkingControl", state.control ?: "PENDING")
                if (state.round > 1) {
                    put("round", state.round)
                    state.roundStart?.let { put("roundStart", it) }
                }
                val delay = record.responseDelay() ?: record.ttftMs
                val count = record.outputTotal
                if (delay != null) put("averageStart", record.startedAt + delay)
                if (count != null && count > 0) put("generatedTokens", count)
                record.generationEndMs?.let { put("lastGrowth", record.startedAt + it) }
                val thoughts = maxOf(record.thinkingTokens, state.thoughtsAtTransition)
                put("phase", when {
                    saving -> "saving"
                    state.stopping -> "stopping"
                    state.phase != null -> state.phase
                    (record.outputTokens ?: 0L) > 0 -> "generating"
                    thoughts > 0 -> "thinking"
                    record.ttftMs != null -> "generating"
                    else -> "waiting"
                })
                record.durationMs?.let { put("durationMs", it) }
                record.ttftMs?.let { put("firstOutputMs", it) }
                record.totalTokens?.takeIf { it >= 0 }?.let { put("totalTokens", it) }
                thoughts.takeIf { it > 0 }?.let { put("thoughtTokens", it) }
                if (saving && count != null && count > 0 && delay != null) {
                    record.durationMs?.takeIf { it > delay }?.let {
                        put("tokensPerSecond", count * 1000.0 / (it - delay)); put("rateKind", "average")
                    }
                }
            } }
        val payload = buildJsonObject {
            put("recordsVersion", version)
            put("active", ids.size)
            put("requests", JsonArray(rows))
            put("replay", replayState)
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(payload.toString().toByteArray(Charsets.UTF_8))
        return JsonObject(payload + ("cursor" to JsonPrimitive(HexFormat.of().formatHex(hash))))
    }

    private val actionSalt = java.util.UUID.randomUUID().toString()
    private fun actionKey(id: String, revision: Long): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest("$actionSalt/$id/$revision".toByteArray()))

    private fun tavernReplay(input: JsonObject) {
        val current = armedReplay.progress.value
        val revision = current["revision"].long ?: throw GatewayFailure(409, "状态已改变。")
        val key = input["key"].text ?: throw GatewayFailure(400, "缺少回放标记。")
        if (input["action"].text == "cancel") {
            val delivery = current["deliveryId"].text ?: throw GatewayFailure(409, "没有等待中的回放。")
            if (actionKey(delivery, revision) != key) throw GatewayFailure(409, "回放已变更。")
            armedReplay.cancel(delivery)
            return
        }
        val row = store.recentMeasurements().firstOrNull { actionKey(it.getValue("id").jsonPrimitive.content, revision) == key }
            ?: throw GatewayFailure(409, "记录已变化，请重新选择。")
        val partial = row["partialReplayable"].boolean == true
        if (input["action"].text != (if (partial) "partial" else "arm") || (!partial && row["complete"].boolean != true))
            throw GatewayFailure(409, "当前记录不可按此方式回放。")
        armedReplay.arm(row.getValue("id").jsonPrimitive.content, null,
            partial, idleRevision = revision)
    }

    @Volatile private var measuredRecent: Pair<String, List<JsonObject>>? = null
    private suspend fun tavernMonitor(after: String?): JsonObject {
        val live = progress(after)
        val version = store.version
        val saved = measuredRecent?.takeIf { it.first == version }?.second ?: withContext(Dispatchers.IO) {
            store.recentMeasurements().map { resultMeasurements(it) }
        }.also { measuredRecent = version to it }
        val savedIds = saved.mapNotNull { it["id"].text }.toSet()
        val fields = setOf("model", "startedAt", "phase", "tokensPerSecond", "firstOutputMs", "thoughtTokens",
            "thinkingControl", "round", "roundStart", "averageStart", "generatedTokens", "lastGrowth", "stopKey")
        val running = live["requests"].items.filterNot { it["id"].text in savedIds }
        return buildJsonObject {
            put("cursor", live.getValue("cursor"))
            put("active", maxOf(running.size, (live["active"].integer ?: 0) - (live["requests"].items.size - running.size)))
            put("requests", JsonArray(running.map { row -> JsonObject(row.jsonObject.filterKeys { it in fields }) }))
            val replay = live["replay"]
            val revision = replay["revision"].long ?: -1L
            val pending = replay["state"].text == "armed"
            val busy = replay["sending"].items.isNotEmpty()
            if (busy) put("replaying", true)
            if (pending) put("pending", buildJsonObject {
                put("model", replay["model"].text.orEmpty())
                put("key", actionKey(replay["deliveryId"].text.orEmpty(), revision))
                put("partial", replay["partialText"].boolean == true)
            })
            put("recent", JsonArray(saved.map { row ->
                val id = row.getValue("id").jsonPrimitive.content
                buildJsonObject {
                    (row - "id").forEach { (name, value) -> put(name, value) }
                    if (!pending && !busy && (row["complete"].boolean == true || row["partialReplayable"].boolean == true))
                        put("replayKey", actionKey(id, revision))
                    if (pending && id == replay["resultId"].text) put("waitingReplay", true)
                }
            }))
        }
    }

    private suspend fun progress(after: String?): JsonObject {
        fun current() = progressSnapshot(active.value, runtime.records.visible.value, store.version, armedReplay.progress.value)
        val initial = current()
        if (after == null) return initial
        if (!progressCursor.matches(after)) throw GatewayFailure(400, "无效的进度标记。")
        if (initial["cursor"].text != after) return initial
        if (!progressWaiters.tryAcquire()) throw GatewayFailure(429, "打开的进度页面过多，请稍后重试。")
        try {
            return withTimeoutOrNull(15_000) {
                combine(active, runtime.records.visible, store.versions, armedReplay.progress) { writers, traces, version, replayState ->
                    progressSnapshot(writers, traces, version, replayState)
                }.first { it["cursor"].text != after }
            } ?: current()
        } finally { progressWaiters.release() }
    }

    private suspend fun deliverReplay(call: ApplicationCall, body: JsonObject) {
        val resultId = body["resultId"].text ?: throw GatewayFailure(400, "必须指定结果编号。")
        val request = body["request"] as? JsonObject ?: throw GatewayFailure(400, "缺少本次明确请求。")
        val scope = body["scope"] as? JsonObject ?: throw GatewayFailure(400, "缺少聊天回合绑定。")
        val record = withContext(Dispatchers.IO) { store.read(resultId) }
        replay.claim(record, body["operationId"].text.orEmpty(), scope, request, body["ticket"].text.orEmpty())
        val candidate = record.native["candidates"].items.firstOrNull()
        val parts = candidate["content"]["parts"].items.filterIsInstance<JsonObject>()
        // Replay performs no model work. Historical usage stays in the immutable archive only.
        val usage = Usage()
        val chunk = GenerationChunk(parts, candidate["finishReason"].text, candidate["finishMessage"].text,
            record.native["promptFeedback"] as? JsonObject, usage, record.native["responseId"].text)
        val stream = request["stream"].boolean == true
        val spec = ModelSpec(record.model, record.upstreamModel)
        val conversion = ResponseConversion(ApiProtocol.OPENAI, spec, stream, true, false, false, runtime.gateway.windowsReplaySignatures)
        call.response.header("X-GGW-Replay-Result", record.id)
        call.response.header("X-GGW-Replay", "true")
        if (stream) {
            call.response.header("X-Accel-Buffering", "no")
            call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                suspend fun event(event: OutputEvent) { writeStringUtf8("data: ${event.body}\n\n"); flush() }
                conversion.accept(chunk, ::event); conversion.finish(::event)
                writeStringUtf8("data: [DONE]\n\n"); flush()
            }
        } else {
            conversion.accept(chunk) {}
            send(call, conversion.clientResponse() ?: throw GatewayFailure(409, "旧结果不能按本次协议交付。"))
        }
        conversion.commitSignatures()
    }

    private suspend fun body(call: ApplicationCall, maxBytes: Int = 32 * 1024 * 1024, checkDepth: Boolean = false): JsonObject {
        val input = call.receiveChannel()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.readAvailable(buffer)
            if (count < 0) break
            if (output.size() + count > maxBytes) throw GatewayFailure(413, "本次输入过大。")
            output.write(buffer, 0, count)
        }
        val text = output.toString(Charsets.UTF_8)
        val decoded = if (checkDepth) parseJson(text) else json.parseToJsonElement(text)
        return decoded as? JsonObject ?: throw GatewayFailure(400, "需要 JSON 对象。")
    }

    private suspend fun send(call: ApplicationCall, value: JsonElement, status: Int = 200) {
        call.respondText(value.toString(), ContentType.Application.Json, HttpStatusCode.fromValue(status))
    }
}
