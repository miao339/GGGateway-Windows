package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.io.Reader
import java.util.Locale

internal class InvocationTrace(
    private val store: InvocationStore,
    initial: InvocationRecord,
    private val clockMs: () -> Long = defaultClock(),
) {
    internal var wallClockMs: () -> Long = System::currentTimeMillis
    private var lastPublished = 0L
    private val protocol = initial.protocol
    private var clientFinishReason: String? = null
    private var errorStatus: String? = null
    private val seenToolCallIds = HashSet<String>()
    private val seenGroundingUrls = HashSet<String>()
    var record = initial
        private set
    val durationMs: Long get() = clockMs()

    init { event("收到请求") }

    companion object {
        private fun defaultClock(): () -> Long {
            val started = System.nanoTime()
            return { (System.nanoTime() - started) / 1_000_000L }
        }
    }

    fun update(change: (InvocationRecord) -> InvocationRecord) {
        record = change(record)
        lastPublished = durationMs
        store.publish(record)
    }

    fun event(title: String, detail: String = "") = update { current ->
        current.copy(events = (current.events + InvocationEvent(durationMs, title,
            DiagnosticRedaction.sanitize(detail).takeUtf16Safe(512))).takeLast(128))
    }

    fun enableQuotaTracking() {
        if (record.quotaAttempts == null) {
            update { it.copy(quotaAttempts = emptyList()) }
        }
    }

    fun recordUpstreamCallAccepted(
        accountId: String,
        upstreamModel: String,
        accountLabel: String = "",
        tier: AccountTier = AccountTier.UNKNOWN,
    ) {
        val now = wallClockMs()
        update { current ->
            val list = current.quotaAttempts.orEmpty().toMutableList()
            val resolvedLabel = accountLabel.ifEmpty { if (current.accountId == accountId) current.accountLabel else "" }
            val resolvedTier = if (tier != AccountTier.UNKNOWN) tier else if (current.accountId == accountId) current.tier else AccountTier.UNKNOWN
            val idx = list.indexOfLast { it.accountId == accountId && it.upstreamModel == upstreamModel && it.countedCall }
            val stubIdx = list.indexOfLast {
                it.accountId == accountId && (it.upstreamModel == upstreamModel || it.upstreamModel.isEmpty()) &&
                    !it.countedCall && !it.hitRequestLimit && !it.hitTokenLimit
            }
            when {
                idx >= 0 -> {
                    val prev = list[idx]
                    list[idx] = prev.copy(
                        startedAt = prev.startedAt ?: now,
                        accountLabel = prev.accountLabel.ifEmpty { resolvedLabel },
                        tier = if (prev.tier != AccountTier.UNKNOWN) prev.tier else resolvedTier,
                    )
                }
                stubIdx >= 0 -> {
                    val prev = list[stubIdx]
                    list[stubIdx] = prev.copy(
                        upstreamModel = upstreamModel,
                        startedAt = now,
                        countedCall = true,
                        accountLabel = resolvedLabel.ifEmpty { prev.accountLabel },
                        tier = if (resolvedTier != AccountTier.UNKNOWN) resolvedTier else prev.tier,
                    )
                }
                else -> {
                    list += QuotaAttempt(
                        accountId = accountId,
                        upstreamModel = upstreamModel,
                        accountLabel = resolvedLabel,
                        tier = resolvedTier,
                        startedAt = now,
                        countedCall = true,
                    )
                }
            }
            current.copy(quotaAttempts = list)
        }
    }

    fun recordDailyQuotaHit(
        accountId: String,
        upstreamModel: String,
        hitRequests: Boolean,
        hitTokens: Boolean,
        accountLabel: String = "",
        tier: AccountTier = AccountTier.UNKNOWN,
    ) {
        if (!hitRequests && !hitTokens) return
        val now = wallClockMs()
        update { current ->
            val list = current.quotaAttempts.orEmpty().toMutableList()
            val resolvedLabel = accountLabel.ifEmpty { if (current.accountId == accountId) current.accountLabel else "" }
            val resolvedTier = if (tier != AccountTier.UNKNOWN) tier else if (current.accountId == accountId) current.tier else AccountTier.UNKNOWN
            val idx = list.indexOfLast {
                it.accountId == accountId && (it.upstreamModel == upstreamModel || it.upstreamModel.isEmpty()) && !it.countedCall
            }
            if (idx >= 0) {
                val prev = list[idx]
                list[idx] = prev.copy(
                    upstreamModel = upstreamModel,
                    startedAt = now,
                    accountLabel = resolvedLabel.ifEmpty { prev.accountLabel },
                    tier = if (resolvedTier != AccountTier.UNKNOWN) resolvedTier else prev.tier,
                    hitRequestLimit = prev.hitRequestLimit || hitRequests,
                    hitTokenLimit = prev.hitTokenLimit || hitTokens,
                )
            } else {
                list += QuotaAttempt(
                    accountId = accountId,
                    upstreamModel = upstreamModel,
                    accountLabel = resolvedLabel,
                    tier = resolvedTier,
                    startedAt = now,
                    countedCall = false,
                    tokens = 0L,
                    hitRequestLimit = hitRequests,
                    hitTokenLimit = hitTokens,
                )
            }
            current.copy(quotaAttempts = list)
        }
    }

    fun select(account: Account, strategy: RoutingStrategy) {
        val now = wallClockMs()
        val switched = record.accountId != null && record.accountId != account.id
        update { current ->
            val attempts = current.quotaAttempts
            val nextAttempts = if (attempts != null) {
                val modelName = current.upstreamModel.ifBlank { current.model }
                val hasPendingStub = attempts.lastOrNull()?.let {
                    it.accountId == account.id && !it.countedCall && !it.hitRequestLimit && !it.hitTokenLimit
                } == true
                if (hasPendingStub) attempts else attempts + QuotaAttempt(
                    accountId = account.id,
                    upstreamModel = modelName,
                    accountLabel = account.label,
                    tier = account.tier,
                    startedAt = now,
                    countedCall = false,
                )
            } else null
            current.copy(
                accountId = account.id,
                accountLabel = account.label,
                tier = account.tier,
                switchCount = current.switchCount + if (switched) 1 else 0,
                quotaAttempts = nextAttempts,
            )
        }
        event(if (switched) "切换账号" else "选中账号", "${strategy.label} · ${account.label}")
    }

    fun retry(reason: String) {
        update { it.copy(retryCount = it.retryCount + 1) }
        event("重试", reason)
    }

    fun continued(number: Int, ceiling: Long) {
        if (record.continued >= number - 1) return
        update { it.copy(continued = number - 1) }
        event("长输出续写", "第 $number 轮 · 输出上限 $ceiling tokens")
    }

    fun signed(duration: Long) {
        update { it.copy(signingMs = (it.signingMs ?: 0) + duration) }
        val formatted = if (duration < 1_000L) "$duration ms" else String.format(Locale.ROOT, "%.2f s", duration / 1000.0)
        event("签名完成", formatted)
    }

    fun observe(chunk: GenerationChunk) {
        val hasRenderablePart = chunk.parts.any { part ->
            !part["text"].text.isNullOrEmpty() ||
                part["inlineData"].present != null ||
                part["fileData"].present != null ||
                part["executableCode"].present != null ||
                part["codeExecutionResult"].present != null ||
                !part["functionCall"]["name"].text?.trim().isNullOrEmpty()
        }
        if (record.ttftMs == null && (!record.stream || hasRenderablePart)) {
            firstContent(if (record.stream) "收到首包" else "收到上游首段响应")
        }
        var addedTools = 0
        val newToolNames = mutableListOf<String>()
        for (part in chunk.parts) {
            val fn = part["functionCall"]
            val rawName = fn["name"].text?.trim()?.takeIf(String::isNotEmpty) ?: continue
            val callId = fn["id"].text?.trim().orEmpty()
            if (callId.isNotEmpty()) {
                if (seenToolCallIds.size >= 256 || !seenToolCallIds.add(callId.takeUtf16Safe(256))) continue
            }
            addedTools++
            val safeName = DiagnosticRedaction.sanitize(rawName).takeUtf16Safe(128)
            newToolNames += safeName
        }
        val previousGroundingCount = seenGroundingUrls.size
        if (chunk.grounding != null && seenGroundingUrls.size < 256) {
            for (raw in chunk.grounding.at(1).items) {
                val uri = raw[0][0].text?.trim()?.takeIf(String::isNotEmpty) ?: continue
                seenGroundingUrls.add(uri.takeUtf16Safe(2_048))
                if (seenGroundingUrls.size >= 256) break
            }
        }
        val usage = chunk.usage
        val previousGenerated = record.outputTotal ?: 0L
        val nextOutput = usage?.let { maxOf(record.outputTokens ?: 0L, it.output) } ?: record.outputTokens
        val nextThinking = usage?.let { maxOf(record.thinkingTokens, it.thoughts) } ?: record.thinkingTokens
        val nextGenerated = nextOutput?.let { Usage.count(it, nextThinking) } ?: 0L
        var startMs = record.generationStartMs
        var startTokens = record.generationStartTokens
        var endMs = record.generationEndMs
        if (usage != null && nextGenerated > 0L) {
            val nowMs = durationMs
            if (startMs == null) {
                startMs = nowMs
                startTokens = nextGenerated
                endMs = nowMs
            } else if (nextGenerated > previousGenerated) {
                endMs = nowMs
            }
        }
        val nextToolCount = if (addedTools > 0) (record.toolCallCount ?: 0) + addedTools else record.toolCallCount
        record = record.copy(finishReason = chunk.finish ?: record.finishReason,
            blocked = record.blocked || chunk.promptBlocked || isSafetyFinish(chunk.finish),
            tools = (record.tools + newToolNames).distinct().take(32),
            toolCallCount = nextToolCount,
            groundingSources = maxOf(record.groundingSources, seenGroundingUrls.size),
            inputTokens = usage?.let { maxOf(record.inputTokens ?: 0L, it.input) } ?: record.inputTokens,
            toolInputTokens = usage?.let { maxOf(record.toolInputTokens, it.tools) } ?: record.toolInputTokens,
            cacheTokens = usage?.let { maxOf(record.cacheTokens, it.cached) } ?: record.cacheTokens,
            outputTokens = nextOutput,
            thinkingTokens = nextThinking,
            totalTokens = usage?.let { maxOf(record.totalTokens ?: 0L, it.total) } ?: record.totalTokens,
            generationStartMs = startMs,
            generationStartTokens = startTokens,
            generationEndMs = endMs).let { updated ->
            val attempts = updated.quotaAttempts
            val accId = updated.accountId
            if (attempts != null && accId != null) {
                val idx = attempts.indexOfLast { it.countedCall && it.accountId == accId }
                if (idx >= 0) {
                    val copyList = attempts.toMutableList()
                    copyList[idx] = copyList[idx].copy(tokens = updated.effectiveQuotaTokens)
                    updated.copy(quotaAttempts = copyList)
                } else updated
            } else updated
        }
        for (name in newToolNames) {
            event("工具调用", name)
        }
        if (previousGroundingCount == 0 && seenGroundingUrls.isNotEmpty()) {
            event("搜索来源", "收到搜索来源")
        }
        if (durationMs - lastPublished > 250) update { it }
    }

    fun returningBufferedResponse() {
        if (!record.stream) firstContent("收到上游首段响应")
    }

    fun observeClientResponse(body: JsonElement) {
        val finish = when (protocol) {
            ApiProtocol.GEMINI -> body["candidates"][0]["finishReason"].text ?: body["promptFeedback"]["blockReason"].text
            else -> body["choices"][0]["finish_reason"].text
        }
        val error = body["error"]
        val kind = error["status"].text ?: error["type"].text
        finish?.takeIf(String::isNotBlank)?.let { clientFinishReason = DiagnosticRedaction.sanitize(it).takeUtf16Safe(128) }
        kind?.takeIf(String::isNotBlank)?.let { errorStatus = DiagnosticRedaction.sanitize(it).takeUtf16Safe(128) }
    }

    private fun firstContent(title: String = "收到首包") {
        if (record.ttftMs != null) return
        update { it.copy(ttftMs = durationMs) }
        event(title)
    }

    suspend fun finish(status: InvocationStatus, httpStatus: Int, error: String?, captureId: String?, grounding: Int) {
        val label = when (status) {
            InvocationStatus.SUCCESS -> "请求完成"
            InvocationStatus.CANCELLED -> "请求取消"
            else -> "请求失败"
        }
        val sanitized = error?.let(DiagnosticRedaction::sanitize)?.takeUtf16Safe(4096)
        val completed = record.copy(status = status, httpStatus = httpStatus, error = sanitized, durationMs = durationMs,
            clientFinishReason = clientFinishReason, errorStatus = errorStatus,
            captureId = captureId, groundingSources = grounding,
            events = (record.events + InvocationEvent(durationMs, label, sanitized?.takeUtf16Safe(512) ?: "HTTP $httpStatus")).takeLast(128))
        store.finish(completed)
    }
}

