package com.gggateway.windows.runtime

import com.gggateway.gateway.DiagnosticRedaction
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.GoogleNativeErrorDetails
import com.gggateway.gateway.exceedsJsonNestingDepth
import com.gggateway.gateway.sanitizeGoogleDiagnosticText
import com.gggateway.gateway.toJson
import com.gggateway.gateway.takeUtf16Safe
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.util.UUID

@Serializable
internal enum class WindowsDiagnosticOperation { ListModels, GetAiStudioBenefitTier, AccountPage, CookieRotation, LocalPause }

@Serializable
internal data class WindowsUpstreamDiagnostic(
    val id: String, val time: String, val operation: WindowsDiagnosticOperation, val httpStatus: Int?,
    val rawResponse: String?, val googleError: JsonObject? = null,
    val bodyDisposition: String, val localNote: String,
) { override fun toString() = "WindowsUpstreamDiagnostic(redacted)" }

internal data class WindowsDiagnosticBody(val rawResponse: String?, val bodyDisposition: String)
private const val DIAGNOSTIC_BODY_BYTES = 64 * 1024
private val diagnosticJson = Json { encodeDefaults = true }
private val credentialField = Regex("(?i)cookie|authorization|credential|password|secret|header|(?:api|access|refresh|id|auth)?[_-]?token$|api[_-]?key|^key$")

