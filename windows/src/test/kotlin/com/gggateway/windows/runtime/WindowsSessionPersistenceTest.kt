package com.gggateway.windows.runtime

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.Cooldown
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Playground
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaPageMetadata
import com.gggateway.windows.signing.WindowsPersistentSessionProvider
import com.gggateway.windows.signing.WindowsSessionMaterialStore
import com.gggateway.windows.signing.WindowsSignerSessionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Synthetic accounts and injected metadata/directory only; no real signer or upstream is reachable. */
class WindowsSessionPersistenceTest {
    private val account = Account(id = "invented-persist-account", profileId = "invented-profile",
        revision = "invented-initial-revision", label = "虚构账号", enabled = false, signedIn = true,
        authUser = 2, cookieSource = AccountCookieSource.JAR, storedCookies = listOf(
            CookieSeed("SAPISID", "invented-root-cookie", ".google.com"),
            CookieSeed("SID", "invented-studio-cookie", "aistudio.google.com"),
            CookieSeed("LOCAL", "invented-two", "aistudio.google.com", "/u/2"),
            CookieSeed("LOCAL", "invented-three", "aistudio.google.com", "/u/3"),
            CookieSeed("RPC", "invented-rpc-cookie", "alkalimakersuite-pa.clients6.google.com", "/\$rpc"),
        ))

    private fun page() = WaaPageMetadata("invented-renewed-api-key", "invented@example.invalid", 3, Playground.chatUrl(3))

    private suspend fun fixture(
        expired: Boolean = false,
        source: Account = account,
        metadata: suspend (Int, String, WaaCookieBridge) -> WaaPageMetadata = { _, _, _ -> page() },
        directory: suspend (String, Boolean) -> Boolean = { _, _ -> true },
        block: suspend (Path, WindowsRuntime) -> Unit,
    ) {
        val root = Files.createTempDirectory("gg-session-persistence-test-")
        val port = ServerSocket(0).use { it.localPort }
        val initial = WindowsPreferences()
        val configured = initial.copy(config = initial.config.copy(port = port, proxyUrl = "http://127.0.0.1:1",
            signerExecutable = root.resolve("missing-invented-signer.exe").toString()), gateway = initial.gateway.copy(
            config = initial.gateway.config.copy(port = port, ipv6Loopback = false), accounts = listOf(source)),
            materials = listOf(WindowsStoredMaterial(source.id, source.revision,
                if (expired) 1 else System.currentTimeMillis() + 60_000, "invented-agent", "invented-initial-api-key",
                mapOf("x-goog-ext-invented" to "invented-template"))))
        WindowsPreferencesStore(root).save(configured)
        val runtime = WindowsRuntime(root, metadataFetcher = metadata, directoryRefresh = directory)
        try {
            runtime.start() // The seeded account is disabled, so refreshAll sends no requests.
            block(root, runtime)
            assertFalse(Files.exists(root.resolve("signer-state")))
        } finally { runtime.close(); root.toFile().deleteRecursively() }
    }

    @Test fun cookieRenewalAndHeaderOnlyChangesSurviveDomainAwareReload(): Unit = runBlocking {
        fixture { root, runtime ->
            runtime.state.updateAccount(account.id) { it.copy(enabled = true) }
            runtime.sessions.acceptCookies(account.id, account.revision, Playground.RPC + "/GenerateContent", listOf(
                "TOKEN=first; Path=/\$rpc; Secure",
                "TOKEN=last; Path=/\$rpc; Secure",
                "SAPISID=invented-renewed-cookie; Domain=google.com; Path=/; Secure",
            ), false)
            runtime.sessions.afterSigning(account.id, account.revision, mapOf("User-Agent" to "invented-next-agent",
                "X-Goog-Api-Key" to "invented-next-api-key", "X-Goog-Ext-Invented" to "invented-next-template"))
            val headerOnly = WindowsPreferencesStore(root).load()
            assertEquals("invented-next-agent", headerOnly.materials.single().userAgent)
            assertEquals("invented-next-api-key", headerOnly.materials.single().apiKey)
            runtime.sessions.afterSigning(account.id, account.revision, mapOf("X-Goog-AuthUser" to "3"))
            val saved = WindowsPreferencesStore(root).load()
            val savedAccount = saved.gateway.accounts.single()
            val savedMaterial = saved.materials.single()
            assertEquals(3, savedAccount.authUser)
            assertTrue(savedAccount.storedCookies.any { it.name == "TOKEN" && it.content == "last" &&
                it.domain == "alkalimakersuite-pa.clients6.google.com" && it.path == "/\$rpc" })
            val restored = WindowsSessionMaterialStore().apply { register(savedAccount, savedMaterial.expiresAtEpochMillis,
                savedAccount.storedCookies, savedMaterial.userAgent, savedMaterial.apiKey, savedMaterial.templateHeaders) }
            val snapshot = restored.snapshot(savedAccount.id, false)
            assertTrue(snapshot.material.upstreamCookies.contains("SAPISID=invented-renewed-cookie"))
            assertFalse(snapshot.material.upstreamCookies.contains("invented-studio-cookie"))
            assertTrue(snapshot.material.studioCookies.contains("LOCAL=invented-three"))
            assertFalse(snapshot.material.studioCookies.contains("TOKEN="))
            assertEquals("invented-next-template", snapshot.material.templateHeaders["x-goog-ext-invented"])
            assertFalse(restored.exportSnapshot(account.id, account.revision).toString().contains("invented-renewed-cookie"))
        }
    }

