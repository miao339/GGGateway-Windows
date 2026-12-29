package com.gggateway.windows.runtime

import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.system.exitProcess

/** Only direct children listed here may be replaced. The launcher is an immutable boot protocol. */
internal object PortableFiles {
    const val manifest = "portable-files.sha256"
    const val app = "lib/gggateway-windows-candidate.jar"
    const val javaExe = "runtime/bin/java.exe"
    const val signer = "bin/waa-signer.exe"
    private const val launcher = "Start.bat"
    private val directories = listOf("runtime", "lib", "licenses", "gggateway-monitor")
    private val standalone = listOf("LICENSE", "NOTICE.md", "README.md", "使用说明.txt", "vendor/GGGateway/LICENSE", signer, "VERSION")
    val units = directories + standalone + manifest
    private val reserved = Regex("""(?i)(?:con|prn|aux|nul|com[0-9¹²³]|lpt[0-9¹²³])(?:\..*)?""")
    private val forbidden = Regex("""[\\:*?"<>|\p{Cntrl}]""")
    private val row = Regex("([0-9a-f]{64})  (.+)")

    fun requirePlain(path: Path) {
        val attrs = Files.readAttributes(path, "dos:*", NOFOLLOW_LINKS)
        require((attrs["attributes"] as Int) and 0x400 == 0 && !Files.isSymbolicLink(path)) { "Link in installation" }
    }

    fun checkRoot(path: Path) {
        require(path.isAbsolute && path.normalize() == path && path.root.toString().matches(Regex("""[a-zA-Z]:\\""")))
        generateSequence(path) { it.parent }.forEach(::requirePlain)
        require(path.toRealPath() == path)
    }

    fun relative(name: String): String {
        require(name.length in 1..220 && !forbidden.containsMatchIn(name))
        require(name.split('/').all { it.isNotBlank() && !it.endsWith('.') && !it.endsWith(' ') && !reserved.matches(it) })
        require(name in standalone || name == manifest || name == launcher || directories.any { name.startsWith("$it/") })
        return name
    }

