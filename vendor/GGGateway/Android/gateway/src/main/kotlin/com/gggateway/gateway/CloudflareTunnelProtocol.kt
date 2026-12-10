package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

data class CloudflareTunnelToken(
    val accountTag: String,
    val tunnelId: UUID,
    val tunnelSecret: ByteArray,
    val endpoint: String = "",
    val rawToken: String = "",
) {
    val tunnelIdBytes: ByteArray
        get() = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putLong(tunnelId.mostSignificantBits)
            .putLong(tunnelId.leastSignificantBits)
            .array()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CloudflareTunnelToken) return false
        return accountTag == other.accountTag &&
            tunnelId == other.tunnelId &&
            tunnelSecret.contentEquals(other.tunnelSecret) &&
            endpoint == other.endpoint
    }

    override fun hashCode(): Int {
        var result = accountTag.hashCode()
        result = 31 * result + tunnelId.hashCode()
        result = 31 * result + tunnelSecret.contentHashCode()
        result = 31 * result + endpoint.hashCode()
        return result
    }

    companion object {
        private val tokenRegex = Regex("""(?:^|[\s="'])(eyJ[A-Za-z0-9+/_-]{16,}={0,2})(?:$|[\s"'])""")

        fun extractRawToken(input: String): String? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("eyJ") && trimmed.none(Char::isWhitespace)) {
                return trimmed
            }
            return tokenRegex.find(trimmed)?.groupValues?.getOrNull(1)
        }

        fun parse(input: String): CloudflareTunnelToken {
            val raw = extractRawToken(input)
                ?: throw IllegalArgumentException("未识别到有效的 Cloudflare Tunnel Token。")
            val jsonBytes = decodeBase64Flexible(raw)
                ?: throw IllegalArgumentException("Cloudflare Tunnel Token 的 Base64 格式无效。")
            val root = runCatching { parseJson(jsonBytes.decodeToString()) as? JsonObject }.getOrNull()
                ?: throw IllegalArgumentException("Cloudflare Tunnel Token 内容不是有效的 JSON。")
            val accountTag = root["a"].text?.trim().orEmpty()
            val tunnelIdRaw = root["t"].text?.trim().orEmpty()
            val secretB64 = root["s"].text?.trim().orEmpty()
            val endpoint = root["e"].text?.trim().orEmpty()
            if (accountTag.isEmpty() || tunnelIdRaw.isEmpty() || secretB64.isEmpty()) {
                throw IllegalArgumentException("Cloudflare Tunnel Token 缺少必要字段（a / t / s）。")
            }
            val tunnelId = runCatching { UUID.fromString(tunnelIdRaw) }.getOrNull()
                ?: throw IllegalArgumentException("Cloudflare Tunnel Token 中的隧道 ID 格式无效。")
            val secretBytes = decodeBase64Flexible(secretB64)
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("Cloudflare Tunnel Token 中的密钥无效。")
            return CloudflareTunnelToken(
                accountTag = accountTag,
                tunnelId = tunnelId,
                tunnelSecret = secretBytes,
                endpoint = endpoint,
                rawToken = raw,
            )
        }

        internal fun decodeBase64Flexible(encoded: String): ByteArray? {
            val cleaned = encoded.trim().replace('-', '+').replace('_', '/')
            val padded = when (cleaned.length % 4) {
                0 -> cleaned
                2 -> "$cleaned=="
                3 -> "$cleaned="
                else -> return null
            }
            return runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
        }
    }
}

internal object CloudflareHeaderCodec {
    const val INTERNAL_UPGRADE_HEADER = "cf-cloudflared-proxy-connection-upgrade"
    const val INTERNAL_TCP_PROXY_SRC_HEADER = "cf-cloudflared-proxy-src"
    const val CONTROL_STREAM_UPGRADE = "control-stream"
    const val CONFIGURATION_UPDATE_UPGRADE = "update-configuration"
    const val WEBSOCKET_UPGRADE = "websocket"

    const val REQUEST_USER_HEADERS = "cf-cloudflared-request-headers"
    const val RESPONSE_USER_HEADERS = "cf-cloudflared-response-headers"
    const val RESPONSE_META_HEADER = "cf-cloudflared-response-meta"

    const val RESPONSE_META_ORIGIN = """{"src":"origin"}"""
    const val RESPONSE_META_CFD = """{"src":"cloudflared"}"""

    private val rawEncoder = Base64.getEncoder().withoutPadding()

    fun isControlHeader(headerName: String): Boolean {
        val lower = headerName.lowercase(Locale.ROOT)
        return lower.startsWith(":") ||
            lower.startsWith("cf-int-") ||
            lower.startsWith("cf-cloudflared-") ||
            lower.startsWith("cf-proxy-")
    }

    fun isWebsocketClientHeader(headerName: String): Boolean {
        val lower = headerName.lowercase(Locale.ROOT)
        return lower == "sec-websocket-accept" || lower == "connection" || lower == "upgrade"
    }

    fun serializeResponseHeaders(headers: List<Pair<String, String>>): String {
        val out = StringBuilder()
        for ((name, value) in headers) {
            if (isControlHeader(name) && !isWebsocketClientHeader(name)) continue
            if (out.isNotEmpty()) out.append(';')
            out.append(rawEncoder.encodeToString(name.toByteArray(Charsets.UTF_8)))
            out.append(':')
            out.append(rawEncoder.encodeToString(value.toByteArray(Charsets.UTF_8)))
        }
        return out.toString()
    }

    fun deserializeHeaders(serialized: String): List<Pair<String, String>> {
        if (serialized.isEmpty()) return emptyList()
        val result = mutableListOf<Pair<String, String>>()
        for (pair in serialized.split(';')) {
            if (pair.isEmpty()) continue
            val colon = pair.indexOf(':')
            if (colon <= 0 || colon >= pair.lastIndex && pair.count { it == ':' } != 1) continue
            val name = CloudflareTunnelToken.decodeBase64Flexible(pair.substring(0, colon))?.decodeToString() ?: continue
            val value = CloudflareTunnelToken.decodeBase64Flexible(pair.substring(colon + 1))?.decodeToString() ?: continue
            result.add(name to value)
        }
        return result
    }

    fun extractHostnamesFromConfig(configJson: String): List<String> =
        runCatching { CloudflareIngressConfig.parse(configJson).forwardHostnames }.getOrElse {
            val root = runCatching { parseJson(configJson) as? JsonObject }.getOrNull() ?: return emptyList()
            val config = (root["config"] as? JsonObject) ?: root
            val ingress = config["ingress"] as? JsonArray ?: return emptyList()
            ingress.mapNotNull { rule ->
                (rule as? JsonObject)?.get("hostname").text?.trim()?.takeIf(String::isNotEmpty)
            }.distinct()
        }
}

internal sealed class CloudflareIngressAction {
    data class ForwardLocal(val port: Int) : CloudflareIngressAction()
    data class HttpStatus(val code: Int) : CloudflareIngressAction()
    data object HelloWorld : CloudflareIngressAction()
}

