package com.gggateway.gateway

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray

@kotlinx.serialization.Serializable
internal data class GoogleNativeErrorDetails(
    val httpStatus: Int? = null,
    val status: String? = null,
    val message: String,
    val localStatus: Int? = null,
    val source: String = "current",
    val redirectTarget: String? = null,
) {
    override fun toString(): String = "GoogleNativeErrorDetails(redacted)"
}

internal fun googleNativeErrorDetails(
    httpStatus: Int?, status: String?, nativeMessage: String?, localStatus: Int? = null, source: String = "current",
    redirectTarget: String? = null,
): GoogleNativeErrorDetails? {
    val safeMessage = nativeMessage?.let(::sanitizeGoogleDiagnosticText)?.takeUtf16Safe(1024)?.trim().orEmpty()
    val safeStatus = status?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) }
    if (safeMessage.isEmpty() && httpStatus == null && safeStatus == null) return null
    return GoogleNativeErrorDetails(httpStatus, safeStatus, safeMessage, localStatus, source, redirectTarget)
}

private val responseSecret = Regex("""(?i)(\b(?:access[_-]?token|refresh[_-]?token|id[_-]?token|token|password|secret|api[_-]?key|site[_-]?key)\s*[:=]\s*)[^\s,;&\]}]+""")
private val googleApiKey = Regex("""\bAIza[A-Za-z0-9_-]{35}(?![A-Za-z0-9_-])""")
internal fun sanitizeGoogleDiagnosticText(text: String): String =
    googleApiKey.replace(responseSecret.replace(DiagnosticRedaction.sanitize(text)) { it.groupValues[1] + "<redacted>" }, "<redacted>")

internal fun GoogleNativeErrorDetails.toJson(): JsonObject = kotlinx.serialization.json.buildJsonObject {
    httpStatus?.let { put("httpStatus", JsonPrimitive(it)) }
    status?.let { put("status", JsonPrimitive(it)) }
    if (message.isNotEmpty()) put("message", JsonPrimitive(message))
    redirectTarget?.let { put("redirectTarget", JsonPrimitive(it)) }
    localStatus?.let { put("localStatus", JsonPrimitive(it)) }
    put("source", JsonPrimitive(source))
}

internal class WindowsRegionPause(val original: GoogleNativeErrorDetails?, val previous: Boolean) :
    GatewayFailure(403, if (previous) PREVIOUS_REGION_PAUSE else Playground.REGION_PAUSE_NOTICE, "PERMISSION_DENIED")

internal const val PREVIOUS_REGION_PAUSE = "本机仍保留上一次的地区暂停。本次上游操作已在本地拦截，请在概览点击「恢复调用」。"

internal class WindowsGoogleFailure(val upstream: UpstreamFailure, val original: GoogleNativeErrorDetails) :
    GatewayFailure(upstream.status, original.message.ifBlank { "Google 返回错误，未提供可显示的错误文字。" },
        upstream.rpcStatus, upstream.retryAfter)

// A successful HTTP response may still carry a Google RPC error. Normal catalog rows and
// numeric benefit-tier replies are data, even when they contain strings mentioning a region.
private val controlErrorArray = Regex("""^\[\s*(?:(?:null\s*)?,\s*\[\s*|\[\s*)?\d{1,2}\s*,\s*""" + "\"")

internal fun controlPayloadError(method: String, body: String): UpstreamFailure? {
    val text = body.trimStart().removePrefix(")]}'").trimStart()
    if (!text.startsWith('{') && !controlErrorArray.containsMatchIn(text)) return null
    val normalized = if (text.startsWith("[,")) "[null," + text.drop(2) else text
    val root = runCatching { parseJson(normalized) }.getOrNull() ?: return null
    val error = root["error"] as? JsonObject
    if (error != null) {
        val code = error["code"].integer ?: return null
        if (code in 400..599 && error["message"].text != null) return UpstreamFailure(code, normalized)
        return null
    }
    val rpc = (root as? JsonArray)?.let { array ->
        if (array[0].integer != null) array else array.firstOrNull { it[0].integer != null } as? JsonArray
    } ?: return null
    val code = rpc[0].integer ?: return null
    if (code !in 1..16 || rpc[1].text.isNullOrBlank()) return null
    if (method == "GetAiStudioBenefitTier" && rpc === root && code in 1..2) return null
    return UpstreamFailure.fromRpcStatus(code, rpc.toString())
}

