@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.gggateway.gateway

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToJsonElement
import java.io.BufferedInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.Writer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.PriorityQueue
import java.util.UUID

object DiagnosticRedaction {
    private const val HEADERS = "authorization|proxy-authorization|cookie|set-cookie|x-api-key|x-goog-api-key|x-gg-tunnel-origin"
    private const val SENSITIVE_COOKIES =
        "SID(?:CC|TS|RTS)?|HSID|SSID|LSID|APISID|SAPISID|__Secure-(?:[13]P)?(?:APISID|SID(?:CC|TS|RTS)?)"
    private val patterns = listOf(
        Regex("""(?i)("(?:$HEADERS)"[ \t]*:[ \t]*")(?:[^"\\\r\n]|\\[^\r\n])*(?=")"""),
        Regex("""(?im)(?<![\w-])((?:$HEADERS)[ \t]*:[ \t]*)[^\r\n]+"""),
        Regex("""(?i)(?<![\w-])((?:$SENSITIVE_COOKIES)[ \t]*=[ \t]*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^;\s"',\]}]+)"""),
        Regex("""(?i)("name"\s*:\s*"(?:$SENSITIVE_COOKIES)"[^{}]{0,256}?"value"\s*:\s*")(?:[^"\\\r\n]|\\[^\r\n])*(?=")"""),
        Regex("""(?i)("name"\s*:\s*"(?:$SENSITIVE_COOKIES)"[^{}]{0,256}?"value"\s*:\s*")(?![^"\r\n]*")[^"\r\n]+"""),
        Regex("""(?i)(?<![\w-])((?:Bearer|SAPISID(?:[13]P)?HASH)[ \t]+)(?:<[^<>\s]+>|[A-Za-z0-9._~+/=-]+)"""),
        Regex("""(?i)([?&](?:amp;)?key=)[^&#\s"'<>\\\]}]+"""),
        Regex("""(?i)((?:--token|service\s+install)[ \t]+)(?:eyJ[A-Za-z0-9+/_-]{16,}={0,2})"""),
        Regex("""()(?<![A-Za-z0-9+/_-])eyJ(?:h|0|z)Ijoi[A-Za-z0-9+/_-]{24,}={0,2}(?![A-Za-z0-9+/_-])"""),
    )
    private val reverseJsonCookiePattern =
        Regex("""(?i)("value"\s*:\s*")(?:[^"\\\r\n]|\\[^\r\n])*("[^{}]{0,256}?"name"\s*:\s*"(?:$SENSITIVE_COOKIES)")""")
    private val cookieLikePattern = Regex(
        """(?i)(?:(?<![\w-])(?:$SENSITIVE_COOKIES)\s*=|"name"\s*:\s*"(?:$SENSITIVE_COOKIES)"|(?:^|\s)cookie\s*:\s*[^;\r\n]+=|"domain"\s*:\s*"[^"]*google\.com"|"expirationDate"\s*:|"httpOnly"\s*:\s*(?:true|false)|"sameSite"\s*:\s*"|(?:^|\s)\.?google\.com\s+(?:TRUE|FALSE)\s+/)""",
    )

    fun sanitize(text: String): String {
        val redacted = patterns.fold(text) { current, regex -> regex.replace(current) { "${it.groupValues[1]}<redacted>" } }
        return reverseJsonCookiePattern.replace(redacted) { "${it.groupValues[1]}<redacted>${it.groupValues[2]}" }
    }

    fun looksLikeCookie(text: String): Boolean = cookieLikePattern.containsMatchIn(text)

    fun sanitizeAccountLabel(text: String): String =
        text.replace(Regex("[\r\n\t]+"), " ").replace(Regex(" {2,}"), " ").trim().take(80)
}

private const val MEBIBYTE = 1024L * 1024
private val segmentPattern = Regex("([0-9]{4}-[0-9]{2}-[0-9]{2})-([0-9]{5})\\.jsonl")
private fun File.files() = listFiles()?.filter { it.isFile }.orEmpty()

