package com.gggateway.gateway

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

object Playground {
    const val ORIGIN = "https://aistudio.google.com"
    const val UPSTREAM = "https://alkalimakersuite-pa.clients6.google.com"
    const val RPC = "$UPSTREAM/\$rpc/google.internal.alkali.applications.makersuite.v1.MakerSuiteService"
    const val BOOTSTRAP_MODEL = "gemini-3.8-flash"
    const val REGION_PAUSE_NOTICE = "Google AI Studio 不支持当前出口 IP 所在地区。上游调用已暂停，请检查出口网络后在「概览」恢复调用。"

    fun chatUrl(authUser: Int): String {
        val account = if (authUser > 0) "/u/$authUser" else ""
        return "$ORIGIN$account/prompts/new_chat?temporary=true&model=$BOOTSTRAP_MODEL"
    }
}

@Serializable
data class CookieSeed(
    val name: String,
    val content: String,
    val domain: String,
    val path: String = "/",
    val expires: Long? = null,
    val secure: Boolean = true,
    val httpOnly: Boolean = false,
    val sameSite: String? = null,
) {
    val url: String get() = "https://${domain.removePrefix(".")}$path"

    override fun toString(): String = "CookieSeed(name=$name, domain=$domain, path=$path)"

    fun setCookieHeader(): String = buildString {
        append("$name=$content; Path=$path")
        if (domain.startsWith('.')) append("; Domain=$domain")
        if (secure) append("; Secure")
        if (httpOnly) append("; HttpOnly")
        expires?.let { append("; Expires=${DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochSecond(it).atZone(ZoneOffset.UTC))}") }
        sameSite?.let { append("; SameSite=$it") }
    }
}

object CookieImport {
    private val cookieName = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val authNames = setOf("SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID")
    private const val MAX_EXPIRATION_SECONDS = 253_402_300_799L

    fun parse(input: String, now: Long = Instant.now().epochSecond): List<CookieSeed> {
        val raw = input.trim()
        require(raw.isNotEmpty()) { "请输入 Cookie 字符串或 JSON。" }
        val json = runCatching { parseJson(raw) }.getOrNull()
        val rows = when {
            json is JsonArray -> json.mapNotNull(::parseRow)
            json is JsonObject && json["cookies"] is JsonArray -> json["cookies"].items.mapNotNull(::parseRow)
            json is JsonObject -> {
                val header = json["cookie"].text ?: json["cookies"].text
                if (header != null) fromHeader(header) else json.entries.mapNotNull { (key, field) ->
                    field.text?.let { CookieSeed(key, it, ".google.com") }
                }
            }
            raw.contains('\t') -> fromNetscape(raw).ifEmpty { fromHeader(raw) }
            else -> fromHeader(raw)
        }
        val valid = rows.filter { item ->
            validCookiePair(item.name, item.content) &&
                item.path.startsWith('/') && item.path.all { it in '!'..'~' && it != ';' && it != '?' && it != '#' } &&
                allowedDomain(item.domain) && (item.expires == null || item.expires > now && item.expires <= MAX_EXPIRATION_SECONDS)
        }.distinctBy { Triple(it.name, it.domain, it.path) }
        require(valid.isNotEmpty()) { "未能从输入内容中解析出有效的 Cookie。" }
        require(valid.any { it.name in authNames }) {
            "未检测到有效的 Google 登录 Cookie，请重新导出。"
        }
        return valid
    }

    internal fun allowedDomain(domain: String): Boolean {
        val host = domain.removePrefix(".")
        return (host == "google.com" || host.endsWith(".google.com")) &&
            host.length <= 253 && host.split('.').all(domainLabel::matches)
    }

    private fun validCookiePair(name: String, content: String): Boolean =
        name.matches(cookieName) && content.isNotEmpty() && content.all { it in '!'..'~' && it != ';' }

    private fun fromHeader(raw: String): List<CookieSeed> = parseHeader(raw).map { (name, content) ->
        CookieSeed(name, content, ".google.com")
    }

    internal fun parseHeader(raw: String): List<Pair<String, String>> = raw
        .let { if (it.startsWith("cookie:", ignoreCase = true)) it.drop(7) else it }
        .split(';').mapNotNull { segment ->
            val index = segment.indexOf('=')
            if (index < 1) return@mapNotNull null
            val name = segment.substring(0, index).trim()
            val content = segment.substring(index + 1).trim()
            (name to content).takeIf { validCookiePair(name, content) }
        }