internal data class CloudflareIngressRule(
    val hostname: String,
    val pathPattern: String,
    val pathRegex: Regex?,
    val action: CloudflareIngressAction,
    val connectTimeoutMs: Long? = null,
) {
    fun matches(normalizedHost: String, requestPath: String): Boolean {
        val hostMatch = hostname.isEmpty() || hostname == "*" || matchHost(hostname, normalizedHost)
        val pathMatch = pathRegex == null || pathRegex.containsMatchIn(requestPath)
        return hostMatch && pathMatch
    }

    companion object {
        internal fun matchHost(ruleHost: String, reqHost: String): Boolean {
            if (ruleHost == reqHost) return true
            if (ruleHost.startsWith("*.")) {
                val suffix = ruleHost.removePrefix("*") // ".example.com"
                return reqHost.endsWith(suffix) && reqHost.length > suffix.length
            }
            return false
        }
    }
}

internal data class CloudflareIngressConfig(
    val version: Int,
    val rules: List<CloudflareIngressRule>,
) {
    val forwardHostnames: List<String> = rules
        .filter { it.action is CloudflareIngressAction.ForwardLocal }
        .mapNotNull { it.hostname.takeIf { h -> h.isNotEmpty() && h != "*" } }
        .distinct()

    fun match(hostHeader: String, rawPath: String): CloudflareIngressAction =
        matchCanonicalEncodedPath(hostHeader, canonicalEncodedPath(rawPath))

    fun matchRuleCanonicalEncodedPath(hostHeader: String, encodedPath: String): CloudflareIngressRule {
        val normalizedHost = stripHostPort(hostHeader).lowercase(Locale.ROOT)
        val normalizedPath = percentDecodePath(encodedPath)
        for (rule in rules) {
            if (rule.matches(normalizedHost, normalizedPath)) {
                return rule
            }
        }
        return rules.last()
    }

    fun matchCanonicalEncodedPath(hostHeader: String, encodedPath: String): CloudflareIngressAction =
        matchRuleCanonicalEncodedPath(hostHeader, encodedPath).action

    companion object {
        private val HTTP_STATUS_REGEX = Regex("""^http_status:(\d{3})$""", RegexOption.IGNORE_CASE)

        fun parse(rawJson: String): CloudflareIngressConfig {
            val root = runCatching { parseJson(rawJson) as? JsonObject }.getOrNull()
                ?: throw IllegalArgumentException("Invalid configuration JSON")
            val version = root["version"].integer ?: 0
            val configObj = (root["config"] as? JsonObject) ?: root

            val warpRouting = configObj["warp-routing"] as? JsonObject
            if (warpRouting?.get("enabled").boolean == true) {
                throw IllegalArgumentException("warp-routing is not supported")
            }

            val topConnectTimeoutMs = validateOriginRequest(configObj["originRequest"] as? JsonObject, "Top-level originRequest")

            val ingressArray = configObj["ingress"] as? JsonArray
                ?: throw IllegalArgumentException("Configuration is missing ingress rules")
            if (ingressArray.isEmpty()) {
                throw IllegalArgumentException("Configuration ingress list is empty")
            }

            val lastIndex = ingressArray.lastIndex
            val parsedRules = ingressArray.mapIndexed { idx, elem ->
                val obj = elem as? JsonObject
                    ?: throw IllegalArgumentException("Ingress rule #$idx must be a JSON object")
                val rawHost = obj["hostname"].text?.trim().orEmpty().lowercase(Locale.ROOT)
                val rawPath = obj["path"].text?.trim().orEmpty()
                val rawService = obj["service"].text?.trim().orEmpty()
                if (rawService.isEmpty()) {
                    throw IllegalArgumentException("Ingress rule #$idx is missing service")
                }

                val ruleConnectTimeoutMs = validateOriginRequest(obj["originRequest"] as? JsonObject, "Ingress rule #$idx originRequest")

                validateHostname(rawHost, idx)
                val isCatchAll = (rawHost.isEmpty() || rawHost == "*") && rawPath.isEmpty()
                if (idx < lastIndex && isCatchAll) {
                    throw IllegalArgumentException("Ingress rule #$idx is a catch-all rule and must be the last rule")
                }
                if (idx == lastIndex && !isCatchAll) {
                    throw IllegalArgumentException("Last ingress rule must be a catch-all rule")
                }

                val regex = if (rawPath.isNotEmpty()) {
                    runCatching { Regex(rawPath) }.getOrElse {
                        throw IllegalArgumentException("Ingress rule #$idx has invalid path regex: ${it.message}")
                    }
                } else null

                val action = parseService(rawService, idx)
                CloudflareIngressRule(
                    hostname = rawHost,
                    pathPattern = rawPath,
                    pathRegex = regex,
                    action = action,
                    connectTimeoutMs = ruleConnectTimeoutMs ?: topConnectTimeoutMs,
                )
            }

            return CloudflareIngressConfig(version = version, rules = parsedRules)
        }

        private val GO_DURATION_PART_REGEX = Regex("""([0-9]+(?:\.[0-9]+)?)(ns|us|µs|μs|ms|s|m|h)""")

        private fun validateOriginRequest(originRequest: JsonObject?, scope: String): Long? {
            if (originRequest == null) return null
            val access = originRequest["access"] as? JsonObject
            if (access?.get("required").boolean == true) {
                throw IllegalArgumentException("$scope requires Cloudflare Access origin verification, which is not supported")
            }
            for (key in listOf("httpHostHeader", "originServerName", "caPool", "proxyType")) {
                if (!originRequest[key].text?.trim().isNullOrEmpty()) {
                    throw IllegalArgumentException("$scope.$key is not supported by GG Gateway")
                }
            }
            // Note: disableChunkedEncoding=true is already satisfied because GG Gateway forwards
            // fixed Content-Length bodies to loopback.
            for (key in listOf("noTLSVerify", "http2Origin", "bastionMode", "matchSNItoHost")) {
                if (originRequest[key].boolean == true) {
                    throw IllegalArgumentException("$scope.$key is not supported by GG Gateway")
                }
            }
            val proxyPort = originRequest["proxyPort"].integer
            if (proxyPort != null && proxyPort > 0) {
                throw IllegalArgumentException("$scope.proxyPort is not supported by GG Gateway")
            }
            val ipRules = originRequest["ipRules"] as? JsonArray
            if (ipRules != null && ipRules.isNotEmpty()) {
                throw IllegalArgumentException("$scope.ipRules is not supported by GG Gateway")
            }
            return parseDurationMilliseconds(originRequest["connectTimeout"], "$scope.connectTimeout")
        }

        private const val MAX_CONNECT_TIMEOUT_MS: Long = Int.MAX_VALUE.toLong()

        private fun parseDurationMilliseconds(element: JsonElement?, field: String): Long? {
            if (element == null || element == JsonNull) return null
            val primitive = element as? JsonPrimitive
                ?: throw IllegalArgumentException("$field has unsupported type")
            if (primitive.isString) {
                val trimmed = primitive.content.trim()
                if (trimmed.isEmpty()) return null
                val totalMs = parseGoDurationMs(trimmed)
                    ?: throw IllegalArgumentException("$field has invalid duration: ${primitive.content}")
                if (totalMs == 0L) return 0L
                if (totalMs !in 1L..MAX_CONNECT_TIMEOUT_MS) {
                    throw IllegalArgumentException("$field is out of supported range")
                }
                return totalMs
            }
            val longVal = primitive.long
            if (longVal != null) {
                if (longVal < 0L) throw IllegalArgumentException("$field cannot be negative")
                if (longVal == 0L) return 0L
                if (longVal > MAX_CONNECT_TIMEOUT_MS / 1_000L) {
                    throw IllegalArgumentException("$field is out of supported range")
                }
                return longVal * 1_000L
            }
            val doubleVal = primitive.number
            if (doubleVal != null) {
                if (doubleVal < 0.0) throw IllegalArgumentException("$field cannot be negative")
                if (doubleVal == 0.0) return 0L
                val ms = doubleVal * 1_000.0
                if (!ms.isFinite() || ms < 1.0 || ms > MAX_CONNECT_TIMEOUT_MS.toDouble()) {
                    throw IllegalArgumentException("$field is out of supported range")
                }
                return Math.round(ms)
            }
            throw IllegalArgumentException("$field has invalid value: ${primitive.content}")
        }

        private fun parseGoDurationMs(text: String): Long? {
            if (text.startsWith("-")) return null
            if (text == "0") return 0L
            var consumed = 0
            var totalMs = 0.0
            for (m in GO_DURATION_PART_REGEX.findAll(text)) {
                if (m.range.first != consumed) return null
                consumed = m.range.last + 1
                val num = m.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
                val delta = when (m.groupValues[2]) {
                    "ns" -> num / 1_000_000.0
                    "us", "µs", "μs" -> num / 1_000.0
                    "ms" -> num
                    "s" -> num * 1_000.0
                    "m" -> num * 60_000.0
                    "h" -> num * 3_600_000.0
                    else -> return null
                }
                totalMs += delta
                if (!totalMs.isFinite() || totalMs > MAX_CONNECT_TIMEOUT_MS.toDouble()) return null
            }
            if (consumed == 0 || consumed != text.length) return null
            val rounded = Math.round(totalMs)
            if (totalMs > 0.0 && rounded == 0L) return null
            if (rounded > MAX_CONNECT_TIMEOUT_MS) return null
            return rounded
        }

        private fun validateHostname(hostname: String, index: Int) {
            if (hostname.isEmpty() || hostname == "*") return
            if (':' in hostname) {
                throw IllegalArgumentException("Ingress rule #$index hostname cannot contain a port: $hostname")
            }
            val stars = hostname.count { it == '*' }
            if (stars > 1 || (stars == 1 && !hostname.startsWith("*."))) {
                throw IllegalArgumentException("Ingress rule #$index has unsupported wildcard hostname: $hostname")
            }
        }

        private fun parseService(service: String, index: Int): CloudflareIngressAction {
            if (service.equals("hello_world", ignoreCase = true) || service.equals("hello-world", ignoreCase = true)) {
                return CloudflareIngressAction.HelloWorld
            }
            HTTP_STATUS_REGEX.matchEntire(service)?.let { match ->
                val code = match.groupValues[1].toIntOrNull()
                    ?: throw IllegalArgumentException("Ingress rule #$index has invalid http_status code: $service")
                if (code !in 100..599) {
                    throw IllegalArgumentException("Ingress rule #$index http_status out of range: $code")
                }
                return CloudflareIngressAction.HttpStatus(code)
            }
            val uri = runCatching { URI(service) }.getOrNull()
                ?: throw IllegalArgumentException("Ingress rule #$index has invalid service URI: $service")
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            val host = uri.host?.lowercase(Locale.ROOT)
            val isLoopback = host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1"
            if (scheme != "http" || !isLoopback || uri.userInfo != null ||
                (!uri.path.isNullOrEmpty() && uri.path != "/") || uri.query != null || uri.fragment != null
            ) {
                throw IllegalArgumentException("Ingress rule #$index service is not supported by GG Gateway: $service")
            }
            val port = if (uri.port == -1) 80 else uri.port
            if (port !in 1..65535) {
                throw IllegalArgumentException("Ingress rule #$index has invalid port: $port")
            }
            return CloudflareIngressAction.ForwardLocal(port)
        }

        internal fun stripHostPort(hostHeader: String): String {
            val trimmed = hostHeader.trim()
            if (trimmed.isEmpty()) return ""
            if (trimmed.startsWith("[")) {
                val end = trimmed.indexOf(']')
                return if (end > 0) trimmed.substring(0, end + 1) else trimmed
            }
            val colon = trimmed.lastIndexOf(':')
            return if (colon > 0 && trimmed.indexOf(':') == colon) trimmed.substring(0, colon) else trimmed
        }

        internal fun extractMatchPath(rawPath: String): String =
            percentDecodePath(canonicalEncodedPath(rawPath))

        internal fun canonicalEncodedPath(rawPath: String): String {
            val noQuery = rawPath.substringBefore('?').substringBefore('#')
            if (noQuery.isEmpty()) return "/"
            val normalized = if (noQuery.startsWith("/")) noQuery else "/$noQuery"
            val parsed = "http://127.0.0.1:18080$normalized".toHttpUrlOrNull()
            return if (parsed != null && parsed.host == "127.0.0.1" && parsed.port == 18080) {
                parsed.encodedPath
            } else {
                normalized
            }
        }

        internal fun percentDecodePath(path: String): String {
            if ('%' !in path) return path
            val out = ByteArrayOutputStream(path.length)
            var i = 0
            while (i < path.length) {
                val nextPct = path.indexOf('%', i)
                if (nextPct < 0) {
                    out.write(path.substring(i).toByteArray(Charsets.UTF_8))
                    break
                }
                if (nextPct > i) {
                    out.write(path.substring(i, nextPct).toByteArray(Charsets.UTF_8))
                }
                if (nextPct + 2 >= path.length) return path
                val hi = Character.digit(path[nextPct + 1], 16)
                val lo = Character.digit(path[nextPct + 2], 16)
                if (hi < 0 || lo < 0) return path
                out.write((hi shl 4) or lo)
                i = nextPct + 3
            }
            return out.toByteArray().decodeToString()
        }
    }
}

