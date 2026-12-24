package com.gggateway.windows.signing

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountSigner
import com.gggateway.gateway.SessionMaterial
import com.gggateway.gateway.SignedRequest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Immutable, request-local context; callers must install it with withContext. */
internal class WindowsSigningScope(
    val accountId: String,
    val revision: String,
    val upstreamModel: String,
    val wireContents: JsonArray? = null,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WindowsSigningScope>
}

/** Sensitive values must never appear in logs, exception messages or toString. */
internal class WindowsSignerSession(
    val accountId: String,
    val revision: String,
    val expiresAtEpochMillis: Long,
    val signerCookies: String,
    val material: SessionMaterial,
) {
    override fun toString(): String = "WindowsSignerSession(redacted)"
}

/**
 * Source of current account state, independent of the Account snapshot supplied by a caller.
 * afterSigning and acceptCookies must atomically check expectedRevision before updating.
 * This provider, not the bridge, owns cookie-domain rules, initial material and header merging.
 */
internal interface WindowsSessionMaterialProvider {
    fun supportsAccount(account: Account): Boolean
    fun isEditing(accountId: String): Boolean
    suspend fun snapshot(accountId: String, allowOffline: Boolean): WindowsSignerSession
    suspend fun afterSigning(
        accountId: String,
        expectedRevision: String,
        headers: Map<String, String>,
    ): WindowsSignerSession
    suspend fun acceptCookies(
        accountId: String,
        expectedRevision: String,
        url: String,
        headers: List<String>,
        allowOffline: Boolean,
    )
}

/** The material lock has been released before durable publication acquires the account state lock. */
internal class WindowsPersistentSessionProvider(
    private val store: WindowsSessionMaterialStore,
    private val transactions: Mutex = Mutex(),
    private val persist: suspend (accountId: String, expectedRevision: String) -> Unit,
) : WindowsSessionMaterialProvider by store {
    override suspend fun afterSigning(
        accountId: String, expectedRevision: String, headers: Map<String, String>,
    ): WindowsSignerSession = transactions.withLock {
        currentCoroutineContext().ensureActive()
        val updated = store.afterSigning(accountId, expectedRevision, headers)
        // The store's cancellation check is the commit boundary. Once committed, finish the save.
        withContext(NonCancellable) { persist(accountId, expectedRevision) }
        updated
    }

    override suspend fun acceptCookies(
        accountId: String, expectedRevision: String, url: String, headers: List<String>, allowOffline: Boolean,
    ) = transactions.withLock {
        currentCoroutineContext().ensureActive()
        store.acceptCookies(accountId, expectedRevision, url, headers, allowOffline)
        withContext(NonCancellable) { persist(accountId, expectedRevision) }
    }

    override fun toString(): String = "WindowsPersistentSessionProvider(redacted)"
}

/**
 * An injected cooperative channel only: this module implements no process or network transport.
 * abandon detaches this request's waiter and discards late replies; it MUST NOT terminate a shared
 * process or send shutdown. The old Go protocol has no per-request remote cancellation method.
 * A channel owns one IPC connection/process and its thread-safe request-ID sequence. Every bridge
 * using that connection must share the same channel; IDs must not be reused during its lifetime.
 */
internal interface WindowsSignerChannel {
    fun nextRequestId(): Long
    suspend fun exchange(request: JsonObject): JsonObject
    fun abandon(requestId: Long)
}

internal class WindowsSignerProtocolException(message: String) : Exception(message)
internal class WindowsSignerSessionException(message: String) : Exception(message)

