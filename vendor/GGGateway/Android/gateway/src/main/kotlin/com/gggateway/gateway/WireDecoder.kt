package com.gggateway.gateway

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal data class Usage(
    val input: Long = 0,
    val output: Long = 0,
    val cached: Long = 0,
    val thoughts: Long = 0,
    val tools: Long = 0,
    val total: Long = 0,
) {
    fun merge(other: Usage) = Usage(maxOf(input, other.input), maxOf(output, other.output), maxOf(cached, other.cached),
        maxOf(thoughts, other.thoughts), maxOf(tools, other.tools), maxOf(total, other.total))

    fun appendRound(round: Usage): Usage = copy(output = count(output, round.output), thoughts = count(thoughts, round.thoughts),
        tools = count(tools, round.tools), total = count(count(count(total, round.output), round.thoughts), round.tools))

    fun json() = objectOf("promptTokenCount" to value(input), "candidatesTokenCount" to value(output), "totalTokenCount" to value(total),
        "cachedContentTokenCount" to value(cached.takeIf { it > 0 }), "thoughtsTokenCount" to value(thoughts.takeIf { it > 0 }),
        "toolUsePromptTokenCount" to value(tools.takeIf { it > 0 }))

    companion object {
        fun count(a: Long, b: Long): Long = if (Long.MAX_VALUE - a < b) Long.MAX_VALUE else a + b

        fun decode(raw: JsonElement?): Usage? {
            if (raw !is JsonArray) return null
            fun at(index: Int) = raw.at(index).long?.coerceAtLeast(0) ?: 0L
            if (listOf(0, 1, 2, 3, 7, 9).none { raw.at(it).long != null }) return null
            val input = at(0)
            val output = at(1)
            val tools = at(7)
            val thoughts = at(9)
            val total = at(2).takeIf { it > 0 } ?: count(count(count(input, output), thoughts), tools)
            return Usage(input, output, at(3), thoughts, tools, total)
        }
    }
}

internal data class GenerationChunk(
    val parts: List<JsonObject> = emptyList(),
    val finish: String? = null,
    val finishMessage: String? = null,
    val feedback: JsonObject? = null,
    val usage: Usage? = null,
    val responseId: String? = null,
    val grounding: JsonArray? = null,
    val checkpoint: String? = null,
) {
    val promptBlocked: Boolean get() = feedback?.get("blockReason").text?.let { it != "BLOCK_REASON_UNSPECIFIED" } == true
    val hasOutput: Boolean get() = parts.isNotEmpty() || finish != null || promptBlocked

    fun gemini(groundingJson: JsonObject? = null): JsonObject {
        val candidate = if (parts.isNotEmpty() || finish != null || groundingJson != null) objectOf(
            "content" to objectOf("role" to value("model"), "parts" to JsonArray(parts)).takeIf { parts.isNotEmpty() },
            "finishReason" to value(finish), "finishMessage" to value(finishMessage), "index" to value(0),
            "groundingMetadata" to groundingJson,
        ) else null
        return objectOf("candidates" to candidate?.let { wireList(it) }, "promptFeedback" to feedback,
            "usageMetadata" to usage?.json(), "responseId" to value(responseId))
    }
}

internal fun isSafetyFinish(reason: String?): Boolean = reason in setOf("SAFETY", "RECITATION", "LANGUAGE", "BLOCKLIST",
    "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY", "IMAGE_PROHIBITED_CONTENT", "IMAGE_RECITATION", "ESCALATION", "MODEL_ARMOR")

internal class WireDecoder {
    private var generation: Int? = null
    private var sawTerminal = false
    private var chunks = 0

    suspend fun consume(source: InputStream, emit: suspend (GenerationChunk) -> Unit) {
        val input = BufferedInputStream(source, 65_536)
        var first = next(input)
        if (first == ')'.code) {
            for (character in "]}'") expect(input.read(), character)
            first = next(input)
        }
        expect(first, '[')
        var batch = next(input)
        if (batch == ','.code) {
            // Sparse JSPB error envelope: [,[code,"message",...]]
            batch = next(input)
        }
        if (batch in '0'.code..'9'.code || batch == '-'.code) {
            handleRpcStatusTrailer(readRawArray(input, firstByte = batch))
            throw GatewayFailure(502, "上游在返回完整生成结果前结束了响应。")
        }
        while (batch != ']'.code) {
            if (batch == 'n'.code) {
                for (character in "ull") expect(input.read(), character)
            } else {
                expect(batch, '[')
                var frame = next(input)
                if (frame != ']'.code && frame != '['.code) {
                    if (frame in '0'.code..'9'.code || frame == '-'.code) {
                        handleRpcStatusTrailer(readRawArray(input, firstByte = frame))
                    } else {
                        throw GatewayFailure(502, "上游返回了无效的 MakerSuite 数据流。")
                    }
                } else {
                    while (frame != ']'.code) {
                        expect(frame, '[')
                        currentCoroutineContext().ensureActive()
                        val raw = readFrame(input)
                        decode(raw)?.let {
                            if (it.finish != null || it.promptBlocked) sawTerminal = true
                            emit(it)
                        }
                        chunks++
                        val separator = next(input)
                        if (separator == ']'.code) break
                        expect(separator, ',')
                        frame = next(input)
                        expect(frame, '[')
                    }
                }
            }
            val separator = next(input)
            if (separator == ']'.code) break
            expect(separator, ',')
            batch = next(input)
            if (batch == ']'.code) expect(batch, '[')
        }
        if (next(input) != -1 || chunks == 0 || !sawTerminal) {
            throw GatewayFailure(502, "上游在返回完整生成结果前结束了响应。")
        }
    }