internal object CloudflareEdgeTls {
    const val HTTP2_SNI = "h2.cftunnel.com"
    const val DEFAULT_EDGE_PORT = 7844
    const val SRV_RECORD = "_v2-origintunneld._tcp.argotunnel.com"
    val FALLBACK_EDGE_HOSTS = listOf("region1.v2.argotunnel.com", "region2.v2.argotunnel.com")

    // Official Cloudflare Origin CA root certificates (ECC, RSA, Origin Pull) used to verify edge nodes.
    private val CLOUDFLARE_ORIGIN_CA_PEMS = listOf(
        """
        -----BEGIN CERTIFICATE-----
        MIICiTCCAi6gAwIBAgIUXZP3MWb8MKwBE1Qbawsp1sfA/Y4wCgYIKoZIzj0EAwIw
        gY8xCzAJBgNVBAYTAlVTMRMwEQYDVQQIEwpDYWxpZm9ybmlhMRYwFAYDVQQHEw1T
        YW4gRnJhbmNpc2NvMRkwFwYDVQQKExBDbG91ZEZsYXJlLCBJbmMuMTgwNgYDVQQL
        Ey9DbG91ZEZsYXJlIE9yaWdpbiBTU0wgRUNDIENlcnRpZmljYXRlIEF1dGhvcml0
        eTAeFw0xOTA4MjMyMTA4MDBaFw0yOTA4MTUxNzAwMDBaMIGPMQswCQYDVQQGEwJV
        UzETMBEGA1UECBMKQ2FsaWZvcm5pYTEWMBQGA1UEBxMNU2FuIEZyYW5jaXNjbzEZ
        MBcGA1UEChMQQ2xvdWRGbGFyZSwgSW5jLjE4MDYGA1UECxMvQ2xvdWRGbGFyZSBP
        cmlnaW4gU1NMIEVDQyBDZXJ0aWZpY2F0ZSBBdXRob3JpdHkwWTATBgcqhkjOPQIB
        BggqhkjOPQMBBwNCAASR+sGALuaGshnUbcxKry+0LEXZ4NY6JUAtSeA6g87K3jaA
        xpIg9G50PokpfWkhbarLfpcZu0UAoYy2su0EhN7wo2YwZDAOBgNVHQ8BAf8EBAMC
        AQYwEgYDVR0TAQH/BAgwBgEB/wIBAjAdBgNVHQ4EFgQUhTBdOypw1O3VkmcH/es5
        tBoOOKcwHwYDVR0jBBgwFoAUhTBdOypw1O3VkmcH/es5tBoOOKcwCgYIKoZIzj0E
        AwIDSQAwRgIhAKilfntP2ILGZjwajktkBtXE1pB4Y/fjAfLkIRUzrI15AiEA5UCL
        XYZZ9m2c3fKwIenMMojL1eqydsgqj/wK4p5kagQ=
        -----END CERTIFICATE-----
        """.trimIndent(),
        """
        -----BEGIN CERTIFICATE-----
        MIIEADCCAuigAwIBAgIID+rOSdTGfGcwDQYJKoZIhvcNAQELBQAwgYsxCzAJBgNV
        BAYTAlVTMRkwFwYDVQQKExBDbG91ZEZsYXJlLCBJbmMuMTQwMgYDVQQLEytDbG91
        ZEZsYXJlIE9yaWdpbiBTU0wgQ2VydGlmaWNhdGUgQXV0aG9yaXR5MRYwFAYDVQQH
        Ew1TYW4gRnJhbmNpc2NvMRMwEQYDVQQIEwpDYWxpZm9ybmlhMB4XDTE5MDgyMzIx
        MDgwMFoXDTI5MDgxNTE3MDAwMFowgYsxCzAJBgNVBAYTAlVTMRkwFwYDVQQKExBD
        bG91ZEZsYXJlLCBJbmMuMTQwMgYDVQQLEytDbG91ZEZsYXJlIE9yaWdpbiBTU0wg
        Q2VydGlmaWNhdGUgQXV0aG9yaXR5MRYwFAYDVQQHEw1TYW4gRnJhbmNpc2NvMRMw
        EQYDVQQIEwpDYWxpZm9ybmlhMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKC
        AQEAwEiVZ/UoQpHmFsHvk5isBxRehukP8DG9JhFev3WZtG76WoTthvLJFRKFCHXm
        V6Z5/66Z4S09mgsUuFwvJzMnE6Ej6yIsYNCb9r9QORa8BdhrkNn6kdTly3mdnykb
        OomnwbUfLlExVgNdlP0XoRoeMwbQ4598foiHblO2B/LKuNfJzAMfS7oZe34b+vLB
        yrP/1bgCSLdc1AxQc1AC0EsQQhgcyTJNgnG4va1c7ogPlwKyhbDyZ4e59N5lbYPJ
        SmXI/cAe3jXj1FBLJZkwnoDKe0v13xeF+nF32smSH0qB7aJX2tBMW4TWtFPmzs5I
        lwrFSySWAdwYdgxw180yKU0dvwIDAQABo2YwZDAOBgNVHQ8BAf8EBAMCAQYwEgYD
        VR0TAQH/BAgwBgEB/wIBAjAdBgNVHQ4EFgQUJOhTV118NECHqeuU27rhFnj8KaQw
        HwYDVR0jBBgwFoAUJOhTV118NECHqeuU27rhFnj8KaQwDQYJKoZIhvcNAQELBQAD
        ggEBAHwOf9Ur1l0Ar5vFE6PNrZWrDfQIMyEfdgSKofCdTckbqXNTiXdgbHs+TWoQ
        wAB0pfJDAHJDXOTCWRyTeXOseeOi5Btj5CnEuw3P0oXqdqevM1/+uWp0CM35zgZ8
        VD4aITxity0djzE6Qnx3Syzz+ZkoBgTnNum7d9A66/V636x4vTeqbZFBr9erJzgz
        hhurjcoacvRNhnjtDRM0dPeiCJ50CP3wEYuvUzDHUaowOsnLCjQIkWbR7Ni6KEIk
        MOz2U0OBSif3FTkhCgZWQKOOLo1P42jHC3ssUZAtVNXrCk3fw9/E15k8NPkBazZ6
        0iykLhH1trywrKRMVw67F44IE8Y=
        -----END CERTIFICATE-----
        """.trimIndent(),
        """
        -----BEGIN CERTIFICATE-----
        MIIGCjCCA/KgAwIBAgIIV5G6lVbCLmEwDQYJKoZIhvcNAQENBQAwgZAxCzAJBgNV
        BAYTAlVTMRkwFwYDVQQKExBDbG91ZEZsYXJlLCBJbmMuMRQwEgYDVQQLEwtPcmln
        aW4gUHVsbDEWMBQGA1UEBxMNU2FuIEZyYW5jaXNjbzETMBEGA1UECBMKQ2FsaWZv
        cm5pYTEjMCEGA1UEAxMab3JpZ2luLXB1bGwuY2xvdWRmbGFyZS5uZXQwHhcNMTkx
        MDEwMTg0NTAwWhcNMjkxMTAxMTcwMDAwWjCBkDELMAkGA1UEBhMCVVMxGTAXBgNV
        BAoTEENsb3VkRmxhcmUsIEluYy4xFDASBgNVBAsTC09yaWdpbiBQdWxsMRYwFAYD
        VQQHEw1TYW4gRnJhbmNpc2NvMRMwEQYDVQQIEwpDYWxpZm9ybmlhMSMwIQYDVQQD
        ExpvcmlnaW4tcHVsbC5jbG91ZGZsYXJlLm5ldDCCAiIwDQYJKoZIhvcNAQEBBQAD
        ggIPADCCAgoCggIBAN2y2zojYfl0bKfhp0AJBFeV+jQqbCw3sHmvEPwLmqDLqynI
        42tZXR5y914ZB9ZrwbL/K5O46exd/LujJnV2b3dzcx5rtiQzso0xzljqbnbQT20e
        ihx/WrF4OkZKydZzsdaJsWAPuplDH5P7J82q3re88jQdgE5hqjqFZ3clCG7lxoBw
        hLaazm3NJJlUfzdk97ouRvnFGAuXd5cQVx8jYOOeU60sWqmMe4QHdOvpqB91bJoY
        QSKVFjUgHeTpN8tNpKJfb9LIn3pun3bC9NKNHtRKMNX3Kl/sAPq7q/AlndvA2Kw3
        Dkum2mHQUGdzVHqcOgea9BGjLK2h7SuX93zTWL02u799dr6Xkrad/WShHchfjjRn
        aL35niJUDr02YJtPgxWObsrfOU63B8juLUphW/4BOjjJyAG5l9j1//aUGEi/sEe5
        lqVv0P78QrxoxR+MMXiJwQab5FB8TG/ac6mRHgF9CmkX90uaRh+OC07XjTdfSKGR
        PpM9hB2ZhLol/nf8qmoLdoD5HvODZuKu2+muKeVHXgw2/A6wM7OwrinxZiyBk5Hh
        CvaADH7PZpU6z/zv5NU5HSvXiKtCzFuDu4/Zfi34RfHXeCUfHAb4KfNRXJwMsxUa
        +4ZpSAX2G6RnGU5meuXpU5/V+DQJp/e69XyyY6RXDoMywaEFlIlXBqjRRA2pAgMB
        AAGjZjBkMA4GA1UdDwEB/wQEAwIBBjASBgNVHRMBAf8ECDAGAQH/AgECMB0GA1Ud
        DgQWBBRDWUsraYuA4REzalfNVzjann3F6zAfBgNVHSMEGDAWgBRDWUsraYuA4REz
        alfNVzjann3F6zANBgkqhkiG9w0BAQ0FAAOCAgEAkQ+T9nqcSlAuW/90DeYmQOW1
        QhqOor5psBEGvxbNGV2hdLJY8h6QUq48BCevcMChg/L1CkznBNI40i3/6heDn3IS
        zVEwXKf34pPFCACWVMZxbQjkNRTiH8iRur9EsaNQ5oXCPJkhwg2+IFyoPAAYURoX
        VcI9SCDUa45clmYHJ/XYwV1icGVI8/9b2JUqklnOTa5tugwIUi5sTfipNcJXHhgz
        6BKYDl0/UP0lLKbsUETXeTGDiDpxZYIgbcFrRDDkHC6BSvdWVEiH5b9mH2BON60z
        0O0j8EEKTwi9jnafVtZQXP/D8yoVowdFDjXcKkOPF/1gIh9qrFR6GdoPVgB3SkLc
        5ulBqZaCHm563jsvWb/kXJnlFxW+1bsO9BDD6DweBcGdNurgmH625wBXksSdD7y/
        fakk8DagjbjKShYlPEFOAqEcliwjF45eabL0t27MJV61O/jHzHL3dknXeE4BDa2j
        bA+JbyJeUMtU7KMsxvx82RmhqBEJJDBCJ3scVptvhDMRrtqDBW5JShxoAOcpFQGm
        iYWicn46nPDjgTU0bX1ZPpTpryXbvciVL5RkVBuyX2ntcOLDPlZWgxZCBp96x07F
        AnOzKgZk4RzZPNAxCXERVxajn/FLcOhglVAKo5H0ac+AitlQ0ip55D2/mf8o72tM
        fVQ6VpyjEXdiIXWUq/o=
        -----END CERTIFICATE-----
        """.trimIndent(),
    )

