package com.gggateway.gateway

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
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
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class WaaSessionChallenge(
    val challengeId: String,
    val inlineScript: String,
    val scriptUrl: String?,
    val scriptDigest: String,
    val bytecode: String,
    val entryGlobal: String,
    val bootstrapPayload: String,
)

data class WaaBootstrapFlags(
    val ids: List<Double>,
    val buckets: List<Int>,
    val persistedToken: String?,
)

data class WaaPageMetadata(
    val apiKey: String,
    val email: String,
    val authUser: Int?,
    val finalUrl: String,
)

data class WaaLoggingContextResult(
    val extensionHeader: String,
    val acceptTermsBody: String?,
)

data class WaaRawExchange(
    val statusCode: Int,
    val elapsedMs: Long,
    val requestBody: String,
    val rawResponseBody: String,
    val decodedResponseBody: String,
    val errorMessage: String?,
)

sealed class WaaFailure(message: String) : Exception(message) {
    class NotSignedIn : WaaFailure("该账号尚未登录 Google AI Studio，请先网页登录或导入 Cookie。")
    class AuthRequired(message: String, val upstreamHttpStatus: Int? = null, val upstreamStatus: String? = null, val nativeMessage: String? = null) : WaaFailure(message)
    class VerificationRequired(message: String, val upstreamHttpStatus: Int? = null, val upstreamStatus: String? = null, val nativeMessage: String? = null) : WaaFailure(message)
    class RegionUnsupported(message: String, val upstreamHttpStatus: Int? = null, val upstreamStatus: String? = null, val nativeMessage: String? = null) : WaaFailure(message)
    class InvalidChallenge(detail: String) : WaaFailure("WAA Challenge 解析失败：$detail")
    class ScriptDigestMismatch(expected: String, actual: String) :
        WaaFailure("WAA 解释器摘要校验失败（期望 ${expected.take(12)}，实际 ${actual.take(12)}）。")
    class HttpFailure(val endpoint: String, val statusCode: Int, detail: String, val upstreamStatus: String? = null, val nativeMessage: String? = null) :
        WaaFailure("$endpoint 返回 HTTP $statusCode：$detail")
}

object WaaProtocol {
    const val CREATE_URL = "https://waa-pa.clients6.google.com/\$rpc/google.internal.waa.v1.Waa/Create"
    const val LOGGING_CONTEXT_URL = "${Playground.RPC}/GetLoggingContext"
    const val ACCEPT_TERMS_URL = "${Playground.RPC}/AcceptTerms"

    const val REQUEST_KEY = "lmnUSbltwc5ULv48iKLX"
    const val WAA_API_KEY = "AIzaSyBGb5fGAyC-pRcRU6MUHb__b_vKha71HRE"
    const val VM_LIFETIME_MS = 12L * 3600L * 1000L

    private const val TERMS_USER_FIELD = 0
    private const val TERMS_PRIMARY_VERSION_FIELD = 2
    private const val TERMS_ACCEPTED_FIELD = 5
    private const val TERMS_SECONDARY_VERSION_FIELD = 6
    private const val TERMS_SURFACE_FIELD = 8

