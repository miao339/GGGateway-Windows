package com.gggateway.windows.signing

import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.HexFormat

/** Each account has its own lazy child and directory, so removing it cannot stop another signer. */
internal class WindowsAccountSignerChannels(
    root: Path,
    private val start: (Path) -> ProcessWindowsSignerChannel,
) : AutoCloseable {
    private val directory = root.toAbsolutePath().normalize()
    private val lock = Any()
    private val accounts = mutableMapOf<String, LazyWindowsSignerChannel>()
    private val retired = mutableSetOf<String>()
    private var closed = false

    fun channel(accountId: String): WindowsSignerChannel = synchronized(lock) {
        if (closed || accountId in retired) throw WindowsSignerProtocolException("Account signer is closed")
        accounts.getOrPut(accountId) {
            val path = directory.resolve(accountDirectory(accountId))
            LazyWindowsSignerChannel {
                prepareDirectory(path)
                start(path)
            }
        }
    }

    /** Block even previously returned channels before removing this account's working credentials. */
    fun forget(accountId: String): Unit = synchronized(lock) {
        retired.add(accountId)
        // Leave a failed close in the pool, with its original child handle, for a cleanup retry.
        accounts[accountId]?.close()
        accounts.remove(accountId)
        cleanState {
            if (checkedDirectory(directory)) purgeAccount(directory.resolve(accountDirectory(accountId)))
        }
    }

    /** Called with the runtime data lock held, before creating any signer channels. */
    fun sweep(validAccountIds: Set<String>): Unit = synchronized(lock) {
        check(!closed && accounts.isEmpty()) { "Signer cleanup requires an inactive pool" }
        cleanState {
            if (!checkedDirectory(directory)) return@cleanState
            val retained = validAccountIds.mapTo(mutableSetOf(), ::accountDirectory)
            Files.newDirectoryStream(directory).use { children ->
                for (child in children) {
                    val name = child.fileName.toString()
                    when {
                        name.matches(WORKER_DIRECTORY) -> purgeWorker(child)
                        name.matches(ACCOUNT_DIRECTORY) && name.lowercase() !in retained -> purgeAccount(child)
                    }
                }
            }
        }
    }

    override fun close(): Unit = synchronized(lock) {
        closed = true
        var failure: Exception? = null
        val entries = accounts.iterator()
        while (entries.hasNext()) {
            try {
                entries.next().value.close()
                entries.remove()
            } catch (e: Exception) {
                if (failure == null) failure = e
            }
        }
        failure?.let { throw it }
    }

    private fun prepareDirectory(path: Path) {
        if (!checkedDirectory(directory)) {
            if (!checkedDirectory(directory.parent)) throw WindowsSignerProtocolException("Missing signer state parent")
            createDirectory(directory)
        }
        if (!checkedDirectory(path)) createDirectory(path)
    }

    private fun createDirectory(path: Path) {
        try {
            Files.createDirectory(path)
        } catch (_: FileAlreadyExistsException) {
            // A different account may have just created the shared parent.
        }
        if (!checkedDirectory(path)) throw WindowsSignerProtocolException("Missing signer state directory")
    }

    private fun purgeAccount(path: Path) {
        if (!checkedDirectory(path)) return
        Files.newDirectoryStream(path).use { children ->
            for (child in children) {
                if (child.fileName.toString().matches(WORKER_DIRECTORY)) purgeWorker(child)
            }
        }
    }

    private fun purgeWorker(path: Path) {
        if (!checkedDirectory(path)) return
        Files.newDirectoryStream(path).use { files ->
            for (file in files) {
                if (!file.fileName.toString().matches(CREDENTIAL_FILE)) continue
                val attributes = attributes(file) ?: continue
                if (!attributes.isRegularFile || file.toRealPath() != file) {
                    throw WindowsSignerProtocolException("Unsafe signer credential path")
                }
                Files.deleteIfExists(file)
            }
        }
    }

    private fun checkedDirectory(path: Path): Boolean {
        val attributes = attributes(path) ?: return false
        // Canonical comparison rejects Windows junctions as well as symbolic links.
        if (!attributes.isDirectory || path.toRealPath() != path) {
            throw WindowsSignerProtocolException("Unsafe signer state directory")
        }
        return true
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private inline fun cleanState(action: () -> Unit) {
        try {
            action()
        } catch (_: IOException) {
            throw WindowsSignerProtocolException("Unable to remove signer session files")
        } catch (_: DirectoryIteratorException) {
            throw WindowsSignerProtocolException("Unable to inspect signer state directories")
        } catch (_: SecurityException) {
            throw WindowsSignerProtocolException("Signer session file access was denied")
        }
    }

    private companion object {
        val ACCOUNT_DIRECTORY = Regex("account-[0-9a-f]{64}", RegexOption.IGNORE_CASE)
        val WORKER_DIRECTORY = Regex("acc_[0-9a-f]{12}_u[0-9]+", RegexOption.IGNORE_CASE)
        val CREDENTIAL_FILE = Regex("""(?:storage-state\.json|\.storage-state\.json-[0-9]{1,10}\.tmp)""", RegexOption.IGNORE_CASE)

        fun accountDirectory(accountId: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(accountId.toByteArray(Charsets.UTF_8))
            return "account-" + HexFormat.of().formatHex(digest)
        }
    }
}