    private fun parseRow(row: kotlinx.serialization.json.JsonElement): CookieSeed? {
        val name = row["name"].text?.trim() ?: return null
        val content = row["value"].text ?: return null
        val expirationDate = row["expirationDate"].number
        val expires = when {
            row["session"].boolean == true || expirationDate == 0.0 -> null
            else -> expirationSeconds(expirationDate ?: row["expires"].number)
        }
        val savedDomain = row["domain"].text?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: ".google.com"
        val domain = when (row["hostOnly"].boolean) {
            true -> savedDomain.removePrefix(".")
            false -> "." + savedDomain.removePrefix(".")
            null -> savedDomain
        }
        val path = row["path"].text?.trim()?.takeIf(String::isNotEmpty) ?: "/"
        val sameSite = row["sameSite"].text?.lowercase()?.let {
            when (it) {
                "no_restriction", "none" -> "None"
                "lax" -> "Lax"
                "strict" -> "Strict"
                else -> null
            }
        }
        return CookieSeed(name, content, domain, path, expires, row["secure"].boolean ?: true, row["httpOnly"].boolean ?: false, sameSite)
    }

    private fun expirationSeconds(raw: Double?): Long? = raw?.takeUnless { it == -1.0 }?.let {
        (if (it > MAX_EXPIRATION_SECONDS) it / 1000 else it).toLong()
    }

    private fun fromNetscape(text: String): List<CookieSeed> = text.lineSequence().mapNotNull { line ->
        val httpOnly = line.startsWith("#HttpOnly_", ignoreCase = true)
        if (line.startsWith('#') && !httpOnly) return@mapNotNull null
        val fields = (if (httpOnly) line.drop("#HttpOnly_".length) else line).split('\t', limit = 7)
        if (fields.size != 7 || !allowedDomain(fields[0].lowercase()) ||
            !fields[1].equals("true", ignoreCase = true) && !fields[1].equals("false", ignoreCase = true)) return@mapNotNull null
        val expiration = fields[4].toLongOrNull() ?: return@mapNotNull null
        val expires = expirationSeconds(expiration.toDouble().takeUnless { it == 0.0 })
        val host = fields[0].lowercase().removePrefix(".")
        val domain = if (fields[1].equals("true", ignoreCase = true)) ".$host" else host
        CookieSeed(fields[5], fields[6], domain, fields[2], expires, fields[3].equals("true", ignoreCase = true), httpOnly)
    }.toList()
}

data class SessionMaterial(
    val upstreamCookies: String,
    val studioCookies: String,
    val authUser: Int,
    val userAgent: String,
    val apiKey: String,
    val templateHeaders: Map<String, String> = emptyMap(),
) {
    private val cookies = CookieImport.parseHeader(upstreamCookies)
    val hasLogin: Boolean get() = sidCookies() != null

    private fun sidCookies(): Triple<String, String, String>? {
        fun first(name: String) = cookies.firstOrNull { it.first == name }?.second
        val firstParty = first("__Secure-1PAPISID")
        val thirdParty = first("__Secure-3PAPISID")
        val base = first("SAPISID") ?: firstParty ?: thirdParty ?: return null
        return Triple(base, firstParty ?: base, thirdParty ?: base)
    }

    internal fun headers(
        clock: Instant = Instant.now(),
        accountTier: AccountTier = AccountTier.UNKNOWN,
        includeTier: Boolean = true,
    ): Map<String, String> {
        val authorization = computeSapisidAuthorization(cookies, clock) ?: throw GatewayFailure(401, "Google 账号尚未登录")
        val primary = Locale.getDefault().toLanguageTag()
        return buildMap {
            for ((key, header) in templateHeaders) {
                val name = key.lowercase()
                if (!name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) continue
                if (name in setOf("x-user-agent", "accept", "accept-language", "sec-fetch-dest", "sec-fetch-mode", "sec-fetch-site", "x-aistudio-visit-id", "x-aistudio-g1-tier") ||
                    name.startsWith("x-goog-ext-") || name == "x-goog-encode-response-if-executable") {
                    asciiHeader(header).takeIf(String::isNotEmpty)?.let { put(name, it) }
                }
            }
            if (!includeTier) {
                remove("x-aistudio-g1-tier")
            } else {
                when (accountTier) {
                    AccountTier.PRO, AccountTier.ULTRA -> put("x-aistudio-g1-tier", requireNotNull(accountTier.headerValue))
                    AccountTier.FREE -> remove("x-aistudio-g1-tier")
                    AccountTier.UNKNOWN -> {
                        val capturedTier = AccountTier.fromHeader(get("x-aistudio-g1-tier")).headerValue
                        if (capturedTier != null) put("x-aistudio-g1-tier", capturedTier) else remove("x-aistudio-g1-tier")
                    }
                }
            }
            put("content-type", "application/json+protobuf")
            putIfAbsent("accept", "*/*")
            putIfAbsent("accept-language", primary)
            putIfAbsent("sec-fetch-dest", "empty")
            putIfAbsent("sec-fetch-mode", "cors")
            putIfAbsent("sec-fetch-site", "same-site")
            putIfAbsent("x-user-agent", "grpc-web-javascript/0.1")
            put("origin", Playground.ORIGIN)
            put("referer", "${Playground.ORIGIN}/")
            put("x-goog-api-key", asciiHeader(apiKey))
            put("x-goog-authuser", authUser.toString())
            put("user-agent", asciiHeader(userAgent).ifEmpty { BrowserUserAgent.FALLBACK })
            put("authorization", authorization)
            put("cookie", cookies.joinToString("; ") { (name, value) -> "$name=$value" })
        }
    }

    private fun asciiHeader(value: String): String = value.filter { it in ' '..'~' || it == '\t' }.trim()

    companion object {
        internal fun computeSapisidAuthorization(cookies: List<Pair<String, String>>, clock: Instant = Instant.now()): String? {
            fun first(name: String) = cookies.firstOrNull { it.first == name }?.second
            val firstParty = first("__Secure-1PAPISID")
            val thirdParty = first("__Secure-3PAPISID")
            val base = first("SAPISID") ?: firstParty ?: thirdParty ?: return null
            val time = clock.epochSecond
            fun hash(content: String) = "${time}_${shaHex("SHA-1", "$time $content ${Playground.ORIGIN}")}"
            return "SAPISIDHASH ${hash(base)} SAPISID1PHASH ${hash(firstParty ?: base)} SAPISID3PHASH ${hash(thirdParty ?: base)}"
        }
    }
}