    private val apiKeyRegex = Regex(""""WIu0Nc":"([^"]{10,256})"""")
    private val emailRegex = Regex(""""oPEP7c":"([^"@\s]+@[^"\s]+)"""")
    private val authUserJsonRegex = Regex(""""QrtxK":(?:"(\d+)"|(\d+))""")
    private val authUserPathRegex = Regex("""^/u/(\d+)(?:/|$)""")

    fun makeVisitToken(): String {
        val raw = UUID.randomUUID().toString().lowercase(Locale.ROOT).toByteArray(Charsets.UTF_8)
        return "v1_${Base64.getEncoder().encodeToString(raw)}"
    }

    fun sha256Base64Url(data: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(data))

    fun stripXssiPrefix(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith(")]}'")) trimmed.drop(4).trim() else trimmed
    }

    fun decodedChallengeText(raw: String): String {
        val cleaned = stripXssiPrefix(raw)
        val outer = runCatching { parseJson(cleaned) as? JsonArray }.getOrNull()
        if (outer != null && outer.size > 1) {
            val encoded = outer[1].text.orEmpty()
            if (encoded.isNotEmpty()) {
                val decoded = runCatching { Base64.getMimeDecoder().decode(encoded) }.getOrNull()
                if (decoded != null) {
                    val shifted = ByteArray(decoded.size) { idx -> ((decoded[idx].toInt() + 97) and 0xFF).toByte() }
                    val text = String(shifted, Charsets.UTF_8)
                    if (text.isNotEmpty()) return text
                }
            }
        }
        return cleaned
    }

    fun parseChallenge(raw: String): WaaSessionChallenge {
        val cleaned = stripXssiPrefix(raw)
        val outer = runCatching { parseJson(cleaned) as? JsonArray }.getOrNull()
            ?: throw WaaFailure.InvalidChallenge("响应不是 JSON 数组")

        val fields: JsonArray = when {
            outer.size > 1 && !outer[1].text.isNullOrEmpty() -> {
                val encoded = outer[1].text.orEmpty()
                val decoded = runCatching { Base64.getMimeDecoder().decode(encoded) }.getOrNull()
                    ?: throw WaaFailure.InvalidChallenge("Challenge Base64 无效")
                val shifted = ByteArray(decoded.size) { idx -> ((decoded[idx].toInt() + 97) and 0xFF).toByte() }
                runCatching { parseJson(String(shifted, Charsets.UTF_8)) as? JsonArray }.getOrNull()
                    ?: throw WaaFailure.InvalidChallenge("解码后的 Challenge 不是 JSON 数组")
            }
            outer.firstOrNull() is JsonArray && (outer.first() as JsonArray).isNotEmpty() -> outer.first() as JsonArray
            else -> throw WaaFailure.InvalidChallenge("响应缺少 Challenge 载荷")
        }

        if (fields.size < 6) {
            throw WaaFailure.InvalidChallenge("Challenge 字段数量不足（${fields.size}）")
        }

        val challengeId = fields[0].text.orEmpty()
        val inlineScript = firstNonEmptyString(fields[1])
        val rawPath = firstNonEmptyString(fields[2])
        val scriptUrl = if (rawPath.isNotEmpty()) {
            val normalized = if (rawPath.startsWith("https:", ignoreCase = true) || rawPath.startsWith("http:", ignoreCase = true)) {
                rawPath
            } else {
                "https:$rawPath"
            }
            normalized.toHttpUrlOrNull()?.toString()
        } else {
            null
        }
        val scriptDigest = fields[3].text.orEmpty()
        val bytecode = fields[4].text.orEmpty()
        val entryGlobal = fields[5].text.orEmpty()
        val bootstrapPayload = if (fields.size > 7) fields[7].text.orEmpty() else ""

        if (scriptDigest.isEmpty() || bytecode.isEmpty() || entryGlobal.isEmpty()) {
            throw WaaFailure.InvalidChallenge("Challenge 缺少解释器摘要、程序或全局入口名")
        }

        return WaaSessionChallenge(
            challengeId = challengeId,
            inlineScript = inlineScript,
            scriptUrl = scriptUrl,
            scriptDigest = scriptDigest,
            bytecode = bytecode,
            entryGlobal = entryGlobal,
            bootstrapPayload = bootstrapPayload,
        )
    }

    fun decodeBootstrapFlags(rawPayload: String): WaaBootstrapFlags {
        val trimmed = rawPayload.trim()
        if (trimmed.isEmpty()) return WaaBootstrapFlags(emptyList(), emptyList(), null)
        val root = runCatching { parseJson(trimmed) as? JsonArray }.getOrNull()
            ?: return WaaBootstrapFlags(emptyList(), emptyList(), null)

        val persistedToken = root.getOrNull(4)?.text?.takeIf(String::isNotEmpty)
        val pairs = (root.getOrNull(5) as? JsonArray).orEmpty().mapNotNull { entry ->
            val tuple = entry as? JsonArray ?: return@mapNotNull null
            val id = tuple.getOrNull(0)?.number ?: return@mapNotNull null
            val rank = tuple.getOrNull(1)?.number ?: return@mapNotNull null
            id to (if (rank <= 53.0) 1 else 2)
        }
        val ordered = pairs.filter { it.second == 1 } + pairs.filter { it.second == 2 }
        return WaaBootstrapFlags(
            ids = ordered.map { it.first },
            buckets = ordered.map { it.second },
            persistedToken = persistedToken,
        )
    }

    fun serializeLoggingContextExtension(raw: String): ByteArray {
        val cleaned = stripXssiPrefix(raw)
        val fields = runCatching { parseJson(cleaned) as? JsonArray }.getOrNull()
            ?: throw WaaFailure.InvalidChallenge("GetLoggingContext 响应不是 JSON 数组")

        val out = ByteArrayOutputStream()
        for (index in fields.indices) {
            val fieldNumber = (index + 1).toLong()
            val item = fields[index] as? JsonPrimitive ?: continue
            if (item == JsonNull) continue
            when {
                item.isString -> writeBytesField(fieldNumber, item.content.toByteArray(Charsets.UTF_8), out)
                item.booleanOrNull != null -> writeVarintField(fieldNumber, if (item.booleanOrNull == true) 1L else 0L, out)
                item.longOrNull != null -> writeVarintField(fieldNumber, item.longOrNull!!, out)
                item.doubleOrNull != null -> {
                    val number = item.doubleOrNull!!
                    if (!number.isFinite() || number != Math.rint(number) || number < Long.MIN_VALUE.toDouble() || number >= 9223372036854775808.0) {
                        throw WaaFailure.InvalidChallenge("GetLoggingContext 包含非整型数值字段（位置 $fieldNumber）")
                    }
                    writeVarintField(fieldNumber, number.toLong(), out)
                }
            }
        }
        return out.toByteArray()
    }

    private data class LoggingContextTermsState(
        val accepted: Boolean,
        val primaryVersion: Long,
        val secondaryVersion: Long?,
        val onboardingCode: Long?,
    )

    private fun parseTermsState(loggingContextRaw: String): LoggingContextTermsState? {
        val fields = runCatching { parseJson(stripXssiPrefix(loggingContextRaw)) as? JsonArray }.getOrNull()
            ?: return null
        if (fields.size <= 6 || fields[5] == JsonNull || fields[6] == JsonNull) return null
        val accepted = fields[5].boolean ?: fields[5].long?.let { it != 0L } ?: return null
        val primaryVersion = fields[6].long ?: 0L
        val secondaryVersion = fields.getOrNull(14)?.long?.takeIf { it != 0L }
        val onboardingCode = fields.getOrNull(9)?.takeIf { it != JsonNull }?.long
        return LoggingContextTermsState(accepted, primaryVersion, secondaryVersion, onboardingCode)
    }

    fun buildTermsAcceptancePayload(loggingContextRaw: String): String? {
        val state = parseTermsState(loggingContextRaw) ?: return null
        if (state.accepted) return null
        val surface = if (state.onboardingCode == null || state.onboardingCode == 0L) 5 else 1
        return wire(
            TERMS_USER_FIELD to value("users/me"),
            TERMS_PRIMARY_VERSION_FIELD to value(state.primaryVersion.takeIf { it != 0L }),
            TERMS_ACCEPTED_FIELD to value(1),
            TERMS_SECONDARY_VERSION_FIELD to value(state.secondaryVersion),
            TERMS_SURFACE_FIELD to value(surface),
        ).toString()
    }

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

    private fun firstNonEmptyString(element: JsonElement): String {
        element.text?.takeIf(String::isNotEmpty)?.let { return it }
        val array = element as? JsonArray ?: return ""
        for (item in array) {
            item.text?.takeIf(String::isNotEmpty)?.let { return it }
        }
        return ""
    }

    private fun writeVarintField(fieldNumber: Long, value: Long, output: ByteArrayOutputStream) {
        writeVarint(fieldNumber shl 3, output)
        writeVarint(value, output)
    }

    private fun writeBytesField(fieldNumber: Long, bytes: ByteArray, output: ByteArrayOutputStream) {
        writeVarint((fieldNumber shl 3) or 2L, output)
        writeVarint(bytes.size.toLong(), output)
        output.write(bytes)
    }

    private fun writeVarint(initial: Long, output: ByteArrayOutputStream) {
        var value = initial
        while ((value and -0x80L) != 0L) {
            output.write(((value and 0x7FL) or 0x80L).toInt())
            value = value ushr 7
        }
        output.write(value.toInt())
    }
}

object WaaShellBridge {
    const val SHELL_HTML =
        "<!doctype html>\n" +
            "<html lang=\"en\">\n" +
            "<head><meta charset=\"utf-8\"><title>Google AI Studio</title></head>\n" +
            "<body><ms-prompt-box><textarea id=\"gg-prompt-input\"></textarea></ms-prompt-box></body>\n" +
            "</html>"

