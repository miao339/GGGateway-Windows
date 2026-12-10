package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.UUID

internal class ThoughtSignatures {
    private data class Entry(val signature: String, val expiration: Long)
    private val entries = LinkedHashMap<Pair<String, String>, Entry>(64, 0.75f, true)

    @Synchronized
    fun put(model: String, id: String, signature: String?) {
        if (id.isBlank() || signature.isNullOrBlank() || signature.length > 65_536) return
        entries[model to id] = Entry(signature, System.currentTimeMillis() + 7_200_000)
        while (entries.size > 512) entries.remove(entries.keys.first())
    }

    @Synchronized
    fun get(model: String, id: String): String? {
        val key = model to id
        val entry = entries[key] ?: return null
        if (entry.expiration > System.currentTimeMillis()) return entry.signature
        entries.remove(key)
        return null
    }
}

internal object RequestConversion {
    fun gemini(protocol: ApiProtocol, raw: JsonObject, spec: ModelSpec, signatures: ThoughtSignatures): JsonObject {
        val converted = when (protocol) {
            ApiProtocol.GEMINI -> normalize(raw, GeminiContext.REQUEST)
            else -> messages(raw, spec)
        }
        val contents = converted["contents"].items
        if (contents.isEmpty()) throw GatewayFailure(400, "No valid conversation messages found")
        val config = converted["generationConfig"].fields.toMutableMap()
        config.remove("presencePenalty")
        config.remove("frequencyPenalty")
        val thinking = (config.remove("thinkingConfig").present ?: config.remove("thinking_config")).fields.toMutableMap()
        if (thinking["includeThoughts"].boolean == null) thinking["includeThoughts"] = requireNotNull(value(true))
        val requestedLevel = (thinking.remove("thinkingLevel").text ?: thinking.remove("thinking_level").text)?.trim()?.uppercase()
        val aliasBudget = thinking.remove("thinking_budget")?.wholeInt
        val budget = thinking["thinkingBudget"].wholeInt ?: aliasBudget
        if (budget != null) {
            thinking["thinkingBudget"] = requireNotNull(value(budget))
        }
        val suffixLevel = spec.thinking
        val explicitlyDisabled = requestedLevel == "NONE" || budget == 0
        if (suffixLevel != null) {
            if (spec.model.supportsThinkingLevelControl) {
                val resolved = spec.model.clampThinkingLevel(suffixLevel) ?: suffixLevel
                thinking["thinkingLevel"] = requireNotNull(value(resolved))
                thinking.remove("thinkingBudget")
            } else {
                legacyThinkingBudget(suffixLevel)?.let { thinking["thinkingBudget"] = requireNotNull(value(it)) }
            }
        } else if (explicitlyDisabled) {
            val lowestLevel = spec.model.effectiveThinkingLevels.firstOrNull()
            if (lowestLevel != null) {
                thinking["thinkingLevel"] = requireNotNull(value(lowestLevel))
                thinking.remove("thinkingBudget")
            } else {
                thinking["includeThoughts"] = requireNotNull(value(false))
                thinking["thinkingBudget"] = requireNotNull(value(0))
            }
        } else if (spec.model.supportsThinkingLevelControl) {
            val resolved = requestedLevel?.let(spec.model::clampThinkingLevel)
            if (resolved != null) {
                thinking["thinkingLevel"] = requireNotNull(value(resolved))
                thinking.remove("thinkingBudget")
            }
        } else if (requestedLevel != null && budget == null) {
            legacyThinkingBudget(requestedLevel)?.let { thinking["thinkingBudget"] = requireNotNull(value(it)) }
        }
        config["thinkingConfig"] = JsonObject(thinking)
        return JsonObject(converted.fields + mapOf("contents" to JsonArray(inject(contents, spec.model.name, signatures)),
            "generationConfig" to JsonObject(config)))
    }