internal fun atomicReplace(temp: File, destination: File) {
    try {
        Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: AtomicMoveNotSupportedException) {
        Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

private fun File.appendJsonLines(lines: Iterable<String>) {
    val buffer = java.io.ByteArrayOutputStream()
    for (line in lines) {
        buffer.write(line.toByteArray())
        buffer.write('\n'.code)
    }
    val payload = buffer.toByteArray()
    if (payload.isEmpty()) return
    RandomAccessFile(this, "rw").use { file ->
        val end = file.length()
        try {
            if (end > 0) {
                file.seek(end - 1)
                val needsNewline = file.read() != '\n'.code
                file.seek(end)
                if (needsNewline) file.write('\n'.code)
            }
            file.write(payload)
        } catch (error: IOException) {
            runCatching { file.setLength(end) }
            throw error
        }
    }
}

@Serializable(with = InvocationStatusSerializer::class)
enum class InvocationStatus(val label: String) { ACTIVE("进行中"), SUCCESS("成功"), ERROR("失败"), CANCELLED("已取消") }

internal object InvocationStatusSerializer :
    StoredEnumSerializer<InvocationStatus>("InvocationStatus", InvocationStatus.entries, InvocationStatus.ERROR)

@Serializable
data class InvocationEvent(val offsetMs: Long = 0, val title: String = "", val detail: String = "")

@Serializable
data class QuotaAttempt(
    val accountId: String = "",
    val upstreamModel: String = "",
    val accountLabel: String = "",
    val tier: AccountTier = AccountTier.UNKNOWN,
    val startedAt: Long? = null,
    val countedCall: Boolean = false,
    val tokens: Long = 0L,
    val hitRequestLimit: Boolean = false,
    val hitTokenLimit: Boolean = false,
)

@Serializable
data class InvocationRecord(
    val id: String = UUID.randomUUID().toString(),
    val startedAt: Long = System.currentTimeMillis(),
    val method: String = "POST",
    val path: String = "",
    val protocol: ApiProtocol = ApiProtocol.DEBUG,
    val model: String = "",
    val upstreamModel: String = "",
    val delivery: String = "非流式",
    val status: InvocationStatus = InvocationStatus.ERROR,
    val accountId: String? = null,
    val accountLabel: String = "",
    val tier: AccountTier = AccountTier.UNKNOWN,
    val httpStatus: Int? = null,
    val error: String? = null,
    val retryCount: Int = 0,
    val switchCount: Int = 0,
    val continued: Int = 0,
    val durationMs: Long? = null,
    val ttftMs: Long? = null,
    val signingMs: Long? = null,
    val generationStartMs: Long? = null,
    val generationStartTokens: Long? = null,
    val generationEndMs: Long? = null,
    val inputTokens: Long? = null,
    val toolInputTokens: Long = 0,
    val cacheTokens: Long = 0,
    val outputTokens: Long? = null,
    val thinkingTokens: Long = 0,
    val totalTokens: Long? = null,
    val finishReason: String? = null,
    val tools: List<String> = emptyList(),
    val toolCallCount: Int? = null,
    val groundingSources: Int = 0,
    val blocked: Boolean = false,
    val imageInput: Boolean = false,
    val captureId: String? = null,
    val thinking: String? = null,
    val quotaAttempts: List<QuotaAttempt>? = null,
    val events: List<InvocationEvent> = emptyList(),
    val clientFinishReason: String? = null,
    val errorStatus: String? = null,
) {
    val inputTotal: Long? get() = inputTokens?.let { Usage.count(it, toolInputTokens) }
    val outputTotal: Long? get() = outputTokens?.let { Usage.count(it, thinkingTokens) }
    val effectiveQuotaTokens: Long
        get() {
            val split = Usage.count(inputTotal ?: 0L, outputTotal ?: 0L)
            return maxOf(split, (totalTokens ?: 0L).coerceAtLeast(0L))
        }
    val latestActivityAt: Long
        get() = maxOf(startedAt, quotaAttempts?.maxOfOrNull { it.startedAt ?: startedAt } ?: startedAt)

    fun matchesScope(
        since: Long = Long.MIN_VALUE,
        untilExclusive: Long = Long.MAX_VALUE,
        targetAccountId: String? = null,
        targetCanonicalModel: String? = null,
    ): Boolean {
        fun modelMatches(raw: String): Boolean {
            if (targetCanonicalModel == null) return true
            return raw == targetCanonicalModel || Catalog.canonicalUpstreamModel(raw) == targetCanonicalModel
        }
        val rawModel = upstreamModel.ifBlank { model }
        val attempts = quotaAttempts
        if (!attempts.isNullOrEmpty()) {
            val direct = attempts.any { att ->
                val ts = att.startedAt ?: startedAt
                ts >= since && ts < untilExclusive &&
                    (targetAccountId == null || att.accountId == targetAccountId) &&
                    modelMatches(att.upstreamModel.ifBlank { rawModel })
            }
            if (direct) return true
            val finalAcc = accountId?.takeIf { it.isNotBlank() }
            if (finalAcc != null && attempts.none { it.accountId == finalAcc }) {
                val tailTs = latestActivityAt
                return tailTs >= since && tailTs < untilExclusive &&
                    (targetAccountId == null || finalAcc == targetAccountId) &&
                    modelMatches(rawModel)
            }
            return false
        }
        return startedAt >= since && startedAt < untilExclusive &&
            (targetAccountId == null || accountId == targetAccountId) &&
            modelMatches(rawModel)
    }
    val stream: Boolean get() = delivery != Delivery.ONE.label
    val today: Boolean get() = QuotaDay.key(Instant.ofEpochMilli(startedAt)) == QuotaDay.key()
    val tokensPerSecond: Double? get() = speedSample()?.let { (tokens, ms) -> tokens * 1_000.0 / ms }
    internal fun speedSample(): Pair<Long, Long>? {
        val total = outputTotal ?: return null
        if (status != InvocationStatus.SUCCESS || total <= 0) return null
        val startMs = generationStartMs
        val startTokens = generationStartTokens
        if (startMs != null && startTokens != null) {
            val endMs = generationEndMs ?: startMs
            if (startMs < 0 || endMs <= startMs || startTokens < 0 || total <= startTokens) return null
            val elapsed = endMs - startMs
            return if (elapsed >= 100) (total - startTokens) to elapsed else null
        }
        val first = ttftMs ?: return null
        val end = durationMs ?: return null
        if (!stream || first < 0 || end <= first) return null
        val elapsed = end - first
        return if (elapsed >= 100) total to elapsed else null
    }
}

data class InvocationCounts(val total: Int, val success: Int, val errors: Int, val active: Int, val averageSpeed: Double?) {
    companion object {
        fun calculate(records: List<InvocationRecord>): InvocationCounts {
            var elapsed = 0.0
            var generated = 0.0
            for (record in records) {
                val (tokens, duration) = record.speedSample() ?: continue
                elapsed += duration
                generated += tokens
            }
            return InvocationCounts(records.size, records.count { it.status == InvocationStatus.SUCCESS },
                records.count { it.status == InvocationStatus.ERROR }, records.count { it.status == InvocationStatus.ACTIVE },
                (generated * 1000.0 / elapsed).takeIf { elapsed > 0 })
        }
    }
}

data class HistoricalFilterOptions(
    val accountLabels: Map<String, String> = emptyMap(),
    val models: List<String> = emptyList(),
) {
    internal fun withNewestRecord(record: InvocationRecord): HistoricalFilterOptions {
        val nextLabels = LinkedHashMap(accountLabels)
        val nextModels = LinkedHashSet<String>(models.size + 4)
        record.upstreamModel.ifBlank { record.model }.takeIf(String::isNotBlank)?.let(nextModels::add)
        record.accountId?.takeIf(String::isNotBlank)?.let { id ->
            val label = record.accountLabel.trim()
            if (label.isNotEmpty()) nextLabels[id] = label else nextLabels.putIfAbsent(id, "历史账号")
        }
        record.quotaAttempts?.forEach { att ->
            if (att.accountId.isNotBlank()) {
                val label = att.accountLabel.trim()
                if (label.isNotEmpty()) nextLabels[att.accountId] = label else nextLabels.putIfAbsent(att.accountId, "历史账号")
            }
            att.upstreamModel.takeIf(String::isNotBlank)?.let(nextModels::add)
        }
        nextModels.addAll(models)
        return HistoricalFilterOptions(accountLabels = nextLabels, models = nextModels.toList())
    }
}

class InvocationStore(private val dir: File, private val config: () -> GatewayConfig) {
    companion object {
        const val STORAGE_LIMIT_MB = 100
    }

    private data class SegmentCache(
        val bytes: Long,
        val modified: Long,
        val summaries: List<InvocationRecord>,
    ) {
        val count: Int get() = summaries.size
    }

    private val lock = Any()
    private val memory = ArrayDeque<InvocationRecord>()
    private val checkedSegments = mutableMapOf<File, SegmentCache>()
    private val recentOrder = compareBy<InvocationRecord> { it.startedAt }.thenBy { it.id }
    private var diskRecent: List<InvocationRecord>? = null
    private var diskRecentLimit = 0
    private var cachedFilterOptions: HistoricalFilterOptions? = null
    private val recording = MutableStateFlow<Map<String, InvocationRecord>>(emptyMap())
    val visible = recording.asStateFlow()
    private val version = MutableStateFlow(0L)
    val revision = version.asStateFlow()
    private val storage = MutableStateFlow(0L)
    val savedBytes = storage.asStateFlow()
    private val storedCount = MutableStateFlow(0)
    val savedCount = storedCount.asStateFlow()

    fun publish(record: InvocationRecord) = recording.update { it + (record.id to record) }

    suspend fun finish(record: InvocationRecord) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val settings = config()
            val cutoff = QuotaDay.retentionStart(Instant.now(), settings.invocationDays)
            val cutoffTime = cutoff.toEpochMilli()
            var retainedRecord = record.latestActivityAt >= cutoffTime
            if (retainedRecord) memory.addFirst(record)
            val expiredInMemory = memory.removeAll { it.latestActivityAt < cutoffTime }
            var evictedInMemory = false
            while (memory.size > 2048) {
                memory.removeLast()
                evictedInMemory = true
            }
            if (!settings.retainInvocations && (expiredInMemory || evictedInMemory)) {
                cachedFilterOptions = null
            }
            recording.update { current ->
                val active = current.values.filter { it.status == InvocationStatus.ACTIVE && it.id != record.id }
                val completed = (listOf(record) + current.values.filter { it.status != InvocationStatus.ACTIVE && it.id != record.id })
                    .filter { it.latestActivityAt >= cutoffTime }.take(128)
                (active + completed).associateBy { it.id }
            }
            if (settings.retainInvocations) {
                runCatching {
                    val budgetBytes = settings.invocationLimitMB.coerceIn(1, 1024) * MEBIBYTE
                    if (retainedRecord) {
                        val line = gatewayJson.encodeToString(record)
                        if (line.toByteArray().size + 1L <= budgetBytes) {
                            appendEncoded(record, line)
                        } else {
                            retainedRecord = false
                            memory.removeAll { it.id == record.id }
                            recording.update { rows -> rows - record.id }
                        }
                    }
                    pruneDiskLocked(QuotaDay.key(cutoff))
                }
            }
            if (retainedRecord) {
                cachedFilterOptions = cachedFilterOptions?.withNewestRecord(record)
            }
            version.update { it + 1 }
        }
    }

    suspend fun query(since: Long, accountId: String? = null): List<InvocationRecord> =
        queryRange(since = since, untilExclusive = Long.MAX_VALUE, accountId = accountId)

    suspend fun queryRange(
        since: Long,
        untilExclusive: Long = Long.MAX_VALUE,
        accountId: String? = null,
    ): List<InvocationRecord> = withContext(Dispatchers.IO) {
        if (untilExclusive <= since) return@withContext emptyList()
        val context = currentCoroutineContext()
        synchronized(lock) {
            val startDay = QuotaDay.key(Instant.ofEpochMilli(since.coerceAtLeast(0L)))
            val found = linkedMapOf<String, InvocationRecord>()
            segments().asReversed().filter { seg ->
                seg.name.take(10) >= startDay
            }.forEach { segment ->
                val summaries = segmentCache(segment)?.summaries ?: return@forEach
                for (record in summaries) {
                    context.ensureActive()
                    if (record.matchesScope(since = since, untilExclusive = untilExclusive, targetAccountId = accountId)) {
                        found[record.id] = record
                    }
                }
            }
            for (record in memory + recording.value.values) {
                if (record.matchesScope(since = since, untilExclusive = untilExclusive, targetAccountId = accountId)) {
                    found[record.id] = record
                }
            }
            found.values.sortedByDescending { it.startedAt }
        }
    }

    suspend fun historicalFilterOptions(): HistoricalFilterOptions = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(lock) {
            cachedFilterOptions?.let { return@synchronized it }
            val labels = linkedMapOf<String, String>()
            val models = linkedSetOf<String>()
            fun collect(record: InvocationRecord) {
                record.accountId?.takeIf(String::isNotBlank)?.let { id ->
                    labels.putIfAbsent(id, record.accountLabel.ifBlank { "历史账号" })
                }
                record.upstreamModel.ifBlank { record.model }.takeIf(String::isNotBlank)?.let(models::add)
                record.quotaAttempts?.forEach { att ->
                    if (att.accountId.isNotBlank()) {
                        labels.putIfAbsent(att.accountId, att.accountLabel.ifBlank { "历史账号" })
                    }
                    att.upstreamModel.takeIf(String::isNotBlank)?.let(models::add)
                }
            }
            for (record in memory) {
                context.ensureActive()
                collect(record)
            }
            for (segment in segments().asReversed()) {
                val summaries = segmentCache(segment)?.summaries ?: continue
                for (record in summaries.asReversed()) {
                    context.ensureActive()
                    collect(record)
                }
            }
            HistoricalFilterOptions(accountLabels = labels, models = models.toList()).also {
                cachedFilterOptions = it
            }
        }
    }

    suspend fun prune(at: Instant = Instant.now()) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val cutoff = QuotaDay.retentionStart(at, config().invocationDays)
            val cutoffTime = cutoff.toEpochMilli()
            pruneDiskLocked(QuotaDay.key(cutoff))
            if (memory.removeAll { it.latestActivityAt < cutoffTime }) {
                cachedFilterOptions = null
            }
            recording.update { records -> records.filterValues { it.status == InvocationStatus.ACTIVE || it.latestActivityAt >= cutoffTime } }
            version.update { it + 1 }
        }
    }

    suspend fun clearCompleted() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val remaining = segments().filter { !it.delete() && it.exists() }
            memory.clear()
            checkedSegments.clear()
            diskRecent = null
            cachedFilterOptions = null
            storage.value = remaining.sumOf { it.length() }
            storedCount.value = remaining.sumOf { segmentCache(it)?.count ?: 0 }
            recording.update { rows -> rows.filterValues { it.status == InvocationStatus.ACTIVE } }
            version.update { it + 1 }
            if (remaining.isNotEmpty()) throw IOException("有部分调用记录无法删除。")
        }
    }

    suspend fun recent(limit: Int = 5): List<InvocationRecord> = withContext(Dispatchers.IO) {
        if (limit <= 0) return@withContext emptyList()
        synchronized(lock) {
            val saved = diskRecent?.takeIf { diskRecentLimit >= limit } ?: readRecent(limit).also {
                diskRecent = it
                diskRecentLimit = limit
            }
            (recording.value.values + memory + saved).distinctBy { it.id }.sortedWith(recentOrder.reversed()).take(limit)
        }
    }

    suspend fun detail(id: String): InvocationRecord? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            recording.value[id]?.let { return@synchronized it }
            memory.firstOrNull { it.id == id }?.let { return@synchronized it }
            val marker = "\"id\":\"$id\""
            for (segment in segments().asReversed()) {
                val record = segment.useLines { lines -> lines.filter { marker in it }.firstNotNullOfOrNull { line ->
                    readRecord(line)?.takeIf { it.id == id }
                } }
                if (record != null) return@synchronized record
            }
            null
        }
    }

    private fun segments() = dir.files().filter { segmentPattern.matches(it.name) }.sortedBy { it.name }

    private fun readRecord(line: String): InvocationRecord? =
        runCatching { gatewayJson.decodeFromString<InvocationRecord>(line) }.getOrNull()?.let {
            if (it.status == InvocationStatus.ACTIVE) it.copy(status = InvocationStatus.ERROR) else it
        }

    private fun readRecent(limit: Int): List<InvocationRecord> {
        val latest = PriorityQueue(recentOrder)
        for (file in segments().asReversed()) {
            val oldest = latest.peek()
            if (latest.size >= limit && oldest != null &&
                file.name.take(10) < QuotaDay.key(Instant.ofEpochMilli(oldest.startedAt))) break
            val summaries = segmentCache(file)?.summaries ?: continue
            for (record in summaries) {
                if (latest.any { it.id == record.id }) continue
                if (latest.size == limit) {
                    if (recentOrder.compare(record, latest.peek()) <= 0) continue
                    latest.remove()
                }
                latest.add(record)
            }
        }
        return latest.sortedWith(recentOrder.reversed())
    }

    private fun appendEncoded(record: InvocationRecord, encodedLine: String) {
        dir.mkdirs()
        val day = QuotaDay.key(Instant.ofEpochMilli(record.latestActivityAt))
        val existing = segments().lastOrNull { it.name.startsWith(day) }
        val segment = if (existing != null && existing.length() < MEBIBYTE) existing else {
            val number = existing?.name?.substringAfterLast('-')?.substringBefore('.')?.toIntOrNull() ?: 0
            dir.resolve("$day-${(number + 1).toString().padStart(5, '0')}.jsonl")
        }
        val previous = if (segment.exists()) segmentCache(segment) else SegmentCache(0L, 0L, emptyList())
        val summary = record.copy(events = emptyList())
        segment.appendJsonLines(listOf(encodedLine))
        if (previous != null) {
            checkedSegments[segment] = SegmentCache(segment.length(), segment.lastModified(), previous.summaries + summary)
        }
        diskRecent = diskRecent?.let { prevRecent ->
            (listOf(summary) + prevRecent.filterNot { it.id == record.id })
                .sortedWith(recentOrder.reversed()).take(diskRecentLimit)
        }
    }

    private fun segmentCache(segment: File): SegmentCache? {
        val size = segment.length()
        val modified = segment.lastModified()
        checkedSegments[segment]?.takeIf { it.bytes == size && it.modified == modified }?.let { return it }
        return runCatching {
            val summaries = segment.useLines { lines ->
                lines.mapNotNull { line -> readRecord(line)?.copy(events = emptyList()) }.toList()
            }
            SegmentCache(size, modified, summaries).also { checkedSegments[segment] = it }
        }.getOrNull()
    }

    private fun pruneDiskLocked(cutoffDay: String) {
        var budget = config().invocationLimitMB.coerceIn(1, 1024) * MEBIBYTE
        var retainedBytes = 0L
        var retainedCount = 0
        val needEvictedIds = memory.isNotEmpty() || recording.value.values.any { it.status != InvocationStatus.ACTIVE }
        val evictedIds = hashSetOf<String>()
        val segments = segments()
        checkedSegments.keys.retainAll(segments.toSet())
        for (segment in segments.asReversed()) {
            val size = segment.length()
            val expired = segment.name.take(10) < cutoffDay
            val stats = if (!expired && size > 0L && budget > 0L) segmentCache(segment) else null
            val corrupt = stats?.count == 0
            if (expired || size == 0L || corrupt || size > budget) {
                if (!expired && !corrupt && size > budget) budget = 0
                val cachedSummaries = if (needEvictedIds) {
                    (stats ?: checkedSegments[segment] ?: if (size > 0L) segmentCache(segment) else null)?.summaries
                } else {
                    null
                }
                if (segment.delete()) {
                    cachedSummaries?.forEach { evictedIds.add(it.id) }
                    checkedSegments.remove(segment)
                    diskRecent = null
                    cachedFilterOptions = null
                } else if (segment.exists()) {
                    retainedBytes += size
                    retainedCount += (stats ?: segmentCache(segment))?.count ?: 0
                    budget = (budget - size).coerceAtLeast(0)
                }
            } else {
                budget -= size
                retainedBytes += size
                retainedCount += stats?.count ?: 0
            }
        }
        if (evictedIds.isNotEmpty()) {
            memory.removeAll { it.id in evictedIds }
            recording.update { rows ->
                rows.filterValues { it.status == InvocationStatus.ACTIVE || it.id !in evictedIds }
            }
        }
        storage.value = retainedBytes
        storedCount.value = retainedCount
    }
}