    const val COMPATIBILITY_SHELL_CSP =
        "default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'; style-src 'unsafe-inline'; " +
            "img-src data: blob:; media-src data: blob:; font-src data:; frame-src https://aistudio.google.com; " +
            "connect-src 'none'; worker-src 'none'; object-src 'none'; form-action 'none'"

    const val COMPATIBILITY_SHELL_HTML =
        "<!doctype html>\n" +
            "<html lang=\"en\">\n" +
            "<head><meta charset=\"utf-8\"><meta http-equiv=\"Content-Security-Policy\" content=\"$COMPATIBILITY_SHELL_CSP\"><title>Google AI Studio</title></head>\n" +
            "<body><ms-prompt-box><textarea id=\"gg-prompt-input\"></textarea></ms-prompt-box></body>\n" +
            "</html>"

    const val SANDBOX_FRAME_CSP =
        "default-src 'none'; script-src 'unsafe-inline' 'unsafe-eval'; style-src 'unsafe-inline'; " +
            "img-src data: blob:; media-src data: blob:; font-src data:; frame-src 'none'; " +
            "connect-src 'none'; worker-src 'none'; object-src 'none'; form-action 'none'"

    val SANDBOX_FRAME_HEADERS: Map<String, String> = mapOf(
        "Cache-Control" to "no-store",
        "Content-Security-Policy" to SANDBOX_FRAME_CSP,
    )

