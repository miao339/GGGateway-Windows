package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.util.UUID

internal enum class Delivery(val label: String) { ONE("非流式"), SSE("SSE"), JSON_ARRAY("JSON 流") }

internal data class OutputEvent(val body: JsonElement)

internal class PartBuffer(
    private val coalesceSignedTail: Boolean,
    private val limit: Long = 32L * 1024 * 1024,
    private val partLimit: Int = 65_536,
    private val visibleTextOnly: Boolean = false,
) {
    private data class TextPart(val text: StringBuilder, val thought: Boolean, var signature: String?)
    private var pending: TextPart? = null
    private val parts = mutableListOf<JsonObject>()
    private var bytes = 0L
    var overflow = false
        private set

    fun append(part: JsonObject) {
        if (overflow) return
        val rawText = part["text"].text
        val rawSignature = part["thoughtSignature"].text
        val thought = part["thought"].boolean == true
        val textOnly = rawText != null && part.keys.all { it == "text" || it == "thought" || it == "thoughtSignature" }
        val text = if (visibleTextOnly && thought && textOnly) "" else rawText
        val signature = when {
            rawSignature.isNullOrEmpty() -> null
            visibleTextOnly -> "1"
            else -> rawSignature
        }
        val sanitizedPart = if (visibleTextOnly && !textOnly) JsonObject(part - "thoughtSignature") else part
        bytes += if (textOnly) text!!.length * 2L + (signature?.length ?: 0) * 2L + 32L else retainedSize(sanitizedPart)
        if (bytes > limit) {
            overflow = true
            parts.clear()
            pending = null
            return
        }
        val active = pending
        if (textOnly && active != null && active.thought == thought && active.signature.isNullOrEmpty() && (coalesceSignedTail || signature.isNullOrEmpty())) {
            active.text.append(text)
            active.signature = signature
            return
        }
        flush()
        if (parts.size >= partLimit) {
            overflow = true
            parts.clear()
            return
        }
        if (textOnly) pending = TextPart(StringBuilder(text!!), thought, signature) else parts.add(sanitizedPart)
    }

    private fun retainedSize(value: JsonElement, depth: Int = 0): Long {
        if (depth >= 128) return limit + 1
        // Count the retained tree without serializing large strings or copying the part.
        var size = 32L
        when (value) {
            is JsonPrimitive -> size += 2L * value.content.length
            is JsonArray -> for (item in value) {
                size += retainedSize(item, depth + 1)
                if (size > limit) break
            }
            is JsonObject -> for ((key, field) in value) {
                size += 32L + 2L * key.length + retainedSize(field, depth + 1)
                if (size > limit) break
            }
        }
        return size
    }

    fun result(): List<JsonObject> {
        flush()
        return parts.toList()
    }

    private fun flush() {
        pending?.let {
            parts.add(
                objectOf(
                    "text" to value(it.text.toString()),
                    "thought" to value(true.takeIf { _ -> it.thought }),
                    "thoughtSignature" to value(it.signature.takeUnless { _ -> visibleTextOnly }),
                ),
            )
        }
        pending = null
    }
}