/** OpenAI SSE has already committed 200, so carry the failure status in the error itself. */
internal fun windowsClientError(protocol: ApiProtocol, failure: GatewayFailure): JsonObject {
    val standard = clientError(protocol, failure) as JsonObject
    val error = standard["error"] as JsonObject
    val extra = mutableMapOf<String, JsonElement>()
    when (failure) {
        is WindowsRegionPause -> {
            failure.original?.let { extra["googleError"] = it.toJson() }
            val note = failure.message.orEmpty()
            extra["localNote"] = JsonPrimitive(note)
            failure.original?.message?.takeIf { it.isNotBlank() }?.let { original ->
                // Some OpenAI clients (including chat error popups) display only error.message.
                extra["message"] = JsonPrimitive((if (failure.previous) "上次触发暂停的 Google 原文：\n" else "") +
                    original + "\n" + note)
            }
            if (protocol == ApiProtocol.OPENAI) {
                extra["code"] = JsonPrimitive(if (failure.previous) "local_region_paused" else "google_region_unsupported")
            }
        }
        is WindowsGoogleFailure -> {
            extra["googleError"] = failure.original.toJson()
            extra["localNote"] = JsonPrimitive("Google 返回错误。网关按 " + failure.upstream.kind + " 处理，状态码 " + failure.status + "。")
        }
    }
    if (protocol != ApiProtocol.OPENAI) return if (extra.isEmpty()) standard else JsonObject(standard + ("error" to JsonObject(error + extra)))
    extra["http_status"] = JsonPrimitive(failure.status)
    val upstream = (failure as? WindowsGoogleFailure)?.upstream ?: failure as? UpstreamFailure
    if (upstream != null) {
        val rpcStatus = upstream.rpcStatus?.takeIf { it in googleRpcStatuses }
        val code = when (upstream.kind) {
            UpstreamFailureKind.AUTH -> "google_auth_required"
            UpstreamFailureKind.VERIFICATION -> "google_verification_required"
            UpstreamFailureKind.REGION -> "google_region_unsupported"
            UpstreamFailureKind.HIGH_DEMAND -> "google_high_demand"
            UpstreamFailureKind.TEMPORARY_LIMIT -> "google_rate_limit"
            UpstreamFailureKind.DAILY_LIMIT -> "google_daily_quota"
            UpstreamFailureKind.OTHER -> rpcStatus?.let { "google_" + it.lowercase() } ?: "google_http_" + failure.status
        }
        extra["code"] = JsonPrimitive(code)
        if (rpcStatus != null) extra["upstream_status"] = JsonPrimitive(rpcStatus)
    }
    return JsonObject(standard + ("error" to JsonObject(error + extra)))
}

@kotlinx.serialization.Serializable
internal data class WindowsDirectoryRefreshResult(
    val loaded: Boolean,
    val message: String? = null,
    val googleError: GoogleNativeErrorDetails? = null,
)
private val googleRpcStatuses = setOf(
    "CANCELLED", "UNKNOWN", "INVALID_ARGUMENT", "DEADLINE_EXCEEDED", "NOT_FOUND", "ALREADY_EXISTS",
    "PERMISSION_DENIED", "RESOURCE_EXHAUSTED", "FAILED_PRECONDITION", "ABORTED", "OUT_OF_RANGE",
    "UNIMPLEMENTED", "INTERNAL", "UNAVAILABLE", "DATA_LOSS", "UNAUTHENTICATED",
)
