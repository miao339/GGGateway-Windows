package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Empty synthetic runtime only: missing signer and deliberately unavailable proxy prevent surprises. */
class WindowsRuntimeTest {
    @Test fun constructingAndClosingAnUnstartedRuntimePerformsNoFilesystemIo(): Unit = runBlocking {
        val parent = Files.createTempDirectory("gg-windows-runtime-constructor-")
        val missing = parent.resolve("not-created")
        try {
            val runtime = WindowsRuntime(missing)
            assertFalse(Files.exists(missing))
            assertFailsWith<WindowsRuntimeException> { runtime.config }
            assertFalse(runtime.toString().contains(missing.toString()))
            runtime.close()
            assertFalse(Files.exists(missing))
            assertFailsWith<WindowsRuntimeException> { runtime.start() }
            assertFalse(Files.exists(missing))
        } finally { parent.toFile().deleteRecursively() }
    }

    @Test fun emptyRuntimeServesModelsWithoutStartingTheMissingSignerOrUsingProxy(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-runtime-empty-")
        val runtime = WindowsRuntime(root)
        val port = unusedPort()
        val original = emptyPreferences(root, port)
        WindowsPreferencesStore(root).save(original)
        try {
            withTimeout(10_000) { runtime.start() }
            assertEquals(port, runtime.gateway.boundPort)
            assertTrue(runtime.state.snapshot.accounts.isEmpty())
            assertFalse(Files.exists(root.resolve("signer-state")))
            assertEquals(Proxy.Type.HTTP, runtime.upstream.http.proxy?.type())
            assertEquals(runtime.upstream.http.proxy, runtime.upstream.metadataClient.proxy)
            val response = withContext(Dispatchers.IO) {
                val connection = URI("http://127.0.0.1:$port/v1/models").toURL()
                    .openConnection(Proxy.NO_PROXY) as HttpURLConnection
                try {
                    connection.connectTimeout = 2_000
                    connection.readTimeout = 2_000
                    connection.setRequestProperty("Authorization", "Bearer " + runtime.state.snapshot.config.apiKey)
                    connection.responseCode to connection.inputStream.bufferedReader().use { it.readText() }
                } finally { connection.disconnect() }
            }
            assertEquals(200, response.first)
            assertTrue(response.second.contains("pg-"))
            assertFalse(Files.exists(root.resolve("signer-state")))
            assertTrue(runtime.records.query(0).isEmpty())
            runtime.start() // Idempotent: it neither opens another listener nor starts a signer.
            assertEquals(port, runtime.gateway.boundPort)
        } finally {
            runtime.close()
            runtime.close()
            assertFalse(withContext(Dispatchers.IO) { listening(port) })
            root.toFile().deleteRecursively()
        }
    }

    @Test fun statePersistencePreservesRuntimeConfigurationAndInvalidImportStaysOffline(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-runtime-persist-")
        val runtime = WindowsRuntime(root)
        val preferences = emptyPreferences(root, unusedPort())
        WindowsPreferencesStore(root).save(preferences)
        try {
            withTimeout(10_000) { runtime.start() }
            runtime.state.update { snapshot -> snapshot.copy(config = snapshot.config.copy(sseKeepalive = false)) }
            val saved = WindowsPreferencesStore(root).load()
            assertEquals(preferences.config, saved.config)
            assertFalse(saved.gateway.config.sseKeepalive)
            assertTrue(saved.materials.isEmpty())
            assertFailsWith<WindowsAccountBootstrapException> {
                runtime.importAccount("not-a-cookie", "synthetic label")
            }
            assertTrue(runtime.state.snapshot.accounts.isEmpty())
            assertFalse(Files.exists(root.resolve("signer-state")))
            assertTrue(WindowsPreferencesStore(root).load().materials.isEmpty())
        } finally { runtime.close(); root.toFile().deleteRecursively() }
    }

