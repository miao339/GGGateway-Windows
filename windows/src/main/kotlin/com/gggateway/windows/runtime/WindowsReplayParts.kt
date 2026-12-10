package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.serialization.json.*

/** A missing selection requests the entire archive, including unfamiliar part types. */
internal class WindowsReplayParts private constructor(val kinds: Set<String>) {
    companion object {
        private val supported = setOf("text", "thought", "tools")

        fun parse(value: JsonElement?): WindowsReplayParts? {
            if (value == null) return null
            if (value !is JsonArray || value.isEmpty() || value.size > supported.size)
                throw GatewayFailure(400, "请选择要回放的正文、原生思考或工具。")
            val kinds = value.mapNotNull { it.text }.toSet()
            if (kinds.size != value.size || !supported.containsAll(kinds))
                throw GatewayFailure(400, "回放类别无效或重复。")
            return WindowsReplayParts(kinds)
        }
    }

    fun select(native: JsonObject): JsonObject {
        val found = mutableSetOf<String>()
        val candidates = native["candidates"].items.map { candidate ->
            val content = candidate["content"] as? JsonObject ?: return@map candidate
            val parts = content["parts"].items
            val newIndices = IntArray(parts.size) { -1 }
            val kept = buildList<JsonElement> {
                parts.forEachIndexed { index, part ->
                    val kind = when {
                        part["functionCall"] is JsonObject || part["functionResponse"] is JsonObject -> "tools"
                        part["text"].text == null -> null
                        part["thought"].boolean == true -> "thought"
                        else -> "text"
                    }
                    if (kind != null && kind in kinds) {
                        newIndices[index] = size
                        add(part)
                        if (kind == "tools" || !part["text"].text.isNullOrEmpty()) found.add(kind)
                    }
                }
            }
            val filtered = candidate.jsonObject.toMutableMap()
            filtered["content"] = JsonObject(content + ("parts" to JsonArray(kept)))
            val grounding = filtered["groundingMetadata"] as? JsonObject
            if (grounding != null) {
                if ("text" in kinds && kept.any { it["text"].text != null && it["thought"].boolean != true })
                    filtered["groundingMetadata"] = remapGrounding(grounding, newIndices)
                else filtered.remove("groundingMetadata")
            }
            JsonObject(filtered)
        }
        if (!found.containsAll(kinds)) throw GatewayFailure(409, "记录没有所选类别的内容，请重新选择。")
        return JsonObject(native + ("candidates" to JsonArray(candidates)))
    }

    private fun remapGrounding(metadata: JsonObject, newIndices: IntArray): JsonObject {
        val supports = metadata["groundingSupports"] as? JsonArray ?: return metadata
        val kept = supports.mapNotNull { support ->
            val segment = support["segment"] as? JsonObject ?: return@mapNotNull null
            // Gemini defaults an omitted partIndex to zero.
            val index = if ("partIndex" in segment) segment["partIndex"].integer ?: return@mapNotNull null else 0
            val mapped = newIndices.getOrNull(index)?.takeIf { it >= 0 } ?: return@mapNotNull null
            JsonObject(support.jsonObject + ("segment" to JsonObject(segment + ("partIndex" to JsonPrimitive(mapped)))))
        }
        return JsonObject(metadata + ("groundingSupports" to JsonArray(kept)))
    }
}