@Serializable(with = LogLevelSerializer::class)
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

internal object LogLevelSerializer : StoredEnumSerializer<LogLevel>("LogLevel", LogLevel.entries, LogLevel.INFO)

@Serializable
data class RuntimeLog(
    val id: Long = 0,
    val timestamp: String = "",
    val level: LogLevel = LogLevel.INFO,
    val category: String = "",
    val message: String = "",
)

data class LogLaunch(val id: Long, val started: Instant)

class RuntimeLogStore internal constructor(
    private val dir: File,
    private val config: () -> GatewayConfig,
    scope: CoroutineScope,
    private val appendBatch: (File, List<String>) -> Unit,
) {
    constructor(dir: File, config: () -> GatewayConfig, scope: CoroutineScope) :
        this(dir, config, scope, { file, lines -> file.appendJsonLines(lines) })

    private companion object {
        const val STATS_FILE = "line-counts.tsv"
    }

    private data class LogSegmentStats(val bytes: Long, val modified: Long, val count: Long)
    private data class InterruptedLogAppend(val file: File, val initialSize: Long)

    private val lock = Any()
    private val liveLock = Any()
    private val clockStart = System.currentTimeMillis()
    private val logPattern = Regex("([0-9]+)-([0-9]+)\\.jsonl")
    private val segmentStats = mutableMapOf<String, LogSegmentStats>()
    private var interruptedAppend: InterruptedLogAppend? = null
    val launchId = files().mapNotNull { it.name.substringBefore('-').toLongOrNull() }.toHashSet().let { taken ->
        generateSequence(clockStart) { it + 1 }.first { it !in taken }
    }
    private var sequence = 0L
    private val pending = ArrayDeque<RuntimeLog>()
    private val writeRequests = Channel<Unit>(Channel.CONFLATED)
    private val entries = MutableStateFlow<List<RuntimeLog>>(emptyList())
    val latest = entries.asStateFlow()
    private val storage = MutableStateFlow(0L)
    val savedBytes = storage.asStateFlow()
    private val storedCount = MutableStateFlow(0L)
    val savedCount = storedCount.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            synchronized(lock) {
                loadStatsLocked()
                pruneLocked()
            }
            for (request in writeRequests) {
                delay(80)
                synchronized(lock) { runCatching { flushLocked() } }
            }
        }
    }

    fun log(category: String, message: String, level: LogLevel = LogLevel.INFO) {
        val sanitized = DiagnosticRedaction.sanitize(message.takeUtf16Safe(32_768)).takeUtf16Safe(8192)
        synchronized(liveLock) {
            val entry = RuntimeLog(++sequence, Instant.now().toString(), level, category.takeUtf16Safe(128), sanitized)
            entries.update { (it + entry).takeLast(600) }
            if (config().retainLogs) {
                if (pending.size == 2048) pending.removeFirst()
                pending.addLast(entry)
                writeRequests.trySend(Unit)
            }
        }
    }

    suspend fun launches(): List<LogLaunch> = withContext(Dispatchers.IO) {
        synchronized(lock) { files().mapNotNull { it.name.substringBefore('-').toLongOrNull() }.distinct().sortedDescending()
            .filterNot { it == launchId }.map { LogLaunch(it, Instant.ofEpochMilli(it)) } }
    }

    suspend fun page(launch: Long?, before: Long? = null, limit: Int = 600): List<RuntimeLog> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val target = launch ?: launchId
            val merged = linkedMapOf<Long, RuntimeLog>()
            if (target == launchId) {
                runCatching { flushLocked() }
                synchronized(liveLock) {
                    for (entry in pending + entries.value) {
                        if (before == null || entry.id < before) merged[entry.id] = entry
                    }
                }
            }
            for (file in files().asReversed().filter { it.name.startsWith("$target-") }) {
                if (merged.size >= limit) break
                file.useLines { lines -> lines.forEach { line ->
                    val entry = runCatching { gatewayJson.decodeFromString<RuntimeLog>(line) }.getOrNull()
                    if (entry != null && (before == null || entry.id < before)) merged.putIfAbsent(entry.id, entry)
                } }
            }
            merged.values.sortedByDescending { it.id }.take(limit)
        }
    }

    suspend fun visit(launch: Long?, accept: (RuntimeLog) -> Boolean): Boolean = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        synchronized(lock) {
            val target = launch ?: launchId
            val recent = if (target == launchId) {
                runCatching { flushLocked() }
                synchronized(liveLock) { (entries.value + pending).distinctBy { it.id }.sortedBy { it.id } }
            } else emptyList()
            var position = 0
            var lastId: Long? = null
            fun deliver(entry: RuntimeLog): Boolean {
                context.ensureActive()
                if (lastId?.let { entry.id <= it } == true) return true
                lastId = entry.id
                return accept(entry)
            }
            for (file in files().filter { it.name.startsWith("$target-") }) {
                val rows = file.useLines { lines ->
                    lines.mapNotNull { line ->
                        context.ensureActive()
                        runCatching { gatewayJson.decodeFromString<RuntimeLog>(line) }.getOrNull()
                    }.sortedBy { it.id }.toList()
                }
                for (row in rows) {
                    while (position < recent.size && recent[position].id <= row.id) {
                        if (!deliver(recent[position++])) return@synchronized false
                    }
                    if (!deliver(row)) return@synchronized false
                }
            }
            while (position < recent.size) {
                if (!deliver(recent[position++])) return@synchronized false
            }
            true
        }
    }

    suspend fun clear(launch: Long? = null, all: Boolean = false) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val target = launch ?: launchId
            if (all || target == launchId) synchronized(liveLock) {
                pending.clear()
                entries.value = emptyList()
            }
            for (file in files()) {
                if ((all || file.name.startsWith("$target-")) && file.delete()) {
                    segmentStats.remove(file.name)
                }
            }
            if (all) dir.resolve(STATS_FILE).delete()
            val remaining = files()
            storage.value = remaining.sumOf { it.length() }
            storedCount.value = remaining.sumOf { countForLocked(it) }
            saveStatsLocked()
        }
    }

    suspend fun prune() = withContext(Dispatchers.IO) { synchronized(lock) { pruneLocked() } }

    private fun files() = dir.files().filter { logPattern.matches(it.name) }.sortedWith(compareBy(
        { it.name.substringBefore('-').toLongOrNull() ?: 0 },
        { it.name.substringAfter('-').substringBefore('.').toLongOrNull() ?: 0 },
    ))

    private fun flushLocked() {
        if (!config().retainLogs) {
            synchronized(liveLock) { pending.clear() }
            return
        }
        recoverInterruptedAppend()
        val through = synchronized(liveLock) { pending.lastOrNull()?.id } ?: return
        while (true) {
            val batch = synchronized(liveLock) { pending.asSequence().takeWhile { it.id <= through }.take(64).toList() }
            if (batch.isEmpty()) break
            append(batch)
            synchronized(liveLock) {
                while (pending.firstOrNull()?.id?.let { it <= batch.last().id } == true) pending.removeFirst()
            }
        }
        pruneLocked()
    }

    private fun recoverInterruptedAppend() {
        val interrupted = interruptedAppend ?: return
        try {
            Files.newByteChannel(interrupted.file.toPath(), StandardOpenOption.WRITE).use { channel ->
                channel.truncate(interrupted.initialSize)
            }
        } catch (_: NoSuchFileException) {
            // Pruning or clearing removed the interrupted segment.
        }
        segmentStats.remove(interrupted.file.name)
        interruptedAppend = null
    }

    private fun append(records: List<RuntimeLog>) {
        if (records.isEmpty()) return
        dir.mkdirs()
        val last = files().lastOrNull { it.name.startsWith("$launchId-") }
        val rolling = last == null || last.length() >= (MEBIBYTE / 4)
        val next = if (rolling) {
            dir.resolve("$launchId-${records.first().id.toString().padStart(12, '0')}.jsonl")
        } else last!!
        val initialSize = next.length()
        val existed = next.exists()
        val hadFreshStats = !existed || hasFreshStatsLocked(next, initialSize)
        val prevCount = if (existed && hadFreshStats) countForLocked(next) else 0L
        val previousModification = next.lastModified()
        val lines = records.map { gatewayJson.encodeToString(it) }
        try {
            appendBatch(next, lines)
        } catch (error: IOException) {
            // Recover this segment before retrying the pending batch or rolling to another file.
            interruptedAppend = InterruptedLogAppend(next, initialSize)
            throw error
        }
        val latest = maxOf(previousModification, clockStart)
        if (next.lastModified() < latest) next.setLastModified(latest)
        val newCount = if (hadFreshStats) {
            prevCount + records.mapTo(HashSet()) { it.id }.size
        } else {
            runCatching { countLines(next) }.getOrDefault(0L)
        }
        segmentStats[next.name] = LogSegmentStats(next.length(), next.lastModified(), newCount)
        if (rolling && last != null) saveStatsLocked()
    }

    private fun pruneLocked() {
        val settings = config()
        val cutoff = System.currentTimeMillis() - settings.logDays * 86_400_000L
        val budget = settings.logLimitMB * MEBIBYTE
        var remaining = budget
        var bytes = 0L
        var count = 0L
        var statsDirty = false
        val allFiles = files()
        if (segmentStats.keys.retainAll(allFiles.mapTo(HashSet()) { it.name })) {
            statsDirty = true
        }
        val (current, archives) = allFiles.asReversed().partition { it.name.startsWith("$launchId-") }
        for (segment in current + archives) {
            val size = segment.length()
            val recent = size > 0 && segment.lastModified() >= cutoff
            if (recent && size <= remaining) {
                remaining -= size
                bytes += size
                val hadCached = hasFreshStatsLocked(segment, size)
                count += countForLocked(segment)
                if (!hadCached) statsDirty = true
            } else {
                if (recent && size <= budget) remaining = 0
                if (!segment.delete() && segment.exists()) {
                    val retained = segment.length()
                    remaining = (remaining - retained).coerceAtLeast(0)
                    bytes += retained
                    count += countForLocked(segment)
                } else {
                    if (segmentStats.remove(segment.name) != null) statsDirty = true
                }
            }
        }
        if (statsDirty) saveStatsLocked()
        storage.value = bytes
        storedCount.value = count
    }

    private fun hasFreshStatsLocked(segment: File, size: Long): Boolean {
        val cached = segmentStats[segment.name] ?: return false
        return cached.bytes == size && cached.modified == segment.lastModified()
    }

    private fun countForLocked(segment: File): Long {
        val size = segment.length()
        val modified = segment.lastModified()
        segmentStats[segment.name]?.takeIf { it.bytes == size && it.modified == modified }?.let { return it.count }
        val counted = runCatching { countLines(segment) }.getOrDefault(0L)
        segmentStats[segment.name] = LogSegmentStats(size, modified, counted)
        return counted
    }

    private fun loadStatsLocked() {
        val index = dir.resolve(STATS_FILE)
        if (!index.isFile) return
        runCatching {
            index.useLines { lines ->
                for (line in lines) {
                    val cols = line.split('\t')
                    if (cols.size != 3) continue
                    val bytes = cols[1].toLongOrNull() ?: continue
                    val modified = cols[2].substringBefore(':').toLongOrNull() ?: continue
                    val count = cols[2].substringAfter(':', "").toLongOrNull() ?: continue
                    segmentStats[cols[0]] = LogSegmentStats(bytes, modified, count)
                }
            }
        }
    }

    private fun saveStatsLocked() {
        val index = dir.resolve(STATS_FILE)
        if (segmentStats.isEmpty()) {
            index.delete()
            return
        }
        runCatching {
            dir.mkdirs()
            val temp = dir.resolve("$STATS_FILE.tmp")
            try {
                temp.bufferedWriter().use { out ->
                    for ((name, stats) in segmentStats) {
                        out.write("$name\t${stats.bytes}\t${stats.modified}:${stats.count}\n")
                    }
                }
                atomicReplace(temp, index)
            } finally {
                temp.delete()
            }
        }
    }

    private fun countLines(file: File): Long {
        val ids = HashSet<Long>()
        file.useLines { lines ->
            for (line in lines) {
                if (line.isBlank()) continue
                val entry = runCatching { gatewayJson.decodeFromString<RuntimeLog>(line) }.getOrNull() ?: continue
                ids.add(entry.id)
            }
        }
        return ids.size.toLong()
    }
}