    fun digest(p: Path): String {
        val sha = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(p).use { stream ->
            val buf = ByteArray(65536)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                sha.update(buf, 0, n)
            }
        }
        return HexFormat.of().formatHex(sha.digest())
    }

    fun readVersion(dir: Path): String {
        val p = dir.resolve("VERSION")
        requirePlain(p)
        require(Files.size(p) in 1..48)
        return Files.readString(p).trim().also { releaseParts(it) }
    }

    fun extract(archive: Path, dst: Path) {
        var remaining = 600L * 1024 * 1024
        val names = mutableSetOf<String>()
        Files.createDirectory(dst)
        ZipInputStream(Files.newInputStream(archive).buffered()).use { zip ->
            val buf = ByteArray(65536)
            while (true) {
                val e = zip.nextEntry ?: break
                require(!e.isDirectory && e.name.startsWith("GGGateway-2333/"))
                val name = relative(e.name.substringAfter('/'))
                require(names.size < 4096 && names.add(name.lowercase(Locale.ROOT)))
                val path = dst.resolve(name)
                require(path.normalize().startsWith(dst))
                Files.createDirectories(path.parent)
                Files.newOutputStream(path, CREATE_NEW).use { file ->
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        remaining -= n
                        require(remaining >= 0)
                        file.write(buf, 0, n)
                    }
                }
            }
        }
    }

    /** Reject a modified installation. In particular, never move user additions inside program directories. */
    fun verify(root: Path, tag: String, allowMissingSigner: Boolean = false): Map<String, String> {
        checkRoot(root)
        val list = root.resolve(manifest)
        requirePlain(list)
        require(Files.size(list) in 1..1_500_000 && readVersion(root) == tag)
        val expected = mutableMapOf<String, String>()
        Files.readAllLines(list).forEach { line ->
            val (hash, name) = requireNotNull(row.matchEntire(line)).destructured
            relative(name)
            require(name != manifest && expected.put(name, hash) == null && expected.size <= 4096)
        }
        require(expected.keys.containsAll(standalone + listOf(launcher, javaExe, app, "gggateway-monitor/manifest.json")))
        if (allowMissingSigner && Files.notExists(root.resolve(signer), NOFOLLOW_LINKS)) expected.remove(signer)
        for (name in listOf("bin", "vendor", "vendor/GGGateway")) {
            val p = root.resolve(name)
            if (Files.exists(p, NOFOLLOW_LINKS)) requirePlain(p)
        }
        for (d in directories) {
            val dir = root.resolve(d)
            val prefix = "$d/"
            val required = expected.keys.filter { it.startsWith(prefix) }.toSet()
            require(required.isNotEmpty())
            val folders = required.flatMap { name ->
                generateSequence(Path.of(name).parent) { it.parent }.map { it.toString().replace('\\', '/') }.toList()
            }.toSet()
            Files.walk(dir).use { paths ->
                paths.forEach { path ->
                    requirePlain(path)
                    val name = root.relativize(path).toString().replace('\\', '/')
                    if (Files.isDirectory(path, NOFOLLOW_LINKS)) require(name in folders)
                    else require(name in required)
                }
            }
        }
        expected.forEach { (name, hash) ->
            val path = root.resolve(name)
            requirePlain(path)
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && digest(path) == hash)
        }
        return expected
    }

    fun move(from: Path, to: Path) {
        requirePlain(from)
        require(Files.notExists(to, NOFOLLOW_LINKS))
        Files.createDirectories(to.parent)
        checkRoot(to.parent)
        Files.move(from, to, ATOMIC_MOVE)
    }

    // Used only for an owned scratch copy. Never recurse into a backup or data/.
    fun removeScratch(root: Path, scratch: Path) {
        val area = root.resolve(".gggateway-update")
        require((scratch.parent == area && scratch.fileName.toString().matches(Regex("""work-\d+"""))) ||
            (scratch.parent == area.resolve("pending") && scratch.fileName.toString() in setOf("runner", "next")))
        checkRoot(scratch)
        val paths = Files.walk(scratch).use { it.toList() }
        paths.forEach(::requirePlain)
        paths.asReversed().forEach { Files.delete(it) }
    }
}

internal class PortableSwap(private val root: Path) {
    private val area = root.resolve(".gggateway-update")
    private val pending = area.resolve("pending")
    private val previous = pending.resolve("previous")
    private val next = pending.resolve("next")
    private val marker = pending.resolve("switched")
    private val runner = pending.resolve("runner")
    private val origin = pending.resolve("from")
    private val target = pending.resolve("to")

    fun workspace(): Path {
        PortableFiles.checkRoot(root)
        if (Files.notExists(area, NOFOLLOW_LINKS)) Files.createDirectory(area)
        PortableFiles.checkRoot(area)
        require(Files.notExists(pending, NOFOLLOW_LINKS)) { "Pending update" }
        require(Files.getFileStore(area).usableSpace > 1_100_000_000L)
        return Files.createTempDirectory(area, "work-")
    }

    fun stage(work: Path, from: String, to: String, sha: String) {
        require(newerRelease(to, from))
        PortableFiles.checkRoot(work)
        require(work.parent == area && work.fileName.toString().startsWith("work-"))
        val archive = work.resolve("release.zip")
        require(PortableFiles.digest(archive) == sha)
        val dst = work.resolve("next")
        PortableFiles.extract(archive, dst)
        val files = PortableFiles.verify(root, from, allowMissingSigner = true)
        val payload = PortableFiles.verify(dst, to)
        require(files.getValue("Start.bat") == payload.getValue("Start.bat")) { "New launcher needed" }
        Files.delete(archive)
        Files.writeString(work.resolve("from"), from, CREATE_NEW)
        Files.writeString(work.resolve("to"), to, CREATE_NEW)
        // A separate copy of the currently trusted runtime releases all handles to live JARs and java.exe.
        val helper = work.resolve("runner")
        files.forEach { (name, hash) ->
            if (name.startsWith("runtime/") || name.startsWith("lib/")) {
                val p = helper.resolve(name)
                Files.createDirectories(p.parent)
                Files.copy(root.resolve(name), p)
                require(PortableFiles.digest(p) == hash)
            }
        }
    }

