package com.gggateway.windows.runtime

import com.gggateway.gateway.GatewayFailure
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal const val RELEASES = "https://github.com/miao339/GGGateway-Windows/releases"
private const val METADATA = "https://api.github.com/repos/miao339/GGGateway-Windows/releases/latest"
private const val ZIP = "GGGateway-2333-windows-x64.zip"
private const val CHECKSUM = "SHA256SUMS.txt"
private val stable = Regex("""v(?:0|[1-9][0-9]{0,7})(?:\.(?:0|[1-9][0-9]{0,7})){2}""")
internal fun releaseParts(s: String): List<Int> {
    require(stable.matches(s))
    return s.drop(1).split('.').map { it.toInt() }
}
internal fun newerRelease(candidate: String, installed: String): Boolean =
    releaseParts(candidate).zip(releaseParts(installed)).firstOrNull { it.first != it.second }?.let { it.first > it.second } == true

internal data class VerifiedAsset(val url: String, val size: Long, val sha: String)
internal data class PublicRelease(val version: String, val archive: VerifiedAsset, val checksums: VerifiedAsset)

internal fun parsePublicRelease(raw: String): PublicRelease {
    val obj = Json.parseToJsonElement(raw).jsonObject
    val tag = obj.getValue("tag_name").jsonPrimitive.content
    releaseParts(tag)
    require(obj["draft"] == JsonPrimitive(false) && obj["prerelease"] == JsonPrimitive(false))
    require(obj["html_url"] == JsonPrimitive("$RELEASES/tag/$tag"))
    fun asset(name: String, limit: Long): VerifiedAsset {
        val a = obj.getValue("assets").jsonArray.single { it.jsonObject["name"] == JsonPrimitive(name) }.jsonObject
        val url = "$RELEASES/download/$tag/$name"
        require(a["state"] == JsonPrimitive("uploaded") && a["browser_download_url"] == JsonPrimitive(url))
        val size = a.getValue("size").jsonPrimitive.long
        val digest = a.getValue("digest").jsonPrimitive.content
        require(size in 1..limit && Regex("sha256:[0-9a-f]{64}").matches(digest))
        return VerifiedAsset(url, size, digest.substringAfter(':'))
    }
    return PublicRelease(tag, asset(ZIP, 240 * 1024 * 1024), asset(CHECKSUM, 65536))
}

internal interface WindowsReleaseSource {
    fun latest(): PublicRelease
    fun download(release: PublicRelease, destination: Path)
}

internal fun checkManifest(bytes: ByteArray, release: PublicRelease) {
    val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    require(sha == release.checksums.sha && bytes.size.toLong() == release.checksums.size)
    val row = bytes.toString(Charsets.US_ASCII).lineSequence().single { it.endsWith("  $ZIP") }
    require(row == release.archive.sha + "  " + ZIP)
}

/** Separate HTTPS client. No account headers, cookies, credentials, custom mirrors or executable URLs from the page. */
internal class GitHubReleases(proxy: Proxy?) : WindowsReleaseSource {
    private val http = OkHttpClient.Builder().proxy(proxy ?: Proxy.NO_PROXY)
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS).build()

    private fun fetch(url: String, asset: Boolean, consume: (InputStream) -> Unit) {
        val first = url.toHttpUrl()
        require(if (asset) url.startsWith("$RELEASES/download/") else url == METADATA)
        val request = Request.Builder().url(first).header("User-Agent", "GGGateway-Windows-Updater")
            .header("Accept-Encoding", "identity").build()
        val call = http.newCall(request)
        if (!asset) call.timeout().timeout(20, TimeUnit.SECONDS)
        call.execute().use { response ->
            if (response.code == 200) {
                consume(requireNotNull(response.body).byteStream())
                return
            }
            // GitHub uses a single expiring redirect for release assets. Never log its URL.
            require(asset && response.code in setOf(302, 307))
            val cdn = requireNotNull(response.header("Location")).toHttpUrl()
            require(cdn.isHttps && cdn.host in setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com") &&
                cdn.port == 443 && cdn.username.isEmpty() && cdn.password.isEmpty())
            http.newCall(request.newBuilder().url(cdn).build()).execute().use { download ->
                require(download.code == 200)
                consume(requireNotNull(download.body).byteStream())
            }
        }
    }

    private fun small(url: String, limit: Int): ByteArray {
        val result = ByteArrayOutputStream()
        fetch(url, url != METADATA) { stream ->
            val buf = ByteArray(8192)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                require(result.size() + n <= limit)
                result.write(buf, 0, n)
            }
        }
        return result.toByteArray()
    }

    override fun latest() = parsePublicRelease(small(METADATA, 1_048_576).toString(Charsets.UTF_8))

    override fun download(release: PublicRelease, destination: Path) {
        val pin = release.archive
        checkManifest(small(release.checksums.url, 65536), release)
        fetch(pin.url, true) { stream ->
            Files.newOutputStream(destination, CREATE_NEW).use { file ->
                val buf = ByteArray(65536)
                var bytes = 0L
                while (true) {
                    val n = stream.read(buf)
                    if (n < 0) break
                    bytes += n
                    require(bytes <= pin.size)
                    file.write(buf, 0, n)
                }
                require(bytes == pin.size)
            }
        }
    }
}

