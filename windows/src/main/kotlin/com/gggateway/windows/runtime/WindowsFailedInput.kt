package com.gggateway.windows.runtime

import com.gggateway.gateway.InvocationRecord
import com.gggateway.gateway.InvocationStatus
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.security.MessageDigest
import java.util.PriorityQueue

/** Local balance only. Never put estimates in upstream usage, quota attempts or replay data. */
internal object WindowsFailedInput {
    const val EVENT = "本机估算输入 Token"
    private val login = Regex(
        """未登[录陆]|尚未登[录陆]|登[录陆](?:已)?失效|(?:需要|请先|重新|请|必须)(?:网页)?登[录陆]|ACCOUNT_LOGIN_REQUIRED|UNAUTHENTICATED|not (?:logged|signed) in|sign[ -]?in required|login required|please (?:sign|log) in|missing required authentication credential""",
        RegexOption.IGNORE_CASE,
    )

    fun isLogin(code: Int?, message: String?, status: String? = null): Boolean =
        code == 401 || status.equals("UNAUTHENTICATED", true) || status.equals("ACCOUNT_LOGIN_REQUIRED", true) ||
            login.containsMatchIn(message.orEmpty())

    fun failure(r: InvocationRecord) = r.status == InvocationStatus.ERROR || r.status == InvocationStatus.CANCELLED
    fun needsEstimate(r: InvocationRecord) = r.effectiveQuotaTokens == 0L &&
        r.quotaAttempts.orEmpty().none { it.tokens > 0L }

    // Earlier failures lack the numeric event. Cache only numbers and never retain prompts.
    private val archived = linkedMapOf<String, Long>()
    fun historical(r: InvocationRecord, store: WindowsResultStore): Long? {
        synchronized(archived) { archived[r.id]?.let { return it } }
        val n = try { estimate(store.read(r.id).request) } catch (_: Exception) { null }
        if (n != null) synchronized(archived) {
            if (archived.size >= 512) archived.remove(archived.keys.first())
            archived[r.id] = n
        }
        return n
    }

    // Count each request separately. Ignore binary payloads, keys, URLs and generation settings.
    fun estimate(request: JsonObject): Long? {
        val pieces = mutableListOf<String>()
        fun content(item: JsonElement?) {
            when (item) {
                is JsonPrimitive -> if (item.isString) pieces.add(item.content)
                is JsonArray -> item.forEach { content(it) }
                is JsonObject -> {
                    content(item["text"] ?: item["content"] ?: item["parts"])
                    for (key in listOf("functionCall","functionResponse","tool_calls","function_call"))
                        item[key]?.let { pieces.add(it.toString()) }
                }
                else -> Unit
            }
        }
        content(request["systemInstruction"] ?: request["system_instruction"] ?: request["system"])
        val turns = request["messages"] ?: request["contents"] ?: request["prompt"] ?: request["input"]
        if (turns is JsonArray) for (m in turns) {
            content((m as? JsonObject)?.get("role"))
            content(m)
        } else content(turns)
        for (key in listOf("tools","functions")) request[key]?.takeIf { it is JsonArray && it.isNotEmpty() }
            ?.let { pieces.add(it.toString()) }
        if (pieces.none { it.isNotBlank() }) return null
        return pieces.sumOf { text ->
            if (text.isEmpty()) 0L else gemma?.count(text) ?: fallback(text)
        }.plus((pieces.size - 1) * 2L).coerceAtLeast(1)
    }

    // Portable fallback if this installation has no matching Tavern tokenizer.
    private fun fallback(s: String): Long {
        var units = 0L
        for (c in s) units += if (c.code in 32..126) 1 else 4
        return (units + 3) / 4
    }

    private val gemma by lazy {
        try {
            val file = windowsGatewayHome().resolveSibling("SillyTavern").resolve("src/tokenizers/gemma.model")
            if (Files.size(file) != 4241003L) null else {
                val bytes = Files.readAllBytes(file)
                val hash = java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
                if (hash == "61a7b147390c64585d6c3543dd6fc636906c9af3865a5548f27f31aee1d4c8e2") GemmaCounter(bytes)
                else null
            }
        } catch (_: Exception) { null }
    }

    // This exact SentencePiece model uses identity normalization and BPE ranks in vocabulary order.
    // Use bounded chunks so a long RP message does not build a request-sized merge queue.
    private class GemmaCounter(bytes: ByteArray) {
        private val ranks = HashMap<String, Int>(350000)
        private val specials = mutableMapOf<Char,MutableList<String>>()
        init {
            var pos = 0
            fun number(): Int {
                var n = 0
                var shift = 0
                do {
                    val x = bytes[pos++].toInt() and 255
                    n = n or ((x and 127) shl shift)
                    shift += 7
                } while (x >= 128)
                return n
            }
            var rank = 0
            while (number() == 10) {
                val end = number() + pos
                require(number() == 10)
                val len = number()
                val piece = String(bytes, pos, len, Charsets.UTF_8)
                pos += len
                require(number() == 21)
                pos += 4
                val type = if (pos < end && number() == 24) number() else 1
                if (type == 1) ranks[piece] = rank
                if (type == 4) specials.getOrPut(piece.first()) { mutableListOf() }.add(piece)
                rank++
                pos = end
            }
            require(ranks.size == 255495)
            specials.values.forEach { it.sortByDescending(String::length) }
        }
        private data class Merge(val rank: Int, val left: Int, val right: Int, val end: Int)
        fun count(text: String): Long {
            val s = text.replace(' ', '▁')
            var start = 0
            var total = 0L
            while (start < s.length) {
                var end = minOf(s.length, start + 8192)
                if (end < s.length && s[end].isLowSurrogate()) end--
                total += chunk(s, start, end)
                start = end
            }
            return total
        }
        private fun chunk(s: String, start: Int, end: Int): Long {
            val next = IntArray(end-start) { -1 }
            val prev = IntArray(end-start) { -1 }
            val special = BooleanArray(end-start)
            val q = PriorityQueue(compareBy<Merge> { it.rank }.thenBy { it.left })
            fun enqueue(i: Int) {
                if (i < start || i >= end || special[i-start]) return
                val j = next[i-start]
                if (j < start || j >= end || special[j-start]) return
                val k = next[j-start]
                val rank = ranks[s.substring(i, k)] ?: return
                q.add(Merge(rank, i, j, k))
            }
            var i = start
            var last = -1
            while (i < end) {
                val mark = specials[s[i]]?.firstOrNull { i + it.length <= end && s.startsWith(it,i) }
                val j = i + (mark?.length ?: Character.charCount(s.codePointAt(i)))
                special[i-start] = mark != null
                next[i-start] = j
                prev[i-start] = last
                enqueue(last)
                last = i
                i = j
            }
            while (q.isNotEmpty()) {
                val (_, a, b, c) = q.remove()
                if (next[a-start] != b || next[b-start] != c) continue
                next[a-start] = c
                next[b-start] = -1
                if (c < end) prev[c-start] = a
                enqueue(prev[a-start])
                enqueue(a)
            }
            var size = 0L
            i = start
            while (i < end) {
                val t = s.substring(i, next[i-start])
                size += if (special[i-start] || ranks.containsKey(t)) 1 else t.toByteArray().size
                i = next[i-start]
            }
            return size
        }
    }
}
