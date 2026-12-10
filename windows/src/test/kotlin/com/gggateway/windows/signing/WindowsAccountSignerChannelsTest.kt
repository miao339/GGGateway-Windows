package com.gggateway.windows.signing

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A synthetic local subprocess and throwaway files, with no real credentials or network access. */
class WindowsAccountSignerChannelsTest {
    @Test fun forgetClosesOnlyOwnedChildAndRemovesOnlyItsCredentialFiles() = withState { root ->
        val running = mutableMapOf<Path, ProcessHandle>()
        WindowsAccountSignerChannels(root) { directory ->
            seedWorker(directory)
            ProcessWindowsSignerChannel(fakeCommand(), directory).also {
                running[directory] = ProcessHandle.of(it.processId).orElseThrow()
            }
        }.use { signers ->
            val deletable = "../synthetic-account"
            val removed = signers.channel(deletable)
            val kept = signers.channel("keep-this-account")
            assertFalse(Files.exists(root))
            removed.nextRequestId()
            kept.nextRequestId()
            val removedDirectory = root.resolve(accountFolder(deletable))
            val keptDirectory = root.resolve(accountFolder("keep-this-account"))
            val removedChild = running.getValue(removedDirectory)
            val keptChild = running.getValue(keptDirectory)
            assertTrue(removedChild.isAlive)
            assertTrue(keptChild.isAlive)

            signers.forget(deletable)

            assertFalse(removedChild.isAlive)
            assertTrue(keptChild.isAlive)
            assertEquals(2L, kept.nextRequestId())
            assertFailsWith<WindowsSignerProtocolException> { removed.nextRequestId() }
            assertFailsWith<WindowsSignerProtocolException> { signers.channel(deletable) }
            assertCredentialsPurged(removedDirectory.resolve(WORKER))
            assertTrue(Files.isRegularFile(keptDirectory.resolve(WORKER).resolve(CREDENTIAL)))
            signers.forget(deletable)
        }
    }

    @Test fun startupSweepCleansLegacyAndOrphanStateAndPreservesKnownAccounts() = withState { root ->
        WindowsAccountSignerChannels(root) { error("cleanup must not start a signer") }.use { signers ->
            signers.sweep(emptySet())
            assertFalse(Files.exists(root))
            val legacy = seedWorker(root)
            val orphan = seedWorker(root.resolve(accountFolder("orphan")))
            val retained = seedWorker(root.resolve(accountFolder("retained")))
            val unrelated = seedWorker(root.resolve("unrelated"))

            signers.sweep(setOf("retained"))
            signers.sweep(setOf("retained"))

            assertCredentialsPurged(legacy)
            assertCredentialsPurged(orphan)
            assertTrue(Files.isRegularFile(retained.resolve(CREDENTIAL)))
            assertTrue(Files.isRegularFile(unrelated.resolve(CREDENTIAL)))
        }
    }

    @Test fun cleanupSurfacesAnUnsafeKnownPathAndAllowsRetry() = withState { root ->
        WindowsAccountSignerChannels(root) { error("cleanup must not start a signer") }.use { signers ->
            val orphan = seedWorker(root.resolve(accountFolder("orphan")))
            Files.delete(orphan.resolve(CREDENTIAL))
            Files.createDirectory(orphan.resolve(CREDENTIAL))

            assertFailsWith<WindowsSignerProtocolException> { signers.forget("orphan") }
            assertTrue(Files.isDirectory(orphan.resolve(CREDENTIAL)))
            Files.delete(orphan.resolve(CREDENTIAL))
            Files.writeString(orphan.resolve(CREDENTIAL), "synthetic")
            signers.forget("orphan")
            assertCredentialsPurged(orphan)
        }
    }

    private fun withState(block: (Path) -> Unit) {
        val temporary = Files.createTempDirectory("gg-signer-state-test-").toRealPath()
        try {
            block(temporary.resolve("signer-state"))
        } finally {
            Files.walk(temporary).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }

    private fun seedWorker(parent: Path): Path {
        val worker = Files.createDirectories(parent.resolve(WORKER))
        for (name in listOf(CREDENTIAL, STAGING, "account-fingerprint.json", "unknown.tmp")) {
            Files.writeString(worker.resolve(name), "synthetic")
        }
        return worker
    }

    private fun assertCredentialsPurged(worker: Path) {
        assertFalse(Files.exists(worker.resolve(CREDENTIAL)))
        assertFalse(Files.exists(worker.resolve(STAGING)))
        assertTrue(Files.isRegularFile(worker.resolve("account-fingerprint.json")))
        assertTrue(Files.isRegularFile(worker.resolve("unknown.tmp")))
    }

    private fun accountFolder(id: String): String =
        "account-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.toByteArray()))

    private fun fakeCommand(): List<String> {
        val sources = listOf(FakeSignerMain::class.java, Json::class.java, KSerializer::class.java, Unit::class.java)
            .map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
        val inherited = System.getProperty("java.class.path").split(File.pathSeparator)
        val classpath = (sources + inherited).filter(String::isNotBlank).distinct().joinToString(File.pathSeparator)
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val executable = Path.of(System.getProperty("java.home"), "bin", javaName).toString()
        return listOf(executable, "-cp", classpath, FakeSignerMain::class.java.name, "echo")
    }

    private companion object {
        const val WORKER = "acc_0123456789ab_u0"
        const val CREDENTIAL = "storage-state.json"
        const val STAGING = ".storage-state.json-1234567890.tmp"
    }
}
