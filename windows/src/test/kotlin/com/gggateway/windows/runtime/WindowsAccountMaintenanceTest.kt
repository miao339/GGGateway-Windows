package com.gggateway.windows.runtime

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.AccountTier
import com.gggateway.gateway.CatalogModel
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.Cooldown
import com.gggateway.gateway.Playground
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaPageMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class WindowsAccountMaintenanceTest {
    private val minute = 60_000L
    private val alpha = account("alpha", 1, AccountTier.PRO)
    private val beta = account("beta", 2, AccountTier.FREE)

    @Test
    fun noRotationMaterialMeansLocalSkipsOnlyAndARefreshCannotChangeTheSchedule() = runBlocking {
        val clock = TestClock()
        val initial = clock.now - minute
        val noSeed = alpha.copy(storedCookies = alpha.storedCookies.take(1))
        fixture(clock, listOf(noSeed, beta), lastRotationAt = { initial },
            rotate = { fail("must not send a rotation") }, metadata = { index, _, _ ->
                WaaPageMetadata("synthetic-key", beta.email, index, Playground.chatUrl(index))
            }) { root, runtime ->
            runtime.maintainAccountsOnce()
            assertEquals(1L, runtime.accountMaintenance.skippedNoSeed)
            assertTrue(runtime.refreshAccount(beta.id))
            val saved = WindowsPreferencesStore(root).load()
            assertEquals(initial, saved.materials.single { it.accountId == beta.id }.lastCookieRotationAt)
            assertEquals(beta.storedCookies, saved.gateway.accounts.single { it.id == beta.id }.storedCookies)
            runtime.maintainAccountsOnce()
            assertEquals(2L, runtime.accountMaintenance.skippedNoSeed)
            assertEquals(0L, runtime.accountMaintenance.rotationsSucceeded)
            assertEquals(0L, runtime.accountMaintenance.failures)
        }
    }

    @Test
    fun independentAccountsKeepSeparateCookiesAndRotationIntervals() = runBlocking {
        val clock = TestClock()
        val firstRunAt = clock.now
        val attempts = ConcurrentHashMap<String, Int>()
        fixture(clock, listOf(alpha, beta), rotate = { cookies ->
            val login = cookies.content("SAPISID")
            val attempt = attempts.merge(login, 1) { previous, added -> previous + added }!!
            if (login == "beta-login" && attempt == 1) WindowsCookieRotationResult.Rejected(429)
            else rotation("$login-rotated-$attempt")
        }) { root, runtime ->
            runtime.maintainAccountsOnce()
            val first = WindowsPreferencesStore(root).load()
            assertEquals(mapOf("alpha-login" to 1, "beta-login" to 1), attempts)
            assertEquals(firstRunAt, first.materials.single { it.accountId == alpha.id }.lastCookieRotationAt)
            assertEquals(0L, first.materials.single { it.accountId == beta.id }.lastCookieRotationAt)
            assertEquals("alpha-login-rotated-1", first.gateway.accounts.single { it.id == alpha.id }.storedCookies.content(SHORT_COOKIE))
            assertEquals(beta, runtime.state.account(beta.id))

            clock.now += minute
            runtime.maintainAccountsOnce()
            assertEquals(mapOf("alpha-login" to 1, "beta-login" to 1), attempts)

            clock.now += minute
            runtime.maintainAccountsOnce()
            assertEquals(mapOf("alpha-login" to 1, "beta-login" to 2), attempts)
            val betaRotationAt = clock.now

            clock.now = firstRunAt + 7 * minute
            runtime.maintainAccountsOnce()
            assertEquals(mapOf("alpha-login" to 2, "beta-login" to 2), attempts)
            val saved = WindowsPreferencesStore(root).load()
            val alphaCookies = listOf(alpha.storedCookies.first(), shortCookie("alpha-login-rotated-2"))
            val betaCookies = listOf(beta.storedCookies.first(), shortCookie("beta-login-rotated-2"))
            assertEquals(listOf(alpha.copy(storedCookies = alphaCookies), beta.copy(storedCookies = betaCookies)), saved.gateway.accounts)
            assertEquals(clock.now, saved.materials.single { it.accountId == alpha.id }.lastCookieRotationAt)
            assertEquals(betaRotationAt, saved.materials.single { it.accountId == beta.id }.lastCookieRotationAt)
            assertEquals(1L, runtime.accountMaintenance.failures)
        }
    }

    @Test
    fun expiredMaterialChecksMetadataWithRotatedCookiesWithoutReplacingAccount() = runBlocking {
        val clock = TestClock()
        val original = alpha.copy(
            cooldowns = mapOf("test-model" to Cooldown(clock.now + 5 * minute, "synthetic 429")),
            models = listOf(CatalogModel("test-model")),
        )
        var probes = 0
        fixture(
            clock,
            listOf(original),
            expiresAt = { clock.now - 1 },
            rotate = { rotation("new-short") },
            metadata = { authUser, _, bridge ->
                probes++
                assertEquals(original.authUser, authUser)
                assertTrue(bridge.cookiesFor(Playground.RPC).contains("$SHORT_COOKIE=new-short"))
                WaaPageMetadata("synthetic-new-key", original.email, authUser, Playground.chatUrl(authUser))
            },
        ) { root, runtime ->
            runtime.maintainAccountsOnce()
            val saved = WindowsPreferencesStore(root).load()
            val account = assertNotNull(runtime.state.account(original.id))
            val material = saved.materials.single()
            assertEquals(1, probes)
            assertEquals(original.copy(storedCookies = listOf(original.storedCookies.first(), shortCookie("new-short"))), account)
            assertEquals(account, saved.gateway.accounts.single())
            assertEquals(original.revision, material.revision)
            assertEquals("synthetic-new-key", material.apiKey)
            assertEquals(clock.now + 12 * 60 * minute, material.expiresAtEpochMillis)
            assertEquals(material.expiresAtEpochMillis, runtime.materialStore.exportSnapshot(original.id, original.revision).expiresAtEpochMillis)
            assertEquals(1L, runtime.accountMaintenance.sessionsRenewed)
        }
    }

    @Test
    fun identicalRotationScopeSharesRequestWhileRetainingEachGoogleAccountIndex() = runBlocking {
        val clock = TestClock()
        val shared = listOf(CookieSeed("SAPISID", "shared-login", ".google.com"), shortCookie("shared-short"))
        val first = alpha.copy(storedCookies = shared + CookieSeed("STUDIO", "first-page", "aistudio.google.com"))
        val second = beta.copy(storedCookies = shared + CookieSeed("STUDIO", "second-page", "aistudio.google.com"))
        val rotations = AtomicInteger()
        fixture(clock, listOf(first, second), rotate = {
            rotations.incrementAndGet()
            assertEquals("shared-login", it.content("SAPISID"))
            rotation("shared-rotated")
        }) { root, runtime ->
            runtime.maintainAccountsOnce()
            assertEquals(1, rotations.get())
            val saved = WindowsPreferencesStore(root).load()
            for (original in listOf(first, second)) {
                val account = saved.gateway.accounts.single { it.id == original.id }
                val expected = original.storedCookies.map { if (it.name == SHORT_COOKIE) shortCookie("shared-rotated") else it }
                assertEquals(original.copy(storedCookies = expected), account)
                assertEquals(clock.now, saved.materials.single { it.accountId == original.id }.lastCookieRotationAt)
            }
        }
    }

    @Test
    fun deletedAccountCannotBeRestoredByReplyThatArrivesDuringRotation() = runBlocking {
        val clock = TestClock()
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture(
            clock,
            listOf(alpha, beta),
            lastRotationAt = { if (it.id == beta.id) clock.now else 0 },
            rotate = { cookies ->
                assertEquals("alpha-login", cookies.content("SAPISID"))
                requested.complete(Unit)
                release.await()
                rotation("deleted-account-reply")
            },
        ) { root, runtime ->
            val maintenance = launch { runtime.maintainAccountsOnce() }
            try {
                withTimeout(5_000) { requested.await() }
                runtime.removeAccount(alpha.id)
            } finally {
                release.complete(Unit)
            }
            withTimeout(5_000) { maintenance.join() }
            val saved = WindowsPreferencesStore(root).load()
            assertEquals(listOf(beta), saved.gateway.accounts)
            assertEquals(beta.id, saved.materials.single().accountId)
            assertEquals(clock.now, saved.materials.single().lastCookieRotationAt)
            assertNull(runtime.state.account(alpha.id))
            assertFalse(runtime.materialStore.supportsAccount(alpha))
            assertEquals(beta, runtime.state.account(beta.id))
        }
    }

    @Test
    fun cancellationWhileAwaitingRotationKeepsSavedAndLiveCredentialsUnchanged() = runBlocking {
        val clock = TestClock()
        val requested = CompletableDeferred<Unit>()
        val response = CompletableDeferred<WindowsCookieRotationResult>()
        fixture(clock, listOf(alpha), rotate = {
            requested.complete(Unit)
            response.await()
        }) { root, runtime ->
            val before = WindowsPreferencesStore(root).load()
            val maintenance = launch { runtime.maintainAccountsOnce() }
            try {
                withTimeout(5_000) { requested.await() }
            } finally {
                maintenance.cancelAndJoin()
            }
            response.complete(rotation("cancelled-reply"))
            assertEquals(before, WindowsPreferencesStore(root).load())
            assertEquals(alpha, runtime.state.account(alpha.id))
            assertEquals(0L, runtime.accountMaintenance.rotationsSucceeded)
            assertFalse(runtime.accountMaintenance.running)
        }
    }

    @Test
    fun failedPreferencesWriteCannotPublishAnUncommittedRotation() = runBlocking {
        val clock = TestClock()
        fixture(clock, listOf(alpha), rotate = { rotation("commit-required") }) { root, runtime ->
            val store = WindowsPreferencesStore(root)
            val savedBefore = store.load()
            val liveBefore = runtime.materialStore.exportSnapshot(alpha.id, alpha.revision)
            val preferencesFile = root.resolve("preferences.json")
            val syntheticFixtureFile = root.resolve("original-synthetic-test-data")
            Files.move(preferencesFile, syntheticFixtureFile)
            try {
                Files.createDirectory(preferencesFile)
                try {
                    runtime.maintainAccountsOnce()
                    assertEquals(alpha, runtime.state.account(alpha.id))
                    assertEquals(liveBefore, runtime.materialStore.exportSnapshot(alpha.id, alpha.revision))
                    assertEquals(0L, runtime.accountMaintenance.rotationsSucceeded)
                    assertEquals(1L, runtime.accountMaintenance.failures)
                } finally {
                    Files.delete(preferencesFile)
                }
            } finally {
                Files.move(syntheticFixtureFile, preferencesFile)
            }
            assertEquals(savedBefore, store.load())

            runtime.maintainAccountsOnce()
            assertEquals("commit-required", store.load().gateway.accounts.single().storedCookies.content(SHORT_COOKIE))
            assertEquals(1L, runtime.accountMaintenance.rotationsSucceeded)
        }
    }

    private suspend fun fixture(
        clock: TestClock,
        accounts: List<Account>,
        expiresAt: (Account) -> Long = { clock.now + 60 * minute },
        lastRotationAt: (Account) -> Long = { 0 },
        rotate: suspend (List<CookieSeed>) -> WindowsCookieRotationResult,
        metadata: suspend (Int, String, WaaCookieBridge) -> WaaPageMetadata = { _, _, _ -> fail("Unexpected metadata fetch") },
        block: suspend (Path, WindowsRuntime) -> Unit,
    ) {
        val root = Files.createTempDirectory("gg-maintenance-test-")
        val port = ServerSocket(0).use { it.localPort }
        val initial = WindowsPreferences()
        val store = WindowsPreferencesStore(root)
        store.save(initial.copy(
            config = initial.config.copy(port = port, proxyUrl = "http://127.0.0.1:9",
                signerExecutable = root.resolve("missing-synthetic.exe").toString()),
            gateway = initial.gateway.copy(
                config = initial.gateway.config.copy(port = port, ipv6Loopback = false),
                // Leave all accounts disabled during gateway startup to skip upstream catalog calls.
                accounts = accounts.map { it.copy(enabled = false) },
            ),
            materials = accounts.map {
                WindowsStoredMaterial(it.id, it.revision, expiresAt(it), "synthetic-agent", "synthetic-key",
                    lastCookieRotationAt = lastRotationAt(it))
            },
        ))
        val runtime = WindowsRuntime(root, metadataFetcher = metadata, directoryRefresh = { _, _ -> true },
            rotateCookies = rotate, maintenanceClock = { clock.now })
        try {
            runtime.start()
            runtime.state.update { it.copy(accounts = accounts) }
            block(root, runtime)
        } finally {
            runtime.close()
            check(root.toFile().deleteRecursively())
        }
    }

    private class TestClock(var now: Long = System.currentTimeMillis())

    private fun account(name: String, authUser: Int, tier: AccountTier) = Account(
        id = "synthetic-$name",
        revision = "synthetic-$name-revision",
        email = "$name@example.invalid",
        authUser = authUser,
        tier = tier,
        signedIn = true,
        cookieSource = AccountCookieSource.JAR,
        storedCookies = listOf(CookieSeed("SAPISID", "$name-login", ".google.com"), shortCookie("$name-short")),
    )

    private fun rotation(value: String) =
        WindowsCookieRotationResult.Updated(listOf("$SHORT_COOKIE=$value; Domain=.google.com; Path=/; Secure"))

    private fun shortCookie(value: String) = CookieSeed(SHORT_COOKIE, value, ".google.com", secure = true)

    private fun List<CookieSeed>.content(name: String): String = single { it.name == name }.content

    private companion object {
        const val SHORT_COOKIE = "__Secure-1PSIDTS"
    }
}