/** Go proof.mint contract adapter. A fake exchange is not evidence of real signer interoperability. */
internal class WindowsSignerBridge(
    private val sessions: WindowsSessionMaterialProvider,
    private val channelForAccount: (String) -> WindowsSignerChannel,
    private val timeoutMillis: Long = 90_000,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) : AccountSigner {
    constructor(
        channel: WindowsSignerChannel,
        sessions: WindowsSessionMaterialProvider,
        timeoutMillis: Long = 90_000,
        nowMillis: () -> Long = System::currentTimeMillis,
    ) : this(sessions, { channel }, timeoutMillis, nowMillis)

    init { require(timeoutMillis > 0) }

    override fun supportsAccount(account: Account): Boolean = sessions.supportsAccount(account)
    override fun isEditing(accountId: String): Boolean = sessions.isEditing(accountId)

    override suspend fun material(account: Account): SessionMaterial = material(account, false)

    override suspend fun material(account: Account, allowOffline: Boolean): SessionMaterial =
        withTimeout(timeoutMillis) {
            checked(account, sessions.snapshot(account.id, allowOffline)).material
        }

    override suspend fun sign(
        account: Account,
        digest: String,
        reload: Boolean,
        promptSample: String,
    ): SignedRequest {
        val scope = currentCoroutineContext()[WindowsSigningScope]
            ?: throw WindowsSignerProtocolException("A request-local signing scope is required")
        if (scope.accountId != account.id || scope.revision != account.revision || scope.upstreamModel.isBlank()) {
            throw WindowsSignerSessionException("Signing scope does not match the account snapshot")
        }
        if (!digest.matches(Regex("[0-9a-fA-F]{64}"))) {
            throw WindowsSignerProtocolException("An explicit SHA-256 digest is required")
        }
        var pendingId: Long? = null
        var requestChannel: WindowsSignerChannel? = null
        var completed = false
        try {
            return withTimeout(timeoutMillis) {
                val initial = checked(account, sessions.snapshot(account.id, false))
                if (initial.signerCookies.isBlank()) {
                    throw WindowsSignerSessionException("Initial signer material is unavailable")
                }
                val channel = channelForAccount(account.id).also { requestChannel = it }
                val id = channel.nextRequestId()
                if (id <= 0) throw WindowsSignerProtocolException("IPC request ID space exhausted")
                pendingId = id
                val request = buildJsonObject {
                    put("id", id)
                    put("method", "proof.mint")
                    put("params", buildJsonObject {
                        put("cookies", initial.signerCookies)
                        put("authUser", initial.material.authUser)
                        put("g1Tier", account.tier.headerValue.orEmpty())
                        put("model", scope.upstreamModel)
                        put("digest", digest)
                        put("pagePrompt", promptSample)
                        put("forceRecreate", reload)
                        scope.wireContents?.let { put("wireContents", it) }
                    })
                }
                val reply = channel.exchange(request)
                currentCoroutineContext().ensureActive()
                val replyId = (reply["id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                if (replyId != id) throw WindowsSignerProtocolException("IPC response ID mismatch")
                val ok = (reply["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                if (ok != true) throw WindowsSignerProtocolException("签名组件拒绝请求，请先检查网络和账号状态（Go signer rejected proof.mint）")
                val proof = reply.string("proof")
                if (reply.string("digest") != digest || !proof.startsWith("!")) {
                    throw WindowsSignerProtocolException("IPC proof or digest is invalid")
                }
                val headers = when (val rawHeaders = reply["headers"]) {
                    null -> emptyMap()
                    is JsonObject -> rawHeaders.mapValues { (_, value) ->
                        (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                            ?: throw WindowsSignerProtocolException("IPC session header is not a string")
                    }
                    else -> throw WindowsSignerProtocolException("IPC session headers are not an object")
                }
                // Check both the signing snapshot's expiry and the provider's current revision.
                checked(account, initial)
                val current = checked(account, sessions.snapshot(account.id, false))
                val authUser = initial.material.authUser
                if (current.material.authUser != authUser || headers.any { (name, value) ->
                        name.equals("X-Goog-AuthUser", ignoreCase = true) && value.trim().toIntOrNull() != authUser
                    }) throw WindowsSignerSessionException("IPC session account selector mismatch")
                // The Go reply contains a flat Cookie request header. Its values have no domain or path,
                // so only scoped Set-Cookie from the upstream HTTP exchange can update the gateway jar.
                val currentHeaders = headers.filterKeys { !it.equals("Cookie", ignoreCase = true) }
                val updated = checked(account, sessions.afterSigning(account.id, account.revision, currentHeaders))
                currentCoroutineContext().ensureActive()
                completed = true
                SignedRequest(proof, updated.material)
            }
        } finally {
            if (!completed) pendingId?.let { id -> runCatching { requestChannel?.abandon(id) } }
        }
    }

    override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) =
        acceptCookies(account, url, headers, false)

    override suspend fun acceptCookies(
        account: Account,
        url: String,
        headers: List<String>,
        allowOffline: Boolean,
    ) {
        withTimeout(timeoutMillis) {
            checked(account, sessions.snapshot(account.id, allowOffline))
            sessions.acceptCookies(account.id, account.revision, url, headers.toList(), allowOffline)
        }
    }

    private fun checked(account: Account, snapshot: WindowsSignerSession): WindowsSignerSession {
        if (snapshot.accountId != account.id || snapshot.revision != account.revision) {
            throw WindowsSignerSessionException("Account session revision changed")
        }
        if (snapshot.expiresAtEpochMillis <= nowMillis()) {
            throw WindowsSignerSessionException("Account session expired")
        }
        return snapshot
    }

    private fun JsonObject.string(name: String): String =
        (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw WindowsSignerProtocolException("Required IPC response field is missing")
}