    fun createSslContext(): Pair<SSLContext, X509TrustManager> {
        val cf = CertificateFactory.getInstance("X.509")
        val cfCerts = CLOUDFLARE_ORIGIN_CA_PEMS.map { pem ->
            cf.generateCertificate(ByteArrayInputStream(pem.toByteArray(Charsets.US_ASCII))) as X509Certificate
        }

        val defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        defaultTmf.init(null as KeyStore?)
        val systemCerts = defaultTmf.trustManagers
            .filterIsInstance<X509TrustManager>()
            .flatMap { it.acceptedIssuers.toList() }

        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null, null)
        (cfCerts + systemCerts).forEachIndexed { idx, cert ->
            ks.setCertificateEntry("ca-$idx", cert)
        }
        val mergedTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        mergedTmf.init(ks)
        val trustManager = mergedTmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf(trustManager), null)
        return sslContext to trustManager
    }
}

internal sealed class TunnelRpcMessage {
    data class BootstrapReturn(val answerId: Int, val importedCapId: Int?) : TunnelRpcMessage()
    data class RegisterSuccess(
        val answerId: Int,
        val connectionUuid: String,
        val locationName: String,
        val remotelyManaged: Boolean,
    ) : TunnelRpcMessage()
    data class RegisterRejected(
        val answerId: Int,
        val cause: String,
        val retryAfterNanos: Long,
        val shouldRetry: Boolean,
    ) : TunnelRpcMessage()
    data class UnregisterAck(val answerId: Int) : TunnelRpcMessage()
    data class RpcException(val answerId: Int?, val reason: String) : TunnelRpcMessage()
    data class Other(val messageWhich: Int) : TunnelRpcMessage()
}