    @Test fun expiredMetadataRefreshKeepsIdentityAndRejectsAnOlderPendingReply(): Unit = runBlocking {
        var directoryCalls = 0
        val source = account.copy(loginRequired = true, verification = "invented-old-verification", successes = 4,
            cooldowns = mapOf("gemini-4-carbon" to Cooldown(System.currentTimeMillis() + 60_000, "HTTP 429")))
        fixture(expired = true, source = source, metadata = { authUser, agent, bridge ->
            assertEquals(2, authUser); assertEquals(EXPECTED_FIREFOX_USER_AGENT, agent)
            assertTrue(bridge.cookiesFor(Playground.chatUrl(2)).contains("LOCAL=invented-two"))
            bridge.acceptSetCookies(Playground.chatUrl(2), listOf("SID=invented-refreshed; Path=/; Secure"))
            page()
        }, directory = { id, allowDisabled ->
            directoryCalls++; assertEquals(account.id, id); assertTrue(allowDisabled); true
        }) { root, runtime ->
            val releaseOld = CompletableDeferred<Unit>()
            val oldReply = async { releaseOld.await(); runCatching {
                runtime.sessions.afterSigning(account.id, account.revision, mapOf("User-Agent" to "invented-obsolete-agent"))
            } }
            assertTrue(runtime.refreshAccount(account.id))
            val fresh = runtime.state.account(account.id)!!
            assertEquals(source.id, fresh.id); assertEquals(source.profileId, fresh.profileId)
            assertEquals(source.label, fresh.label); assertFalse(fresh.enabled)
            assertEquals(4, fresh.successes); assertTrue(fresh.signedIn)
            assertFalse(fresh.loginRequired); assertEquals(source.verification, fresh.verification)
            assertEquals(source.cooldowns, fresh.cooldowns)
            assertEquals(source.cooldownClearedAt, fresh.cooldownClearedAt)
            assertEquals(3, fresh.authUser); assertTrue(fresh.revision != source.revision)
            assertEquals(false, runtime.materialStore.isExpired(account.id))
            assertFalse(runtime.materialStore.isEditing(account.id))
            val beforeLate = Files.readAllBytes(root.resolve("preferences.json")).toList()
            releaseOld.complete(Unit)
            assertIs<WindowsSignerSessionException>(oldReply.await().exceptionOrNull())
            assertEquals(beforeLate, Files.readAllBytes(root.resolve("preferences.json")).toList())
            val saved = WindowsPreferencesStore(root).load().materials.single()
            assertEquals(fresh.revision, saved.revision)
            assertEquals(EXPECTED_FIREFOX_USER_AGENT, saved.userAgent)
            assertEquals(1, directoryCalls)
        }
    }

    @Test fun refreshCannotReplaceAStoredOwnerWithAnotherAccount(): Unit = runBlocking {
        val original = account.copy(email = "original@example.invalid")
        fixture(source = original, directory = { _, _ -> error("no directory after mismatched owner") }) { root, runtime ->
            val failure = assertFailsWith<WindowsAccountBootstrapException> { runtime.refreshAccount(original.id) }
            assertEquals("ACCOUNT_IDENTITY_MISMATCH", failure.code)
            assertFalse(runtime.materialStore.isEditing(original.id))
            assertEquals(original, WindowsPreferencesStore(root).load().gateway.accounts.single())
            assertEquals(original, runtime.state.account(original.id))
        }
    }

