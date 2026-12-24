package com.gggateway.windows.runtime

import com.gggateway.gateway.Account
import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.items
import com.gggateway.gateway.get
import com.gggateway.gateway.text
import com.gggateway.windows.signing.WindowsSignerSessionException
import kotlinx.coroutines.runBlocking
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Disabled synthetic account, missing signer and rejected local proxy: no upstream access. */
class WindowsAccountManagementTest {
    private suspend fun fixture(saveCaptures: Boolean = false, block: suspend (Path, WindowsRuntime, Account) -> Unit) {
        val root = Files.createTempDirectory("gg-account-management-test-")
        val port = ServerSocket(0).use { it.localPort }
        val account = Account(id = "synthetic-management", revision = "synthetic-revision",
            label = "虚构账号", email = "synthetic@example.invalid", enabled = false, signedIn = true,
            storedCookies = listOf(CookieSeed("SAPISID", "synthetic-only", ".google.com")))
        val initial = WindowsPreferences()
        WindowsPreferencesStore(root).save(initial.copy(
            config = initial.config.copy(port = port, proxyUrl = "http://127.0.0.1:1",
                signerExecutable = root.resolve("missing-synthetic.exe").toString()),
            gateway = initial.gateway.copy(config = initial.gateway.config.copy(port = port, ipv6Loopback = false,
                saveCaptures = saveCaptures),
                accounts = listOf(account)),
            materials = listOf(WindowsStoredMaterial(account.id, account.revision, System.currentTimeMillis() + 60_000,
                "synthetic-agent", "synthetic-key")),
        ))
        val runtime = WindowsRuntime(root)
        try { runtime.start(); block(root, runtime, account); assertFalse(Files.exists(root.resolve("signer-state"))) }
        finally { runtime.close(); root.toFile().deleteRecursively() }
    }

    @Test fun explicitEmailAndDeletionRemovePersistedAndMemoryMaterialWithoutRemovingResults(): Unit = runBlocking {
        fixture { root, runtime, account ->
            assertEquals("synthetic@example.invalid", runtime.accountEmail(account.id))
            val kept = root.resolve("results"); Files.createDirectory(kept); Files.writeString(kept.resolve("synthetic-result.txt"), "synthetic")
            val abandoned = root.resolve(".preferences-995214463177456.tmp")
            Files.writeString(abandoned, "synthetic-only")
            runtime.removeAccount(account.id)
            assertFalse(Files.exists(abandoned))
            assertFalse(Files.readString(root.resolve("preferences.json")).contains("synthetic-only"))
            assertTrue(runtime.state.snapshot.accounts.isEmpty())
            val saved = WindowsPreferencesStore(root).load()
            assertTrue(saved.gateway.accounts.isEmpty()); assertTrue(saved.materials.isEmpty())
            assertFalse(runtime.materialStore.supportsAccount(account))
            assertFailsWith<WindowsSignerSessionException> { runtime.materialStore.exportSnapshot(account.id, account.revision) }
            assertFailsWith<GatewayFailure> { runtime.accountEmail(account.id) }
            assertFailsWith<GatewayFailure> { runtime.removeAccount(account.id) }
            assertEquals("synthetic", Files.readString(kept.resolve("synthetic-result.txt")))
        }
    }

    @Test fun listSelectionPersistsAndRejectsUnknownOrSuffixIds(): Unit = runBlocking {
        fixture { root, runtime, _ ->
            runtime.saveVisibleModels(listOf("pg-gemini-4-hydrogen"))
            assertEquals(setOf("gemini-4-hydrogen"), WindowsPreferencesStore(root).load().visibleModels)
            assertEquals(listOf("gemini-4-hydrogen"), runtime.clientModelList(ApiProtocol.OPENAI, emptyMap())["data"].items.map { it["id"].text })
            runtime.state.update { it.copy(regionPause = "synthetic pause") }
            assertEquals(setOf("gemini-4-hydrogen"), WindowsPreferencesStore(root).load().visibleModels)
            for (ids in listOf(listOf("pg-gemini-4-hydrogen-low"), listOf("pg-gemini-99-imagined"),
                listOf("pg-gemini-4-hydrogen", "pg-gemini-4-hydrogen"))) {
                assertFailsWith<GatewayFailure> { runtime.saveVisibleModels(ids) }
                assertEquals(setOf("gemini-4-hydrogen"), WindowsPreferencesStore(root).load().visibleModels)
            }
            runtime.saveVisibleModels(WindowsModelSelection.knownIds(runtime.upstream.catalog()).toList())
            assertEquals(null, WindowsPreferencesStore(root).load().visibleModels)
            runtime.saveVisibleModels(emptyList())
            assertTrue(runtime.clientModelList(ApiProtocol.OPENAI, emptyMap())["data"].items.isEmpty())
            assertEquals(emptySet(), WindowsPreferencesStore(root).load().visibleModels)
        }
    }

    @Test fun startupDisablesLegacyCapturesAndLaterEnablingLeavesMemoryAndStorageUnchanged(): Unit = runBlocking {
        fixture(saveCaptures = true) { root, runtime, _ ->
            assertFalse(runtime.state.snapshot.config.saveCaptures)
            assertFalse(WindowsPreferencesStore(root).load().gateway.config.saveCaptures)
            val before = Files.readAllBytes(root.resolve("preferences.json")).toList()
            assertFailsWith<WindowsRuntimeException> {
                runtime.state.update { it.copy(config = it.config.copy(saveCaptures = true)) }
            }
            assertFalse(runtime.state.snapshot.config.saveCaptures)
            assertFalse(WindowsPreferencesStore(root).load().gateway.config.saveCaptures)
            assertEquals(before, Files.readAllBytes(root.resolve("preferences.json")).toList())
        }
    }
}