    const val SANDBOX_FRAME_HTML = "<!DOCTYPE html>"

    fun classifyInvalidProof(proof: String): String {
        if (proof.isEmpty()) return "empty"
        val kind = when {
            proof.startsWith("FNL", ignoreCase = true) -> when {
                "SecurityError" in proof -> "FNL/SecurityError"
                "TypeError" in proof -> "FNL/TypeError"
                "ReferenceError" in proof -> "FNL/ReferenceError"
                else -> "FNL"
            }
            proof.startsWith("~") -> "tilde-error"
            proof.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } -> "hex-fallback"
            else -> "non-bang"
        }
        return "$kind, len=${proof.length}"
    }

    enum class CompatibilityShellDecision { PASS_LOCAL, SYNTHETIC_SANDBOX_HTML, BLOCK_EMPTY }

    fun classifyCompatibilityShellRequest(
        scheme: String?,
        host: String?,
        port: Int,
        userInfo: String?,
        path: String?,
        method: String?,
        isForMainFrame: Boolean,
        acceptHeader: String?,
    ): CompatibilityShellDecision {
        val normalizedScheme = scheme?.lowercase(Locale.ROOT)
        if (normalizedScheme == "data" || normalizedScheme == "about" || normalizedScheme == "blob") {
            return CompatibilityShellDecision.PASS_LOCAL
        }
        val sameStudioOrigin = normalizedScheme == "https" &&
            host.equals("aistudio.google.com", ignoreCase = true) &&
            port in setOf(-1, 443) &&
            userInfo == null
        val isSandboxFrame = !isForMainFrame &&
            method.equals("GET", ignoreCase = true) &&
            sameStudioOrigin &&
            (path?.contains("bscframe", ignoreCase = true) == true ||
                acceptHeader?.contains("text/html", ignoreCase = true) == true)
        return if (isSandboxFrame) {
            CompatibilityShellDecision.SYNTHETIC_SANDBOX_HTML
        } else {
            CompatibilityShellDecision.BLOCK_EMPTY
        }
    }

    private fun jsString(text: String): String = JsonPrimitive(text).toString()

