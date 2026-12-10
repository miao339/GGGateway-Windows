package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull

internal class OutputContinuation private constructor(val totalLimit: Long) {
    private val seenCheckpoints = mutableMapOf<String, Long>()
    var roundLimit = minOf(totalLimit, ROUND_SIZE)
        private set
    var number = 1
        private set
    var token: String? = null
        private set
    var previousUsage: Usage? = null
        private set

    fun request(original: JsonArray): JsonArray {
        val body = original.toMutableList()
        val config = original.at(WireEncoder.CONFIG).items.toMutableList()
        config.setSlot(WireEncoder.CONTINUE_OUTPUT, requireNotNull(value(1)))
        config.setSlot(WireEncoder.MAX_TOKENS, requireNotNull(value(roundLimit)))
        body.setSlot(WireEncoder.CONFIG, JsonArray(config))
        body.setSlot(WireEncoder.REQUEST_FLAG, JsonNull)
        token?.let { body.setSlot(WireEncoder.CHECKPOINT, requireNotNull(value(it))) }
        return JsonArray(body)
    }

    fun advance(next: String, usage: Usage?) {
        if (number >= 64) throw GatewayFailure(502, "长输出已达到续写轮数上限。")
        val ceiling = roundLimit + minOf(ROUND_SIZE, totalLimit - roundLimit)
        if (seenCheckpoints.put(next, ceiling) == ceiling) throw GatewayFailure(502, "上游重复返回同一续写 token，生成无法继续推进。")
        token = next
        roundLimit = ceiling
        number++
        if (usage != null) previousUsage = usage
    }

    companion object {
        private const val ROUND_SIZE = 32_768L

        fun create(model: CatalogModel, wire: JsonArray): OutputContinuation? {
            val max = model.continuationLimit?.takeIf { it > 0 } ?: return null
            val raw = wire.at(WireEncoder.CONFIG)[WireEncoder.MAX_TOKENS].present
            val requested = if (raw != null) {
                val tokens = raw.long ?: raw.number?.takeIf { it > 0 && it % 1.0 == 0.0 }?.toLong()
                tokens?.takeIf { it > 0 } ?: return null
            } else model.outputLimit?.takeIf { it > 0 } ?: ROUND_SIZE
            return OutputContinuation(minOf(max, requested))
        }
    }
}

internal class OutputRound(private val continuation: OutputContinuation?, initialResponseId: String?) {
    private var checkpoint: String? = null
    private var requested = false
    private var pendingLength: GenerationChunk? = null
    private var lengthCheckpoint: String? = null
    private var usage: Usage? = null
    var responseId: String? = initialResponseId
        private set
    val cumulativeUsage: Usage? get() = usage?.let { continuation?.previousUsage?.appendRound(it) ?: it } ?: continuation?.previousUsage

    fun process(chunk: GenerationChunk): GenerationChunk {
        if (continuation == null && chunk.finish == "CONTINUATION") throw GatewayFailure(502, "上游要求续写，但模型目录中没有续写能力。")
        if (responseId == null) responseId = chunk.responseId
        chunk.usage?.let { usage = usage?.merge(it) ?: it }
        if (continuation == null) return chunk.copy(responseId = responseId, usage = cumulativeUsage.takeIf { chunk.usage != null })
        chunk.checkpoint?.let {
            checkpoint = it
            if (pendingLength != null) lengthCheckpoint = it
        }
        when (chunk.finish) {
            "CONTINUATION" -> { requested = true; pendingLength = null }
            "MAX_TOKENS" -> if (continuation.roundLimit < continuation.totalLimit && pendingLength == null) {
                pendingLength = GenerationChunk(finish = chunk.finish, finishMessage = chunk.finishMessage)
                lengthCheckpoint = chunk.checkpoint
            }
            null -> Unit
            else -> { pendingLength = null; lengthCheckpoint = null }
        }
        val hidesFinish = requested || pendingLength != null
        return chunk.copy(finish = chunk.finish.takeUnless { hidesFinish }, finishMessage = chunk.finishMessage.takeUnless { hidesFinish },
            checkpoint = null, usage = cumulativeUsage.takeIf { chunk.usage != null }, responseId = responseId)
    }

    fun next(): String? = if (requested) checkpoint ?: throw GatewayFailure(502, "上游要求续写，但响应缺少续写 token。")
        else lengthCheckpoint.takeIf { pendingLength != null }

    fun lengthFinish(): GenerationChunk? = pendingLength?.takeIf { !requested && lengthCheckpoint == null }?.copy(responseId = responseId)
}

internal fun MutableList<JsonElement>.setSlot(slot: Int, value: JsonElement) {
    while (size <= slot) add(JsonNull)
    this[slot] = value
}