/** Response bodies only. Authentication HTML and cookie rotation bodies are deliberately excluded. */
internal fun cleanWindowsDiagnosticResponse(operation: WindowsDiagnosticOperation, raw: String?): WindowsDiagnosticBody {
    if (operation == WindowsDiagnosticOperation.LocalPause) return WindowsDiagnosticBody(null, "未发送请求（本地拦截）")
    if (operation == WindowsDiagnosticOperation.CookieRotation) return WindowsDiagnosticBody(null, "凭证安全原因不保存响应正文")
    if (operation == WindowsDiagnosticOperation.AccountPage) return WindowsDiagnosticBody(null, "账号页面正文不保存")
    if (raw == null) return WindowsDiagnosticBody(null, "无响应")
    if (raw.isEmpty()) return WindowsDiagnosticBody(null, "无响应")
    if (raw.trimStart().startsWith("<") ||
        Regex("(?i)<(?:html|script|input|!doctype)\\b").containsMatchIn(raw)) return WindowsDiagnosticBody(null, "因凭证排除")
    // Oversized structured material is not parsed or copied into an unbounded secondary archive.
    if (raw.length > DIAGNOSTIC_BODY_BYTES * 4) return WindowsDiagnosticBody(null, "超出安全上限（正文未保存）")
    var redacted = false
    fun clean(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> {
            val cookieEntry = value.containsKey("name") && value.containsKey("value") &&
                (value.containsKey("domain") || DiagnosticRedaction.looksLikeCookie(value.toString()))
            val fields = value.mapValues { (name, child) ->
                if (credentialField.containsMatchIn(name) || (cookieEntry && name == "value")) {
                    redacted = true
                    JsonPrimitive("<redacted>")
                } else clean(child)
            }
            JsonObject(fields)
        }
        is JsonArray -> JsonArray(value.map(::clean))
        is JsonPrimitive -> if (value.isString) {
            val safe = sanitizeGoogleDiagnosticText(value.content)
            if (safe != value.content) redacted = true
            JsonPrimitive(safe)
        } else value
    }
    val prefix = raw.takeIf { it.startsWith(")]}'") }?.let { raw.takeWhile { ch -> ch != '{' && ch != '[' } }.orEmpty()
    val payload = if (prefix.isNotEmpty()) raw.removePrefix(prefix).trimStart() else raw
    if (exceedsJsonNestingDepth(payload)) return WindowsDiagnosticBody(null, "结构过深（正文未保存）")
    val normalized = if (payload.startsWith("[,")) "[null," + payload.drop(2) else payload
    val parsed = runCatching { diagnosticJson.parseToJsonElement(normalized) }.getOrNull()
    if (parsed == null && (prefix.isNotEmpty() || raw.trimStart().firstOrNull() in listOf('{', '[')))
        return WindowsDiagnosticBody(null, "结构无法安全保存（正文未保存）")
    val safe = if (parsed != null) { val cleaned = clean(parsed); if (redacted) prefix + cleaned.toString() else raw }
        else sanitizeGoogleDiagnosticText(raw).also { redacted = it != raw }
    val bytes = safe.toByteArray(Charsets.UTF_8)
    if (bytes.size <= DIAGNOSTIC_BODY_BYTES) return WindowsDiagnosticBody(safe, if (redacted) "脱敏" else "完整")
    var end = DIAGNOSTIC_BODY_BYTES
    while (end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
    return WindowsDiagnosticBody(String(bytes, 0, end, Charsets.UTF_8), "截短")
}

/** Uses the exact generation-record retention instance: one budget, one clear queue, one lock order. */
internal class WindowsUpstreamDiagnosticStore(private val root: Path, private val retention: WindowsResultRetention, private val lock: Any) {
    fun save(operation: WindowsDiagnosticOperation, httpStatus: Int?, rawResponse: String?, localNote: String?,
        googleError: GoogleNativeErrorDetails? = null): String? = synchronized(lock) {
        val id = UUID.randomUUID().toString()
        var began = false
        try {
            require(httpStatus == null || httpStatus in 100..599)
            val body = cleanWindowsDiagnosticResponse(operation, rawResponse)
            val disposition = if (operation == WindowsDiagnosticOperation.AccountPage && googleError != null)
                "仅保存 Google 错误字段；页面正文未保存（可能含账号材料）" else body.bodyDisposition
            val record = WindowsUpstreamDiagnostic(id, Instant.now().toString(), operation, httpStatus, body.rawResponse,
                googleError?.toJson(), disposition, DiagnosticRedaction.sanitize(localNote.orEmpty()).takeUtf16Safe(1024))
            val bytes = diagnosticJson.encodeToString(record).toByteArray(Charsets.UTF_8)
            retention.begin(id); began = true
            retention.write(id, bytes.size.toLong()) {
                val temporary = root.resolve(id).resolve("diagnostic.tmp")
                Files.write(temporary, bytes, CREATE_NEW, WRITE)
                Files.move(temporary, root.resolve(id).resolve("diagnostic.json"), ATOMIC_MOVE)
            }
            id
        } catch (_: Exception) {
            if (began) runCatching {
                retention.discardActive(id)
                Files.deleteIfExists(root.resolve(id).resolve(".created-at"))
                Files.deleteIfExists(root.resolve(id))
            }
            null // Diagnostics can never turn a Google response into a transport failure or retry.
        } finally { if (began) runCatching { retention.finish(id) } }
    }

    private fun path(id: String): Path {
        if (!Regex("[0-9a-fA-F-]{36}").matches(id)) throw GatewayFailure(400, "无效的诊断编号。")
        return root.resolve(id).resolve("diagnostic.json")
    }

    fun detail(id: String): JsonObject = synchronized(lock) { retention.readVisible(id) {
        val file = path(id)
        if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) > 512 * 1024) throw GatewayFailure(404, "诊断记录不存在或无法读取。")
        val record = diagnosticJson.decodeFromString<WindowsUpstreamDiagnostic>(Files.readString(file))
        if (record.id != id) throw GatewayFailure(409, "诊断编号与目录不一致。")
        diagnosticJson.encodeToJsonElement(record).jsonObject
    } }

    fun page(requestedPage: Int = 1): JsonObject = synchronized(lock) { retention.snapshot {
        val ids = retention.visibleIds().filter { Files.isRegularFile(path(it), NOFOLLOW_LINKS) }
        val pages = maxOf(1, (ids.size + 9) / 10); val page = requestedPage.coerceIn(1, pages)
        buildJsonObject {
            put("records", JsonArray(ids.drop((page - 1) * 10).take(10).map { id -> JsonObject(detail(id) - "rawResponse") }))
            put("page", page); put("pageSize", 10); put("totalPages", pages); put("total", ids.size)
            put("version", retention.version); put("storageBytes", retention.usageBytes()); put("maxStorageBytes", retention.maxBytes)
        }
    } }
}
