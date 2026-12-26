package com.gggateway.windows.signing

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.CookieImport
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import com.gggateway.gateway.SessionMaterial
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Collections
import java.util.Locale
import kotlin.coroutines.CoroutineContext

/** Domain-aware export for the candidate owner only. Never log or flatten the cookie seeds. */
internal data class WindowsSessionMaterialSnapshot(
    val accountId: String,
    val revision: String,
    val expiresAtEpochMillis: Long,
    val authUser: Int,
    val cookies: List<CookieSeed>,
    val userAgent: String,
    val apiKey: String,
    val templateHeaders: Map<String, String>,
    val lastCookieRotationAt: Long = 0,
) {
    override fun toString(): String = "WindowsSessionMaterialSnapshot(redacted)"
}

/** Explicit, memory-only material. Registration never reads an account, file, browser or network. */
internal class WindowsSessionMaterialStore(
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : WindowsSessionMaterialProvider {
    private data class Entry(
        val accountId: String, val revision: String, val expiresAt: Long,
        val enabled: Boolean, val editing: Boolean, val supported: Boolean,
        val cookies: List<CookieSeed>, val authUser: Int, val userAgent: String,
        val apiKey: String, val templates: Map<String, String>,
        val lastCookieRotationAt: Long,
    ) {
        override fun toString(): String = "WindowsSessionEntry(redacted)"
    }
    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private val usedRevisions = mutableMapOf<String, MutableSet<String>>()

    /** A replacement must supply a fresh Account.revision, including after an earlier replacement. */
    fun register(
        account: Account, expiresAtEpochMillis: Long, cookies: List<CookieSeed>,
        userAgent: String, apiKey: String, templateHeaders: Map<String, String> = emptyMap(),
        editing: Boolean = false, supported: Boolean = true,
        lastCookieRotationAt: Long = 0,
    ) {
        valid(account.id.isNotBlank() && account.revision.isNotBlank() && account.authUser >= 0 &&
            expiresAtEpochMillis > 0 && lastCookieRotationAt >= 0)
        val seeds = cookies.toList()
        valid(seeds.isNotEmpty() && seeds.all { seed ->
            CookieImport.allowedDomain(seed.domain) &&
                seed.path.startsWith('/') && seed.path.all { it in '!'..'~' && it !in ";?#" } &&
                (seed.expires == null || seed.expires > 0) &&
                CookieImport.parseHeader("${seed.name}=${seed.content}") == listOf(seed.name to seed.content)
        })
        valid(seeds.distinctBy { Triple(it.name, it.domain, it.path) }.size == seeds.size)
        val templates = immutable(normalize(templateHeaders).filterKeys(::isTemplate))
        val next = Entry(account.id, account.revision, expiresAtEpochMillis, account.enabled, editing, supported,
            seeds, account.authUser, headerValue(userAgent), headerValue(apiKey), templates, lastCookieRotationAt)
        synchronized(lock) {
            if (!usedRevisions.getOrPut(account.id) { mutableSetOf() }.add(account.revision)) {
                throw WindowsSignerSessionException("Registering replacement material requires a fresh revision")
            }
            entries[account.id] = next
        }
    }

    fun setStatus(
        accountId: String, expectedRevision: String, enabled: Boolean? = null,
        editing: Boolean? = null, supported: Boolean? = null,
    ) = synchronized(lock) {
        val current = revision(accountId, expectedRevision)
        entries[accountId] = current.copy(enabled = enabled ?: current.enabled,
            editing = editing ?: current.editing, supported = supported ?: current.supported)
    }

    override fun supportsAccount(account: Account): Boolean = synchronized(lock) {
        entries[account.id]?.let { it.supported && it.revision == account.revision } == true
    }

    override fun isEditing(accountId: String): Boolean = synchronized(lock) { entries[accountId]?.editing == true }

    /** Called only after the owner has committed account removal to its marked preferences. */
    fun remove(accountId: String) = synchronized(lock) {
        entries.remove(accountId)
        usedRevisions.remove(accountId)
        Unit
    }

    fun isExpired(accountId: String): Boolean? = synchronized(lock) { entries[accountId]?.let { it.expiresAt <= nowMillis() } }

    /** Exact revision only; expired material may be exported to renew metadata, never to sign. */
    fun exportSnapshot(accountId: String, expectedRevision: String): WindowsSessionMaterialSnapshot = synchronized(lock) {
        val current = revision(accountId, expectedRevision)
        WindowsSessionMaterialSnapshot(current.accountId, current.revision, current.expiresAt, current.authUser,
            Collections.unmodifiableList(current.cookies.toList()), current.userAgent, current.apiKey,
            immutable(current.templates), current.lastCookieRotationAt)
    }

    /** Publish only after the runtime's atomic save, with the same account transaction held. */
    internal fun publishMaintenance(material: WindowsSessionMaterialSnapshot) = synchronized(lock) {
        val current = revision(material.accountId, material.revision)
        entries[material.accountId] = current.copy(cookies = material.cookies.toList(),
            apiKey = material.apiKey, expiresAt = material.expiresAtEpochMillis,
            lastCookieRotationAt = material.lastCookieRotationAt)
    }

    override suspend fun snapshot(accountId: String, allowOffline: Boolean): WindowsSignerSession {
        val context = currentCoroutineContext()
        return synchronized(lock) {
            val result = snapshotOf(available(accountId, allowOffline))
            context.ensureActive()
            result
        }
    }

    override suspend fun afterSigning(
        accountId: String, expectedRevision: String, headers: Map<String, String>,
    ): WindowsSignerSession {
        val normalized = normalize(headers)
        val context = currentCoroutineContext()
        return synchronized(lock) {
            val current = available(accountId, false, expectedRevision)
            val authUser = normalized["x-goog-authuser"]?.let { value ->
                value.toIntOrNull()?.takeIf { it >= 0 && value.all(Char::isDigit) }
                    ?: throw WindowsSignerSessionException("Invalid session account selector")
            } ?: current.authUser
            val next = current.copy(authUser = authUser,
                userAgent = normalized["user-agent"] ?: current.userAgent,
                apiKey = normalized["x-goog-api-key"] ?: current.apiKey,
                templates = immutable(current.templates + normalized.filterKeys(::isTemplate)))
            val result = snapshotOf(next)
            // A flat Cookie header proves no domain or path: only accept an unchanged known view.
            normalized["cookie"]?.let { raw ->
                val pairs = CookieImport.parseHeader(raw)
                val before = snapshotOf(current).material
                val known = listOf(before.upstreamCookies, before.studioCookies,
                    result.material.upstreamCookies, result.material.studioCookies)
                if (pairs.size != raw.split(';').size || known.none { CookieImport.parseHeader(it) == pairs }) {
                    throw WindowsSignerSessionException("Signer cookies do not match registered scopes")
                }
            }
            commit(current, next, context, false)
            result
        }
    }

    override suspend fun acceptCookies(
        accountId: String, expectedRevision: String, url: String, headers: List<String>, allowOffline: Boolean,
    ) {
        val source = url.toHttpUrlOrNull()
        valid(source != null && source.isHttps && CookieImport.allowedDomain(source.host))
        val supplied = headers.toList()
        valid(supplied.all { raw -> raw.all { it in ' '..'~' || it == '\t' } })
        val context = currentCoroutineContext()
        synchronized(lock) {
            val current = available(accountId, allowOffline, expectedRevision)
            // Empty values cannot round-trip through the persisted store. Respect
            // deletions without retaining a stale value or writing an invalid entry.
            val merged = AccountCookieJar.accept(current.cookies, url, supplied).filterNot { it.content.isEmpty() }
            val next = current.copy(cookies = merged)
            commit(current, next, context, allowOffline)
        }
    }

    private fun commit(current: Entry, next: Entry, context: CoroutineContext, allowOffline: Boolean) {
        // Called only under lock; revision, availability and cancellation are checked at publication.
        if (available(current.accountId, allowOffline, current.revision) !== current) {
            throw WindowsSignerSessionException("Account session changed before commit")
        }
        context.ensureActive()
        entries[current.accountId] = next
    }

    private fun revision(accountId: String, expected: String? = null): Entry {
        val current = entries[accountId] ?: throw WindowsSignerSessionException("Account material is unavailable")
        if (expected != null && current.revision != expected) {
            throw WindowsSignerSessionException("Account session revision changed")
        }
        return current
    }

    private fun available(accountId: String, allowOffline: Boolean, expected: String? = null): Entry {
        val current = revision(accountId, expected)
        if (current.expiresAt <= nowMillis()) throw WindowsSignerSessionException("Account session expired")
        if (!current.supported) throw WindowsSignerSessionException("Account is not supported")
        if (current.editing) throw WindowsSignerSessionException("Account material is being edited")
        if (!current.enabled && !allowOffline) throw WindowsSignerSessionException("Account is disabled")
        return current
    }

    private fun snapshotOf(entry: Entry): WindowsSignerSession {
        val nowSeconds = nowMillis() / 1_000
        val upstream = AccountCookieJar.header(entry.cookies, Playground.RPC, nowSeconds)
        val studio = AccountCookieJar.header(entry.cookies, Playground.chatUrl(entry.authUser), nowSeconds)
        val material = SessionMaterial(upstream, studio, entry.authUser, entry.userAgent, entry.apiKey, entry.templates)
        return WindowsSignerSession(entry.accountId, entry.revision, entry.expiresAt, studio, material)
    }

    private fun normalize(headers: Map<String, String>): Map<String, String> {
        val normalized = linkedMapOf<String, String>()
        for ((rawName, rawValue) in headers) {
            val name = rawName.lowercase(Locale.ROOT)
            valid(name.isNotEmpty() && name.all { it in 'a'..'z' || it in '0'..'9' || it == '-' })
            val value = headerValue(rawValue)
            val previous = normalized.put(name, value)
            valid(previous == null || previous == value)
        }
        return normalized
    }

    private fun headerValue(value: String): String {
        valid(value.isNotBlank() && value.all { it in ' '..'~' || it == '\t' })
        return value.trim()
    }

    private fun isTemplate(name: String): Boolean = name in setOf(
        "x-user-agent", "accept", "accept-language", "sec-fetch-dest", "sec-fetch-mode", "sec-fetch-site",
        "x-aistudio-visit-id", "x-aistudio-g1-tier", "x-goog-encode-response-if-executable",
    ) || name.startsWith("x-goog-ext-")

    private fun immutable(headers: Map<String, String>): Map<String, String> =
        Collections.unmodifiableMap(LinkedHashMap(headers))

    private fun valid(condition: Boolean) {
        if (!condition) throw WindowsSignerSessionException("Invalid session material")
    }

    override fun toString(): String = "WindowsSessionMaterialStore(redacted)"
}
