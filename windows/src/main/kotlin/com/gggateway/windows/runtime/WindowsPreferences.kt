package com.gggateway.windows.runtime

import com.gggateway.gateway.CookieImport
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.GoogleNativeErrorDetails
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.Locale

internal const val WINDOWS_GATEWAY_PORT = 2_333
private const val BUNDLED_SIGNER = "bin/waa-signer.exe"
internal fun windowsGatewayHome(): Path = Path.of(System.getProperty("gggateway.home", ".")).toAbsolutePath().normalize()

@Serializable
internal data class WindowsRuntimeConfig(
    val host: String = "127.0.0.1",
    val port: Int = WINDOWS_GATEWAY_PORT,
    /**
     * 留空 = 自动：有系统代理就用，没有就直连（TUN 用户走这条）。
     * 填了地址 = 手动：只用这个代理。
     */
    val proxyUrl: String = "",
    /** `auto` / `direct` / `manual`；缺省时按 proxyUrl 是否为空推断，兼容旧配置。 */
    val proxyMode: String = "auto",
    val signerExecutable: String = windowsGatewayHome().resolve(BUNDLED_SIGNER).toString(),
) {
    // Older packages serialized the default as an absolute path, even on a fresh install.
    // Never run the previous copy's bundled binary, even if that directory still exists.
    fun forPortableHome(home: Path): WindowsRuntimeConfig {
        if (!signerExecutable.replace('\\', '/').endsWith("/$BUNDLED_SIGNER", ignoreCase = true)) return this
        return copy(signerExecutable = home.toAbsolutePath().normalize().resolve(BUNDLED_SIGNER).toString())
    }

    fun resolvedProxyMode(): ProxyMode = when (proxyMode.lowercase(Locale.ROOT)) {
        "direct" -> ProxyMode.DIRECT
        "manual" -> ProxyMode.MANUAL
        "auto" -> if (proxyUrl.isBlank()) ProxyMode.AUTO else ProxyMode.MANUAL
        else -> if (proxyUrl.isBlank()) ProxyMode.AUTO else ProxyMode.MANUAL
    }

    fun validate() {
        preferenceCheck(host.lowercase(Locale.ROOT) in setOf("127.0.0.1", "::1", "localhost"))
        preferenceCheck(port in GatewayConfig.PORT_RANGE)
        preferenceCheck(proxyMode.lowercase(Locale.ROOT) in setOf("auto", "direct", "manual"))
        // 空 proxyUrl 在 auto / direct 下是合法的；manual 必须给地址。
        if (proxyUrl.isNotEmpty()) {
            val proxy = try { URI(proxyUrl) } catch (_: Exception) { null }
            preferenceCheck(proxy != null && proxy.scheme.equals("http", true) &&
                !proxy.host.isNullOrBlank() && proxy.port in 1..65_535 && proxy.rawUserInfo == null &&
                proxy.rawPath in listOf("", "/") && proxy.rawQuery == null && proxy.rawFragment == null)
        }
        if (proxyMode.lowercase(Locale.ROOT) == "manual") preferenceCheck(proxyUrl.isNotEmpty())
        preferenceCheck(signerExecutable.isNotBlank() && signerExecutable.none(Char::isISOControl))
        val absolute = try { Path.of(signerExecutable).isAbsolute } catch (_: Exception) { false }
        val windowsAbsolute = signerExecutable.length > 3 && signerExecutable[0].isLetter() &&
            signerExecutable[1] == ':' && signerExecutable[2] in "/\\"
        preferenceCheck(absolute || windowsAbsolute)
    }
    override fun toString(): String = "WindowsRuntimeConfig(redacted)"
}