    private fun handleRpcStatusTrailer(raw: Pair<String, JsonArray>) {
        val (text, array) = raw
        val code = array.at(0).integer ?: throw GatewayFailure(502, "上游返回了无效的 MakerSuite 数据流。")
        if (code != 0) {
            throw UpstreamFailure.fromRpcStatus(code, text)
        }
    }

    private fun next(input: InputStream): Int {
        while (true) {
            val byte = input.read()
            if (byte != 0x20 && byte != 0x09 && byte != 0x0d && byte != 0x0a) return byte
        }
    }

    private fun expect(actual: Int, expected: Char) {
        if (actual != expected.code) throw GatewayFailure(502, "上游返回了无效的 MakerSuite 数据流。")
    }

    private suspend fun readFrame(input: InputStream): JsonArray = readRawArray(input).second

    private suspend fun readRawArray(input: InputStream, firstByte: Int? = null): Pair<String, JsonArray> {
        val bytes = ByteArrayOutputStream()
        bytes.write('['.code)
        var depth = 1
        var quoted = false
        var escaped = false
        fun consumeByte(byte: Int) {
            if (byte == -1 || bytes.size() >= 16 * 1024 * 1024 || depth > 256) {
                throw GatewayFailure(502, "上游响应分片不完整或超出处理上限。")
            }
            bytes.write(byte)
            when {
                escaped -> escaped = false
                quoted && byte == '\\'.code -> escaped = true
                byte == '"'.code -> quoted = !quoted
                !quoted && (byte == '['.code || byte == '{'.code) -> depth++
                !quoted && (byte == ']'.code || byte == '}'.code) -> depth--
            }
        }
        if (firstByte != null) consumeByte(firstByte)
        while (depth != 0) {
            if (bytes.size() % 65536 == 0) currentCoroutineContext().ensureActive()
            consumeByte(input.read())
        }
        val text = bytes.toByteArray().decodeToString()
        val parsed = try {
            parseJson(text) as? JsonArray ?: throw GatewayFailure(502, "上游返回了无法解析的响应分片。")
        } catch (error: IllegalArgumentException) {
            throw GatewayFailure(502, "上游返回了无法解析的响应分片。")
        }
        return text to parsed
    }

    internal fun decode(frame: JsonArray): GenerationChunk? {
        val generationId = (frame.at(4) as? JsonArray)?.let { it.at(1).integer ?: 0 }
        val candidate = frame.at(0)[0]
        val parts = candidate[0][0].items.mapNotNull(::decodePart)
        val reason = candidate[1].integer?.takeIf { it > 0 }?.let { finishReasons[it] ?: "UNKNOWN_FINISH_REASON_$it" }
        val feedback = frame.at(1)[0].integer?.takeIf { it >= 0 }?.let {
            objectOf("blockReason" to value(blockReasons.getOrNull(it) ?: "UNKNOWN_BLOCK_REASON_$it"),
                "blockReasonMessage" to value(frame.at(1)[2].text?.takeIf(String::isNotEmpty)))
        }
        if (generationId != null && generation != null && generationId != generation) return null
        val chunk = GenerationChunk(parts, reason, candidate[3].text?.takeIf(String::isNotEmpty), feedback, Usage.decode(frame.at(2)),
            frame.at(7).text?.takeIf(String::isNotEmpty), candidate[7] as? JsonArray, candidate[8].text?.takeIf(String::isNotEmpty))
        if (generationId != null && generation == null) {
            if (!chunk.hasOutput) return null
            generation = generationId
        }
        return chunk.takeIf { it.hasOutput || it.usage != null || feedback != null || it.grounding != null || it.checkpoint != null || it.responseId != null }
    }