    private fun messages(request: JsonObject, spec: ModelSpec): JsonObject {
        val messages = request["messages"].items
        if (messages.isEmpty()) throw GatewayFailure(400, "messages must be a non-empty array")
        val system = mutableListOf<String>()
        val contents = mutableListOf<JsonObject>()
        val namesById = mutableMapOf<String, String>()
        val onlySystem = messages.all { it["role"].text?.lowercase() in setOf("system", "developer") }
        var collectingSystem = true
        for (message in messages) {
            val role = message["role"].text.orEmpty().trim().lowercase()
            if (collectingSystem && !onlySystem && role in setOf("system", "developer")) {
                system.addAll(textParts(message["content"]))
                continue
            }
            collectingSystem = false
            val body = message["content"]
            if (role == "tool") {
                val id = message["tool_call_id"].text.orEmpty()
                val name = message["name"].text?.takeIf(String::isNotBlank) ?: namesById[id] ?: "tool"
                val parts = toolResult(id, name, body)
                val last = contents.lastOrNull()
                if (last["role"].text == "user" && last["parts"].items.firstOrNull()?.get("functionResponse") != null) {
                    contents[contents.lastIndex] = content("user", last["parts"].items + parts)
                } else contents.add(content("user", parts))
                continue
            }
            val parts = openAIContent(body).toMutableList().apply {
                for (tool in message["tool_calls"].items) {
                    val name = tool["function"]["name"].text?.trim()?.takeIf(String::isNotEmpty) ?: continue
                    val id = tool["id"].text.orEmpty()
                    if (id.isNotEmpty()) namesById[id] = name
                    val args = tool["function"]["arguments"]
                    val parsed = args as? JsonObject ?: args.text?.let { parseStrictJsonOrNull(it) as? JsonObject }
                    add(functionCall(name, id, parsed))
                }
            }
            if (parts.isEmpty()) continue
            contents.add(content(if (role in setOf("assistant", "model")) "model" else "user", parts))
        }
        val tools = tools(request)
        val format = request["response_format"]
        val stop = request["stop"]
        val stops = stop.text?.let { listOfNotNull(value(it.takeIf(String::isNotEmpty))) } ?: stop.items.filter { !it.text.isNullOrEmpty() }
        val config = objectOf("temperature" to request["temperature"].present, "topP" to request["top_p"].present, "topK" to request["top_k"].present,
            "maxOutputTokens" to (request["max_completion_tokens"].present ?: request["max_tokens"].present),
            "stopSequences" to JsonArray(stops).takeIf { stops.isNotEmpty() },
            "responseMimeType" to value("application/json".takeIf { format["type"].text in setOf("json_object", "json_schema") }),
            "responseSchema" to format["json_schema"]["schema"].present,
            "thinkingConfig" to thinking(request, spec))
        return objectOf("contents" to JsonArray(contents), "generationConfig" to config,
            "systemInstruction" to content("user", listOf(text(system.joinToString("\n\n")))).takeIf { system.isNotEmpty() },
            "tools" to JsonArray(tools).takeIf { tools.isNotEmpty() }, "toolConfig" to toolChoice(request["tool_choice"]))
    }

    private fun content(role: String, parts: List<JsonElement>) = objectOf("role" to value(role), "parts" to JsonArray(parts))
    private fun text(text: String) = objectOf("text" to value(text))
    private fun inline(mime: String, data: String) = objectOf("inlineData" to objectOf("mimeType" to value(mime), "data" to value(data)))

    private fun textParts(content: JsonElement?): List<String> = content.text?.takeIf(String::isNotBlank)?.let(::listOf)
        ?: content.items.mapNotNull { it["text"].text?.takeIf(String::isNotBlank) }

    private fun openAIContent(content: JsonElement?): List<JsonObject> {
        val simple = content.text ?: content["text"].text
        if (simple != null) return listOf(text(simple)).takeUnless { simple.isEmpty() }.orEmpty()
        return content.items.mapNotNull { block ->
            when (block["type"].text) {
                "text" -> block["text"].text?.takeIf(String::isNotEmpty)?.let(::text)
                "image_url" -> dataUri(block["image_url"]["url"].text ?: block["image_url"].text)
                "input_audio" -> {
                    val audio = block["input_audio"]
                    val data = audio["data"].text?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
                    dataUri(data) ?: inline(audio["mime_type"].text ?: audio["mimeType"].text ?: "audio/${audio["format"].text ?: "wav"}", data)
                }
                else -> null
            }
        }
    }

    private fun dataUri(url: String?): JsonObject? {
        if (url == null || !url.startsWith("data:")) return null
        val comma = url.indexOf(',')
        if (comma < 12 || comma == url.lastIndex) return null
        val header = url.substring(5, comma)
        if (!header.endsWith(";base64")) return null
        return inline(header.removeSuffix(";base64").ifBlank { "application/octet-stream" }, url.substring(comma + 1))
    }

    private fun functionCall(name: String, id: String, args: JsonObject?) = objectOf("functionCall" to objectOf(
        "name" to value(name), "id" to value(id.takeIf(String::isNotEmpty)), "args" to (args ?: JsonObject(emptyMap()))))

    private fun toolResult(id: String, name: String, body: JsonElement?): List<JsonObject> {
        val input = if (body is JsonArray) value(textParts(body).joinToString("\n")) else body.present
        val string = input.text
        val parsed = string?.takeIf(String::isNotBlank)?.let(::parseStrictJsonOrNull) ?: input
        val response = parsed as? JsonObject ?: objectOf("result" to (parsed ?: value("")))
        val media = openAIContent(body).filter { it["inlineData"] != null }
        return listOf(objectOf("functionResponse" to objectOf("name" to value(name), "id" to value(id.takeIf(String::isNotEmpty)), "response" to response))) + media
    }