    @Test fun persistedRegionErrorReturnsAsOriginalOnPausedRequestAndClearsWhenResumed(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-runtime-region-error-")
        val runtime = WindowsRuntime(root)
        val port = unusedPort()
        val error = GoogleNativeErrorDetails(403, "PERMISSION_DENIED", "synthetic Google original text", 403)
        val defaults = WindowsPreferences()
        WindowsPreferencesStore(root).save(defaults.copy(
            config = defaults.config.copy(port = port, proxyUrl = "http://127.0.0.1:1",
                signerExecutable = root.resolve("missing-synthetic-signer.exe").toString()),
            gateway = defaults.gateway.copy(config = defaults.gateway.config.copy(port = port, ipv6Loopback = false),
                regionPause = "synthetic region pause"),
            regionGoogleError = error,
        ))
        try {
            runtime.start()
            val observed = mutableListOf<GoogleNativeErrorDetails>()
            val observer = object : WindowsGenerationObserver {
                override fun googleError(error: GoogleNativeErrorDetails) { observed += error }
            }
            val failure = assertFailsWith<GatewayFailure> {
                withContext(WindowsGenerationObservation(observer)) {
                    runtime.upstream.generate(ModelSpec("pg-gemini-4-argon", CatalogModel("gemini-4-argon")),
                        JsonArray(emptyList()), Catalog(emptyList(), false),
                        InvocationTrace(runtime.records, InvocationRecord(path = "/synthetic-test",
                            protocol = ApiProtocol.OPENAI, model = "gemini-4-argon")), null) {}
                }
            }
            assertEquals(PREVIOUS_REGION_PAUSE, failure.message)
            assertEquals(error.copy(source = "previous"), observed.single())
            assertEquals(error, WindowsPreferencesStore(root).load().regionGoogleError)
            assertTrue(runtime.resumeRegionCalls())
            assertEquals(null, runtime.state.snapshot.regionPause)
            assertEquals(null, WindowsPreferencesStore(root).load().regionGoogleError)
            assertEquals(null, WindowsPreferencesStore(root).load().gateway.regionPause)
        } finally { runtime.close(); root.toFile().deleteRecursively() }
    }

    @Test fun rejectedPreferencesFailBeforeListeningAndAreNotOverwritten(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-runtime-unowned-")
        val target = root.resolve("preferences.json")
        val original = """{"format":"some-other-program","private":"synthetic-secret"}"""
        Files.writeString(target, original)
        val runtime = WindowsRuntime(root)
        try {
            val failure = assertFailsWith<WindowsPreferencesException> { runtime.start() }
            assertFalse(failure.toString().contains("synthetic-secret"))
            assertEquals(original, Files.readString(target))
            assertFalse(Files.exists(root.resolve("signer-state")))
            assertFailsWith<WindowsRuntimeException> { runtime.start() }
            assertFailsWith<WindowsPreferencesException> { WindowsRuntime(root).start() }
        } finally { runtime.close(); root.toFile().deleteRecursively() }
    }