internal object CloudflareCapnpRpc {
    const val DEFAULT_CLIENT_VERSION = "2026.12.0"
    const val REGISTRATION_SERVER_INTERFACE_ID: Long = -0x08e96a138017ab69L // 0xf71695ec7fe85497uL
    const val METHOD_REGISTER_CONNECTION = 0
    const val METHOD_UNREGISTER_CONNECTION = 1

    private const val MSG_ABORT = 1
    private const val MSG_CALL = 2
    private const val MSG_RETURN = 3
    private const val MSG_FINISH = 4
    private const val MSG_BOOTSTRAP = 8

    fun encodeBootstrap(questionId: Int = 0): ByteArray {
        val w = SegmentBuilder()
        val rootPtr = w.allocWords(1) // word 0
        val msg = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(rootPtr, msg)
        w.putU16(msg.dataByteOffset, MSG_BOOTSTRAP)
        val boot = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(msg.ptrWord(0), boot)
        w.putU32(boot.dataByteOffset, questionId)
        return w.toFramedBytes()
    }

    fun encodeRegisterConnection(
        questionId: Int = 1,
        bootstrapQuestionId: Int = 0,
        token: CloudflareTunnelToken,
        clientId: ByteArray,
        connIndex: Int = 0,
        numPreviousAttempts: Int = 0,
        version: String = DEFAULT_CLIENT_VERSION,
        arch: String = "android_arm64",
        features: List<String> = listOf("serialized_headers", "allow_remote_config"),
    ): ByteArray {
        val w = SegmentBuilder()
        val rootPtr = w.allocWords(1)
        val msg = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(rootPtr, msg)
        w.putU16(msg.dataByteOffset, MSG_CALL)

        val call = w.allocStruct(dataWords = 3, ptrCount = 3)
        w.writeStructPtr(msg.ptrWord(0), call)
        w.putU32(call.dataByteOffset + 0, questionId)
        w.putU16(call.dataByteOffset + 4, METHOD_REGISTER_CONNECTION)
        w.putU16(call.dataByteOffset + 6, 0) // sendResultsTo = caller
        w.putU64(call.dataByteOffset + 8, REGISTRATION_SERVER_INTERFACE_ID)

        // target: MessageTarget -> promisedAnswer(bootstrapQuestionId)
        val target = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(call.ptrWord(0), target)
        w.putU16(target.dataByteOffset + 4, 1) // which = promisedAnswer
        val promised = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(target.ptrWord(0), promised)
        w.putU32(promised.dataByteOffset + 0, bootstrapQuestionId)

        // params: Payload
        val payload = w.allocStruct(dataWords = 0, ptrCount = 2)
        w.writeStructPtr(call.ptrWord(1), payload)

        // RegistrationServer_registerConnection_Params (data=8B=1w, ptrs=3)
        val params = w.allocStruct(dataWords = 1, ptrCount = 3)
        w.writeStructPtr(payload.ptrWord(0), params)
        w.putU8(params.dataByteOffset + 0, connIndex)

        // ptr(0): TunnelAuth (data=0w, ptrs=2)
        val auth = w.allocStruct(dataWords = 0, ptrCount = 2)
        w.writeStructPtr(params.ptrWord(0), auth)
        w.writeText(auth.ptrWord(0), token.accountTag)
        w.writeData(auth.ptrWord(1), token.tunnelSecret)

        // ptr(1): tunnelId (16 bytes)
        w.writeData(params.ptrWord(1), token.tunnelIdBytes)

        // ptr(2): ConnectionOptions (data=8B=1w, ptrs=2)
        val options = w.allocStruct(dataWords = 1, ptrCount = 2)
        w.writeStructPtr(params.ptrWord(2), options)
        w.putU8(options.dataByteOffset + 0, 0) // replaceExisting = false
        w.putU8(options.dataByteOffset + 1, 0) // compressionQuality = 0
        w.putU8(options.dataByteOffset + 2, numPreviousAttempts.coerceIn(0, 255))

        // ClientInfo (data=0w, ptrs=4)
        val clientInfo = w.allocStruct(dataWords = 0, ptrCount = 4)
        w.writeStructPtr(options.ptrWord(0), clientInfo)
        w.writeData(clientInfo.ptrWord(0), clientId)
        w.writeTextList(clientInfo.ptrWord(1), features)
        w.writeText(clientInfo.ptrWord(2), version)
        w.writeText(clientInfo.ptrWord(3), arch)

        // originLocalIp = 127.0.0.1
        w.writeData(options.ptrWord(1), byteArrayOf(127, 0, 0, 1))

        return w.toFramedBytes()
    }