    fun initVmExpression(
        scriptDigest: String,
        interpreterSource: String,
        entryGlobal: String,
        bytecode: String,
        flags: WaaBootstrapFlags,
    ): String {
        val idsJson = JsonArray(flags.ids.map(::JsonPrimitive)).toString()
        val bucketsJson = JsonArray(flags.buckets.map(::JsonPrimitive)).toString()
        val tokenJson = jsString(flags.persistedToken.orEmpty())
        return """
            (async () => {
              if (typeof Object.hasOwn !== "function") {
                Object.defineProperty(Object, "hasOwn", {
                  value: function (target, property) {
                    if (target === null || target === undefined) {
                      throw new TypeError("Cannot convert undefined or null to object");
                    }
                    return Object.prototype.hasOwnProperty.call(Object(target), property);
                  },
                  configurable: true,
                  writable: true
                });
              }
              if (window.__waaVM && typeof window.__waaVM.shutdown === "function") {
                try { window.__waaVM.shutdown(); } catch (_) {}
              }
              window.__waaVM = null;

              const digest = ${jsString(scriptDigest)};
              const entry = ${jsString(entryGlobal)};
              if (!entry) throw new Error("缺少 WAA 全局入口名");

              if (window.__waaScriptDigest !== digest || !window[entry] || typeof window[entry].a !== "function") {
                const source = ${jsString(interpreterSource)};
                if (!source) throw new Error("WAA 解释器源码为空");
                const script = document.createElement("script");
                script.textContent = source;
                (document.head || document.documentElement).appendChild(script);
                script.remove();
                window.__waaScriptDigest = digest;
              }

              const holder = window[entry];
              if (!holder || typeof holder.a !== "function") {
                throw new Error("WAA 解释器未暴露初始化函数: " + entry);
              }

              const bootstrapFlags = [$idsJson, $bucketsJson];
              const savedToken = $tokenJson;
              const initialState = savedToken.length > 0 ? savedToken : undefined;
              const noop = function () {};
              const loggers = [noop, noop, noop, noop];

              await new Promise((resolve, reject) => {
                let settled = false;
                const timer = setTimeout(() => {
                  if (!settled) {
                    settled = true;
                    reject(new Error("WAA VM 初始化超时"));
                  }
                }, 15000);
                try {
                  holder.a(
                    ${jsString(bytecode)},
                    function (snapshotFn, shutdownFn) {
                      if (settled) return;
                      settled = true;
                      clearTimeout(timer);
                      if (typeof snapshotFn !== "function") {
                        reject(new Error("WAA 解释器未返回 snapshot 函数"));
                        return;
                      }
                      window.__waaVM = {
                        snapshot: snapshotFn,
                        shutdown: typeof shutdownFn === "function" ? shutdownFn : null
                      };
                      resolve(true);
                    },
                    true,
                    undefined,
                    noop,
                    bootstrapFlags,
                    initialState,
                    false,
                    loggers
                  );
                } catch (err) {
                  if (!settled) {
                    settled = true;
                    clearTimeout(timer);
                    reject(err);
                  }
                }
              });
              return { ok: true };
            })()
        """.trimIndent()
    }

    fun snapshotExpression(digest: String, promptSample: String): String = """
        (async () => {
          const vm = window.__waaVM;
          if (!vm || typeof vm.snapshot !== "function") {
            throw new Error("WAA VM 尚未就绪");
          }
          const field = document.getElementById("gg-prompt-input") || document.querySelector("ms-prompt-box textarea");
          const digestText = ${jsString(digest)};
          const nextSample = ${jsString(promptSample)};
          if (field && (digestText.length > 0 || nextSample.length > 0)) {
            const sampleText = nextSample.length > 0 ? nextSample : "hi";
            field.value = sampleText;
            try {
              field.dispatchEvent(new window.InputEvent("input", { bubbles: true, inputType: "insertText", data: sampleText }));
            } catch (_) {
              field.dispatchEvent(new window.Event("input", { bubbles: true }));
            }
            field.dispatchEvent(new window.Event("change", { bubbles: true }));
          }
          const binding = digestText.length > 0 ? { content: digestText } : undefined;
          try {
            const proof = await new Promise((resolve, reject) => {
              let settled = false;
              const timer = setTimeout(() => {
                if (!settled) {
                  settled = true;
                  reject(new Error("WAA snapshot 计算超时"));
                }
              }, 15000);
              try {
                vm.snapshot(
                  function (value) {
                    if (settled) return;
                    settled = true;
                    clearTimeout(timer);
                    resolve(String(value || ""));
                  },
                  [binding, undefined, undefined, undefined]
                );
              } catch (err) {
                if (!settled) {
                  settled = true;
                  clearTimeout(timer);
                  reject(err);
                }
              }
            });
            return { proof };
          } finally {
            if (field && field.value !== "") {
              field.value = "";
            }
          }
        })()
    """.trimIndent()