    @Test fun sameDataDirectoryRejectsContendersBeforePreferencesOrMaintenance(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-runtime-lock-")
        val owner = WindowsRuntime(root)
        val replacement = WindowsRuntime(root)
        val original = emptyPreferences(root, unusedPort())
        WindowsPreferencesStore(root).save(original)
        val preferences = root.resolve("preferences.json")
        val expired = Files.createDirectories(root.resolve("results/7cd7894d-0429-4a73-9941-0bb15aa567d3"))
        Files.writeString(expired.resolve(".clear-after"), "0")
        val hooks = WindowsManagementHooks(replacement, root)
        try {
            owner.start()
            Files.setLastModifiedTime(preferences, FileTime.fromMillis(1_600_000_000_000))
            val writeTime = Files.getLastModifiedTime(preferences)
            repeat(2) {
                val contender = WindowsRuntime(root)
                try {
                    val failure = assertFailsWith<WindowsRuntimeException> { contender.start(hooks) }
                    assertTrue(failure.message.orEmpty().contains("另一个 GGGateway 实例"))
                    assertEquals(writeTime, Files.getLastModifiedTime(preferences))
                    assertTrue(Files.isDirectory(expired))
                } finally { contender.close() }
            }
            owner.close()
            replacement.start(hooks)
            assertFalse(Files.exists(expired))
            assertEquals(original.config.port, replacement.gateway.boundPort)
        } finally {
            owner.close()
            replacement.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun migratedPortableDataUsesCurrentBundleAndKeepsPreferences(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-portable-move-")
        val old = root.resolve("old/bin/waa-signer.exe")
        val home = root.resolve("新版 网关")
        val data = home.resolve("data")
        val runtime = WindowsRuntime(data)
        try {
            Files.createDirectories(old.parent)
            Files.writeString(old, "old copy still present")
            val initial = emptyPreferences(data, unusedPort())
            val account = Account(id = "disabled-migration-test", enabled = false)
            val saved = initial.copy(
                config = initial.config.copy(signerExecutable = old.toString()),
                gateway = initial.gateway.copy(accounts = listOf(account)),
                visibleModels = setOf("gemini-4-hydrogen"), replayTavernPort = 8100,
            )
            val store = WindowsPreferencesStore(data)
            store.save(saved)
            // The new signer is deliberately absent. Management and replay must stay usable.
            runtime.start(portableHome = home)
            val expected = saved.config.copy(signerExecutable = home.resolve("bin/waa-signer.exe").toString())
            assertEquals(expected, runtime.config)
            assertEquals(saved.copy(config = expected), store.load())
            assertEquals(saved.config.port, runtime.gateway.boundPort)
            assertFalse(Files.exists(data.resolve("signer-state")))
        } finally {
            runtime.close()
            root.toFile().deleteRecursively()
        }
    }

    @Test fun portableRelocationMatchesWindowsPathsAndKeepsCustomExecutable() {
        val home = Path.of("new").toAbsolutePath()
        val config = WindowsRuntimeConfig(signerExecutable = """D:\old\BIN\WAA-SIGNER.EXE""")
        val migrated = config.forPortableHome(home)
        assertEquals(home.resolve("bin/waa-signer.exe").toString(), migrated.signerExecutable)
        assertEquals(migrated, migrated.forPortableHome(home))
        for (custom in listOf("helpers/waa-signer.exe", "bin/custom.exe", "otherbin/waa-signer.exe")) {
            val manual = config.copy(signerExecutable = home.resolveSibling("external").resolve(custom).toString())
            assertEquals(manual, manual.forPortableHome(home))
        }
    }

    @Test fun productionBindingKeepsAccountAndModelPreferencesWhenPortAndSignerMove(): Unit = runBlocking {
        val root = Files.createTempDirectory("gg-windows-runtime-binding-")
        val runtime = WindowsRuntime(root)
        val original = emptyPreferences(root, 18_765)
        val account = com.gggateway.gateway.Account(id = "synthetic-binding-account", enabled = false)
        val migrated = original.copy(gateway = original.gateway.copy(accounts = listOf(account)),
            visibleModels = setOf("pg-gemini-4-argon"))
        WindowsPreferencesStore(root).save(migrated)
        val signer = Files.writeString(root.resolve("synthetic-signer.exe"), "not executable")
        val port = unusedPort()
        try {
            runtime.start(binding = WindowsRuntimeBinding(port, signer))
            val saved = WindowsPreferencesStore(root).load()
            assertEquals(port, runtime.gateway.boundPort)
            assertEquals(port, saved.config.port)
            assertEquals(signer.toString(), saved.config.signerExecutable)
            assertEquals(migrated.config.proxyUrl, saved.config.proxyUrl)
            assertEquals(migrated.gateway.config.copy(port = port), saved.gateway.config)
            assertEquals(migrated.gateway.accounts, saved.gateway.accounts)
            assertEquals(migrated.visibleModels, saved.visibleModels)
            assertFalse(Files.exists(root.resolve("signer-state")))
        } finally {
            runtime.close()
            root.toFile().deleteRecursively()
        }
    }

    private fun emptyPreferences(root: Path, port: Int): WindowsPreferences {
        val defaults = WindowsPreferences()
        return defaults.copy(
            config = defaults.config.copy(port = port, proxyUrl = "http://127.0.0.1:1",
                signerExecutable = root.resolve("missing-synthetic-signer.exe").toString()),
            gateway = defaults.gateway.copy(config = defaults.gateway.config.copy(port = port, ipv6Loopback = false)),
        )
    }

    private fun unusedPort(): Int = ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { socket ->
        assertTrue(socket.localPort in 1025..65_535)
        socket.localPort
    }

    private fun listening(port: Int): Boolean = runCatching {
        Socket().use { socket -> socket.connect(InetSocketAddress("127.0.0.1", port), 500) }
    }.isSuccess
}
