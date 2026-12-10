package com.gggateway.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ReleaseUpdatesTest {
    @Test fun selectsHighestPublishedAndroidVersionWithAnUploadedApk() {
        val body = """
            [
              {"tag_name":"ios-v2.0.0","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-iOS-v2.0.0.ipa","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.12.0","draft":false,"prerelease":false,"assets":[]},
              {"tag_name":"android-v0.13.0","draft":true,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.13.0.apk","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.14.0","draft":false,"prerelease":true,"assets":[{"name":"GGGateway-Android-v0.14.0.apk","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.11.0","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.11.0.apk","state":"starter","size":0}]},
              {"tag_name":"android-v0.10.0","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.10.0.apk","state":"uploaded","size":3}]},
              {"tag_name":"android-v0.9.9","draft":false,"prerelease":false,"assets":[{"name":"GGGateway-Android-v0.9.9.apk","state":"uploaded","size":3}]}
            ]
        """.trimIndent()
        val installed = assertNotNull(AppReleaseVersion.parse("0.9.0"))
        assertEquals("0.10.0", ReleaseUpdates.newestVersion(body, installed).text)
        assertNull(ReleaseUpdates.create("example/GGGateway", "0.9.0-dev"))
        assertEquals("https://github.com/example/GGGateway", ReleaseUpdates.repositoryUrl("example/GGGateway"))
    }

    @Test fun sessionIgnoreRepromptsOnNewerVersionOrAppRestart() = runBlocking {
        val store = InMemoryUpdateStore()
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        var clock = 1_000_000L
        var remoteVersion = "0.2.0"

        val coordinator = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = { remoteVersion },
        )

        coordinator.check()
        assertEquals("0.2.0", coordinator.activePrompt.value?.version)

        // Ignore for this app session: resuming within or after 24h with same 0.2.0 must not re-prompt.
        coordinator.ignoreForSession("0.2.0")
        assertNull(coordinator.activePrompt.value)

        clock += 60_000L
        coordinator.check()
        assertNull(coordinator.activePrompt.value)

        clock += 25 * 3600_000L
        coordinator.check()
        assertNull(coordinator.activePrompt.value)

        // Detecting an even newer version in the same session prompts again.
        remoteVersion = "0.2.1"
        clock += 25 * 3600_000L
        coordinator.check()
        assertEquals("0.2.1", coordinator.activePrompt.value?.version)
        coordinator.ignoreForSession("0.2.1")
        assertNull(coordinator.activePrompt.value)

        // Restarting the app (new coordinator instance) re-prompts even inside the 24h check window.
        clock += 120_000L
        val restarted = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = {
                assertFailsWith<IllegalStateException> { throw IllegalStateException("Unexpected network call") }
                remoteVersion
            },
        )
        restarted.check()
        assertEquals("0.2.1", restarted.activePrompt.value?.version)
    }

    @Test fun skipVersionRequiresStrictlyNewerReleaseAndRespectsAutoCheckToggle() = runBlocking {
        val store = InMemoryUpdateStore()
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        var clock = 5_000_000L
        var remoteVersion = "0.2.0"

        val coordinator = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = { remoteVersion },
        )

        coordinator.check()
        assertEquals("0.2.0", coordinator.activePrompt.value?.version)

        coordinator.skip("0.2.0")
        assertNull(coordinator.activePrompt.value)
        assertEquals(
            ReleaseUpdateCoordinator.Status.Available(
                version = "0.2.0",
                url = "https://github.com/example/GGGateway/releases/tag/android-v0.2.0",
                skipped = true,
            ),
            coordinator.status.value,
        )

        // Neither restart nor manual check re-prompts while version <= 0.2.0.
        clock += 300_000L
        val restarted = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { clock },
            fetchLatest = { remoteVersion },
        )
        restarted.check()
        assertNull(restarted.activePrompt.value)
        restarted.check(manual = true)
        assertNull(restarted.activePrompt.value)

        // Disabling auto-check suppresses automatic checks even when 0.3.0 is out, until manually checked.
        restarted.setAutoCheckEnabled(false)
        remoteVersion = "0.3.0"
        clock += 25 * 3600_000L
        restarted.check()
        assertNull(restarted.activePrompt.value)

        restarted.check(manual = true)
        assertEquals("0.3.0", restarted.activePrompt.value?.version)
    }

    @Test fun manualFailurePreservesAvailableLinkAndResetDropsInFlightCheck() = runBlocking {
        val store = InMemoryUpdateStore()
        val source = assertNotNull(ReleaseUpdates.create("example/GGGateway", "0.1.0"))
        var shouldFail = false

        val coordinator = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { 10_000_000L },
            fetchLatest = {
                if (shouldFail) throw java.io.IOException("network error")
                "0.2.0"
            },
        )

        coordinator.check()
        coordinator.ignoreForSession("0.2.0")
        shouldFail = true
        coordinator.check(manual = true)
        assertEquals(
            ReleaseUpdateCoordinator.Status.Available(
                version = "0.2.0",
                url = "https://github.com/example/GGGateway/releases/tag/android-v0.2.0",
                skipped = false,
                checkFailed = true,
            ),
            coordinator.status.value,
        )

        // Resetting while a check is suspended must discard the stale result.
        val gate = CompletableDeferred<String>()
        val racing = ReleaseUpdateCoordinator(
            source = source,
            store = store,
            nowMillis = { 99_000_000L },
            fetchLatest = { gate.await() },
        )
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            racing.check(manual = true)
        }
        assertEquals(ReleaseUpdateCoordinator.Status.Checking, racing.status.value)

        racing.resetPreferences()
        assertEquals(ReleaseUpdateCoordinator.Status.Idle, racing.status.value)

        gate.complete("0.2.0")
        job.join()
        assertEquals(ReleaseUpdateCoordinator.Status.Idle, racing.status.value)
        assertNull(racing.activePrompt.value)
        assertNull(store.getCachedVersion("example/GGGateway"))
    }

    private class InMemoryUpdateStore : UpdatePreferenceStore {
        private var autoCheck: Boolean? = null
        private val checkTimes = mutableMapOf<String, Long>()
        private val cachedVersions = mutableMapOf<String, String>()
        private val skippedVersions = mutableMapOf<String, String>()

        override fun getAutoCheck(defaultValue: Boolean): Boolean = autoCheck ?: defaultValue
        override fun setAutoCheck(enabled: Boolean) { autoCheck = enabled }
        override fun getLastCheckMillis(repository: String): Long = checkTimes[repository] ?: 0L
        override fun setLastCheckMillis(repository: String, millis: Long) { checkTimes[repository] = millis }
        override fun getCachedVersion(repository: String): String? = cachedVersions[repository]
        override fun setCachedVersion(repository: String, version: String) { cachedVersions[repository] = version }
        override fun getSkippedVersion(repository: String): String? = skippedVersions[repository]
        override fun setSkippedVersion(repository: String, version: String) { skippedVersions[repository] = version }
        override fun clear() {
            autoCheck = null
            checkTimes.clear()
            cachedVersions.clear()
            skippedVersions.clear()
        }
    }
}
