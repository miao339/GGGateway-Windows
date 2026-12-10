package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** A user-owned, one-shot slot. No account access or upstream work is performed here. */
internal class WindowsArmedReplay(
    private val readRecord: (String) -> WindowsResultRecord,
    private val validateRecord: (WindowsResultRecord) -> Unit,
) {
    class Armed(val record: WindowsResultRecord, val selection: WindowsReplayParts?, val native: JsonObject)
    private val lock = Any()
    private var armed: Armed? = null

    fun arm(resultId: String, kinds: JsonElement? = null): JsonObject {
        val selection = WindowsReplayParts.parse(kinds)
        val record = readRecord(resultId)
        requireComplete(record)
        validateRecord(record)
        val next = Armed(record, selection, selection?.select(record.native) ?: record.native)
        return synchronized(lock) { armed = next; status() }
    }

    fun cancel(): JsonObject = synchronized(lock) { armed = null; status() }

    fun status(): JsonObject = synchronized(lock) { buildJsonObject {
        put("state", if (armed == null) "idle" else "armed")
        put("oneShot", true)
        armed?.let {
            put("resultId", it.record.id); put("model", it.record.model)
            it.selection?.let { selection -> put("kinds", JsonArray(selection.kinds.map(::JsonPrimitive))) }
        }
    } }

    /** A matching request consumes even a missing/changed record; it must fail without generating. */
    fun claim(requestedModel: String): Armed? {
        val selected = synchronized(lock) {
            val current = armed ?: return null
            if (modelKey(current.record.model) != modelKey(requestedModel)) return null
            armed = null
            current
        }
        val record = readRecord(selected.record.id)
        requireComplete(record)
        if (record != selected.record) throw GatewayFailure(409, "待回放的结果已经改变，本次未交付，也没有请求上游。")
        validateRecord(record)
        return selected
    }

    suspend fun deliver(
        call: ApplicationCall, protocol: ApiProtocol, request: JsonObject, requestedModel: String,
        stream: Boolean, jsonArray: Boolean, signatures: ThoughtSignatures,
    ): Boolean {
        // An ordinary generation may use its legacy default, but that is not explicit replay intent.
        if (protocol == ApiProtocol.OPENAI && request["model"].text.isNullOrBlank()) return false
        val selected = withContext(Dispatchers.IO) { claim(requestedModel) } ?: return false
        WindowsReplayDelivery.deliver(call, selected, protocol, request, requestedModel, stream, jsonArray, signatures)
        return true
    }

    private fun requireComplete(record: WindowsResultRecord) {
        if (!record.complete || record.status != InvocationStatus.SUCCESS.name || record.httpStatus != 200)
            throw GatewayFailure(409, "该结果不完整，不能等待回放；没有请求上游。")
    }

    private fun modelKey(raw: String): String = WindowsModelSelection.canonicalId(raw.trim().removePrefix("models/"))
}

/** Convert the complete delivered result, not raw continuation chunks, into the requested protocol. */
internal object WindowsReplayDelivery {
    fun requireCompatible(record: WindowsResultRecord, protocol: ApiProtocol, request: JsonObject) {
        requireWindowsReplayRequestCompatible(record.request, request)
        if (protocol == ApiProtocol.OPENAI && (record.native["candidates"].items.size > 1 || (request["n"].wholeInt ?: 1) > 1))
            throw GatewayFailure(409, "当前 OpenAI 回放只支持一个候选结果，本次未交付，也没有请求上游。")
    }

    fun nativePayload(native: JsonObject): JsonObject =
        JsonObject(native + ("usageMetadata" to Usage().json()))

    fun chunk(native: JsonObject, includeGrounding: Boolean = true): GenerationChunk {
        val candidate = native["candidates"].items.firstOrNull()
        return GenerationChunk(
            parts = candidate["content"]["parts"].items.filterIsInstance<JsonObject>(),
            finish = candidate["finishReason"].text, finishMessage = candidate["finishMessage"].text,
            feedback = native["promptFeedback"] as? JsonObject, usage = Usage(),
            responseId = native["responseId"].text,
            grounding = if (includeGrounding) groundingWire(candidate["groundingMetadata"]) else null,
        )
    }

