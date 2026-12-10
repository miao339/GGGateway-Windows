package com.gggateway.windows.signing

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountSigner
import com.gggateway.gateway.SessionMaterial
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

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

internal class WindowsSignerSessionException(message: String) : Exception(message)

internal class WindowsAccountSessions(
    private val sessions: WindowsSessionMaterialProvider,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val timeoutMillis: Long = 15_000,
) : AccountSigner {
    override fun isEditing(accountId: String): Boolean = sessions.isEditing(accountId)

    override suspend fun material(account: Account): SessionMaterial = material(account, false)

    override suspend fun material(account: Account, allowOffline: Boolean): SessionMaterial =
        withTimeout(timeoutMillis) {
            checked(account, sessions.snapshot(account.id, allowOffline)).material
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

}
