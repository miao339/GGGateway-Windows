package com.gggateway.gateway

import kotlinx.serialization.json.*

private val searchTypes = Regex("""(?:web_search(?:_preview)?(?:_\d{4}_?\d{2}_?\d{2})?|google_?search)""")
private val searchKeys = setOf("google_search", "googleSearch", "web_search", "webSearch")

/** Normalize explicit client opt-ins before the ordinary OpenAI / Gemini conversion. */
internal fun normalizeSearchTools(request: JsonObject): JsonObject {
    fun enabled(e: JsonElement?) = e == JsonPrimitive(true) || (e is JsonObject && e["enabled"] != JsonPrimitive(false))
    val choice = request["tool_choice"]
    val disabled = (choice.text ?: choice["type"].text).equals("none", ignoreCase = true)
    var search = (request["web_search_options"] is JsonObject && enabled(request["web_search_options"])) ||
        request["enable_web_search"] == JsonPrimitive(true) || searchKeys.any { enabled(request[it]) }
    var options = JsonObject(emptyMap())
    var changed = false
    val tools = request["tools"].items.mapNotNull { tool ->
        if (tool !is JsonObject) return@mapNotNull tool
        if (searchTypes.matches(tool["type"].text.orEmpty().lowercase())) {
            changed = true
            if (tool["enabled"] != JsonPrimitive(false)) search = true
            return@mapNotNull null
        }
        val keys = tool.keys.intersect(searchKeys)
        if (keys.isEmpty()) return@mapNotNull tool
        changed = true
        for (key in keys) {
            if (enabled(tool[key])) search = true
            if (key.startsWith("google") && tool[key] is JsonObject) options = tool.getValue(key) as JsonObject
        }
        JsonObject(tool - keys).takeIf { it.isNotEmpty() }
    }.toMutableList()
    if (!search && !changed && request["web_search_options"] !is JsonObject) return request
    if (search && !disabled) tools.add(objectOf("googleSearch" to options))
    return JsonObject(request.toMutableMap().apply {
        remove("web_search_options")
        if (tools.isEmpty()) remove("tools") else put("tools", JsonArray(tools))
    })
}
