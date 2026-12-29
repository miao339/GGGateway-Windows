package com.gggateway.windows.runtime

import com.gggateway.gateway.GatewayFailure
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class WindowsPortableUpdatesTest {
    private val old = "v0.4.4"
    private val new = "v0.4.5"
    private val filename = "GGGateway-2333-windows-x64.zip"
    private val tagUrl = "$RELEASES/tag/$new"
    private val sha = "a".repeat(64)
    private fun release() = buildJsonObject {
        put("draft", false); put("prerelease", false); put("html_url", tagUrl); put("tag_name", new)
        put("assets", buildJsonArray {
            for (file in listOf(filename, "SHA256SUMS.txt")) add(buildJsonObject {
                put("name", file); put("state", "uploaded"); put("size", 120)
                put("browser_download_url", "$RELEASES/download/$new/$file"); put("digest", "sha256:$sha")
            })
        })
    }.toString()

    @Test fun strictSourceAndOrderedVersions() {
        assertTrue(newerRelease("v0.10.2", "v0.9.99"))
        assertFalse(newerRelease(old, old))
        assertFalse(newerRelease(old, new))
        for (tag in listOf("v1", "v0.04.4", "v1.2.3-pre", "v1.2.3/..", "v99999999999.1.2")) {
            assertFails { releaseParts(tag) }
        }
        assertEquals(new, parsePublicRelease(release()).version)
        for (invalid in listOf(release().replace("false", "true"), release().replace("sha256:", "bad:"),
            release().replace("github.com", "github.com.example.org"), release().replace("/download/", "/else/"),
            release().replace("120", "900000000"), release().replace("uploaded", "unverified"))) {
            assertFails { parsePublicRelease(invalid) }
        }
    }

    @Test fun rejectTraversalAndPersonalData() {
        for (item in listOf("runtime/../data", "/lib/x", "lib/COM1.txt", "runtime/x:stream", "lib/ab.",
            "bin/other.exe", "data/preferences.json", "lib/../lib/x", "runtime\\malicious", "x.exe", "lib/x/../y"))
            assertFails { PortableFiles.relative(item) }
    }

    private fun fixture(block: (Path, Path) -> Unit) {
        val parent = Files.createTempDirectory("portable-test-").toRealPath()
        val live = Files.createDirectory(parent.resolve("网关 2333"))
        val archive = parent.resolve("fixture.zip")
        try {
            fun bundle(root: Path, version: String) {
                val lines = mutableListOf<String>()
                for (name in listOf(PortableFiles.javaExe, PortableFiles.app, PortableFiles.signer, "LICENSE", "NOTICE.md",
                    "README.md", "使用说明.txt", "vendor/GGGateway/LICENSE", "gggateway-monitor/manifest.json", "licenses/test",
                    "Start.bat", "VERSION")) {
                    val path = root.resolve(name)
                    Files.createDirectories(path.parent)
                    Files.writeString(path, if (name == "Start.bat") "test" else version)
                    lines.add(PortableFiles.digest(path) + "  " + name)
                }
                Files.write(root.resolve(PortableFiles.manifest), lines)
            }
            bundle(live, old)
            Files.createDirectory(live.resolve("data"))
            Files.writeString(live.resolve("data/preferences.json"), "personal")
            val stage = Files.createDirectory(parent.resolve("payload"))
            bundle(stage, new)
            ZipOutputStream(Files.newOutputStream(archive)).use { zip ->
                Files.walk(stage).use { files ->
                    files.filter { Files.isRegularFile(it) }.forEach { p ->
                        zip.putNextEntry(ZipEntry("GGGateway-2333/" + stage.relativize(p).toString().replace('\\', '/')))
                        Files.copy(p, zip)
                        zip.closeEntry()
                    }
                }
            }
            block(live, archive)
            assertEquals("personal", Files.readString(live.resolve("data/preferences.json")))
        } finally {
            val paths = Files.walk(parent).use { it.toList() }
            assertTrue(paths.all { it.toRealPath().startsWith(parent.toRealPath()) })
            paths.asReversed().forEach { Files.deleteIfExists(it) }
        }
    }

    private fun prepared(root: Path, zip: Path): PortableSwap {
        val swap = PortableSwap(root)
        val work = swap.workspace()
        Files.copy(zip, work.resolve("release.zip"))
        swap.stage(work, old, new, PortableFiles.digest(zip))
        swap.arm(work)
        return swap
    }

    @Test fun upgradesKeepsDataAndBacksUpOriginal() = fixture { root, zip ->
        val swap = prepared(root, zip)
        assertTrue(swap.install { true })
        swap.finish(false)
        PortableFiles.verify(root, new)
        val backup = Files.list(root.resolve(".gggateway-update")).use { it.toList().single() }
        assertEquals(old, PortableFiles.readVersion(backup))
        assertEquals(old, Files.readString(backup.resolve(PortableFiles.app)))
    }

    @Test fun abortBeforeCommitAndFailedBootBothRestoreOriginal() = fixture { root, zip ->
        val swap = prepared(root, zip)
        assertFalse(swap.install { false })
        swap.finish(true)
        PortableFiles.verify(root, old)
        val again = prepared(root, zip)
        assertTrue(again.install { true })
        again.restore()
        again.finish(true)
        PortableFiles.verify(root, old)
    }

    @Test fun refusesCustomFilesBadDigestAndDeletedSignerStaysDeleted() = fixture { root, zip ->
        val custom = root.resolve("lib/private.txt")
        Files.writeString(custom, "local")
        assertFails { prepared(root, zip) }
        assertEquals("local", Files.readString(custom))
        Files.delete(custom)
        val swap = PortableSwap(root)
        val scratch = swap.workspace()
        Files.copy(zip, scratch.resolve("release.zip"))
        assertFails { swap.stage(scratch, old, new, sha) }
        assertFails { swap.stage(scratch, new, old, PortableFiles.digest(zip)) }
        Files.delete(root.resolve(PortableFiles.signer))
        val valid = prepared(root, zip)
        assertTrue(valid.install { true })
        valid.finish(false)
        assertFalse(Files.exists(root.resolve(PortableFiles.signer)))
    }

    @Test fun neverInterruptRequestsArrivingDuringDownload() = fixture { root, zip ->
        val started = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val remote = object : WindowsReleaseSource {
            override fun latest() = parsePublicRelease(release()).let { it.copy(archive = it.archive.copy(sha = PortableFiles.digest(zip))) }
            override fun download(release: PublicRelease, destination: Path) {
                started.countDown()
                check(resume.await(10, TimeUnit.SECONDS))
                Files.copy(zip, destination)
            }
        }
        var restarted = false
        var replay = false
        val service = PortableUpdates(root, old, { remote }, { replay }, { restarted = true })
        fun waitFor(phase: String) {
            repeat(500) {
                if (service.status()["phase"] == JsonPrimitive(phase)) return
                Thread.sleep(20)
            }
            fail("Expected $phase, got " + service.status())
        }
        service.check(true)
        waitFor("available")
        assertFailsWith<GatewayFailure> { service.install("v99.9.9") }
        replay = true
        assertFailsWith<GatewayFailure> { service.install(new) }
        replay = false
        service.install(new)
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertTrue(service.enter())
        resume.countDown()
        waitFor("failed")
        service.leave()
        assertFalse(restarted)
        service.install(new)
        waitFor("installing")
        assertTrue(restarted)
        assertFalse(service.enter())
    }
}