    fun encodeUnregisterConnection(
        questionId: Int = 2,
        bootstrapQuestionId: Int = 0,
        importedCapId: Int? = null,
    ): ByteArray {
        val w = SegmentBuilder()
        val rootPtr = w.allocWords(1)
        val msg = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(rootPtr, msg)
        w.putU16(msg.dataByteOffset, MSG_CALL)

        val call = w.allocStruct(dataWords = 3, ptrCount = 3)
        w.writeStructPtr(msg.ptrWord(0), call)
        w.putU32(call.dataByteOffset + 0, questionId)
        w.putU16(call.dataByteOffset + 4, METHOD_UNREGISTER_CONNECTION)
        w.putU16(call.dataByteOffset + 6, 0)
        w.putU64(call.dataByteOffset + 8, REGISTRATION_SERVER_INTERFACE_ID)

        val target = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(call.ptrWord(0), target)
        if (importedCapId != null) {
            w.putU16(target.dataByteOffset + 4, 0) // importedCap
            w.putU32(target.dataByteOffset + 0, importedCapId)
        } else {
            w.putU16(target.dataByteOffset + 4, 1) // promisedAnswer
            val promised = w.allocStruct(dataWords = 1, ptrCount = 1)
            w.writeStructPtr(target.ptrWord(0), promised)
            w.putU32(promised.dataByteOffset + 0, bootstrapQuestionId)
        }

        val payload = w.allocStruct(dataWords = 0, ptrCount = 2)
        w.writeStructPtr(call.ptrWord(1), payload)
        val emptyParams = w.allocStruct(dataWords = 0, ptrCount = 0)
        w.writeStructPtr(payload.ptrWord(0), emptyParams)
        return w.toFramedBytes()
    }

    fun encodeFinish(questionId: Int, releaseResultCaps: Boolean): ByteArray {
        val w = SegmentBuilder()
        val rootPtr = w.allocWords(1)
        val msg = w.allocStruct(dataWords = 1, ptrCount = 1)
        w.writeStructPtr(rootPtr, msg)
        w.putU16(msg.dataByteOffset, MSG_FINISH)

        val finish = w.allocStruct(dataWords = 1, ptrCount = 0)
        w.writeStructPtr(msg.ptrWord(0), finish)
        w.putU32(finish.dataByteOffset + 0, questionId)
        // releaseResultCaps defaults to true (bit 32 = 0 means true, 1 means false)
        // requireEarlyCancellationWorkaround defaults to true (bit 33 = 0 means true)
        var flags = 0
        if (!releaseResultCaps) flags = flags or 1
        w.putU8(finish.dataByteOffset + 4, flags)
        return w.toFramedBytes()
    }

    /**
     * Reads one complete framed Cap'n Proto message from [buffer] if enough bytes are present.
     * Returns pair of (decoded message, bytes consumed), or null if more bytes are needed.
     */
    fun tryDecodeNext(
        buffer: ByteArray,
        bootstrapQuestionId: Int = 0,
        registerQuestionId: Int = 1,
        unregisterQuestionId: Int = 2,
    ): Pair<TunnelRpcMessage, Int>? {
        if (buffer.size < 8) return null
        val headerBuf = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
        val segCountMinus1 = headerBuf.getInt(0)
        if (segCountMinus1 < 0 || segCountMinus1 > 512) {
            throw IllegalArgumentException("Invalid Cap'n Proto segment count: $segCountMinus1")
        }
        val segCount = segCountMinus1 + 1
        val rawHeaderBytes = (1 + segCount) * 4
        val headerBytes = if (rawHeaderBytes % 8 == 0) rawHeaderBytes else rawHeaderBytes + 4
        if (buffer.size < headerBytes) return null

        val segWordCounts = IntArray(segCount)
        var totalWords = 0L
        for (i in 0 until segCount) {
            val words = headerBuf.getInt(4 + i * 4)
            if (words < 0 || words > 4 * 1024 * 1024) {
                throw IllegalArgumentException("Invalid Cap'n Proto segment size: $words")
            }
            segWordCounts[i] = words
            totalWords += words.toLong()
        }
        val totalBytesLong = headerBytes.toLong() + totalWords * 8L
        if (totalBytesLong > 16L * 1024 * 1024) {
            throw IllegalArgumentException("Cap'n Proto message exceeds 16 MiB limit")
        }
        val totalBytes = totalBytesLong.toInt()
        if (buffer.size < totalBytes) return null

        val segments = Array(segCount) { ByteArray(0) }
        var offset = headerBytes
        for (i in 0 until segCount) {
            val len = segWordCounts[i] * 8
            segments[i] = buffer.copyOfRange(offset, offset + len)
            offset += len
        }

        val reader = MessageReader(segments)
        val root = reader.readStruct(segIdx = 0, ptrWord = 0)
            ?: return TunnelRpcMessage.Other(-1) to totalBytes
        val msgWhich = root.u16(0)
        val decoded: TunnelRpcMessage = when (msgWhich) {
            MSG_ABORT -> {
                val exc = reader.readStruct(root.segIdx, root.ptrWord(0))
                val reason = exc?.let { reader.readText(it.segIdx, it.ptrWord(0)) }.orEmpty()
                TunnelRpcMessage.RpcException(null, reason.ifEmpty { "Edge aborted RPC session" })
            }
            MSG_RETURN -> decodeReturn(reader, root, bootstrapQuestionId, registerQuestionId, unregisterQuestionId)
            else -> TunnelRpcMessage.Other(msgWhich)
        }
        return decoded to totalBytes
    }

