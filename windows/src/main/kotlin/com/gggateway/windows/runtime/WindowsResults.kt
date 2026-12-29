package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant

// WireEncoder.ConfigSlot.THINKING is private. Read only the final numeric controls.
// Slot 0 requests thought output and says nothing about the effort.
internal fun windowsThinkingControl(wire: JsonArray): String {
    val config = wire.at(WireEncoder.CONFIG).at(16)
    return when (config.at(3).integer) {
        1 -> "LOW"
        2 -> "MEDIUM"
        3 -> "HIGH"
        4 -> "MINIMAL"
        6 -> "XHIGH"
        null -> config.at(1).integer?.let { "BUDGET:$it" } ?: "DEFAULT"
        else -> "UNKNOWN"
    }
}

@Serializable
internal data class WindowsRawResponse(
    val accountId: String, val upstreamModel: String, val round: Int, val httpStatus: Int,
    var localNote: String? = null,
    var googleError: GoogleNativeErrorDetails? = null,
)

@Serializable
internal data class WindowsRawArchive(
    val name: String, val size: Long, val sha256: String,
    val eof: Boolean = false, val response: WindowsRawResponse? = null,
)

@Serializable
internal data class WindowsResultTiming(val durationMs: Long, val firstOutputMs: Long? = null,
    val observedTokensPerSecond: Double? = null,
    @OptIn(ExperimentalSerializationApi::class) @EncodeDefault(EncodeDefault.Mode.NEVER)
    val responseMs: Long? = null)

@Serializable
internal data class WindowsResultRecord(
    val id: String, val createdAt: String, val model: String, val upstreamModel: CatalogModel,
    val protocol: ApiProtocol, val request: JsonObject, val status: String, val complete: Boolean,
    val native: JsonObject, val nativeChunks: List<JsonObject>, val rawRounds: List<String>,
    val warning: String? = null, val httpStatus: Int = 200,
    val rawArchives: List<WindowsRawArchive> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val timing: WindowsResultTiming? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val googleError: GoogleNativeErrorDetails? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val thinkingControl: String? = null,
) {
    override fun toString(): String = "WindowsResultRecord(redacted)"

    // A decoded stream may end in a remote error before read() returns -1.
    // Partial replay still requires a committed, byte-for-byte verified archive.
    fun hasPartialText(): Boolean {
        if (complete || status !in listOf(InvocationStatus.ERROR.name, InvocationStatus.CANCELLED.name) ||
            rawArchives.none { it.response?.httpStatus == 200 && it.size > 0 } ||
            native["promptFeedback"]["blockReason"].text?.let { it != "BLOCK_REASON_UNSPECIFIED" } == true) return false
        val candidate = native["candidates"].items.singleOrNull() ?: return false
        if (candidate["finishReason"].text !in listOf(null, "MAX_TOKENS", "CONTINUATION", "STOP")) return false
        return candidate["content"]["parts"].items.any { !it["text"].text.isNullOrBlank() }
    }
}

