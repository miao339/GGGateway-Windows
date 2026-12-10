package com.gggateway.windows.runtime

import com.gggateway.gateway.GatewayFailure
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** All files, including active raw bytes and atomic-publication temporaries, share this budget. */
internal class WindowsResultBudgetExceeded(cause: Throwable? = null) : Exception(cause)

internal class WindowsResultRetention(
    private val root: Path,
    val maxBytes: Long = 50_000_000L,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val graceMillis: Long = 24L * 60 * 60 * 1_000,
    private val deleteTree: (Path) -> Unit = ::deleteWindowsResultTree,
) : AutoCloseable {
    private val lock = Any()
    private val active = mutableSetOf<String>()
    private val idPattern = Regex("[0-9a-fA-F-]{36}")
    private var maintenance: ScheduledExecutorService? = null
    private var closed = false
    private var snapshotDepth = 0
    private val instanceId = UUID.randomUUID().toString()
    private val revision = MutableStateFlow(0L)

    // Read or observe only the revision, without visiting files or locking an active writer.
    private fun stamp(value: Long) = "$instanceId:$value"
    val version: String get() = stamp(revision.value)
    val versions = revision.map(::stamp)
    private fun noteChange() { revision.value += 1 }

    init { require(maxBytes > 0 && graceMillis > 0) }

    fun begin(id: String) = synchronized(lock) {
        check(!closed)
        val destination = directory(id)
        Files.createDirectories(root)
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw WindowsResultBudgetExceeded()
        maintainLocked()
        Files.createDirectory(destination)
        active += id
        val created = nowMillis().toString()
        try { write(id, created.toByteArray().size.toLong()) { Files.writeString(destination.resolve(CREATED), created) } }
        catch (failure: Exception) { active -= id; remove(destination); throw failure }
    }

    fun finish(id: String) = synchronized(lock) {
        if (active.remove(id)) noteChange()
        maintainLocked()
    }

    /** The action must never write more than additionalBytes before releasing this lock. */
    fun <T> write(id: String, additionalBytes: Long, action: () -> T): T = synchronized(lock) {
        check(id in active)
        if (additionalBytes < 0 || additionalBytes > maxBytes) throw WindowsResultBudgetExceeded()
        // Fail before the supplied write action. A local eviction/inspection failure is an archive limit,
        // not an upstream transport failure; the actual output write keeps its existing error semantics.
        try { makeRoom(additionalBytes) }
        catch (known: WindowsResultBudgetExceeded) { throw known }
        catch (failure: Exception) { throw WindowsResultBudgetExceeded(failure) }
        action()
    }

    /** Called only after the writer has closed its own streams. Other active records are untouched. */
    fun discardActive(id: String) = synchronized(lock) {
        check(id in active)
        val destination = directory(id)
        if (Files.isDirectory(destination, NOFOLLOW_LINKS)) Files.list(destination).use { files ->
            files.filter { it.fileName.toString() != CREATED }.forEach(::remove)
        }
    }

    fun <T> readVisible(id: String, action: () -> T): T = synchronized(lock) {
        maintainLocked()
        val destination = directory(id)
        if (!Files.isDirectory(destination, NOFOLLOW_LINKS) || Files.exists(destination.resolve(CLEARED), NOFOLLOW_LINKS))
            throw GatewayFailure(404, "这条记录已清空或删除。")
        action()
    }

    fun visibleIds(): List<String> = synchronized(lock) {
        maintainLocked()
        val visible = directories().filter { it.fileName.toString() !in active && !Files.exists(it.resolve(CLEARED), NOFOLLOW_LINKS) }
        newestFirst(visible).map { it.fileName.toString() }
    }

    /** Store callers already hold the store lock; callbacks never acquire it in reverse order. */
    fun <T> snapshot(action: () -> T): T = synchronized(lock) {
        maintainLocked()
        snapshotDepth++
        try { action() } finally { snapshotDepth-- }
    }

    /** Hidden immediately. The on-disk deadline survives restart; the hard size limit still wins. */
    fun clearAll(): Int = synchronized(lock) {
        maintainLocked()
        val marker = deadline(nowMillis()).toString().toByteArray()
        var cleared = 0
        for (destination in directories().sortedBy(::created)) {
            val id = destination.fileName.toString()
            if (id in active || Files.exists(destination.resolve(CLEARED), NOFOLLOW_LINKS)) continue
            // Markers also count. Eviction may remove this record while making room for its marker.
            try {
                makeRoom(marker.size.toLong())
                if (Files.isDirectory(destination, NOFOLLOW_LINKS)) {
                    Files.write(destination.resolve(CLEARED), marker)
                    noteChange()
                }
                cleared++
            } catch (_: WindowsResultBudgetExceeded) {
                // An active writer can consume the remaining budget. Clearing must not exceed it.
                if (Files.isDirectory(destination, NOFOLLOW_LINKS)) {
                    remove(destination)
                    noteChange()
                }
                cleared++
            }
        }
        cleared
    }

    fun usageBytes(): Long = synchronized(lock) { maintainLocked(); size(root) }
    fun clearedCount(): Int = synchronized(lock) { maintainLocked(); directories().count { Files.exists(it.resolve(CLEARED), NOFOLLOW_LINKS) } }
    fun maintain() = synchronized(lock) { if (!closed) maintainLocked() }

    fun startMaintenance() = synchronized(lock) {
        check(!closed)
        if (maintenance != null) return@synchronized
        maintainLocked()
        maintenance = Executors.newSingleThreadScheduledExecutor { work -> Thread(work, "gggateway-record-retention").apply { isDaemon = true } }
            .also { executor -> executor.scheduleWithFixedDelay({ runCatching { maintain() } }, 30, 30, TimeUnit.SECONDS) }
    }

    override fun close() = synchronized(lock) { closed = true; maintenance?.shutdownNow(); maintenance = null }

    private fun maintainLocked() {
        // A page is one point-in-time view, including nested readVisible/usage queries.
        if (snapshotDepth > 0) return
        val now = nowMillis()
        val generations = mutableListOf<Path>()
        for (destination in directories()) {
            if (destination.fileName.toString() in active) continue
            val marker = destination.resolve(CLEARED)
            if (Files.exists(marker, NOFOLLOW_LINKS)) {
                val deadline = if (Files.isRegularFile(marker, NOFOLLOW_LINKS) && Files.size(marker) <= 32)
                    Files.readString(marker).toLongOrNull() else null
                if (deadline == null || now >= deadline) {
                    remove(destination)
                    noteChange()
                }
            } else if (!Files.isRegularFile(destination.resolve("diagnostic.json"), NOFOLLOW_LINKS)) {
                generations.add(destination)
            }
        }
        maintainGenerationCount(generations, now)
        makeRoom(0)
    }

    private fun maintainGenerationCount(generations: List<Path>, now: Long) {
        val ordered = if (generations.size > PROTECTED_GENERATIONS) newestFirst(generations) else generations
        for ((index, directory) in ordered.withIndex()) {
            val marker = directory.resolve(OVERFLOW_SINCE)
            if (index < PROTECTED_GENERATIONS) {
                // A record promoted back into the newest 100 gets a fresh grace period next time.
                if (Files.exists(marker, NOFOLLOW_LINKS)) Files.delete(marker)
            } else if (Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
                val since = Files.getLastModifiedTime(marker, NOFOLLOW_LINKS).toMillis()
                if (now >= deadline(since)) {
                    remove(directory)
                    noteChange()
                }
            } else {
                // The timestamp is the first observed overflow. An empty marker costs no archive bytes.
                Files.createFile(marker)
                Files.setLastModifiedTime(marker, FileTime.fromMillis(now))
            }
        }
    }

    private fun deadline(since: Long): Long =
        if (since > Long.MAX_VALUE - graceMillis) Long.MAX_VALUE else since + graceMillis

    private fun newestFirst(paths: List<Path>): List<Path> =
        paths.map { path -> path to created(path) }
            .sortedWith(compareByDescending<Pair<Path, Long>> { it.second }.thenByDescending { it.first.fileName.toString() })
            .map { it.first }

    private fun makeRoom(extra: Long) {
        var used = size(root)
        if (used <= maxBytes - extra) return
        for (destination in newestFirst(directories().filter { it.fileName.toString() !in active }).asReversed()) {
            val bytes = size(destination)
            remove(destination)
            noteChange()
            used -= bytes
            if (used <= maxBytes - extra) return
        }
        throw WindowsResultBudgetExceeded()
    }

    private fun directories(): List<Path> = if (!Files.isDirectory(root, NOFOLLOW_LINKS)) emptyList() else
        Files.list(root).use { children -> children.filter { idPattern.matches(it.fileName.toString()) && Files.isDirectory(it, NOFOLLOW_LINKS) }.toList() }

    private fun created(directory: Path): Long {
        val marker = directory.resolve(CREATED)
        return if (Files.isRegularFile(marker, NOFOLLOW_LINKS) && Files.size(marker) <= 32)
            Files.readString(marker).toLongOrNull() ?: Files.getLastModifiedTime(directory, NOFOLLOW_LINKS).toMillis()
        else Files.readAttributes(directory, BasicFileAttributes::class.java, NOFOLLOW_LINKS).creationTime().toMillis()
    }

    private fun directory(id: String): Path {
        if (!idPattern.matches(id)) throw GatewayFailure(400, "无效的结果编号。")
        return root.resolve(id)
    }

    private fun size(path: Path): Long {
        if (!Files.exists(path, NOFOLLOW_LINKS)) return 0
        var bytes = 0L
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                bytes = Math.addExact(bytes, attrs.size())
                return FileVisitResult.CONTINUE
            }
        })
        return bytes
    }

    private fun remove(path: Path) = deleteTree(path)

    private companion object {
        const val PROTECTED_GENERATIONS = 100
        const val CREATED = ".created-at"
        const val CLEARED = ".clear-after"
        const val OVERFLOW_SINCE = ".overflow-since"
    }
}

private fun deleteWindowsResultTree(path: Path) {
    // walkFileTree does not follow symbolic links or junction targets.
    Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult { Files.delete(file); return FileVisitResult.CONTINUE }
        override fun postVisitDirectory(directory: Path, error: java.io.IOException?): FileVisitResult {
            if (error != null) throw error
            Files.delete(directory); return FileVisitResult.CONTINUE
        }
    })
}