    const val SHUTDOWN_EXPRESSION = """
        (() => {
          if (window.__waaVM && typeof window.__waaVM.shutdown === "function") {
            try { window.__waaVM.shutdown(); } catch (_) {}
          }
          window.__waaVM = null;
          return { ok: true };
        })()
    """
}

class WaaInterpreterCache(private val cacheDir: File? = null) {
    private val memory = ConcurrentHashMap<String, String>()

    suspend fun load(hash: String): String? {
        memory[hash]?.let { return it }
        val file = fileFor(hash) ?: return null
        return withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext null
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@withContext null
            if (WaaProtocol.sha256Base64Url(bytes) != hash) return@withContext null
            val text = bytes.toString(Charsets.UTF_8)
            memory[hash] = text
            text
        }
    }

    suspend fun store(source: String, hash: String) {
        val bytes = source.toByteArray(Charsets.UTF_8)
        if (WaaProtocol.sha256Base64Url(bytes) != hash) return
        memory[hash] = source
        val file = fileFor(hash) ?: return
        withContext(Dispatchers.IO) {
            runCatching {
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${file.name}.${UUID.randomUUID()}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(bytes)
                    tmp.delete()
                }
            }
        }
    }

    private fun fileFor(hash: String): File? {
        val dir = cacheDir ?: return null
        val safe = hash.filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        if (safe.isEmpty()) return null
        return File(dir, "$safe.js")
    }
}

interface WaaCookieBridge {
    suspend fun cookiesFor(url: String): String
    suspend fun acceptSetCookies(url: String, headers: List<String>)
}