/** Own candidate records only. Archive failure is explicit; no silent diagnostic-size truncation. */
internal class WindowsResultStore(
    private val root: Path,
    private val maxBytes: Long = 128L * 1024 * 1024,
    private val openRaw: (Path) -> OutputStream = { Files.newOutputStream(it, CREATE_NEW, WRITE) },
    private val publish: (Path, ByteArray) -> Unit = ::publishWindowsResult,
    private val retention: WindowsResultRetention = WindowsResultRetention(root),
) : AutoCloseable {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = false }
    private val idPattern = Regex("[0-9a-fA-F-]{36}")
    private val rawPattern = Regex("""raw-[0-9]+\.bin""")
    private val digestPattern = Regex("[0-9a-f]{64}")
    private val lock = Any()
    val diagnostics = WindowsUpstreamDiagnosticStore(root, retention, lock)

    private fun resultIds() = retention.visibleIds().filter { !Files.isRegularFile(root.resolve(it).resolve("diagnostic.json"), NOFOLLOW_LINKS) }
    private class Raw(val name: String, val output: OutputStream, val response: WindowsRawResponse?) {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var closed = false
        var eof = false
        fun snapshot() = WindowsRawArchive(name, written, digest.digest().hex(), eof, response)
    }
    init { require(maxBytes in 1..(Int.MAX_VALUE - 1).toLong()) }

    private fun directory(id: String): Path {
        if (!idPattern.matches(id)) throw GatewayFailure(400, "无效的结果编号。")
        return root.resolve(id)
    }

    fun begin(id: String, protocol: ApiProtocol, request: JsonObject, spec: ModelSpec): Writer {
        val destination = directory(id)
        try { synchronized(lock) { retention.begin(id) } }
        catch (_: Exception) { throw GatewayFailure(507, "无法创建本地结果目录，未开始生成。") }
        return Writer(id, protocol, request, spec, destination)
    }

    fun list(): List<JsonObject> = synchronized(lock) {
        retention.snapshot { resultIds().map(::listedSummary) }
    }

    val version: String get() = retention.version
    val versions get() = retention.versions

    // Reuse only the five immutable, redacted summaries while the live progress cursor changes.
    private var monitorVersion: String? = null
    private var monitorRows = emptyList<JsonObject>()
    private val monitorFields = setOf("id", "createdAt", "model", "status", "complete", "httpStatus",
        "durationMs", "firstOutputMs", "responseMs", "outputTokens", "totalTokens", "tokensPerSecond", "rateKind",
        "thinkingControl", "controlReconstructed", "thoughtTokens", "partialReplayable", "manualStop")

    fun recentMeasurements(): List<JsonObject> = synchronized(lock) {
        if (monitorVersion == version) return@synchronized monitorRows
        retention.snapshot {
            val previous = monitorRows.associateBy { it["id"].text }
            monitorRows = resultIds().take(5).map { id ->
                previous[id] ?: JsonObject(listedSummary(id).filterKeys { it in monitorFields })
            }
            monitorVersion = version
            monitorRows
        }
    }

    // Published result IDs are immutable. Only cache the base model, never the request or response.
    @Serializable private data class ModelHeader(val id: String, val upstreamModel: CatalogModel)
    private val headerJson = Json { ignoreUnknownKeys = true }
    private val modelIndex = mutableMapOf<String, String>()

    @OptIn(ExperimentalSerializationApi::class)
    private fun archivedModel(id: String): String {
        val dir = directory(id)
        val file = dir.resolve("result.json").takeIf { Files.isRegularFile(it, NOFOLLOW_LINKS) }
            ?: dir.resolve("archive-failure.json")
        return try {
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > maxBytes) return "模型未知"
            val header = Files.newInputStream(file, NOFOLLOW_LINKS).use { headerJson.decodeFromStream<ModelHeader>(it) }
            header.upstreamModel.name.takeIf { header.id == id && it.isNotBlank() } ?: "模型未知"
        } catch (_: Exception) { "模型未知" }
    }

    /** Count across visible history before pagination. Only verify and summarize the ten displayed records. */
    fun page(requestedPage: Int = 1, models: Set<String> = emptySet()): JsonObject = synchronized(lock) {
        retention.snapshot {
            val all = resultIds()
            modelIndex.keys.retainAll(all.toHashSet())
            val counts = all.groupingBy { id -> modelIndex.getOrPut(id) { archivedModel(id) } }.eachCount()
            val ids = if (models.isEmpty()) all else all.filter { modelIndex[it] in models }
            val pages = maxOf(1, (ids.size + 9) / 10)
            val page = requestedPage.coerceIn(1, pages)
            buildJsonObject {
                put("records", JsonArray(ids.drop((page - 1) * 10).take(10).map(::listedSummary)))
                put("page", page); put("pageSize", 10); put("totalPages", pages); put("total", ids.size)
                put("totalAll", all.size)
                put("modelCounts", buildJsonObject { counts.toSortedMap().forEach { (name, count) -> put(name, count) } })
                put("version", retention.version)
                put("storageBytes", retention.usageBytes()); put("maxStorageBytes", retention.maxBytes); put("cleared", retention.clearedCount())
            }
        }
    }

    fun clearAll(): JsonObject = synchronized(lock) {
        val count = retention.clearAll()
        modelIndex.clear()
        buildJsonObject { put("cleared", count); put("deleteAfterHours", 24); put("storageBytes", retention.usageBytes()) }
    }

    fun startMaintenance() = retention.startMaintenance()
    fun maintain() = retention.maintain()
    override fun close() = retention.close()

    private fun listedSummary(id: String): JsonObject = try { summary(read(id)) }
        catch (failure: GatewayFailure) { invalidSummary(id, failure.message.orEmpty()) }

    /** Complete results revalidate the original byte lengths and SHA-256 on every read. */
    fun read(id: String): WindowsResultRecord = retention.readVisible(id) {
        val destination = directory(id)
        if (!Files.isDirectory(destination, NOFOLLOW_LINKS)) throw GatewayFailure(404, "指定结果不存在。")
        val result = destination.resolve("result.json")
        val failure = destination.resolve("archive-failure.json")
        val file = when {
            Files.isRegularFile(result, NOFOLLOW_LINKS) -> result
            Files.isRegularFile(failure, NOFOLLOW_LINKS) -> failure
            else -> throw GatewayFailure(404, "指定结果尚未保存，或保存过程已中断。")
        }
        var record = try {
            json.decodeFromString<WindowsResultRecord>(decodeUtf8(readLimited(file, if (file == failure) FAILURE_MANIFEST_LIMIT else maxBytes)))
        } catch (known: GatewayFailure) { throw known }
        catch (_: Exception) { throw GatewayFailure(409, "结果文件损坏，不能取回。") }
        if (record.id != id) throw GatewayFailure(409, "结果编号与保存目录不一致，不能取回。")
        if (file == failure && record.complete) throw GatewayFailure(409, "失败记录不能标为完整结果。")
        if (file != failure && Files.isRegularFile(failure, NOFOLLOW_LINKS)) {
            val failed = try { json.decodeFromString<WindowsResultRecord>(decodeUtf8(readLimited(failure, FAILURE_MANIFEST_LIMIT))) }
            catch (_: Exception) { throw GatewayFailure(409, "失败记录损坏，禁止取回。") }
            if (failed.id != id || failed.complete) throw GatewayFailure(409, "失败记录与当前结果不一致，禁止取回。")
            if (record.complete) record = record.copy(status = "ARCHIVE_FAILED", complete = false, warning = failed.warning)
        }
        if (record.complete && Files.exists(destination.resolve(UNCOMMITTED_RESULT), NOFOLLOW_LINKS))
            record = record.copy(status = "ARCHIVE_FAILED", complete = false, warning = "结果发布没有完整结束，禁止回放。")
        if (record.complete) validateComplete(record)
        else if (record.hasPartialText()) {
            try {
                if (Files.exists(failure, NOFOLLOW_LINKS) || Files.exists(destination.resolve(UNCOMMITTED_RESULT), NOFOLLOW_LINKS))
                    throw GatewayFailure(409, "部分结果归档未正常结束。")
                validateRaw(record)
            } catch (invalid: GatewayFailure) {
                record = record.copy(status = "ARCHIVE_INVALID", warning = invalid.message)
            }
        }
        record
    }

    /** Inject into the replay ledger so preparation and consumption each check current disk data. */
    fun requireReplayable(record: WindowsResultRecord) {
        val current = read(record.id)
        if (!current.complete || current != record) throw GatewayFailure(409, "指定结果已改变或不完整，禁止取回；没有重新生成。")
    }

    fun requireArmedReplayable(record: WindowsResultRecord) {
        if (record.complete) return requireReplayable(record)
        val current = read(record.id)
        if (!current.hasPartialText() || current != record)
            throw GatewayFailure(409, "部分内容不可用或记录已经改变，没有请求上游。")
    }

    fun detail(record: WindowsResultRecord): JsonObject {
        if (record.complete) requireReplayable(record)
        return buildJsonObject {
            summary(record).forEach { (key, value) -> put(key, value) }
            put("native", record.native); put("nativeChunks", JsonArray(record.nativeChunks)); put("views", views(record.native))
            put("upstreamResponses", JsonArray(record.rawArchives.mapNotNull { archive ->
                archive.response?.let { response -> buildJsonObject {
                    put("accountId", response.accountId); put("model", response.upstreamModel)
                    put("round", response.round); put("httpStatus", response.httpStatus)
                    response.localNote?.let { put("localNote", it) }
                    response.googleError?.let { put("googleError", it.toJson()) }
                    put("size", archive.size); put("completeBody", archive.eof)
                } }
            }))
            record.googleError?.let { put("googleError", it.toJson()) }
            record.warning?.let { put("warning", it) }
        }
    }

    fun export(record: WindowsResultRecord): JsonObject {
        if (record.complete) requireReplayable(record)
        return buildJsonObject {
            put("record", json.encodeToJsonElement(record))
            put("rawRounds", JsonArray(record.rawRounds.map { name ->
                if (!rawPattern.matches(name)) throw GatewayFailure(409, "原始记录路径无效。")
                JsonPrimitive(decodeUtf8(readLimited(directory(record.id).resolve(name), maxBytes)))
            }))
        }
    }

    private fun validateComplete(record: WindowsResultRecord) {
        if (record.status != InvocationStatus.SUCCESS.name || record.httpStatus != 200 || !hasTerminal(record.native))
            throw GatewayFailure(409, "结果缺少完整结束状态，禁止取回。")
        validateRaw(record)
    }

    private fun validateRaw(record: WindowsResultRecord) {
        if (record.nativeChunks.isEmpty() || record.rawRounds.isEmpty() || record.rawRounds.distinct().size != record.rawRounds.size ||
            record.rawArchives.map { it.name } != record.rawRounds || record.rawArchives.none { (it.response?.httpStatus ?: 200) == 200 })
            throw GatewayFailure(409, "结果缺少完整结束状态或原始档案，禁止取回。")
        var total = 0L
        for (archive in record.rawArchives) {
            if (!rawPattern.matches(archive.name) || archive.size !in 0..maxBytes || !digestPattern.matches(archive.sha256) ||
                (archive.response?.httpStatus ?: 200) == 200 && (archive.size == 0L || (!archive.eof && !record.hasPartialText())))
                throw GatewayFailure(409, "原始档案校验信息或结束状态无效。")
            total += archive.size
            if (total > maxBytes) throw GatewayFailure(409, "原始档案总量超过读取上限。")
            val raw = directory(record.id).resolve(archive.name)
            try {
                if (!Files.isRegularFile(raw, NOFOLLOW_LINKS) || Files.size(raw) != archive.size || sha256File(raw, archive.size) != archive.sha256)
                    throw GatewayFailure(409, "原始档案缺失或已改变，禁止取回。")
            } catch (known: GatewayFailure) { throw known }
            catch (_: Exception) { throw GatewayFailure(409, "无法核验原始档案，禁止取回。") }
        }
    }

    // Older archives: reapply the converter to settings only, never re-send or modify messages.
    private fun historicControl(record: WindowsResultRecord): String? {
        if ((!record.complete && record.rawArchives.none { it.response != null }) || record.request.isEmpty()) return null
        val catalog = Catalog(listOf(CatalogEntry(record.upstreamModel, emptySet())), false)
        val spec = WindowsModelSelection.resolve(catalog, record.model) ?: return null
        return try {
            val request = buildJsonObject {
                if (record.protocol == ApiProtocol.GEMINI) {
                    for (key in listOf("generationConfig", "generation_config")) record.request[key]?.let { put(key, it) }
                    put("contents", buildJsonArray { add(buildJsonObject { put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", ".") })
                    }) }) })
                } else {
                    for (key in listOf("thinking", "thinkingLevel", "thinking_level", "thinkingBudget", "thinking_budget",
                        "reasoning_effort", "reasoning", "extra_body")) record.request[key]?.let { put(key, it) }
                    put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", ".") }) })
                }
            }
            val body = RequestConversion.gemini(record.protocol, request, spec, ThoughtSignatures())
            windowsThinkingControl(WireEncoder.encode(body, spec.model.name))
        } catch (_: Exception) { null }
    }

    private fun summary(record: WindowsResultRecord): JsonObject {
        val view = views(record.native)
        val usage = record.native["usageMetadata"]
        val outputTokens = usage["candidatesTokenCount"].long?.takeIf { it >= 0 }
        val thoughtTokens = usage["thoughtsTokenCount"].long?.takeIf { it > 0 }
        return withTiming(buildJsonObject {
            put("id", record.id); put("createdAt", record.createdAt); put("model", record.model)
            val control = record.thinkingControl ?: historicControl(record)
            if (control != null && (control in CatalogModel.canonicalThinkingLevels ||
                control in setOf("DEFAULT", "UNKNOWN", "UNSENT") || control.matches(Regex("BUDGET:(-1|[0-9]{1,10})")))) {
                put("thinkingControl", control)
                if (record.thinkingControl == null) put("controlReconstructed", true)
            }
            put("status", record.status); put("complete", record.complete); put("replayable", record.complete); put("httpStatus", record.httpStatus)
            if (record.hasPartialText()) put("partialReplayable", true)
            if (record.httpStatus == 499 && record.warning == MANUAL_STOP_REASON) put("manualStop", true)
            put("textChars", view["text"]!!.jsonPrimitive.content.codePointCount(0, view["text"]!!.jsonPrimitive.content.length))
            put("thoughtChars", view["thought"]!!.jsonPrimitive.content.codePointCount(0, view["thought"]!!.jsonPrimitive.content.length))
            put("toolCalls", view["tools"]!!.jsonArray.size)
            usage["totalTokenCount"].long?.takeIf { it >= 0 }?.let { put("totalTokens", it) }
            usage["promptTokenCount"].long?.takeIf { it > 0 }?.let { input ->
                put("inputTokens", input)
                usage["cachedContentTokenCount"].long?.takeIf { it in 0..input }?.let { put("cacheTokens", it) }
            }
            outputTokens?.let { put("outputTokens", it) }
            thoughtTokens?.let { put("thoughtTokens", it) }
            record.warning?.let { put("warning", it) }
        }, record.timing)
    }

    private fun invalidSummary(id: String, warning: String) = buildJsonObject {
        put("id", id); put("createdAt", ""); put("model", ""); put("status", "ARCHIVE_INVALID")
        put("complete", false); put("replayable", false); put("textChars", 0); put("thoughtChars", 0); put("toolCalls", 0); put("warning", warning)
    }

    inner class Writer(
        private val id: String, private val protocol: ApiProtocol, private val request: JsonObject,
        private val spec: ModelSpec, private val destination: Path,
    ) : WindowsGenerationObserver {
        private val created = Instant.now().toString()
        private val chunks = mutableListOf<JsonObject>()
        private val raw = mutableListOf<Raw>()
        private val parts = PartBuffer(false, maxBytes)
        private var accounted = 0L
        private var reason: String? = null
        private var message: String? = null
        private var blockMessage: String? = null
        private var promptBlocked = false
        private var feedback: JsonObject? = null
        private var usage: Usage? = null
        private var responseId: String? = null
        private val grounding = Grounding()
        private var archiveFailure: String? = null
        private var budgetDisabled = false
        private var ended = false
        private var response: WindowsRawResponse? = null
        private var googleError: GoogleNativeErrorDetails? = null
        private var control = "UNSENT"
        @Synchronized override fun thinkingControl(control: String) { this.control = control }

        @Synchronized override fun response(accountId: String, upstreamModel: String, round: Int, httpStatus: Int) {
            check(!ended)
            if (accountId.isBlank() || upstreamModel.isBlank() || round < 1 || httpStatus !in 100..599)
                failArchive("原始响应关联信息无效。")
            response = WindowsRawResponse(accountId, upstreamModel, round, httpStatus)
            googleError = null
        }
        @Synchronized override fun localNote(note: String) {
            response?.localNote = DiagnosticRedaction.sanitize(note).takeUtf16Safe(1024)
        }
        @Synchronized override fun googleError(error: GoogleNativeErrorDetails) {
            if (!ended) {
                googleError = error
                if (error.source == "current") response?.googleError = error
            }
        }

        private fun failArchive(message: String): Nothing {
            archiveFailure = archiveFailure ?: message
            throw GatewayFailure(507, message)
        }

        private fun accountBytes(count: Long): Boolean {
            if (budgetDisabled) return false
            if (count < 0 || count > maxBytes - accounted) { disableForBudget(); return false }
            accounted += count
            return true
        }

        private fun disableForBudget() {
            if (budgetDisabled) return
            budgetDisabled = true
            archiveFailure = "本地生成记录达到保存上限，本条归档已丢弃、不可回放；上游交付继续。"
            raw.forEach { closeRaw(it, false) }
            // Byte growth was rejected before writing. Leaving the existing fragment behind is safe
            // when local cleanup fails; it must never terminate the already-started upstream stream.
            runCatching { retention.discardActive(id) }
            chunks.clear()
        }

        @Synchronized override fun wrap(source: InputStream): InputStream {
            check(!ended)
            if (budgetDisabled) return source
            if (raw.size >= MAX_RAW_ROUNDS) { disableForBudget(); return source }
            val name = "raw-" + (raw.size + 1) + ".bin"
            val output = try { openRaw(destination.resolve(name)) } catch (_: Exception) { failArchive("无法创建原始响应档案。") }
            val archive = Raw(name, output, response).also(raw::add)
            return object : InputStream() {
                override fun read(): Int = source.read().also { value -> synchronized(this@Writer) {
                    if (value >= 0) writeRaw(archive, byteArrayOf(value.toByte()), 0, 1) else archive.eof = true
                } }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int = source.read(buffer, offset, length).also { count -> synchronized(this@Writer) {
                    if (count > 0) writeRaw(archive, buffer, offset, count) else if (count < 0) archive.eof = true
                } }
                override fun close() { try { source.close() } finally { synchronized(this@Writer) { closeRaw(archive, true) } } }
            }
        }

        private fun writeRaw(archive: Raw, bytes: ByteArray, offset: Int, count: Int) {
            if (budgetDisabled) return
            check(!ended && !archive.closed)
            if (!accountBytes(count.toLong())) return
            try { retention.write(id, count.toLong()) { archive.output.write(bytes, offset, count) } }
            catch (_: WindowsResultBudgetExceeded) { disableForBudget(); return }
            catch (_: Exception) { failArchive("原始响应写入失败，档案不完整，禁止取回。") }
            archive.digest.update(bytes, offset, count)
            archive.written += count
        }

        private fun closeRaw(archive: Raw, throwing: Boolean) {
            if (archive.closed) return
            archive.closed = true
            try { archive.output.close() } catch (_: Exception) {
                archiveFailure = archiveFailure ?: "原始响应关闭或刷写失败，档案不完整，禁止取回。"
                if (throwing) throw GatewayFailure(507, archiveFailure!!)
            }
        }

        override suspend fun chunk(original: GenerationChunk) {
            val context = currentCoroutineContext()
            synchronized(this) {
                check(!ended)
                val saved = buildJsonObject {
                    put("response", original.gemini()); original.grounding?.let { put("rawGrounding", it) }; original.checkpoint?.let { put("checkpoint", it) }
                }
                context.ensureActive()
                if (!accountBytes(saved.toString().toByteArray(Charsets.UTF_8).size.toLong())) return
                chunks += saved
            }
        }

        override suspend fun delivered(chunk: GenerationChunk) {
            val context = currentCoroutineContext()
            synchronized(this) {
                check(!ended); context.ensureActive(); if (budgetDisabled) return
                chunk.parts.forEach(parts::append)
                if (parts.overflow) { disableForBudget(); return }
                if (chunk.promptBlocked) {
                    promptBlocked = true
                    chunk.feedback["blockReasonMessage"].text?.takeIf(String::isNotBlank)?.let { blockMessage = it }
                }
                chunk.feedback?.let { if (chunk.promptBlocked || !promptBlocked) feedback = it }
                chunk.finish?.let {
                    if (isSafetyFinish(it) || !isSafetyFinish(reason)) reason = it
                    if (isSafetyFinish(it)) chunk.finishMessage?.takeIf(String::isNotBlank)?.let { blockMessage = it }
                }
                if (!promptBlocked && !isSafetyFinish(reason)) chunk.finishMessage?.let { message = it }
                chunk.usage?.let { usage = usage?.merge(it) ?: it }; chunk.responseId?.let { if (responseId == null) responseId = it }
                chunk.grounding?.let(grounding::add)
            }
        }

        @Synchronized fun finish(status: InvocationStatus, code: Int, error: String?, timing: WindowsResultTiming? = null): WindowsResultRecord {
            try {
            check(!ended); ended = true
            raw.forEach { closeRaw(it, false) }
            val archives = raw.map { it.snapshot() }
            val native = GenerationChunk(parts.result(), reason, if (isSafetyFinish(reason)) blockMessage else message, feedback, usage, responseId).gemini(grounding.json())
            val complete = status == InvocationStatus.SUCCESS && code == 200 && hasTerminal(native) && archiveFailure == null && raw.isNotEmpty() && chunks.isNotEmpty()
            var record = WindowsResultRecord(id, created, spec.requestId, spec.model, protocol, request, status.name, complete,
                native, chunks.toList(), raw.map { it.name }, if (complete) null else archiveFailure ?: error ?: "仅保存了本地收到的残片，不能完整取回。", code, archives, timing, googleError, control)
            if (budgetDisabled) return saveFailure(record, archiveFailure!!)
            if (complete) try { validateComplete(record) } catch (_: Exception) {
                archiveFailure = "发布前原始档案校验失败，禁止取回。"
                record = record.copy(complete = false, warning = archiveFailure)
            }
            val payload = try { json.encodeToString(record).toByteArray(Charsets.UTF_8) }
            catch (_: Exception) { return saveFailure(record, "无法编码完整结果，禁止取回。") }
            if (payload.size > maxBytes) return saveFailure(record, "完整结果文件超过本地保存上限，禁止取回。")
            try { retention.write(id, payload.size.toLong() + 1) {
                // A failed publisher cannot leave a complete-looking file, even if its failure
                // manifest and cleanup both fail. The guard survives a process restart.
                Files.write(destination.resolve(UNCOMMITTED_RESULT), byteArrayOf(1), CREATE_NEW, WRITE)
                publish(destination.resolve("result.json"), payload)
                Files.delete(destination.resolve(UNCOMMITTED_RESULT))
            } }
            catch (_: WindowsResultBudgetExceeded) { disableForBudget(); return saveFailure(record, archiveFailure!!) }
            catch (_: Exception) { return saveFailure(record, "完整结果写入或发布失败，禁止取回。") }
            if (archiveFailure != null) saveFailureManifest(record, archiveFailure!!)
            return record
            } finally { runCatching { retention.finish(id) } }
        }

        private fun saveFailure(record: WindowsResultRecord, warning: String): WindowsResultRecord {
            archiveFailure = archiveFailure ?: warning
            val failure = failureRecord(record, archiveFailure!!)
            saveFailureManifest(failure, archiveFailure!!)
            return failure
        }

        private fun failureRecord(record: WindowsResultRecord, warning: String) = record.copy(
            model = record.model.take(256), upstreamModel = CatalogModel(record.upstreamModel.name.take(256)), request = JsonObject(emptyMap()),
            status = "ARCHIVE_FAILED", complete = false, native = JsonObject(emptyMap()), nativeChunks = emptyList(), warning = warning,
            rawRounds = if (budgetDisabled) emptyList() else record.rawRounds, rawArchives = if (budgetDisabled) emptyList() else record.rawArchives,
        )

        private fun saveFailureManifest(record: WindowsResultRecord, warning: String) {
            val bytes = json.encodeToString(failureRecord(record, warning)).toByteArray(Charsets.UTF_8)
            if (bytes.size > FAILURE_MANIFEST_LIMIT) return
            try { retention.write(id, bytes.size.toLong()) { publish(destination.resolve("archive-failure.json"), bytes) } }
            catch (_: WindowsResultBudgetExceeded) {
                // A failed publisher must not leave a complete-looking result without its failure marker.
                disableForBudget()
                val minimal = json.encodeToString(failureRecord(record, archiveFailure ?: warning)).toByteArray(Charsets.UTF_8)
                try { retention.write(id, minimal.size.toLong()) { publish(destination.resolve("archive-failure.json"), minimal) } }
                catch (_: Exception) { /* The discarded/guarded archive stays unavailable; delivery is already independent. */ }
            }
            catch (_: Exception) { /* Local manifest publication failure does not change upstream delivery. */ }
        }
    }

    companion object {
        private const val FAILURE_MANIFEST_LIMIT = 64L * 1024
        private const val MAX_RAW_ROUNDS = 128
        private const val UNCOMMITTED_RESULT = ".publishing"
        /** Timing is an optional view over an immutable result; old replay fingerprints stay unchanged. */
        fun withTiming(summary: JsonObject, timing: WindowsResultTiming?): JsonObject {
            if (timing == null || timing.durationMs < 0) return summary
            val generated = Usage.count(summary["outputTokens"].long?.coerceAtLeast(0) ?: 0,
                summary["thoughtTokens"].long?.coerceAtLeast(0) ?: 0)
            val start = timing.responseMs ?: timing.firstOutputMs
            val elapsed = start?.let { timing.durationMs - it }
            return buildJsonObject {
                summary.filterKeys { it != "rateKind" && it != "tokensPerSecond" }.forEach { (key, value) -> put(key, value) }
                put("durationMs", timing.durationMs)
                timing.firstOutputMs?.takeIf { it in 0..timing.durationMs }?.let { put("firstOutputMs", it) }
                timing.responseMs?.let { put("responseMs", it) }
                if (elapsed != null && elapsed in 1..timing.durationMs && generated > 0) {
                    put("tokensPerSecond", generated * 1000.0 / elapsed)
                    put("rateKind", "average")
                }
            }
        }

        fun views(native: JsonObject): JsonObject {
            val parts = native["candidates"].items.flatMap { it["content"]["parts"].items }.filterIsInstance<JsonObject>()
            return buildJsonObject {
                put("text", parts.filter { it["thought"].boolean != true }.mapNotNull { it["text"].text }.joinToString(""))
                put("thought", parts.filter { it["thought"].boolean == true }.mapNotNull { it["text"].text }.joinToString(""))
                put("tools", JsonArray(parts.filter { it["functionCall"] is JsonObject || it["functionResponse"] is JsonObject }))
            }
        }
    }
}