@Serializable
internal data class WindowsStoredMaterial(
    val accountId: String,
    val revision: String,
    val expiresAtEpochMillis: Long,
    val userAgent: String,
    val apiKey: String,
    val templateHeaders: Map<String, String> = emptyMap(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val lastCookieRotationAt: Long = 0,
) {
    override fun toString(): String = "WindowsStoredMaterial(redacted)"
}

@Serializable
internal data class WindowsPreferences(
    val config: WindowsRuntimeConfig = WindowsRuntimeConfig(),
    val gateway: GatewayPreferences = GatewayPreferences(config = GatewayConfig(port = config.port)),
    val materials: List<WindowsStoredMaterial> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val visibleModels: Set<String>? = null,
    val regionGoogleError: GoogleNativeErrorDetails? = null,
    // Existing files without this setting allowed 8008. Fresh stores explicitly start unpaired.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val replayTavernPort: Int? = 8_008,
    // Optional local monitor actions require separate, explicit permission even on upgrades.
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val monitorPort: Int? = null,
) {
    override fun toString(): String = "WindowsPreferences(redacted)"
}

internal class WindowsPreferencesException(message: String) : Exception(message)

private const val PREFERENCES_FORMAT = "gggateway-windows-candidate-v1"
private const val MAX_PREFERENCES_BYTES = 8 * 1024 * 1024

@Serializable
private data class PreferencesEnvelope(val format: String, val preferences: WindowsPreferences)

/** No constructor I/O. Only this candidate's marked preferences.json and atomic staging file are used. */
internal class WindowsPreferencesStore(root: Path) {
    private val directory = root.toAbsolutePath().normalize()
    private val target = directory.resolve("preferences.json")
    private val lock = Any()
    private val json = Json { encodeDefaults = true; prettyPrint = true; ignoreUnknownKeys = false }

    fun load(): WindowsPreferences = synchronized(lock) {
        guarded {
            if (!Files.exists(target, NOFOLLOW_LINKS)) WindowsPreferences(replayTavernPort = null) else readOwned()
        }
    }

    fun save(preferences: WindowsPreferences) = synchronized(lock) {
        guarded {
            validatePreferences(preferences)
            val bytes = json.encodeToString(PreferencesEnvelope(PREFERENCES_FORMAT, preferences)).toByteArray(Charsets.UTF_8)
            preferenceCheck(bytes.size <= MAX_PREFERENCES_BYTES)
            Files.createDirectories(directory)
            preferenceCheck(Files.isDirectory(directory, NOFOLLOW_LINKS))
            if (Files.exists(target, NOFOLLOW_LINKS)) readOwned()
            discardAbandonedWrites()
            val temporary = Files.createTempFile(directory, ".preferences-", ".tmp")
            try {
                FileChannel.open(temporary, WRITE, TRUNCATE_EXISTING).use { channel ->
                    val buffer = ByteBuffer.wrap(bytes)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    channel.force(true)
                }
                // No non-atomic fallback: an unsupported move must leave the earlier file intact.
                Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally {
                runCatching { Files.deleteIfExists(temporary) }
            }
            Unit
        }
    }

    /** The runtime owns the directory lock. Abandoned staging files are useless after a restart. */
    private fun discardAbandonedWrites() {
        Files.newDirectoryStream(directory, ".preferences-*.tmp").use { files ->
            for (file in files) {
                if (file.fileName.toString().matches(STAGING_NAME) && Files.isRegularFile(file, NOFOLLOW_LINKS)) {
                    Files.delete(file)
                }
            }
        }
    }

    private fun readOwned(): WindowsPreferences {
        preferenceCheck(Files.isRegularFile(target, NOFOLLOW_LINKS) && Files.size(target) <= MAX_PREFERENCES_BYTES)
        val stored = json.decodeFromString<PreferencesEnvelope>(Files.readString(target, Charsets.UTF_8))
        preferenceCheck(stored.format == PREFERENCES_FORMAT)
        validatePreferences(stored.preferences)
        return stored.preferences
    }

    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (failure: WindowsPreferencesException) {
        throw failure
    } catch (_: Exception) {
        // Parser and file exceptions can contain credentials or local paths.
        throw WindowsPreferencesException("Unable to read or atomically save candidate preferences")
    }

    override fun toString(): String = "WindowsPreferencesStore(redacted)"

    private companion object {
        val STAGING_NAME = Regex("""\.preferences-[0-9]{1,20}\.tmp""")
    }
}

private fun validatePreferences(preferences: WindowsPreferences) {
    preferences.config.validate()
    preferences.replayTavernPort?.let { preferenceCheck(it in 1..65_535) }
    preferences.monitorPort?.let { preferenceCheck(it in 1..65_535) }
    preferenceCheck(preferences.visibleModels?.all(WindowsModelSelection::isAllowedId) != false)
    preferences.regionGoogleError?.let { error ->
        preferenceCheck(error.message.length <= 1024 && (error.message.isNotBlank() || error.httpStatus != null || error.status != null))
        preferenceCheck(error.httpStatus == null || error.httpStatus in 100..599)
        preferenceCheck(error.localStatus == null || error.localStatus in 100..599)
        preferenceCheck(error.status == null || error.status.matches(Regex("[A-Z][A-Z0-9_]{0,63}")))
        preferenceCheck(error.source in setOf("current", "previous"))
    }
    preferenceCheck(preferences.gateway.config.port == preferences.config.port && !preferences.gateway.config.allowLan)
    val accounts = preferences.gateway.accounts
    preferenceCheck(accounts.distinctBy { it.id }.size == accounts.size)
    preferenceCheck(preferences.materials.distinctBy { it.accountId }.size == preferences.materials.size)
    for (account in accounts) {
        preferenceCheck(account.id.isNotBlank() && account.revision.isNotBlank() && account.authUser >= 0)
        preferenceCheck(account.storedCookies.all { seed ->
            CookieImport.allowedDomain(seed.domain) && seed.path.startsWith('/') &&
                seed.path.all { it in '!'..'~' && it !in ";?#" } &&
                CookieImport.parseHeader("${seed.name}=${seed.content}") == listOf(seed.name to seed.content)
        })
        preferenceCheck(account.storedCookies.distinctBy { Triple(it.name, it.domain, it.path) }.size == account.storedCookies.size)
    }
    for (material in preferences.materials) {
        val account = accounts.singleOrNull { it.id == material.accountId }
        preferenceCheck(account != null && account.revision == material.revision && material.expiresAtEpochMillis > 0 &&
            material.lastCookieRotationAt >= 0)
        preferenceCheck(windowsHeaderValue(material.userAgent) && windowsHeaderValue(material.apiKey))
        preferenceCheck(material.templateHeaders.all { (name, value) ->
            name.isNotBlank() && name.all { it.isLetterOrDigit() && it.code < 128 || it == '-' } &&
                name.lowercase(Locale.ROOT) !in setOf("authorization", "cookie") && windowsHeaderValue(value)
        })
    }
}

internal fun windowsHeaderValue(value: String): Boolean =
    value.isNotBlank() && value.all { it in ' '..'~' || it == '\t' }

private fun preferenceCheck(condition: Boolean) {
    if (!condition) throw WindowsPreferencesException("Invalid candidate preferences")
}