object BrowserUserAgent {
    internal const val FALLBACK =
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Mobile Safari/537.36"
    private val semicolonWv = Regex("""(?i)\s*;\s*wv(?=\s*[;)])""")
    private val leadingWv = Regex("""(?i)\(\s*wv\s*;\s*""")
    private val standaloneWv = Regex("""(?i)\(\s*wv\s*\)""")
    private val versionToken = Regex("""(?i)\bVersion/[^\s;)]+\s*""")
    private val multiSpace = Regex("""\s{2,}""")
    private val emptySemi = Regex(""";(?:\s*;)+""")
    private val openSemi = Regex("""\(\s*;\s*""")
    private val closeSemi = Regex("""\s*;\s*\)""")
    private val chromeToken = Regex("""(?i)\bChrome/\d""")
    private val chromeVersionPattern = Regex("""(?i)\bChrome/((\d+)(?:\.\d+)*)""")

    data class ClientHintBrand(val brand: String, val majorVersion: String, val fullVersion: String)

    fun fromWebView(raw: String): String {
        val ascii = raw.filter { it in ' '..'~' }.trim()
        if (ascii.isEmpty()) return FALLBACK
        val cleaned = ascii
            .replace(semicolonWv, "")
            .replace(leadingWv, "(")
            .replace(standaloneWv, "(Linux; Android 10; K)")
            .replace(versionToken, "")
            .replace(emptySemi, ";")
            .replace(openSemi, "(")
            .replace(closeSemi, ")")
            .replace(multiSpace, " ")
            .trim()
        return if (chromeToken.containsMatchIn(cleaned)) cleaned else FALLBACK
    }

    fun alignClientHintBrands(existing: List<ClientHintBrand>, userAgent: String): List<ClientHintBrand> {
        if (existing.isEmpty()) {
            val match = chromeVersionPattern.find(userAgent) ?: return emptyList()
            val full = match.groupValues[1]
            val major = match.groupValues[2]
            return listOf(
                ClientHintBrand("Not;A=Brand", "99", "99.0.0.0"),
                ClientHintBrand("Chromium", major, full),
                ClientHintBrand("Google Chrome", major, full),
            )
        }
        val seen = LinkedHashSet<String>()
        return buildList {
            for (entry in existing) {
                val alignedBrand = if ("webview" in entry.brand.lowercase(Locale.ROOT)) "Google Chrome" else entry.brand
                if (seen.add(alignedBrand.lowercase(Locale.ROOT))) {
                    add(entry.copy(brand = alignedBrand))
                }
            }
        }
    }
}

data class SignedRequest(val proof: String, val session: SessionMaterial)

interface AccountSigner {
    fun isEditing(accountId: String): Boolean = false
    fun supportsAccount(account: Account): Boolean = true
    suspend fun material(account: Account): SessionMaterial
    suspend fun material(account: Account, allowOffline: Boolean): SessionMaterial = material(account)
    suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String = ""): SignedRequest
    suspend fun acceptCookies(account: Account, url: String, headers: List<String>)
    suspend fun acceptCookies(account: Account, url: String, headers: List<String>, allowOffline: Boolean) =
        acceptCookies(account, url, headers)
}