/** Explicit preparation freezes result, full target, purpose and request. No next-request slot. */
internal class WindowsReplayLedger(
    private val validateRecord: (WindowsResultRecord) -> Unit = { throw GatewayFailure(409, "取回校验器尚未接入，禁止取回；没有重新生成。") },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val ttlMillis: Long = 5L * 60 * 1_000,
    private val capacity: Int = 100_000,
) {
    private data class Prepared(val resultId: String, val recordFingerprint: String, val scope: JsonObject, val purpose: String,
        val requestFingerprint: String, val ticket: String, val expiresAt: Long, var consumed: Boolean = false)
    private val operations = mutableMapOf<String, Prepared>()
    private val random = SecureRandom()
    private val json = Json { encodeDefaults = true }
    init { require(ttlMillis > 0 && capacity > 0) }

    @Synchronized fun prepare(record: WindowsResultRecord, operationId: String, scope: JsonObject, request: JsonObject, purpose: String = "regenerate"): String {
        validate(record, operationId, scope, request, purpose)
        if (operations.containsKey(operationId)) throw GatewayFailure(409, "取回操作编号已登记或使用，不能重新绑定。")
        if (operations.size >= capacity) throw GatewayFailure(503, "本地取回登记已满，本次操作未登记。")
        val now = nowMillis()
        if (now < 0 || now > Long.MAX_VALUE - ttlMillis) throw GatewayFailure(503, "本地取回时钟无效。")
        val ticket = ByteArray(32).also(random::nextBytes).hex()
        operations[operationId] = Prepared(record.id, fingerprint(json.encodeToJsonElement(record)), parseJson(scope.toString()) as JsonObject,
            purpose, fingerprint(request), ticket, now + ttlMillis)
        return ticket
    }

    @Synchronized fun claim(record: WindowsResultRecord, operationId: String, scope: JsonObject, request: JsonObject, ticket: String) {
        val prepared = operations[operationId] ?: throw GatewayFailure(409, "取回操作未登记，禁止交付；没有重新生成。")
        if (prepared.consumed) throw GatewayFailure(409, "本次取回操作已使用，禁止重复交付。")
        val now = nowMillis()
        if (now < 0 || now >= prepared.expiresAt) throw GatewayFailure(409, "取回操作已过期，本次未交付。")
        if (ticket.length != 64 || ticket.any { it !in '0'..'9' && it !in 'a'..'f' } ||
            !MessageDigest.isEqual(prepared.ticket.toByteArray(Charsets.US_ASCII), ticket.toByteArray(Charsets.US_ASCII)) ||
            prepared.resultId != record.id || prepared.scope != scope || prepared.requestFingerprint != fingerprint(request) ||
            prepared.recordFingerprint != fingerprint(json.encodeToJsonElement(record)))
            throw GatewayFailure(409, "取回票据、结果、目标回合或请求不匹配，本次未交付。")
        validate(record, operationId, scope, request, prepared.purpose)
        prepared.consumed = true
    }

    private fun validate(record: WindowsResultRecord, operationId: String, scope: JsonObject, request: JsonObject, purpose: String) {
        if (!record.complete || record.status != InvocationStatus.SUCCESS.name || record.httpStatus != 200 || !hasTerminal(record.native))
            throw GatewayFailure(409, "该结果不完整，禁止取回；没有重新生成。")
        if (operationId.length !in 16..128 || operationId.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' && it != '-' })
            throw GatewayFailure(400, "取回操作编号无效。")
        if (purpose !in setOf("normal", "regenerate") || scope.containsKey("purpose") && scope["purpose"].text != purpose ||
            scope["chatId"].text.isNullOrBlank() || scope["characterAvatar"].text.isNullOrBlank() || scope["turnId"].text.isNullOrBlank() ||
            scope["groupId"]?.let { it != JsonNull && (it !is JsonPrimitive || !it.isString || it.content.isNotEmpty()) } == true)
            throw GatewayFailure(409, "缺少明确的单聊回合与用途绑定，或当前取回类型尚不支持。")
        if (request["model"].text?.removePrefix("models/") != record.model.removePrefix("models/"))
            throw GatewayFailure(409, "指定结果与本次模型不匹配；没有请求上游。")
        requireWindowsReplayRequestCompatible(record.request, request)
        validateRecord(record)
    }

    private fun fingerprint(value: JsonElement): String = sha256(canonical(value).toString().toByteArray(Charsets.UTF_8))
    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        else -> value
    }
}

