package com.gggateway.gateway

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class AppReleaseVersion private constructor(
    val text: String,
    private val components: List<Long>,
) : Comparable<AppReleaseVersion> {
    override fun compareTo(other: AppReleaseVersion): Int {
        for (index in components.indices) {
            val comparison = components[index].compareTo(other.components[index])
            if (comparison != 0) return comparison
        }
        return 0
    }

    companion object {
        fun parse(text: String): AppReleaseVersion? {
            val parts = text.split('.')
            if (parts.size != 3 || parts.any { part -> part.isEmpty() || part.any { it !in '0'..'9' } }) return null
            val components = parts.mapNotNull(String::toLongOrNull)
            if (components.size != parts.size) return null
            return AppReleaseVersion(text, components)
        }
    }
}

class ReleaseUpdates private constructor(val repository: String, internal val installedVersion: AppReleaseVersion) {
    val installedVersionText: String get() = installedVersion.text

    val repositoryUrl: String get() = "https://github.com/$repository"

    fun newerVersion(text: String): String? = AppReleaseVersion.parse(text)?.takeIf { it > installedVersion }?.text

    fun releaseUrl(version: String): String = "https://github.com/$repository/releases/tag/android-v$version"

    suspend fun latestVersion(): String = withContext(Dispatchers.IO) {
        val url = "https://api.github.com/repos/$repository/releases".toHttpUrl().newBuilder()
            .addQueryParameter("per_page", "30")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "GGGateway/${installedVersion.text}")
            .build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw IOException("GitHub HTTP ${response.code}")
            val body = response.body?.string() ?: throw IOException("Empty GitHub response")
            newestVersion(body, installedVersion).text
        }
    }

    companion object {
        private val repositoryPattern = Regex("[A-Za-z0-9][A-Za-z0-9-]*/[A-Za-z0-9_.-]+")
        private val client by lazy { OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build() }

        fun isValidRepository(repository: String): Boolean =
            repositoryPattern.matches(repository) && !repository.endsWith("/.") && !repository.endsWith("/..")

        fun repositoryUrl(repository: String): String? =
            repository.trim().takeIf(::isValidRepository)?.let { "https://github.com/$it" }

        fun create(repository: String, installedVersion: String): ReleaseUpdates? {
            val trimmed = repository.trim()
            if (!isValidRepository(trimmed)) return null
            return AppReleaseVersion.parse(installedVersion)?.let { ReleaseUpdates(trimmed, it) }
        }

        internal fun newestVersion(body: String, minimum: AppReleaseVersion): AppReleaseVersion {
            val releases = parseJson(body) as? JsonArray ?: throw IOException("Invalid GitHub response")
            var newest = minimum
            for (release in releases) {
                if (release["draft"].boolean != false || release["prerelease"].boolean != false) continue
                val tag = release["tag_name"].text?.takeIf { it.startsWith("android-v") } ?: continue
                val version = AppReleaseVersion.parse(tag.removePrefix("android-v")) ?: continue
                if (version <= newest) continue
                val expected = "GGGateway-Android-v${version.text}.apk"
                if (release["assets"].items.any {
                    it["name"].text == expected && it["state"].text == "uploaded" && (it["size"].long ?: 0) > 0
                }) newest = version
            }
            return newest
        }

        private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancelCallOffMain(this) }
            enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isCancelled) {
                        response.close()
                    } else {
                        continuation.resume(response) { _, value, _ -> closeResponseOffMain(value) }
                    }
                }
            })
        }
    }
}

interface UpdatePreferenceStore {
    fun getAutoCheck(defaultValue: Boolean): Boolean
    fun setAutoCheck(enabled: Boolean)
    fun getLastCheckMillis(repository: String): Long
    fun setLastCheckMillis(repository: String, millis: Long)
    fun getCachedVersion(repository: String): String?
    fun setCachedVersion(repository: String, version: String)
    fun getSkippedVersion(repository: String): String?
    fun setSkippedVersion(repository: String, version: String)
    fun clear()
}