    private fun decodePart(part: JsonElement): JsonObject? {
        if (part !is JsonArray || part.isEmpty() || part.size == 2 && part.at(0) is JsonArray && part.at(1).text != null) return null
        val thought = part.at(12).integer == 1 || part.at(12).boolean == true || part.at(0).integer == 1 || part.at(0).boolean == true
        val signature = value(part.at(14).text?.takeIf(String::isNotEmpty))
        fun objectPart(name: String, detail: JsonObject) = objectOf(name to detail, "thoughtSignature" to signature,
            "thought" to value(true.takeIf { thought }))
        (part.at(2) as? JsonArray)?.takeIf { it.size >= 2 }?.let {
            return objectPart("inlineData", objectOf("mimeType" to value(it.at(0).text.orEmpty()), "data" to value(it.at(1).text.orEmpty())))
        }
        ((part.at(10) as? JsonArray) ?: (part.at(3) as? JsonArray))?.let { call ->
            call.at(0).text?.takeIf(String::isNotEmpty)?.let { name ->
                return objectPart("functionCall", objectOf("name" to value(name), "args" to decodeStruct(call.at(1)), "id" to value(call.at(2).text)))
            }
        }
        ((part.at(11) as? JsonArray) ?: (part.at(4) as? JsonArray))?.let { response ->
            response.at(0).text?.let { name ->
                val inlineParts = response.at(7).items.mapNotNull { item -> item[0][0].text?.let { mime ->
                    objectOf("inlineData" to objectOf("mimeType" to value(mime), "data" to value(item[0][1].text.orEmpty())))
                } }
                return objectPart("functionResponse", objectOf("name" to value(name), "response" to decodeStruct(response.at(1)),
                    "id" to value(response.at(2).text), "parts" to JsonArray(inlineParts).takeIf { it.isNotEmpty() }))
            }
        }
        part.at(5)[1].text?.let { uri -> return objectPart("fileData", objectOf("mimeType" to value(part.at(5)[0].text.orEmpty()), "fileUri" to value(uri))) }
        part.at(8)[1].text?.let { code -> return objectPart("executableCode", objectOf("language" to value(if (part.at(8)[0].integer == 1) "PYTHON" else "LANGUAGE_UNSPECIFIED"), "code" to value(code))) }
        part.at(9)[1].text?.let { output ->
            val outcome = when (part.at(9)[0].integer) { 2 -> "OUTCOME_FAILED"; 3 -> "OUTCOME_DEADLINE_EXCEEDED"; else -> "OUTCOME_OK" }
            return objectPart("codeExecutionResult", objectOf("outcome" to value(outcome), "output" to value(output)))
        }
        val text = part.at(1).text.orEmpty()
        if (text.isEmpty() && signature == null && !thought) return null
        return objectOf("text" to value(text), "thought" to value(true.takeIf { thought }), "thoughtSignature" to signature)
    }

    private fun decodeStruct(data: JsonElement?): JsonObject = when (data) {
        is JsonObject -> data
        else -> JsonObject(buildMap {
            for (entry in data.at(0).items) entry[0].text?.let { put(it, decodeScalar(entry[1])) }
        })
    }

    private fun decodeScalar(data: JsonElement?): JsonElement {
        if (data !is JsonArray) return data ?: JsonNull
        val flag = data.at(3).boolean ?: data.at(3).integer?.takeIf { it == 0 || it == 1 }?.let { it == 1 }
        return value(flag) ?: data.at(1).present ?: value(data.at(2).text) ?: data.at(4).present?.let(::decodeStruct)
            ?: (data.at(5) as? JsonArray)?.let { JsonArray(it.at(0).items.map(::decodeScalar)) } ?: JsonNull
    }

    companion object {
        private val blockReasons = listOf("BLOCK_REASON_UNSPECIFIED", "SAFETY", "OTHER", "BLOCKLIST", "PROHIBITED_CONTENT", "IMAGE_SAFETY")
        private val finishReasons = mapOf(1 to "STOP", 2 to "MAX_TOKENS", 3 to "SAFETY", 4 to "RECITATION", 5 to "LANGUAGE",
            6 to "OTHER", 7 to "BLOCKLIST", 8 to "PROHIBITED_CONTENT", 9 to "SPII", 10 to "MALFORMED_FUNCTION_CALL",
            11 to "IMAGE_SAFETY", 12 to "UNEXPECTED_TOOL_CALL", 13 to "TOO_MANY_TOOL_CALLS", 14 to "IMAGE_PROHIBITED_CONTENT",
            15 to "NO_IMAGE", 16 to "IMAGE_RECITATION", 17 to "IMAGE_OTHER", 22 to "CONTINUATION")
    }
}