internal class PortableUpdates(
    private val root: Path?,
    private val current: String,
    private val source: () -> WindowsReleaseSource,
    private val busy: () -> Boolean,
    private val restart: () -> Unit,
    private val rolledBack: Boolean = false,
) {
    private var release: PublicRelease? = null
    private var phase = if (root == null) "unsupported" else if (rolledBack) "failed" else "idle"
    private var message = when {
        root == null -> "一键更新仅支持用 Start.bat 启动的 Windows 2333 正式便携包。"
        rolledBack -> "新版未能正常启动，已恢复旧版。请检查文件占用和可用空间。"
        else -> ""
    }
    private var requests = 0
    private var closed = false
    private var checkedAt = 0L

    @Synchronized fun enter(): Boolean {
        if (phase == "installing" || closed) return false
        requests++
        return true
    }
    @Synchronized fun leave() { requests-- }
    @Synchronized fun close() { closed = true }
    private fun inUse() = requests > 0 || busy()
    private fun available() = root != null && release?.let { newerRelease(it.version, current) } == true

    @Synchronized fun status() = buildJsonObject {
        put("supported", root != null)
        put("current", current)
        put("latest", release?.version.orEmpty())
        put("available", available())
        put("busy", inUse())
        put("phase", phase)
        put("message", message)
        put("releaseUrl", release?.let { "$RELEASES/tag/" + it.version } ?: "$RELEASES/latest")
    }

    @Synchronized fun check(manual: Boolean): JsonObject {
        if (root == null || closed || phase in setOf("checking", "downloading", "installing")) return status()
        if (!manual && (rolledBack || System.currentTimeMillis() - checkedAt in 0..300_000)) return status()
        phase = "checking"
        message = "正在查询 GitHub 正式版…"
        thread(isDaemon = true, name = "ggg-check") {
            val candidate = runCatching { source().latest() }.getOrNull()
            synchronized(this) {
                release = candidate
                checkedAt = System.currentTimeMillis()
                phase = when { candidate == null -> "failed"; available() -> "available"; else -> "current" }
                message = when (phase) {
                    "failed" -> "未能确认 GitHub 正式版，请检查网络或稍后重试。"
                    "available" -> "有新版本可用。"
                    else -> "目前没有更新的正式版。"
                }
            }
        }
        return status()
    }

    @Synchronized fun install(tag: String): JsonObject {
        val pin = release
        if (root == null || closed || pin == null || phase !in setOf("available", "failed") ||
            !available() || pin.version != tag) throw GatewayFailure(409, "请重新检查更新后再安装。")
        if (inUse()) throw GatewayFailure(409, "请等请求结束，并先完成或取消待回放内容。")
        phase = "downloading"
        message = "正在下载并校验安装包，当前服务可继续使用。"
        val local = requireNotNull(root)
        val swap = PortableSwap(local)
        thread(isDaemon = true, name = "ggg-update") {
            var scratch: Path? = null
            var retry = "下载或校验失败，原版本未更改。请检查网络后重试。"
            try {
                val remote = source()
                require(remote.latest() == pin)
                retry = "请检查安装目录权限和可用空间，或确认是否留有未完成的更新。"
                val work = swap.workspace()
                scratch = work
                retry = "下载或校验失败，原版本未更改。请检查网络后重试。"
                remote.download(pin, work.resolve("release.zip"))
                retry = "安装包校验失败或本地程序文件有改动。已保留原版，请从发布页手动更新。"
                swap.stage(work, current, tag, pin.archive.sha)
                synchronized(this) {
                    retry = "有新请求或待回放内容，版本未更改。空闲后可重新安装。"
                    require(!closed && !inUse())
                    retry = "无法准备安装，已保留原版。请检查目录权限。"
                    swap.arm(work)
                    scratch = null
                    phase = "installing"
                    message = "正在替换程序，即将自动重启，请勿关闭网关窗口。"
                    restart()
                }
            } catch (_: Exception) {
                scratch?.let { runCatching { PortableFiles.removeScratch(local, it) } }
                synchronized(this) {
                    phase = "failed"
                    message = retry
                }
            }
        }
        return status()
    }

    companion object {
        fun portableHome(home: Path, port: Int): Path? = runCatching {
            require(port == WINDOWS_GATEWAY_PORT && System.getProperty("gggateway.portable") == "1")
            PortableFiles.checkRoot(home)
            require(home == Path.of("").toAbsolutePath().normalize())
            require(Path.of(System.getProperty("java.home")).toRealPath() == home.resolve("runtime"))
            val jar = Path.of(PortableUpdates::class.java.protectionDomain.codeSource.location.toURI())
            require(jar.toRealPath() == home.resolve(PortableFiles.app))
            PortableFiles.requirePlain(home.resolve(PortableFiles.manifest))
            PortableFiles.readVersion(home)
            home
        }.getOrNull()
    }
}