class WaaNetworkClient(
    private val client: OkHttpClient = defaultHttpClient,
    private val pageOrigin: String = Playground.ORIGIN,
    private val loggingContextUrl: String = WaaProtocol.LOGGING_CONTEXT_URL,
    private val acceptTermsUrl: String = WaaProtocol.ACCEPT_TERMS_URL,
    private val createUrl: String = WaaProtocol.CREATE_URL,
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
                    if (WaaProtocol.isGoogleAccountsHost(host)) {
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
            return WaaProtocol.extractPageMetadata(body.toString(Charsets.UTF_8), finalUrl = targetUrl)
        }
        throw WaaFailure.HttpFailure("AI Studio 页面", 310, "重定向次数过多")
    }

    suspend fun fetchLoggingContext(
        authUser: Int,
        apiKey: String,
        visitId: String,
        userAgent: String,
        cookieBridge: WaaCookieBridge,
    ): WaaLoggingContextResult {
        val headers = buildRpcHeaders(loggingContextUrl, authUser, apiKey, visitId, userAgent, cookieBridge)
        val (code, respHeaders, body) = postRpc(loggingContextUrl, "[]", headers, timeoutSeconds = 12)
        val setCookies = respHeaders.values("Set-Cookie")
        if (setCookies.isNotEmpty()) {
            cookieBridge.acceptSetCookies(loggingContextUrl, setCookies)
        }
        val text = body.toString(Charsets.UTF_8)
        if (code != 200) {
            throw classifyRpcError("GetLoggingContext", code, text)
        }
        val encoded = WaaProtocol.serializeLoggingContextExtension(text)
        val acceptBody = WaaProtocol.buildTermsAcceptancePayload(text)
        return WaaLoggingContextResult(
            extensionHeader = Base64.getEncoder().encodeToString(encoded),
            acceptTermsBody = acceptBody,
        )
    }

    suspend fun submitAcceptTerms(
        authUser: Int,
        apiKey: String,
        visitId: String,
        bodyJson: String,
        userAgent: String,
        cookieBridge: WaaCookieBridge,
    ) {
        val headers = buildRpcHeaders(acceptTermsUrl, authUser, apiKey, visitId, userAgent, cookieBridge)
        val (code, respHeaders, body) = postRpc(acceptTermsUrl, bodyJson, headers, timeoutSeconds = 12)
        val setCookies = respHeaders.values("Set-Cookie")
        if (setCookies.isNotEmpty()) {
            cookieBridge.acceptSetCookies(acceptTermsUrl, setCookies)
        }
        if (code != 200) {
            throw classifyRpcError("AcceptTerms", code, body.toString(Charsets.UTF_8))
        }
    }

    suspend fun createChallenge(
        authUser: Int,
        refresh: Pair<String, String>?,
        userAgent: String,
        cookieBridge: WaaCookieBridge,
        onRawExchange: (suspend (WaaRawExchange) -> Unit)? = null,
    ): WaaSessionChallenge {
        val headers = buildRpcHeaders(createUrl, authUser, WaaProtocol.WAA_API_KEY, null, userAgent, cookieBridge)
        val payload = buildList<JsonElement> {
            add(JsonPrimitive(WaaProtocol.REQUEST_KEY))
            if (refresh != null) {
                add(JsonPrimitive(refresh.first))
                add(JsonPrimitive(refresh.second))
            }
        }
        val requestBody = JsonArray(payload).toString()
        val startedAt = System.nanoTime()
        val (code, respHeaders, body) = postRpc(createUrl, requestBody, headers, timeoutSeconds = 15)
        val elapsedMs = ((System.nanoTime() - startedAt) / 1_000_000L).coerceAtLeast(0L)
        val setCookies = respHeaders.values("Set-Cookie")
        if (setCookies.isNotEmpty()) {
            cookieBridge.acceptSetCookies(createUrl, setCookies)
        }
        val text = body.toString(Charsets.UTF_8)
        val decodedText = WaaProtocol.decodedChallengeText(text)
        if (code != 200) {
            val failure = classifyRpcError("Waa/Create", code, text)
            onRawExchange?.invoke(
                WaaRawExchange(
                    statusCode = code,
                    elapsedMs = elapsedMs,
                    requestBody = requestBody,
                    rawResponseBody = text,
                    decodedResponseBody = decodedText,
                    errorMessage = failure.message,
                ),
            )
            throw failure
        }
        return try {
            val challenge = WaaProtocol.parseChallenge(text)
            onRawExchange?.invoke(
                WaaRawExchange(
                    statusCode = code,
                    elapsedMs = elapsedMs,
                    requestBody = requestBody,
                    rawResponseBody = text,
                    decodedResponseBody = decodedText,
                    errorMessage = null,
                ),
            )
            challenge
        } catch (error: Exception) {
            onRawExchange?.invoke(
                WaaRawExchange(
                    statusCode = code,
                    elapsedMs = elapsedMs,
                    requestBody = requestBody,
                    rawResponseBody = text,
                    decodedResponseBody = decodedText,
                    errorMessage = error.message,
                ),
            )
            throw error
        }
    }

    suspend fun loadInterpreter(
        challenge: WaaSessionChallenge,
        userAgent: String,
        cookieBridge: WaaCookieBridge,
        cache: WaaInterpreterCache,
    ): String {
        if (challenge.inlineScript.isNotEmpty()) {
            val actual = WaaProtocol.sha256Base64Url(challenge.inlineScript.toByteArray(Charsets.UTF_8))
            if (actual != challenge.scriptDigest) {
                throw WaaFailure.ScriptDigestMismatch(challenge.scriptDigest, actual)
            }
            cache.store(challenge.inlineScript, challenge.scriptDigest)
            return challenge.inlineScript
        }
        cache.load(challenge.scriptDigest)?.let { return it }
        val url = challenge.scriptUrl ?: throw WaaFailure.InvalidChallenge("缺少 WAA 解释器下载地址")

        val cookieHeader = cookieBridge.cookiesFor(url)
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "*/*")
            .header("Referer", "${Playground.ORIGIN}/")
            .header("User-Agent", userAgent.ifBlank { BrowserUserAgent.FALLBACK })
            .header("Accept-Language", Locale.getDefault().toLanguageTag())
            .header("Sec-Fetch-Dest", "script")
            .header("Sec-Fetch-Mode", "no-cors")
            .header("Sec-Fetch-Site", "same-site")
            .apply {
                if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader)
            }
            .build()

        val (code, _, body) = execute(request, timeoutSeconds = 20, maxBytes = 8 * 1024 * 1024)
        if (code != 200) {
            throw WaaFailure.HttpFailure("WAA 解释器", code, "下载失败")
        }
        val actual = WaaProtocol.sha256Base64Url(body)
        if (actual != challenge.scriptDigest) {
            throw WaaFailure.ScriptDigestMismatch(challenge.scriptDigest, actual)
        }
        val source = body.toString(Charsets.UTF_8)
        cache.store(source, challenge.scriptDigest)
        return source
    }

    private suspend fun buildRpcHeaders(
        url: String,
        authUser: Int,
        apiKey: String,
        visitId: String?,
        userAgent: String,
        cookieBridge: WaaCookieBridge,
    ): Map<String, String> {
        val rawCookies = cookieBridge.cookiesFor(url)
        val parsed = CookieImport.parseHeader(rawCookies)
        val authorization = SessionMaterial.computeSapisidAuthorization(parsed) ?: throw WaaFailure.NotSignedIn()
        val cookieHeader = parsed.joinToString("; ") { (k, v) -> "$k=$v" }
        return buildMap {
            put("content-type", "application/json+protobuf")
            put("accept", "*/*")
            put("accept-language", Locale.getDefault().toLanguageTag())
            put("sec-fetch-dest", "empty")
            put("sec-fetch-mode", "cors")
            put("sec-fetch-site", "same-site")
            put("x-user-agent", "grpc-web-javascript/0.1")
            put("x-goog-api-key", apiKey)
            put("x-goog-authuser", authUser.coerceAtLeast(0).toString())
            put("authorization", authorization)
            put("cookie", cookieHeader)
            put("origin", Playground.ORIGIN)
            put("referer", "${Playground.ORIGIN}/")
            put("user-agent", userAgent.ifBlank { BrowserUserAgent.FALLBACK })
            if (!visitId.isNullOrEmpty()) put("x-aistudio-visit-id", visitId)
        }
    }

    private fun classifyRpcError(endpoint: String, statusCode: Int, rawBody: String): WaaFailure {
        val failure = UpstreamFailure(statusCode, rawBody)
        return when (failure.kind) {
            UpstreamFailureKind.REGION -> WaaFailure.RegionUnsupported(failure.message.orEmpty(), statusCode, failure.rpcStatus, failure.nativeMessage)
            UpstreamFailureKind.VERIFICATION -> WaaFailure.VerificationRequired(failure.message.orEmpty(), statusCode, failure.rpcStatus, failure.nativeMessage)
            UpstreamFailureKind.AUTH -> if (statusCode == 401) {
                WaaFailure.AuthRequired(failure.message.orEmpty(), statusCode, failure.rpcStatus, failure.nativeMessage)
            } else {
                WaaFailure.HttpFailure(endpoint, statusCode, failure.message.orEmpty(), failure.rpcStatus, failure.nativeMessage)
            }
            else -> WaaFailure.HttpFailure(endpoint, statusCode, failure.message.orEmpty(), failure.rpcStatus, failure.nativeMessage)
        }
    }

    private suspend fun postRpc(
        url: String,
        bodyJson: String,
        headers: Map<String, String>,
        timeoutSeconds: Long,
    ): Triple<Int, okhttp3.Headers, ByteArray> {
        val request = Request.Builder()
            .url(url)
            .post(bodyJson.toRequestBody("application/json+protobuf".toMediaType()))
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .build()
        return execute(request, timeoutSeconds = timeoutSeconds, maxBytes = 4 * 1024 * 1024)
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