    private fun decodeReturn(
        reader: MessageReader,
        root: StructRef,
        bootstrapQuestionId: Int,
        registerQuestionId: Int,
        unregisterQuestionId: Int,
    ): TunnelRpcMessage {
        val ret = reader.readStruct(root.segIdx, root.ptrWord(0)) ?: return TunnelRpcMessage.Other(MSG_RETURN)
        val answerId = ret.u32(0)
        val retWhich = ret.u16(6)
        if (retWhich == 1) { // exception
            val exc = reader.readStruct(ret.segIdx, ret.ptrWord(0))
            val reason = exc?.let { reader.readText(it.segIdx, it.ptrWord(0)) }.orEmpty()
            return TunnelRpcMessage.RpcException(answerId, reason.ifEmpty { "RPC call failed" })
        }
        if (retWhich != 0) {
            return TunnelRpcMessage.RpcException(answerId, "Unexpected RPC Return variant: $retWhich")
        }
        val payload = reader.readStruct(ret.segIdx, ret.ptrWord(0))
            ?: return TunnelRpcMessage.RpcException(answerId, "Missing RPC return payload")

        return when (answerId) {
            bootstrapQuestionId -> {
                val capTable = reader.readCompositeList(payload.segIdx, payload.ptrWord(1))
                val importedId = capTable.firstNotNullOfOrNull { cap ->
                    val w = cap.u16(0)
                    if (w == 1 || w == 2) cap.u32(4) else null
                }
                TunnelRpcMessage.BootstrapReturn(answerId, importedId)
            }
            registerQuestionId -> {
                val results = reader.readStruct(payload.segIdx, payload.ptrWord(0))
                    ?: return TunnelRpcMessage.RpcException(answerId, "Missing RegisterConnection results")
                val connResp = reader.readStruct(results.segIdx, results.ptrWord(0))
                    ?: return TunnelRpcMessage.RpcException(answerId, "Missing ConnectionResponse")
                when (connResp.u16(0)) {
                    1 -> { // connectionDetails
                        val details = reader.readStruct(connResp.segIdx, connResp.ptrWord(0))
                            ?: return TunnelRpcMessage.RpcException(answerId, "Missing ConnectionDetails")
                        val uuidBytes = reader.readData(details.segIdx, details.ptrWord(0))
                        val uuidStr = if (uuidBytes.size == 16) {
                            val bb = ByteBuffer.wrap(uuidBytes).order(ByteOrder.BIG_ENDIAN)
                            UUID(bb.long, bb.long).toString()
                        } else ""
                        val location = reader.readText(details.segIdx, details.ptrWord(1))
                        val remotelyManaged = details.bit(0)
                        TunnelRpcMessage.RegisterSuccess(answerId, uuidStr, location, remotelyManaged)
                    }
                    0 -> { // error
                        val err = reader.readStruct(connResp.segIdx, connResp.ptrWord(0))
                        val cause = err?.let { reader.readText(it.segIdx, it.ptrWord(0)) }.orEmpty()
                        val retryAfter = err?.i64(0) ?: 0L
                        val shouldRetry = err?.bit(64) ?: false
                        TunnelRpcMessage.RegisterRejected(answerId, cause.ifEmpty { "Registration rejected" }, retryAfter, shouldRetry)
                    }
                    else -> TunnelRpcMessage.RpcException(answerId, "Unknown ConnectionResponse union tag: ${connResp.u16(0)}")
                }
            }
            unregisterQuestionId -> TunnelRpcMessage.UnregisterAck(answerId)
            else -> TunnelRpcMessage.Other(MSG_RETURN)
        }
    }

    private data class StructAlloc(val wordOffset: Int, val dataWords: Int, val ptrCount: Int) {
        val dataByteOffset: Int get() = wordOffset * 8
        fun ptrWord(index: Int): Int = wordOffset + dataWords + index
    }

    private class SegmentBuilder {
        private var buf = ByteArray(512)
        private var wordCount = 0

        fun allocWords(words: Int): Int {
            val start = wordCount
            val neededBytes = (wordCount + words) * 8
            if (neededBytes > buf.size) {
                var nextSize = buf.size * 2
                while (nextSize < neededBytes) nextSize *= 2
                buf = buf.copyOf(nextSize)
            }
            wordCount += words
            return start
        }

        fun allocStruct(dataWords: Int, ptrCount: Int): StructAlloc {
            val start = allocWords(dataWords + ptrCount)
            return StructAlloc(start, dataWords, ptrCount)
        }

        fun putU8(byteOffset: Int, value: Int) {
            buf[byteOffset] = (value and 0xFF).toByte()
        }