    @Test fun expiredLastCookieDoesNotResurrectOrBreakOtherAccountsAtRestart(): Unit = runBlocking {
        val source = account.copy(storedCookies = account.storedCookies.take(1))
        fixture(source = source) { root, runtime ->
            runtime.sessions.acceptCookies(source.id, source.revision, Playground.RPC,
                listOf("SAPISID=; Domain=google.com; Path=/; Max-Age=0; Secure"), true)
            val saved = WindowsPreferencesStore(root).load()
            assertTrue(saved.gateway.accounts.single().loginRequired)
            assertTrue(saved.gateway.accounts.single().storedCookies.isEmpty())
            runtime.close()
            val other = account.copy(id = "unaffected", profileId = "unaffected")
            WindowsPreferencesStore(root).save(saved.copy(gateway = saved.gateway.copy(accounts = saved.gateway.accounts + other),
                materials = saved.materials + saved.materials.single().copy(accountId = other.id)))
            val reopened = WindowsRuntime(root)
            try {
                reopened.start()
                assertTrue(reopened.state.account(source.id)!!.loginRequired)
                assertFalse(reopened.materialStore.supportsAccount(source))
                assertTrue(reopened.materialStore.supportsAccount(other))
                assertEquals(other, reopened.state.account(other.id))
                assertEquals("ACCOUNT_LOGIN_REQUIRED", assertFailsWith<WindowsAccountBootstrapException> {
                    reopened.refreshAccount(source.id)
                }.code)
            } finally { reopened.close() }
        }
    }

    @Test fun metadataFailurePreservesEarlierFileAndClearsEditing(): Unit = runBlocking {
        fixture(expired = true, metadata = { _, _, _ -> error("invented-private-metadata") },
            directory = { _, _ -> error("directory must not run after metadata failure") }) { root, runtime ->
            val before = Files.readAllBytes(root.resolve("preferences.json")).toList()
            val failure = assertFailsWith<WindowsAccountBootstrapException> { runtime.refreshAccount(account.id) }
            assertFalse(failure.toString().contains("invented-private-metadata"))
            assertEquals(before, Files.readAllBytes(root.resolve("preferences.json")).toList())
            assertEquals(account.revision, runtime.state.account(account.id)!!.revision)
            assertFalse(runtime.materialStore.isEditing(account.id))
        }
    }

    @Test fun revisionChangedDuringMetadataCannotBeOverwrittenByTheOldRefresh(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        fixture(expired = true, metadata = { _, _, _ -> entered.complete(Unit); release.await(); page() }) { root, runtime ->
            val refreshing = async { runCatching { runtime.refreshAccount(account.id) } }
            entered.await()
            runtime.state.updateAccount(account.id) { it.copy(revision = "invented-external-replacement") }
            val before = Files.readAllBytes(root.resolve("preferences.json")).toList()
            release.complete(Unit)
            assertIs<WindowsRuntimeException>(refreshing.await().exceptionOrNull())
            assertEquals("invented-external-replacement", runtime.state.account(account.id)!!.revision)
            assertEquals(before, Files.readAllBytes(root.resolve("preferences.json")).toList())
            assertTrue(WindowsPreferencesStore(root).load().materials.isEmpty())
        }
    }

    @Test fun cancellationAtTheMaterialCommitNeverCallsPersistence(): Unit = runBlocking {
        val job = Job(); var cancelAtCommit = false; var reads = 0; var saves = 0
        val store = WindowsSessionMaterialStore { if (cancelAtCommit && ++reads == 3) job.cancel(); 0 }
        store.register(account.copy(enabled = true), 1_000, account.storedCookies, "invented-agent", "invented-api-key")
        val provider = WindowsPersistentSessionProvider(store) { _, _ -> saves++ }
        assertFailsWith<CancellationException> {
            withContext(job) { cancelAtCommit = true; provider.afterSigning(account.id, account.revision,
                mapOf("User-Agent" to "invented-cancelled-agent")) }
        }
        assertEquals(0, saves)
        assertEquals("invented-agent", store.exportSnapshot(account.id, account.revision).userAgent)
    }

    @Test fun mutationAlreadyCommittedFinishesPersistenceWhenCallerIsCancelled(): Unit = runBlocking {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var saved = false
        val store = WindowsSessionMaterialStore { 0 }
        store.register(account.copy(enabled = true), 1_000, account.storedCookies, "invented-agent", "invented-api-key")
        val provider = WindowsPersistentSessionProvider(store) { id, revision ->
            entered.complete(Unit); release.await()
            assertTrue(currentCoroutineContext()[Job]!!.isActive)
            assertEquals("invented-committed-agent", store.exportSnapshot(id, revision).userAgent)
            saved = true
        }
        val mutation = async { provider.afterSigning(account.id, account.revision,
            mapOf("User-Agent" to "invented-committed-agent")) }
        entered.await(); mutation.cancel(); release.complete(Unit); mutation.join()
        assertTrue(saved); assertTrue(mutation.isCancelled)
    }
}