    suspend fun deliver(
        call: ApplicationCall, selected: WindowsArmedReplay.Armed, protocol: ApiProtocol, request: JsonObject,
        requestedModel: String, stream: Boolean, jsonArray: Boolean, signatures: ThoughtSignatures,
    ) {
        val record = selected.record
        requireCompatible(record, protocol, request)
        val candidate = selected.native["candidates"][0]
        val filtered = selected.selection != null
        if (filtered && protocol == ApiProtocol.OPENAI && candidate["content"]["parts"].items.any { it["functionResponse"] is JsonObject })
            throw GatewayFailure(409, "OpenAI 助手消息无法包含工具的返回结果。请用 Gemini 格式回放，或取消勾选工具。")
        call.response.header("X-GGW-Replay", "true")
        call.response.header("X-GGW-Replay-Result", record.id)
        if (protocol == ApiProtocol.GEMINI) {
            // Native metadata, thoughts and tools remain intact; historical usage stays in the archive.
            val payload = nativePayload(selected.native)
            if (!stream) call.respondText(payload.toString(), ContentType.Application.Json)
            else {
                call.response.header("X-Accel-Buffering", "no")
                call.respondBytesWriter(if (jsonArray) ContentType.Application.Json else ContentType.Text.EventStream, HttpStatusCode.OK) {
                    writeStringUtf8(if (jsonArray) "[$payload]" else "data: $payload\n\n")
                    flush()
                }
            }
            return
        }
        val replay = chunk(selected.native, includeGrounding = !filtered)
        // Filtering can bring two text parts together. Resolve their citations before the converter merges them.
        val grounding = candidate["groundingMetadata"]
        val citations = if (filtered && grounding is JsonObject) annotations(grounding, replay.parts) else emptyList()
        val conversion = ResponseConversion(protocol, ModelSpec(requestedModel, record.upstreamModel), stream,
            request["stream_options"]["include_usage"].boolean ?: true, !filtered, false, signatures)
        if (stream) {
            call.response.header("X-Accel-Buffering", "no")
            call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                suspend fun emit(body: JsonElement) { writeStringUtf8("data: $body\n\n"); flush() }
                conversion.accept(replay) { emit(it.body) }
                conversion.finish { event ->
                    val choice = event.body["choices"][0]
                    // All selected parts were sent by accept(). A finish-message fallback is outside that selection.
                    if (filtered && !choice["delta"]["content"].text.isNullOrEmpty()) return@finish
                    if (citations.isNotEmpty() && choice["finish_reason"].text != null) {
                        val delta = objectOf("annotations" to JsonArray(citations))
                        emit(withChoice(event.body, objectOf("index" to choice["index"], "delta" to delta, "finish_reason" to JsonNull)))
                    }
                    emit(event.body)
                }
                writeStringUtf8("data: [DONE]\n\n"); flush()
            }
        } else {
            conversion.accept(replay) {}
            val payload = conversion.clientResponse() ?: throw GatewayFailure(409, "该结果不能按本次协议回放；没有请求上游。")
            val response = if (filtered) {
                val choice = payload["choices"].items.single().jsonObject
                val message = choice.getValue("message").jsonObject.toMutableMap()
                // A finish message can otherwise replace empty or whitespace-only selected text.
                val visibleText = replay.parts.asSequence().filter { it["thought"].boolean != true }.mapNotNull { it["text"].text }
                if (visibleText.none { it.isNotBlank() }) message["content"] = JsonPrimitive(visibleText.joinToString(""))
                if (citations.isNotEmpty()) message["annotations"] = JsonArray(citations)
                withChoice(payload, JsonObject(choice + ("message" to JsonObject(message))))
            } else payload
            call.respondText(response.toString(), ContentType.Application.Json)
        }
        conversion.commitSignatures()
    }

    private fun withChoice(payload: JsonElement, choice: JsonObject): JsonObject =
        JsonObject(payload.jsonObject + ("choices" to wireList(choice)))

    /** The saved metadata was produced by Grounding; reconstruct its input to reuse the normal citation conversion. */
    private fun groundingWire(metadata: JsonElement?): JsonArray? {
        if (metadata !is JsonObject) return null
        return buildJsonArray {
            add(buildJsonArray {
                add(metadata["searchEntryPoint"]["renderedContent"] ?: JsonNull)
                add(metadata["searchEntryPoint"]["sdkBlob"] ?: JsonNull)
            })
            add(JsonArray(metadata["groundingChunks"].items.map { source -> buildJsonArray { add(buildJsonArray {
                add(source["web"]["uri"] ?: JsonNull); add(source["web"]["title"] ?: JsonNull)
            }) } }))
            add(JsonArray(metadata["groundingSupports"].items.map { support -> buildJsonArray {
                add(buildJsonArray { for (field in listOf("partIndex", "startIndex", "endIndex", "text")) add(support["segment"][field] ?: JsonNull) })
                add(support["groundingChunkIndices"] ?: JsonArray(emptyList()))
                add(support["confidenceScores"] ?: JsonArray(emptyList()))
            } }))
            add(JsonNull)
            add(metadata["webSearchQueries"] ?: JsonArray(emptyList()))
        }
    }
}