@Serializable(with = CaptureCategorySerializer::class)
enum class CaptureCategory(val label: String, internal val diskName: String) {
    CHAT("对话请求", "chat"), CONTROL("其他请求", "control")
}

internal object CaptureCategorySerializer :
    StoredEnumSerializer<CaptureCategory>("CaptureCategory", CaptureCategory.entries, CaptureCategory.CONTROL, CaptureCategory::diskName)

@Serializable
data class CaptureSummary(
    val id: String = "",
    @SerialName("invocationID") val invocationId: String? = null,
    val createdAt: String = "",
    val category: CaptureCategory = CaptureCategory.CONTROL,
    val method: String = "",
    val clientPath: String = "",
    val protocolKind: String = "",
    val model: String = "",
    val accountLabel: String = "",
    val stream: Boolean = false,
    val httpStatus: Int = 0,
    val durationMs: Long = 0,
    val byteSize: Long = 0,
    val errorMessage: String? = null,
)

@Serializable
data class CaptureRound(val number: Int = 1, val wireBody: String = "", val rawResponse: String = "")

@Serializable
data class CapturedTraffic(
    val summary: CaptureSummary = CaptureSummary(),
    val clientRequestHeaders: String = "",
    val clientRequestBody: String = "",
    val upstreamWireBody: String = "",
    val upstreamRawResponse: String = "",
    val upstreamRounds: List<CaptureRound> = emptyList(),
    val upstreamChunks: List<String> = emptyList(),
    val upstreamMergedResponse: String = "",
    val clientRawResponse: String = "",
    val clientChunks: List<String> = emptyList(),
    val clientMergedResponse: String = "",
)