        fun putU16(byteOffset: Int, value: Int) {
            buf[byteOffset] = (value and 0xFF).toByte()
            buf[byteOffset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        fun putU32(byteOffset: Int, value: Int) {
            buf[byteOffset] = (value and 0xFF).toByte()
            buf[byteOffset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[byteOffset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[byteOffset + 3] = ((value ushr 24) and 0xFF).toByte()
        }

        fun putU64(byteOffset: Int, value: Long) {
            for (i in 0 until 8) {
                buf[byteOffset + i] = ((value ushr (i * 8)) and 0xFFL).toByte()
            }
        }

        fun writeStructPtr(ptrWord: Int, target: StructAlloc) {
            val relWords = target.wordOffset - (ptrWord + 1)
            val ptr = ((relWords.toLong() and 0x3FFFFFFFL) shl 2) or
                ((target.dataWords.toLong() and 0xFFFFL) shl 32) or
                ((target.ptrCount.toLong() and 0xFFFFL) shl 48)
            putU64(ptrWord * 8, ptr)
        }

        fun writeData(ptrWord: Int, bytes: ByteArray) {
            val words = (bytes.size + 7) / 8
            val targetWord = allocWords(words)
            System.arraycopy(bytes, 0, buf, targetWord * 8, bytes.size)
            writeListPtr(ptrWord, targetWord, elemSizeCode = 2, count = bytes.size)
        }

        fun writeText(ptrWord: Int, text: String) {
            val utf8 = text.toByteArray(Charsets.UTF_8)
            val totalLen = utf8.size + 1 // trailing NUL byte required by Cap'n Proto Text
            val words = (totalLen + 7) / 8
            val targetWord = allocWords(words)
            System.arraycopy(utf8, 0, buf, targetWord * 8, utf8.size)
            buf[targetWord * 8 + utf8.size] = 0
            writeListPtr(ptrWord, targetWord, elemSizeCode = 2, count = totalLen)
        }

        fun writeTextList(ptrWord: Int, items: List<String>) {
            val targetWord = allocWords(items.size)
            writeListPtr(ptrWord, targetWord, elemSizeCode = 6, count = items.size)
            for ((index, item) in items.withIndex()) {
                writeText(targetWord + index, item)
            }
        }

        private fun writeListPtr(ptrWord: Int, targetWord: Int, elemSizeCode: Int, count: Int) {
            val relWords = targetWord - (ptrWord + 1)
            val ptr = 1L or
                ((relWords.toLong() and 0x3FFFFFFFL) shl 2) or
                ((elemSizeCode.toLong() and 0x7L) shl 32) or
                ((count.toLong() and 0x1FFFFFFFL) shl 35)
            putU64(ptrWord * 8, ptr)
        }

        fun toFramedBytes(): ByteArray {
            val out = ByteArrayOutputStream(8 + wordCount * 8)
            val hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            hdr.putInt(0) // 1 segment -> count - 1 = 0
            hdr.putInt(wordCount)
            out.write(hdr.array())
            out.write(buf, 0, wordCount * 8)
            return out.toByteArray()
        }
    }

    private data class StructRef(
        val seg: ByteArray,
        val segIdx: Int,
        val dataWord: Int,
        val dataWords: Int,
        val ptrCount: Int,
    ) {
        private fun inData(byteOffset: Int, len: Int): Boolean =
            byteOffset >= 0 && byteOffset + len <= dataWords * 8 && dataWord * 8 + byteOffset + len <= seg.size

        fun bit(bitIndex: Int): Boolean {
            val byteIdx = bitIndex / 8
            if (!inData(byteIdx, 1)) return false
            return ((seg[dataWord * 8 + byteIdx].toInt() ushr (bitIndex % 8)) and 1) != 0
        }

        fun u16(byteOffset: Int): Int {
            if (!inData(byteOffset, 2)) return 0
            val base = dataWord * 8 + byteOffset
            return (seg[base].toInt() and 0xFF) or ((seg[base + 1].toInt() and 0xFF) shl 8)
        }

        fun u32(byteOffset: Int): Int {
            if (!inData(byteOffset, 4)) return 0
            val base = dataWord * 8 + byteOffset
            return (seg[base].toInt() and 0xFF) or
                ((seg[base + 1].toInt() and 0xFF) shl 8) or
                ((seg[base + 2].toInt() and 0xFF) shl 16) or
                ((seg[base + 3].toInt() and 0xFF) shl 24)
        }

        fun i64(byteOffset: Int): Long {
            if (!inData(byteOffset, 8)) return 0L
            val base = dataWord * 8 + byteOffset
            var v = 0L
            for (i in 0 until 8) {
                v = v or ((seg[base + i].toLong() and 0xFFL) shl (i * 8))
            }
            return v
        }

        fun ptrWord(index: Int): Int = if (index in 0 until ptrCount) dataWord + dataWords + index else -1
    }

    private class MessageReader(private val segments: Array<ByteArray>) {
        private fun readU64(segIdx: Int, wordIdx: Int): Long? {
            if (segIdx !in segments.indices || wordIdx < 0) return null
            val seg = segments[segIdx]
            val base = wordIdx * 8
            if (base < 0 || base + 8 > seg.size) return null
            var v = 0L
            for (i in 0 until 8) {
                v = v or ((seg[base + i].toLong() and 0xFFL) shl (i * 8))
            }
            return v
        }

        private data class ResolvedPtr(val segIdx: Int, val targetWord: Int, val rawPtr: Long)

        private fun resolvePointer(segIdx: Int, ptrWord: Int): ResolvedPtr? {
            val raw = readU64(segIdx, ptrWord) ?: return null
            if (raw == 0L) return null
            val kind = (raw and 3L).toInt()
            if (kind == 2) {
                // Far pointer
                val doubleFar = ((raw ushr 2) and 1L) != 0L
                val padOffset = ((raw ushr 3) and 0x1FFFFFFFL).toInt()
                val targetSeg = ((raw ushr 32) and 0xFFFFFFFFL).toInt()
                if (!doubleFar) {
                    val landingPtr = readU64(targetSeg, padOffset) ?: return null
                    if (landingPtr == 0L) return null
                    val rel = signExtend30(((landingPtr ushr 2) and 0x3FFFFFFFL).toInt())
                    return ResolvedPtr(targetSeg, padOffset + 1 + rel, landingPtr)
                } else {
                    val pad0 = readU64(targetSeg, padOffset) ?: return null
                    val pad1 = readU64(targetSeg, padOffset + 1) ?: return null
                    val finalOffset = ((pad0 ushr 3) and 0x1FFFFFFFL).toInt()
                    val finalSeg = ((pad0 ushr 32) and 0xFFFFFFFFL).toInt()
                    return ResolvedPtr(finalSeg, finalOffset, pad1)
                }
            }
            val rel = signExtend30(((raw ushr 2) and 0x3FFFFFFFL).toInt())
            return ResolvedPtr(segIdx, ptrWord + 1 + rel, raw)
        }

        private fun signExtend30(v: Int): Int = if ((v and 0x20000000) != 0) v or -0x40000000 else v

        fun readStruct(segIdx: Int, ptrWord: Int): StructRef? {
            val resolved = resolvePointer(segIdx, ptrWord) ?: return null
            if ((resolved.rawPtr and 3L) != 0L) return null
            val dataWords = ((resolved.rawPtr ushr 32) and 0xFFFFL).toInt()
            val ptrCount = ((resolved.rawPtr ushr 48) and 0xFFFFL).toInt()
            if (resolved.segIdx !in segments.indices || resolved.targetWord < 0) return null
            val seg = segments[resolved.segIdx]
            if ((resolved.targetWord + dataWords + ptrCount) * 8 > seg.size) return null
            return StructRef(seg, resolved.segIdx, resolved.targetWord, dataWords, ptrCount)
        }

        fun readData(segIdx: Int, ptrWord: Int): ByteArray {
            val resolved = resolvePointer(segIdx, ptrWord) ?: return ByteArray(0)
            if ((resolved.rawPtr and 3L) != 1L) return ByteArray(0)
            val elemSize = ((resolved.rawPtr ushr 32) and 7L).toInt()
            if (elemSize != 2) return ByteArray(0)
            val count = ((resolved.rawPtr ushr 35) and 0x1FFFFFFFL).toInt()
            if (resolved.segIdx !in segments.indices || resolved.targetWord < 0 || count <= 0) return ByteArray(0)
            val seg = segments[resolved.segIdx]
            val start = resolved.targetWord * 8
            if (start + count > seg.size) return ByteArray(0)
            return seg.copyOfRange(start, start + count)
        }

        fun readText(segIdx: Int, ptrWord: Int): String {
            val raw = readData(segIdx, ptrWord)
            if (raw.isEmpty()) return ""
            val len = if (raw.last() == 0.toByte()) raw.size - 1 else raw.size
            return raw.copyOf(len).decodeToString()
        }

        fun readCompositeList(segIdx: Int, ptrWord: Int): List<StructRef> {
            val resolved = resolvePointer(segIdx, ptrWord) ?: return emptyList()
            if ((resolved.rawPtr and 3L) != 1L) return emptyList()
            val elemSize = ((resolved.rawPtr ushr 32) and 7L).toInt()
            if (elemSize != 7) return emptyList()
            val tagWord = readU64(resolved.segIdx, resolved.targetWord) ?: return emptyList()
            if ((tagWord and 3L) != 0L) return emptyList()
            val elemCount = ((tagWord ushr 2) and 0x3FFFFFFFL).toInt()
            val dataWords = ((tagWord ushr 32) and 0xFFFFL).toInt()
            val ptrCount = ((tagWord ushr 48) and 0xFFFFL).toInt()
            val stride = dataWords + ptrCount
            val seg = segments[resolved.segIdx]
            val out = ArrayList<StructRef>(elemCount)
            var cursor = resolved.targetWord + 1
            for (i in 0 until elemCount) {
                if ((cursor + stride) * 8 > seg.size) break
                out.add(StructRef(seg, resolved.segIdx, cursor, dataWords, ptrCount))
                cursor += stride
            }
            return out
        }
    }
}
