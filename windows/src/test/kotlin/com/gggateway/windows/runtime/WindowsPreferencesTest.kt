package com.gggateway.windows.runtime

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.CookieSeed
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsPreferencesTest {
    private fun sample(): WindowsPreferences {
        val account = Account(id = "invented-account", revision = "invented-revision", signedIn = true,
            cookieSource = AccountCookieSource.JAR, storedCookies = listOf(
                CookieSeed("SAPISID", "invented-secret-cookie", ".google.com"),
                CookieSeed("SID", "invented-host-cookie", "aistudio.google.com", "/u/2"),
            ))
        val initial = WindowsPreferences()
        return initial.copy(gateway = initial.gateway.copy(accounts = listOf(account)), materials = listOf(
            WindowsStoredMaterial(account.id, account.revision, 10_000, "invented-agent", "invented-secret-api-key",
                mapOf("x-goog-ext-invented" to "invented-extension")),
        ))
    }

    private fun temporaryStore(block: (Path, WindowsPreferencesStore) -> Unit) {
        val root = Files.createTempDirectory("gg-windows-preferences-test-")
        try {
            block(root, WindowsPreferencesStore(root))
        } finally {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    @Test fun constructorAndMissingLoadDoNotCreateFilesAndDefaultsStayOnCandidateLoopback() = temporaryStore { root, store ->
        val missingRoot = root.resolve("not-created")
        val lazyStore = WindowsPreferencesStore(missingRoot)
        assertFalse(Files.exists(missingRoot))
        val loaded = lazyStore.load()
        assertFalse(Files.exists(missingRoot))
        assertEquals("127.0.0.1", loaded.config.host)
        assertEquals(WINDOWS_GATEWAY_PORT, loaded.config.port)
        // 发布版的默认值是空：auto 模式在没检测到系统代理时直连，用户机器上没有固定的本地端口。
        assertEquals("", loaded.config.proxyUrl)
        assertEquals(windowsGatewayHome().resolve("bin/waa-signer.exe").toString(), loaded.config.signerExecutable)
        assertEquals(loaded.config.port, loaded.gateway.config.port)
        assertTrue(store.load().materials.isEmpty())
        assertFalse(Files.exists(root.resolve("preferences.json")))
    }

    @Test fun savesAndReloadsOnlyOwnedPreferencesWithFullCookieScopesAndNoBackupFiles() = temporaryStore { root, store ->
        val original = sample()
        store.save(original)
        assertEquals(original, WindowsPreferencesStore(root).load())
        val changed = original.copy(materials = original.materials.map { it.copy(userAgent = "invented-updated-agent") })
        store.save(changed)
        assertEquals(changed, store.load())
        assertEquals("aistudio.google.com", store.load().gateway.accounts.single().storedCookies.last().domain)
        assertEquals("/u/2", store.load().gateway.accounts.single().storedCookies.last().path)
        Files.list(root).use { files -> assertEquals(listOf("preferences.json"), files.map { it.fileName.toString() }.toList()) }
    }

    @Test fun invalidSaveLeavesExistingBytesUnchanged() = temporaryStore { root, store ->
        val original = sample()
        store.save(original)
        val target = root.resolve("preferences.json")
        val before = Files.readAllBytes(target).toList()
        val invalid = listOf(
            original.copy(config = original.config.copy(host = "0.0.0.0")),
            original.copy(config = original.config.copy(port = 80)),
            original.copy(config = original.config.copy(proxyUrl = "socks5://127.0.0.1:10808")),
            original.copy(config = original.config.copy(proxyUrl = "http://invented:secret@127.0.0.1:10808")),
            original.copy(config = original.config.copy(proxyUrl = "http://127.0.0.1:10808/path")),
            original.copy(config = original.config.copy(proxyUrl = "http://127.0.0.1")),
            original.copy(materials = original.materials.map { it.copy(revision = "obsolete") }),
            original.copy(gateway = original.gateway.copy(config = original.gateway.config.copy(allowLan = true))),
        )
        for (preferences in invalid) {
            assertFailsWith<WindowsPreferencesException> { store.save(preferences) }
            assertEquals(before, Files.readAllBytes(target).toList())
        }
    }

    @Test fun malformedAndUnownedFilesAreNeverOverwrittenAndParserDetailsStayRedacted() = temporaryStore { root, store ->
        val target = root.resolve("preferences.json")
        for (raw in listOf("{invented-secret-cookie", "{\"format\":\"other-program\",\"preferences\":{}}")) {
            Files.writeString(target, raw)
            val loadFailure = assertFailsWith<WindowsPreferencesException> { store.load() }
            assertFalse(loadFailure.toString().contains("invented-secret-cookie"))
            assertNull(loadFailure.cause)
            assertFailsWith<WindowsPreferencesException> { store.save(sample()) }
            assertEquals(raw, Files.readString(target))
        }
    }

    @Test fun anUnpairedFreshInstallAndALegacyInstallKeepDistinctReplayPortSettings() = temporaryStore { root, store ->
        val fresh = store.load()
        assertNull(fresh.replayTavernPort)
        store.save(fresh)
        assertNull(store.load().replayTavernPort)

        store.save(fresh.copy(replayTavernPort = 8008))
        assertFalse(Files.readString(root.resolve("preferences.json")).contains("replayTavernPort"))
        assertEquals(8008, store.load().replayTavernPort)
    }

    @Test fun descriptionsDoNotPrintStoredCredentialsOrPaths() = temporaryStore { _, store ->
        val preferences = sample()
        val rendered = "$store $preferences ${preferences.config} ${preferences.materials.single()}"
        assertFalse(rendered.contains("invented-secret-cookie"))
        assertFalse(rendered.contains("invented-secret-api-key"))
        assertFalse(rendered.contains("G:/AI"))
        assertFalse(rendered.contains("invented-account"))
    }
}