internal const val TRUNCATION = "\n\n[内容过长，已截断]"
internal const val CAPTURE_FIELD_LIMIT = 512 * 1024
internal const val CAPTURE_CHUNK_LIMIT = 64 * 1024
internal const val CAPTURE_CHUNK_COUNT = 500
private val truncationBytes = TRUNCATION.toByteArray().size
private val fragmentLimitNotice = TRUNCATION.trim()
private val fragmentLimitNoticeBytes = fragmentLimitNotice.toByteArray().size

internal fun writeCaptureJson(
    json: JsonElement, write: (String) -> Unit, requestBody: Reader? = null, canWrite: () -> Boolean = { true },
) {
    fun escapedSlice(text: String) {
        val escaped = JsonPrimitive(text).toString()
        write(escaped.substring(1, escaped.length - 1))
    }

    fun quoted(text: String) {
        write("\"")
        var offset = 0
        // Escape a small slice at a time. A single JSON string can contain a full image.
        while (offset < text.length && canWrite()) {
            var end = minOf(offset + 2048, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
            escapedSlice(text.substring(offset, end))
            offset = end
        }
        if (canWrite()) write("\"")
    }

    fun quoted(source: Reader) {
        write("\"")
        val buffer = CharArray(8192)
        var carry = 0
        while (canWrite()) {
            val count = source.read(buffer, carry, buffer.size - carry)
            if (count < 0) {
                if (carry > 0) escapedSlice(String(buffer, 0, carry))
                break
            }
            val length = carry + count
            carry = if (length > 0 && buffer[length - 1].isHighSurrogate()) 1 else 0
            escapedSlice(String(buffer, 0, length - carry))
            if (carry > 0) buffer[0] = buffer[length - 1]
        }
        if (canWrite()) write("\"")
    }

    fun emit(node: JsonElement, depth: Int) {
        if (!canWrite()) return
        if (depth >= 128) throw CaptureDepthExceeded()
        when (node) {
            is JsonObject -> {
                write("{")
                for ((index, entry) in node.entries.withIndex()) {
                    if (!canWrite()) return
                    if (index > 0) write(",")
                    quoted(entry.key)
                    write(":")
                    if (depth == 0 && entry.key == "clientRequestBody" && requestBody != null) quoted(requestBody)
                    else emit(entry.value, depth + 1)
                }
                write("}")
            }
            is JsonArray -> {
                write("[")
                for ((index, item) in node.withIndex()) {
                    if (!canWrite()) return
                    if (index > 0) write(",")
                    emit(item, depth + 1)
                }
                write("]")
            }
            is JsonPrimitive -> if (node.isString) quoted(node.content) else write(node.content)
        }
    }
    emit(json, 0)
}

private class CaptureDepthExceeded : IllegalArgumentException()

internal class CaptureBuffer(private val limit: Int = CAPTURE_FIELD_LIMIT) {
    private val out = ByteArrayOutputStream()
    private var truncated = false
    val size: Int get() = out.size()

    fun append(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        val keep = minOf(length, limit - size)
        if (keep > 0) out.write(bytes, offset, keep)
        if (keep < length) truncated = true
    }

    fun append(text: String) {
        if (text.isEmpty()) return
        var end = minOf(text.length, limit - size)
        if (end < text.length && end > 0 && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        if (end > 0) append(text.substring(0, end).toByteArray())
        if (end != text.length) truncated = true
    }

    fun appendJson(json: JsonElement) {
        try {
            writeCaptureJson(json, ::append) { !truncated }
        } catch (_: CaptureDepthExceeded) {
            truncated = true
        }
    }

    fun text(): String {
        val bytes = out.toByteArray()
        val suffix = if (truncated && limit >= truncationBytes) TRUNCATION else ""
        var end = minOf(bytes.size, limit - if (suffix.isEmpty()) 0 else truncationBytes)
        if (truncated && end > 0) {
            var start = end - 1
            while (start >= 0 && bytes[start].toInt() and 0xc0 == 0x80) start--
            if (start >= 0) {
                val count = when (bytes[start].toInt() and 0xff) {
                    in 0x00..0x7f -> 1
                    in 0xc2..0xdf -> 2
                    in 0xe0..0xef -> 3
                    in 0xf0..0xf4 -> 4
                    else -> 1
                }
                if (start + count > end) end = start
            } else end = 0
        }
        return bytes.decodeToString(0, end) + suffix
    }

    fun wrap(source: InputStream): InputStream = object : FilterInputStream(source) {
        override fun read(bytes: ByteArray, off: Int, len: Int): Int = super.read(bytes, off, len).also {
            if (it > 0) append(bytes, off, it)
        }

        override fun read(): Int = super.read().also { if (it >= 0) append(byteArrayOf(it.toByte())) }
    }
}

internal fun capturedJson(json: JsonElement?): String =
    if (json == null) "" else CaptureBuffer().apply { appendJson(json) }.text()

internal class RequestCapture(val headers: String) {
    private data class SavedRound(val value: CaptureRound, val bytes: Int)
    private val rounds = ArrayDeque<SavedRound>()
    private var previousBytes = 0
    val clientRaw = CaptureBuffer()
    private val clientFragments = Fragments()
    private val upstreamFragments = Fragments()
    val clientChunks: List<String> get() = clientFragments.items
    val upstreamChunks: List<String> get() = upstreamFragments.items
    val lastRound: CaptureRound? get() = rounds.lastOrNull()?.value
    val allRounds: List<CaptureRound> get() = if (rounds.size > 1) rounds.map { it.value } else emptyList()

    fun round(number: Int, wire: JsonArray, raw: CaptureBuffer) {
        val redacted = wire.toMutableList()
        if (redacted.size > WireEncoder.PROOF) redacted[WireEncoder.PROOF] = requireNotNull(value("<redacted_signature>"))
        if (redacted.size > WireEncoder.CHECKPOINT) redacted[WireEncoder.CHECKPOINT] = requireNotNull(value("<redacted_continuation_token>"))
        val requestWire = CaptureBuffer().apply { appendJson(JsonArray(redacted)) }
        val response = raw.text()
        if (number == 1) {
            rounds.clear()
            previousBytes = 0
        } else if (rounds.lastOrNull()?.value?.number == number) {
            rounds.removeLast()
        } else {
            previousBytes += rounds.lastOrNull()?.bytes ?: 0
        }
        // Keep up to 512 KiB of earlier rounds, with room for both fields of the latest round.
        while (rounds.size >= 16 || previousBytes > CAPTURE_FIELD_LIMIT && rounds.isNotEmpty()) {
            previousBytes = (previousBytes - rounds.removeFirst().bytes).coerceAtLeast(0)
        }
        rounds.addLast(SavedRound(CaptureRound(number, requestWire.text(), response), requestWire.size + raw.size))
    }

    fun clientChunk(payload: String, json: String) {
        clientRaw.append(payload)
        clientFragments.append { append(json) }
    }

    fun upstreamChunk(decoded: JsonElement) { upstreamFragments.append { appendJson(decoded) } }

    private class Fragments {
        private var bytes = 0
        private var limitReached = false
        val items = mutableListOf<String>()

        fun append(write: CaptureBuffer.() -> Unit) {
            if (limitReached) return
            val remaining = CAPTURE_FIELD_LIMIT - bytes - fragmentLimitNoticeBytes
            if (items.size == CAPTURE_CHUNK_COUNT - 1 || remaining < truncationBytes) {
                items.add(fragmentLimitNotice)
                limitReached = true
                return
            }
            val fragment = CaptureBuffer(minOf(CAPTURE_CHUNK_LIMIT, remaining))
            fragment.write()
            items.add(fragment.text())
            bytes += fragment.size
        }
    }
}