internal class ResponseConversion(
    private val protocol: ApiProtocol,
    private val spec: ModelSpec,
    private val stream: Boolean,
    private val includeUsage: Boolean,
    private val includeGrounding: Boolean,
    private val capture: Boolean,
    private val signatures: ThoughtSignatures,
) {
    private val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").take(24)
    private val created = Instant.now().epochSecond
    private val buffered = when {
        !stream -> PartBuffer(protocol == ApiProtocol.OPENAI)
        capture -> PartBuffer(protocol == ApiProtocol.OPENAI, CAPTURE_FIELD_LIMIT.toLong(), CAPTURE_CHUNK_COUNT)
        else -> null
    }
    private val citationsBuffer = if (stream && includeGrounding && protocol == ApiProtocol.OPENAI) {
        PartBuffer(coalesceSignedTail = true, limit = 4L * 1024 * 1024, partLimit = 4_096, visibleTextOnly = true)
    } else null
    private val grounding = Grounding()
    private var feedback: JsonObject? = null
    private var promptBlocked = false
    private var blockMessage: String? = null
    private var responseId: String? = null
    private var reason: String? = null
    private var finishMessage: String? = null
    var usage: Usage? = null
        private set
    private val toolProofs = linkedMapOf<String, String>()
    private var toolCount = 0
    private var started = false
    private var geminiStarted = false
    private var hasText = false

    val groundingSources: Int get() = grounding.sourceCount
    val upstreamFinish: String? get() = reason
    val blocked: Boolean get() = promptBlocked || isSafetyFinish(reason)
    private val visibleFinishMessage: String?
        get() = if (blocked) blockMessage ?: "内容被拦截（${feedback["blockReason"].text?.takeIf { promptBlocked } ?: reason}）。"
        else finishMessage

    suspend fun accept(chunk: GenerationChunk, emit: suspend (OutputEvent) -> Unit) {
        chunk.usage?.let { usage = usage?.merge(it) ?: it }
        chunk.responseId?.let { if (responseId == null) responseId = it }
        if (chunk.promptBlocked) {
            promptBlocked = true
            chunk.feedback["blockReasonMessage"].text?.takeIf(String::isNotBlank)?.let { blockMessage = it }
        }
        chunk.feedback?.let { if (chunk.promptBlocked || !promptBlocked) feedback = it }
        chunk.finish?.let {
            if (isSafetyFinish(it) || !isSafetyFinish(reason)) reason = it
            if (isSafetyFinish(it)) chunk.finishMessage?.takeIf(String::isNotBlank)?.let { message -> blockMessage = message }
        }
        if (!blocked) chunk.finishMessage?.let { finishMessage = it }
        val newGrounding = chunk.grounding?.let(grounding::add)
        val parts = chunk.parts.map(::preparePart)
        parts.forEach { part ->
            buffered?.append(part)
            citationsBuffer?.append(part)
        }
        if (buffered?.overflow == true && !stream) throw GatewayFailure(502, "响应超过一次性返回的大小上限，请使用流式请求。")
        if (!stream) return
        when (protocol) {
            ApiProtocol.GEMINI -> {
                val hasContent = parts.isNotEmpty() || chunk.finish != null || chunk.promptBlocked || newGrounding != null
                if (hasContent || geminiStarted && chunk.usage != null) {
                    val frameUsage = chunk.usage ?: usage.takeUnless { geminiStarted }
                    geminiStarted = true
                    emit(OutputEvent(chunk.copy(parts = parts, grounding = null, usage = frameUsage).gemini(newGrounding)))
                }
            }
            else -> for (part in parts) openAIPart(part, emit)
        }
    }

    suspend fun finish(emit: suspend (OutputEvent) -> Unit) {
        if (stream) when (protocol) {
            ApiProtocol.GEMINI -> Unit
            else -> {
                startOpenAI(emit)
                val citations = if (includeGrounding && citationsBuffer?.overflow == false) {
                    annotations(grounding.json(), citationsBuffer.result())
                } else emptyList()
                if (citations.isNotEmpty()) emit(OutputEvent(openAIChunk(objectOf("annotations" to JsonArray(citations)))))
                if (!hasText && toolCount == 0 && !visibleFinishMessage.isNullOrBlank()) {
                    emit(OutputEvent(openAIChunk(objectOf("content" to value(visibleFinishMessage)))))
                }
                emit(OutputEvent(openAIChunk(JsonObject(emptyMap()), openAIStop())))
                if (includeUsage && usage != null) emit(OutputEvent(objectOf(*openAIFields("chat.completion.chunk"),
                    "choices" to JsonArray(emptyList()), "usage" to openAIUsage(usage))))
            }
        }
    }

    fun commitSignatures() = toolProofs.forEach { (id, signature) -> signatures.put(spec.model.name, id, signature) }

    fun mergedGemini(): JsonObject? {
        if (buffered?.overflow == true || stream && buffered == null) return null
        return GenerationChunk(buffered?.result().orEmpty(), reason, if (isSafetyFinish(reason)) blockMessage else finishMessage,
            feedback, usage, responseId).gemini(grounding.json())
    }

    fun clientResponse(): JsonObject? {
        if (buffered?.overflow == true || buffered == null) return null
        val parts = buffered.result()
        return when (protocol) {
            ApiProtocol.GEMINI -> mergedGemini()
            else -> {
                val content = parts.mapNotNull { if (it["thought"].boolean == true) null else visibleText(it) }.joinToString("")
                val reasoning = parts.mapNotNull { if (it["thought"].boolean == true) it["text"].text else null }.joinToString("")
                val tools = parts.filter { it["functionCall"] is JsonObject }.map { openAITool(it, null) }
                val citations = if (includeGrounding) annotations(grounding.json(), parts) else emptyList()
                val text = if (content.isBlank() && tools.isEmpty()) visibleFinishMessage.orEmpty() else content
                val message = objectOf("role" to value("assistant"), "content" to value(text),
                    "reasoning_content" to value(reasoning.takeIf(String::isNotEmpty)), "tool_calls" to JsonArray(tools).takeIf { it.isNotEmpty() },
                    "annotations" to JsonArray(citations).takeIf { it.isNotEmpty() })
                objectOf(*openAIFields("chat.completion"), "choices" to wireList(objectOf("index" to value(0), "message" to message,
                    "finish_reason" to value(openAIStop()))), "usage" to openAIUsage(usage))
            }
        }
    }

    private fun preparePart(part: JsonObject): JsonObject {
        val call = part["functionCall"] as? JsonObject ?: return part
        val previousId = call["id"].text?.takeIf(String::isNotBlank)
        val id = previousId ?: toolCallId()
        part["thoughtSignature"].text?.takeIf(String::isNotBlank)?.let { if (toolProofs.size < 256) toolProofs[id] = it }
        if (!stream || protocol == ApiProtocol.GEMINI) toolCount++
        if (previousId != null || protocol == ApiProtocol.GEMINI) return part
        return JsonObject(part + ("functionCall" to JsonObject(call + ("id" to requireNotNull(value(id))))))
    }

    private fun openAIFields(type: String) = arrayOf("id" to value(id), "object" to value(type), "created" to value(created), "model" to value(spec.requestId))

    private fun openAIChunk(delta: JsonObject, finish: String? = null) = objectOf(*openAIFields("chat.completion.chunk"),
        "choices" to wireList(objectOf("index" to value(0), "delta" to delta, "finish_reason" to (value(finish) ?: JsonNull))))

    private fun openAITool(part: JsonObject, index: Int?) = objectOf("id" to value(part["functionCall"]["id"].text), "type" to value("function"),
        "index" to value(index), "function" to objectOf("name" to value(part["functionCall"]["name"].text),
            "arguments" to value(part["functionCall"]["args"]?.toString() ?: "{}")))

    private suspend fun startOpenAI(emit: suspend (OutputEvent) -> Unit) {
        if (!started) {
            started = true
            emit(OutputEvent(openAIChunk(objectOf("role" to value("assistant"), "content" to value("")))))
        }
    }

    private suspend fun openAIPart(part: JsonObject, emit: suspend (OutputEvent) -> Unit) {
        val delta = when {
            part["functionCall"] is JsonObject -> objectOf("tool_calls" to wireList(openAITool(part, toolCount++)))
            part["thought"].boolean == true -> part["text"].text?.takeIf(String::isNotEmpty)?.let { objectOf("reasoning_content" to value(it)) }
            else -> visibleText(part)?.takeIf(String::isNotEmpty)?.let { hasText = true; objectOf("content" to value(it)) }
        }
        if (delta != null) {
            startOpenAI(emit)
            emit(OutputEvent(openAIChunk(delta)))
        }
    }

    private fun visibleText(part: JsonObject): String? {
        part["text"].text?.let { return it }
        part["executableCode"]["code"].text?.let { return "\n```python\n$it\n```\n" }
        part["codeExecutionResult"]["output"].text?.let { return "\n```\n$it\n```\n" }
        part["inlineData"]["data"].text?.let { return "![image](data:${part["inlineData"]["mimeType"].text.orEmpty()};base64,$it)" }
        return part["fileData"]["fileUri"].text
    }

    private fun openAIStop() = when {
        blocked -> "content_filter"
        reason == "MAX_TOKENS" -> "length"
        toolCount > 0 -> "tool_calls"
        else -> "stop"
    }

    private fun openAIUsage(usage: Usage?): JsonObject {
        val count = usage ?: Usage()
        return objectOf("prompt_tokens" to value(Usage.count(count.input, count.tools)), "completion_tokens" to value(Usage.count(count.output, count.thoughts)),
            "total_tokens" to value(count.total), "completion_tokens_details" to objectOf("reasoning_tokens" to value(count.thoughts)),
            "prompt_tokens_details" to objectOf("cached_tokens" to value(count.cached)).takeIf { count.cached > 0 })
    }
}