    private fun thinking(request: JsonObject, spec: ModelSpec): JsonObject {
        val extra = request["extra_body"]
        val google = extra["google"]["thinking_config"].present ?: extra["google"]["thinkingConfig"]
        val candidates = listOf(request, extra, google)
        val explicit = request["thinking"].present ?: extra["thinking"]
        val type = explicit["type"].text?.trim()?.lowercase()
        val level = candidates.firstNotNullOfOrNull { it["thinking_level"].text ?: it["thinkingLevel"].text }
        val budget = candidates.firstNotNullOfOrNull { it["thinking_budget"].wholeInt ?: it["thinkingBudget"].wholeInt }
        val include = candidates.firstNotNullOfOrNull { it["include_thoughts"].boolean ?: it["includeThoughts"].boolean }
        val effort = candidates.firstNotNullOfOrNull { it["reasoning_effort"].text ?: it["reasoning"]["effort"].text }
        if (spec.thinking != null) {
            return objectOf("includeThoughts" to value(include ?: true))
        }
        val supportsLevels = spec.model.supportsThinkingLevelControl
        val lowestLevel = spec.model.effectiveThinkingLevels.firstOrNull()

        fun control(raw: String): JsonObject {
            val normalized = raw.trim().uppercase()
            if (normalized == "NONE") {
                return if (lowestLevel != null) {
                    objectOf("includeThoughts" to value(include ?: true), "thinkingLevel" to value(lowestLevel))
                } else {
                    objectOf("includeThoughts" to value(false), "thinkingBudget" to value(0))
                }
            }
            if (supportsLevels) {
                val resolvedLevel = spec.model.clampThinkingLevel(normalized)
                return objectOf("includeThoughts" to value(include ?: true), "thinkingLevel" to value(resolvedLevel))
            }
            return objectOf("includeThoughts" to value(include ?: true), "thinkingBudget" to value(legacyThinkingBudget(normalized)))
        }

        val hasThinkingObject = explicit is JsonObject
        return when {
            type == "disabled" -> control("none")
            type == "enabled" -> {
                val tokens = explicit["budget_tokens"].wholeInt ?: explicit["budgetTokens"].wholeInt
                if (tokens == 0 && lowestLevel != null) {
                    objectOf("includeThoughts" to value(include ?: true), "thinkingLevel" to value(lowestLevel))
                } else if (tokens == null && supportsLevels) {
                    control(if (spec.model.supportsThinkingVariant("HIGH")) "high" else spec.model.effectiveThinkingLevels.last())
                } else {
                    objectOf("includeThoughts" to value(include ?: (tokens != 0)), "thinkingBudget" to value(tokens ?: 1024))
                }
            }
            type == "adaptive" -> control(effort ?: "high")
            hasThinkingObject -> objectOf("includeThoughts" to value(include ?: true))
            level != null -> control(level)
            budget != null -> if (budget == 0 && lowestLevel != null) {
                objectOf("includeThoughts" to value(include ?: true), "thinkingLevel" to value(lowestLevel))
            } else {
                objectOf("includeThoughts" to value(include ?: (budget != 0)), "thinkingBudget" to value(budget))
            }
            effort != null -> control(effort)
            else -> objectOf("includeThoughts" to value(include ?: true))
        }
    }

    private fun legacyThinkingBudget(level: String): Int? = when (level) {
        "MINIMAL" -> 1
        "LOW" -> 1024
        "MEDIUM" -> 16_000
        "HIGH", "XHIGH", "MAX" -> 32_000
        else -> null
    }

    private fun tools(request: JsonObject): List<JsonObject> = buildList {
        var search = request["web_search_options"] is JsonObject
        val declarations = request["tools"].items.mapNotNull { tool ->
            val type = tool["type"].text.orEmpty().lowercase()
            if (type == "google_search" || tool["googleSearch"].present != null) {
                search = true
                return@mapNotNull null
            }
            if (type != "function") return@mapNotNull null
            val fields = tool["function"]
            val name = fields["name"].text?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            objectOf("name" to value(name), "description" to value(fields["description"].text),
                "parameters" to fields["parameters"].present)
        }
        if (search) add(objectOf("googleSearch" to JsonObject(emptyMap())))
        if (declarations.isNotEmpty()) add(objectOf("functionDeclarations" to JsonArray(declarations)))
    }

    private fun toolChoice(choice: JsonElement?): JsonObject? {
        if (choice.present == null) return null
        val instruction = choice.text ?: choice["type"].text
        val name = choice["function"]["name"].text?.trim()?.takeIf(String::isNotEmpty)
        val mode = when (instruction?.lowercase()) {
            "none" -> "NONE"
            "auto" -> "AUTO"
            "function", "required" -> "ANY"
            else -> "VALIDATED"
        }
        return objectOf("functionCallingConfig" to objectOf("mode" to value(mode), "allowedFunctionNames" to name?.let { wireList(value(it)) }))
    }