class RawTrafficStore(private val dir: File, private val config: () -> GatewayConfig) {
    private val lock = Any()
    private val newestFirst = compareByDescending<CaptureSummary> { Instant.parse(it.createdAt) }.thenByDescending { it.id }
    private val records = MutableStateFlow<List<CaptureSummary>>(emptyList())
    val summaries = records.asStateFlow()

    suspend fun load() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            dir.mkdirs()
            val files = dir.files()
            val summaries = files.filter { it.extension == "json" }.mapNotNull { source ->
                val id = source.nameWithoutExtension
                if (file(id) == null) return@mapNotNull null
                val sidecar = dir.resolve("$id.summary")
                val indexed = readSummary(sidecar)?.takeIf {
                    it.id == id && it.byteSize == source.length() && sidecar.lastModified() >= source.lastModified()
                }
                val summary = indexed ?: extractSummary(source)?.takeIf { it.id.isEmpty() || it.id == id } ?: CaptureSummary()
                normalize(summary, id, source).also {
                    if (indexed == null) runCatching { writeSummary(it) }
                }
            }
            for (source in files) {
                if (source.extension in setOf("tmp", "request") ||
                    source.extension == "summary" && file(source.nameWithoutExtension)?.isFile != true) source.delete()
            }
            records.value = summaries.sortedWith(newestFirst)
            pruneLocked()
        }
    }

    internal suspend fun stageRequest(id: String, body: InputStream) = withContext(Dispatchers.IO) {
        val staged = requireNotNull(stagedRequest(id))
        dir.mkdirs()
        try {
            staged.outputStream().use { body.copyTo(it) }
        } catch (error: IOException) {
            staged.delete()
            throw error
        }
        Unit
    }

    suspend fun save(entry: CapturedTraffic): String? = save(entry, null)

    internal suspend fun saveStaged(entry: CapturedTraffic): String? = save(entry, stagedRequest(entry.summary.id))

    private suspend fun save(entry: CapturedTraffic, staged: File?): String? = withContext(Dispatchers.IO) {
        try {
            synchronized(lock) {
                val settings = config()
                if (!settings.saveCaptures) return@synchronized null
                val budget = settings.captureLimitMB * MEBIBYTE
                if ((staged?.length() ?: 0) > budget) return@synchronized null
                val detail = file(entry.summary.id) ?: return@synchronized null
                dir.mkdirs()
                val temp = dir.resolve("${entry.summary.id}.tmp")
                try {
                    val initialSummary = normalize(entry.summary, entry.summary.id, temp, fallback = Instant.now())
                    val json = gatewayJson.encodeToJsonElement(entry.copy(summary = initialSummary))
                    CaptureQuotaStream(temp.outputStream(), budget).bufferedWriter().use { output ->
                        staged?.takeIf { it.isFile }?.bufferedReader().use { body ->
                            writeCaptureJson(json, { output.write(it) }, requestBody = body)
                        }
                    }
                    val bytes = temp.length()
                    val summary = initialSummary.copy(byteSize = bytes)
                    atomicReplace(temp, detail)
                    runCatching { writeSummary(summary) }
                    records.value = (listOf(summary) + records.value.filterNot { it.id == summary.id }).sortedWith(newestFirst)
                    pruneLocked()
                    summary.id.takeIf { detail.isFile }
                } catch (_: IOException) {
                    null
                } finally {
                    temp.delete()
                }
            }
        } finally {
            staged?.delete()
        }
    }

    suspend fun detail(id: String): CapturedTraffic? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val source = file(id)?.takeIf { it.isFile } ?: return@synchronized null
            runCatching { source.inputStream().buffered().use { gatewayJson.decodeFromStream<CapturedTraffic>(it) } }.getOrNull()
                ?.let { it.copy(summary = normalize(it.summary, id, source)) }
        }
    }

    suspend fun preview(id: String): CapturePreview? = withContext(Dispatchers.IO) {
        val source = file(id) ?: return@withContext null
        val context = currentCoroutineContext()
        runCatching { source.inputStream().use { it.readPreview(context::ensureActive) } }.getOrNull()?.let {
            it.copy(traffic = it.traffic.copy(summary = normalize(it.traffic.summary, id, source)))
        }
    }

    suspend fun exportClientRequest(id: String, headers: String, destination: () -> Writer): Boolean = withContext(Dispatchers.IO) {
        val source = file(id) ?: return@withContext false
        val input = try { source.inputStream() } catch (_: FileNotFoundException) { return@withContext false }
        val context = currentCoroutineContext()
        input.use {
            val body = it.openClientRequestBody(context::ensureActive)
            val first = body?.read() ?: -1
            if (headers.isBlank() && first < 0) return@withContext false
            destination().use { output ->
                if (headers.isNotBlank()) {
                    output.write(headers)
                    if (first >= 0) output.write("\n\n")
                }
                if (first >= 0) {
                    output.write(first)
                    requireNotNull(body).copyTo(output)
                }
            }
        }
        true
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            dir.files().filter { it.extension in setOf("json", "summary", "tmp") }.forEach { it.delete() }
            records.value = emptyList()
        }
    }

    suspend fun prune() = withContext(Dispatchers.IO) { synchronized(lock) { pruneLocked() } }

    private fun file(id: String): File? = id.takeIf { it.length == 36 && runCatching { UUID.fromString(it).toString() == it }.getOrDefault(false) }
        ?.let { dir.resolve("$it.json") }

    private fun stagedRequest(id: String): File? = file(id)?.resolveSibling("$id.request")

    private fun normalize(summary: CaptureSummary, id: String, source: File,
        fallback: Instant = Instant.ofEpochMilli(source.lastModified())): CaptureSummary {
        val timestamp = runCatching { Instant.parse(summary.createdAt) }.getOrDefault(fallback)
        val error = summary.errorMessage?.let(DiagnosticRedaction::sanitize)?.takeUtf16Safe(2048)
        return summary.copy(id = id, createdAt = timestamp.toString(), byteSize = source.length(), errorMessage = error)
    }

    private fun readSummary(source: File): CaptureSummary? = if (source.length() in 1..65_536) {
        runCatching { gatewayJson.decodeFromString<CaptureSummary>(source.readText()) }.getOrNull()
    } else null

    private fun writeSummary(summary: CaptureSummary) {
        val temp = dir.resolve("${summary.id}.summary.tmp")
        try {
            temp.writeText(gatewayJson.encodeToString(summary))
            atomicReplace(temp, dir.resolve("${summary.id}.summary"))
        } finally {
            temp.delete()
        }
    }

    private val summaryPrefix = Regex("""^\s*\{\s*"summary"\s*:\s*(?=\{)""")

    private fun extractSummary(source: File): CaptureSummary? = runCatching {
        source.inputStream().buffered().use(::readSummaryPrefix)
    }.getOrNull()

    // Captures start with a summary object. Leave the stream at the first byte of the remaining fields.
    private fun readSummaryPrefix(source: BufferedInputStream): CaptureSummary? {
        val buffer = ByteArray(65_536)
        source.mark(buffer.size)
        val length = source.read(buffer)
        if (length <= 0) return null
        val prefix = String(buffer, 0, length, Charsets.ISO_8859_1)
        val start = summaryPrefix.find(prefix)?.range?.last?.plus(1) ?: return null
        var depth = 0
        var quoted = false
        var escaped = false
        for (index in start until prefix.length) {
            val char = prefix[index]
            if (quoted) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '"') quoted = false
            } else when (char) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> if (--depth == 0) {
                    val summary = gatewayJson.decodeFromString<CaptureSummary>(String(buffer, start, index + 1 - start, Charsets.UTF_8))
                    source.reset()
                    source.skip(index + 1L)
                    return summary
                }
            }
        }
        return null
    }

    private fun delete(id: String): Boolean {
        val detail = file(id) ?: return false
        if (detail.exists() && !detail.delete()) return false
        dir.resolve("$id.summary").delete()
        return true
    }

    private fun pruneLocked() {
        val settings = config()
        val cutoff = Instant.now().minusSeconds(settings.captureHours * 3600L)
        val budget = settings.captureLimitMB * MEBIBYTE
        var remaining = budget
        val next = records.value.filter { entry ->
            val current = Instant.parse(entry.createdAt) >= cutoff
            if (current && entry.byteSize <= remaining) {
                remaining -= entry.byteSize
                true
            } else {
                // A file too large for the entire quota cannot have disqualified any of its neighbours.
                if (current && entry.byteSize <= budget) remaining = 0
                if (delete(entry.id)) false
                else {
                    remaining = (remaining - entry.byteSize).coerceAtLeast(0)
                    true
                }
            }
        }
        if (next != records.value) records.value = next
    }
}

private class CaptureQuotaStream(output: OutputStream, private var remaining: Long) : FilterOutputStream(output) {
    override fun write(byte: Int) {
        reserve(1)
        out.write(byte)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        reserve(length)
        out.write(bytes, offset, length)
    }

    private fun reserve(length: Int) {
        if (length > remaining) throw IOException("Capture exceeds storage quota")
        remaining -= length
    }
}