    fun arm(work: Path) {
        require(work.parent == area && work.fileName.toString().startsWith("work-"))
        PortableFiles.move(work, pending)
    }

    private fun moveBack() {
        PortableFiles.checkRoot(previous)
        for (key in PortableFiles.units.asReversed()) {
            val backup = previous.resolve(key)
            if (Files.notExists(backup, NOFOLLOW_LINKS)) continue
            val destination = root.resolve(key)
            if (Files.exists(destination, NOFOLLOW_LINKS)) PortableFiles.move(destination, next.resolve(key))
            PortableFiles.move(backup, destination)
        }
        PortableFiles.verify(root, Files.readString(origin), allowMissingSigner = true)
    }

    private fun executableCheck(): Boolean {
        val check = ProcessBuilder(root.resolve(PortableFiles.javaExe).toString(), "-cp", root.resolve("lib").toString() + "\\*",
            "com.gggateway.windows.CandidateMainKt", "--check").directory(root.toFile()).inheritIO().start()
        if (!check.waitFor(30, TimeUnit.SECONDS)) {
            check.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            return false
        }
        return check.exitValue() == 0
    }

    fun install(probe: () -> Boolean = ::executableCheck): Boolean {
        PortableFiles.checkRoot(pending)
        val from = Files.readString(origin)
        val to = Files.readString(target)
        require(newerRelease(to, from))
        val old = PortableFiles.verify(root, from, allowMissingSigner = true)
        val fresh = PortableFiles.verify(next, to)
        require(old.getValue("Start.bat") == fresh.getValue("Start.bat"))
        Files.createDirectory(previous)
        try {
            for (key in PortableFiles.units) {
                if (key == PortableFiles.signer && key !in old) continue
                PortableFiles.move(root.resolve(key), previous.resolve(key))
                PortableFiles.move(next.resolve(key), root.resolve(key))
            }
            PortableFiles.verify(root, to, allowMissingSigner = true)
            require(probe())
            Files.writeString(marker, to, CREATE_NEW)
            return true
        } catch (_: Exception) {
            moveBack()
            return false
        }
    }

    fun restore() {
        PortableFiles.checkRoot(pending)
        require(Files.readString(marker) == Files.readString(target))
        moveBack()
    }

    /** Called only by the new service after its listener has started, never by the running helper. */
    fun finish(rolledBack: Boolean) {
        PortableFiles.checkRoot(pending)
        val tag = if (rolledBack) Files.readString(origin) else Files.readString(marker)
        require(PortableFiles.readVersion(root) == tag)
        Files.deleteIfExists(marker)
        if (!rolledBack) {
            PortableFiles.move(previous, area.resolve("backup-" + Files.readString(origin).also { releaseParts(it) } + "-" + UUID.randomUUID()))
        }
        for (p in listOf(runner, next)) if (Files.exists(p, NOFOLLOW_LINKS)) PortableFiles.removeScratch(root, p)
        // An empty directory tree can remain after rollback. Keep it if any unexpected file is present.
        if (rolledBack && Files.exists(previous, NOFOLLOW_LINKS)) {
            PortableFiles.checkRoot(previous)
            val entries = Files.walk(previous).use { it.toList() }
            entries.forEach { PortableFiles.requirePlain(it); require(Files.isDirectory(it, NOFOLLOW_LINKS)) }
            entries.asReversed().forEach { Files.delete(it) }
        }
        Files.delete(origin)
        Files.delete(target)
        Files.delete(pending)
    }
}

fun main(args: Array<String>) {
    val status = try {
        val swap = PortableSwap(Path.of("").toAbsolutePath().normalize())
        when (args.singleOrNull()) {
            "install" -> if (swap.install()) 0 else 1
            "restore" -> { swap.restore(); 0 }
            else -> 2
        }
    } catch (_: Exception) {
        System.err.println("更新程序已停止，请保留备份并按照使用说明恢复。")
        2
    }
    exitProcess(status)
}