    private fun inject(contents: List<JsonElement>, model: String, signatures: ThoughtSignatures): List<JsonElement> {
        val lastUser = contents.indexOfLast { content ->
            content["role"].text.equals("user", true) && content["parts"].items.isNotEmpty() && content["parts"].items.none { it["functionResponse"] is JsonObject }
        }
        val requires = model.startsWith("gemini-3") || model.startsWith("gemini-4")
        return contents.mapIndexed { index, content ->
            if (content !is JsonObject) return@mapIndexed content
            var first = true
            val parts = content["parts"].items.map { part ->
                val call = part["functionCall"]
                if (call !is JsonObject || part !is JsonObject) return@map part
                val fallback = first && requires && index > lastUser
                first = false
                if (!part["thoughtSignature"].text.isNullOrBlank()) return@map part
                val signature = signatures.get(model, call["id"].text.orEmpty()) ?: "context_engineering_is_the_way_to_go".takeIf { fallback }
                if (signature != null) JsonObject(part + ("thoughtSignature" to requireNotNull(value(signature)))) else part
            }
            JsonObject(content + ("parts" to JsonArray(parts)))
        }
    }

    private enum class GeminiContext(val aliases: Map<String, String> = emptyMap()) {
        REQUEST(mapOf("system_instruction" to "systemInstruction", "safety_settings" to "safetySettings", "generation_config" to "generationConfig", "tool_config" to "toolConfig")),
        GENERATION(mapOf("stop_sequences" to "stopSequences", "max_output_tokens" to "maxOutputTokens", "top_p" to "topP", "top_k" to "topK",
            "response_mime_type" to "responseMimeType", "response_schema" to "responseSchema", "response_json_schema" to "responseJsonSchema",
            "response_modalities" to "responseModalities", "media_resolution" to "mediaResolution", "thinking_config" to "thinkingConfig")),
        THINKING(mapOf("include_thoughts" to "includeThoughts", "thinking_level" to "thinkingLevel", "thinking_budget" to "thinkingBudget")),
        CONTENT, RESPONSE,
        PART(mapOf("inline_data" to "inlineData", "file_data" to "fileData", "function_call" to "functionCall", "function_response" to "functionResponse",
            "executable_code" to "executableCode", "code_execution_result" to "codeExecutionResult", "thought_signature" to "thoughtSignature")),
        MEDIA(mapOf("mime_type" to "mimeType", "file_uri" to "fileUri")),
        TOOL(mapOf("function_declarations" to "functionDeclarations", "google_search" to "googleSearch", "code_execution" to "codeExecution",
            "google_maps" to "googleMaps", "url_context" to "urlContext")),
        DECLARATION(mapOf("parameters_json_schema" to "parametersJsonSchema")),
        TOOL_CONFIG(mapOf("function_calling_config" to "functionCallingConfig")),
        FUNCTION_CALLING(mapOf("allowed_function_names" to "allowedFunctionNames"));

        fun child(key: String): GeminiContext? = when (this) {
            REQUEST -> when (key) {
                "generationConfig" -> GENERATION
                "contents", "systemInstruction" -> CONTENT
                "tools" -> TOOL
                "toolConfig" -> TOOL_CONFIG
                else -> null
            }
            GENERATION -> THINKING.takeIf { key == "thinkingConfig" }
            CONTENT, RESPONSE -> PART.takeIf { key == "parts" }
            PART -> when (key) { "inlineData", "fileData" -> MEDIA; "functionResponse" -> RESPONSE; else -> null }
            TOOL -> DECLARATION.takeIf { key == "functionDeclarations" }
            TOOL_CONFIG -> FUNCTION_CALLING.takeIf { key == "functionCallingConfig" }
            else -> null
        }
    }

    private fun normalize(raw: JsonObject, context: GeminiContext): JsonObject = JsonObject(buildMap {
        for ((key, field) in raw) {
            val canonical = context.aliases[key] ?: key
            if (canonical != key && raw[canonical].present != null) continue
            if (canonical == key && field.present == null && context.aliases.any { it.value == key && raw[it.key].present != null }) continue
            val child = context.child(canonical)
            put(canonical, when {
                child == null -> field
                field is JsonObject -> normalize(field, child)
                field is JsonArray -> JsonArray(field.map { if (it is JsonObject) normalize(it, child) else it })
                else -> field
            })
        }
    })
}

internal fun toolCallId() = "call_" + UUID.randomUUID().toString().replace("-", "").take(24)