private fun hasTerminal(native: JsonObject): Boolean = native["candidates"].items.any {
    !it["finishReason"].text.isNullOrBlank() && it["finishReason"].text != "CONTINUATION"
} || native["promptFeedback"]["blockReason"].text?.let { it != "BLOCK_REASON_UNSPECIFIED" && it.isNotBlank() } == true

private fun readLimited(file: Path, maxBytes: Long): ByteArray {
    try {
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > maxBytes) throw GatewayFailure(409, "结果档案缺失或超过读取上限。")
        val bytes = Files.newInputStream(file).use { it.readNBytes((maxBytes + 1).toInt()) }
        if (bytes.size > maxBytes) throw GatewayFailure(409, "结果档案读取时超过大小上限。")
        return bytes
    } catch (known: GatewayFailure) { throw known }
    catch (_: Exception) { throw GatewayFailure(409, "无法读取本地结果档案。") }
}

private fun sha256File(file: Path, expectedSize: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    Files.newInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            count += read
            if (count > expectedSize) throw GatewayFailure(409, "原始档案读取时发生变化。")
            digest.update(buffer, 0, read)
        }
    }
    if (count != expectedSize) throw GatewayFailure(409, "原始档案不完整。")
    return digest.digest().hex()
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
private fun decodeUtf8(bytes: ByteArray): String = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()
} catch (_: Exception) { throw GatewayFailure(409, "结果档案不是完整有效的 UTF-8，未替换或补齐内容。") }

private fun publishWindowsResult(target: Path, bytes: ByteArray) {
    val temporary = Files.createTempFile(target.parent, ".result-", ".tmp")
    try {
        FileChannel.open(temporary, WRITE, TRUNCATE_EXISTING).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) channel.write(buffer)
            channel.force(true)
        }
        Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
    } finally { runCatching { Files.deleteIfExists(temporary) } }
}