class ReleaseUpdateCoordinator(
    private val source: ReleaseUpdates?,
    val repositoryUrl: String? = source?.repositoryUrl,
    private val store: UpdatePreferenceStore,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val fetchLatest: suspend (ReleaseUpdates) -> String = { it.latestVersion() },
) {
    sealed interface Status {
        data object Idle : Status
        data object Checking : Status
        data object Current : Status
        data class Available(
            val version: String,
            val url: String,
            val skipped: Boolean,
            val checkFailed: Boolean = false,
        ) : Status
        data object Failed : Status
    }

    data class Prompt(val version: String, val installedVersion: String, val url: String)

    companion object {
        private const val CHECK_INTERVAL_MILLIS = 24 * 60 * 60 * 1000L
    }

    private var generation = 0L
    private var sessionIgnoredVersion: AppReleaseVersion? = null
    private val mutableAutoCheck = MutableStateFlow(store.getAutoCheck(defaultValue = true))
    private val mutablePrompt = MutableStateFlow<Prompt?>(null)
    private val mutableStatus = MutableStateFlow(
        source?.let { cachedVersion(it)?.let { cached -> statusFor(cached, it) } } ?: Status.Idle
    )

    val isEnabled: Boolean get() = source != null
    val installedVersionText: String? get() = source?.installedVersionText
    val autoCheckEnabled: StateFlow<Boolean> = mutableAutoCheck.asStateFlow()
    val activePrompt: StateFlow<Prompt?> = mutablePrompt.asStateFlow()
    val status: StateFlow<Status> = mutableStatus.asStateFlow()

    fun setAutoCheckEnabled(enabled: Boolean): Boolean {
        val previous = mutableAutoCheck.value
        if (previous == enabled) return false
        store.setAutoCheck(enabled)
        mutableAutoCheck.value = enabled
        return enabled
    }

    fun ignoreForSession(version: String) {
        val parsed = AppReleaseVersion.parse(version)
        if (parsed != null) {
            val existing = sessionIgnoredVersion
            if (existing == null || parsed > existing) {
                sessionIgnoredVersion = parsed
            }
        }
        if (mutablePrompt.value?.version == version) {
            mutablePrompt.value = null
        }
    }

    fun skip(version: String) {
        val source = source ?: return
        val parsed = AppReleaseVersion.parse(version) ?: return
        val existing = skippedVersion(source)
        if (existing == null || parsed > existing) {
            store.setSkippedVersion(source.repository, parsed.text)
        }
        if (mutablePrompt.value?.version == version) {
            mutablePrompt.value = null
        }
        val current = mutableStatus.value as? Status.Available
        val parsedCurrent = current?.version?.let(AppReleaseVersion::parse)
        if (parsedCurrent != null) {
            mutableStatus.value = statusFor(parsedCurrent, source, checkFailed = current.checkFailed)
        }
    }

    fun resetPreferences() {
        generation++
        store.clear()
        sessionIgnoredVersion = null
        mutableAutoCheck.value = true
        mutablePrompt.value = null
        mutableStatus.value = Status.Idle
    }

    suspend fun check(manual: Boolean = false) {
        val source = source ?: return
        val previous = mutableStatus.value
        if (previous == Status.Checking) return
        if (!manual && !mutableAutoCheck.value) return

        val now = nowMillis()
        val last = store.getLastCheckMillis(source.repository)
        if (!manual && last > 0L && now >= last && now - last < CHECK_INTERVAL_MILLIS) {
            presentCachedIfEligible(source)
            return
        }

        val requestGeneration = generation
        mutableStatus.value = Status.Checking
        store.setLastCheckMillis(source.repository, now)
        try {
            val latestText = fetchLatest(source)
            if (requestGeneration != generation) return
            val parsed = AppReleaseVersion.parse(latestText) ?: throw IOException("Invalid release version: $latestText")
            store.setCachedVersion(source.repository, parsed.text)
            mutableStatus.value = statusFor(parsed, source)
            presentIfEligible(parsed, source, manual)
        } catch (error: CancellationException) {
            if (requestGeneration == generation) {
                mutableStatus.value = previous
            }
            throw error
        } catch (_: Exception) {
            if (requestGeneration != generation) return
            if (previous is Status.Available) {
                mutableStatus.value = previous.copy(checkFailed = manual)
                if (!manual) presentCachedIfEligible(source)
            } else {
                mutableStatus.value = if (manual) Status.Failed else previous
            }
        }
    }

    private fun cachedVersion(source: ReleaseUpdates): AppReleaseVersion? =
        store.getCachedVersion(source.repository)?.let(AppReleaseVersion::parse)

    private fun skippedVersion(source: ReleaseUpdates): AppReleaseVersion? =
        store.getSkippedVersion(source.repository)?.let(AppReleaseVersion::parse)

    private fun isSkipped(version: AppReleaseVersion, source: ReleaseUpdates): Boolean {
        val skipped = skippedVersion(source) ?: return false
        return version <= skipped
    }

    private fun statusFor(
        version: AppReleaseVersion,
        source: ReleaseUpdates,
        checkFailed: Boolean = false,
    ): Status {
        if (version <= source.installedVersion) return Status.Current
        return Status.Available(
            version = version.text,
            url = source.releaseUrl(version.text),
            skipped = isSkipped(version, source),
            checkFailed = checkFailed,
        )
    }

    private fun presentCachedIfEligible(source: ReleaseUpdates) {
        val cached = cachedVersion(source) ?: return
        presentIfEligible(cached, source, manual = false)
    }

    private fun presentIfEligible(version: AppReleaseVersion, source: ReleaseUpdates, manual: Boolean) {
        if (version <= source.installedVersion) {
            mutablePrompt.value = null
            return
        }
        if (!manual && !mutableAutoCheck.value) return
        if (isSkipped(version, source)) return
        val ignored = sessionIgnoredVersion
        if (!manual && ignored != null && version <= ignored) return
        mutablePrompt.value = Prompt(
            version = version.text,
            installedVersion = source.installedVersionText,
            url = source.releaseUrl(version.text),
        )
    }
}
