package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal object WireEncoder {
    private object RequestSlot {
        const val MODEL = 0
        const val CONTENTS = 1
        const val SAFETY = 2
        const val CONFIG = 3
        const val PROOF = 4
        const val SYSTEM = 5
        const val TOOLS = 6
        const val REQUEST_FLAG = 10
        const val CHECKPOINT = 16
    }

    private object ConfigSlot {
        const val STOP = 1
        const val MAX_TOKENS = 3
        const val TEMPERATURE = 4
        const val TOP_P = 5
        const val TOP_K = 6
        const val RESPONSE_MIME_TYPE = 7
        const val RESPONSE_SCHEMA = 8
        const val PRESENCE_PENALTY = 9
        const val FREQUENCY_PENALTY = 10
        const val IMAGE_OUTPUT = 14
        const val THINKING = 16
        const val MEDIA_RESOLUTION = 17
        const val CONTINUE_OUTPUT = 45
    }

    private object PartSlot {
        const val TEXT = 1
        const val INLINE_DATA = 2
        const val FILE_DATA = 5
        const val EXECUTABLE_CODE = 8
        const val CODE_RESULT = 9
        const val FUNCTION_CALL = 10
        const val FUNCTION_RESPONSE = 11
        const val THOUGHT = 12
        const val THOUGHT_SIGNATURE = 14
    }

    private object SchemaSlot {
        const val TYPE = 0
        const val FORMAT = 1
        const val DESCRIPTION = 2
        const val NULLABLE = 3
        const val ENUM_VALUES = 4
        const val ITEMS = 5
        const val PROPERTIES = 6
        const val REQUIRED = 7
        const val MIN_PROPERTIES = 8
        const val MAX_PROPERTIES = 9
        const val MINIMUM = 10
        const val MAXIMUM = 11
        const val MIN_LENGTH = 12
        const val MAX_LENGTH = 13
        const val PATTERN = 14
        const val EXAMPLE = 15
        const val ANY_OF = 17
        const val MAX_ITEMS = 20
        const val MIN_ITEMS = 21
        const val PROPERTY_ORDERING = 22
    }

    const val CONFIG = RequestSlot.CONFIG
    const val PROOF = RequestSlot.PROOF
    const val REQUEST_FLAG = RequestSlot.REQUEST_FLAG
    const val CHECKPOINT = RequestSlot.CHECKPOINT
    const val MAX_TOKENS = ConfigSlot.MAX_TOKENS
    const val CONTINUE_OUTPUT = ConfigSlot.CONTINUE_OUTPUT

    fun encode(body: JsonObject, model: String): JsonArray {
        val settings = body["safetySettings"].items.mapNotNull(::safety)
        val tools = encodeTools(body["tools"].items, body["toolConfig"])
        return wire(
            RequestSlot.MODEL to value("models/$model"),
            RequestSlot.CONTENTS to JsonArray(body["contents"].items.mapNotNull(::content)),
            RequestSlot.SAFETY to JsonArray(settings).takeIf { it.isNotEmpty() },
            RequestSlot.CONFIG to config(body["generationConfig"]),
            RequestSlot.SYSTEM to content(body["systemInstruction"]),
            RequestSlot.TOOLS to JsonArray(tools).takeIf { it.isNotEmpty() },
            RequestSlot.REQUEST_FLAG to value(1),
        )
    }

    fun contentDigest(request: JsonArray): String {
        val fragments = buildList {
            for (turn in request.at(RequestSlot.CONTENTS).items) {
                for (part in turn[0].items) {
                    add(digestFragment(part))
                }
            }
        }
        return shaHex("SHA-256", fragments.joinToString(" "))
    }

    private fun digestFragment(part: JsonElement): String = when {
        part[PartSlot.TEXT].text != null -> part[PartSlot.TEXT].text.orEmpty()
        part[PartSlot.INLINE_DATA] is JsonArray -> part[PartSlot.INLINE_DATA][1].text.orEmpty()
        part[PartSlot.FILE_DATA] is JsonArray -> part[PartSlot.FILE_DATA][0].text.orEmpty()
        else -> ""
    }

    fun promptSample(request: JsonArray): String {
        for (content in request.at(RequestSlot.CONTENTS).items.asReversed()) {
            val role = content[1].text?.trim()?.lowercase() ?: "user"
            if (role != "user") continue
            for (part in content[0].items.asReversed()) {
                val text = part[PartSlot.TEXT].text?.trim()
                if (!text.isNullOrEmpty()) return text.takeUtf16Safe(256)
            }
        }
        return ""
    }

    private fun content(node: JsonElement?): JsonArray? {
        val parts = node["parts"].items.mapNotNull(::part)
        if (parts.isEmpty()) return null
        return wireList(JsonArray(parts), value(node["role"].text?.trim()?.ifEmpty { "user" } ?: "user"))
    }

    private fun part(node: JsonElement): JsonArray? {
        val signature = value(node["thoughtSignature"].text?.takeIf { it.isNotEmpty() })
        (node["inlineData"] as? JsonObject)?.let { return wire(PartSlot.INLINE_DATA to inline(it), PartSlot.THOUGHT_SIGNATURE to signature) }
        (node["fileData"] as? JsonObject)?.let {
            return wire(
                PartSlot.FILE_DATA to wireList(value(it["mimeType"].text.orEmpty()), value(it["fileUri"].text.orEmpty())),
                PartSlot.THOUGHT_SIGNATURE to signature,
            )
        }
        (node["functionCall"] as? JsonObject)?.let {
            return wire(
                PartSlot.FUNCTION_CALL to wire(
                    0 to value(it["name"].text.orEmpty()),
                    1 to struct(it["args"]),
                    2 to value(it["id"].text?.takeIf(String::isNotEmpty)),
                ),
                PartSlot.THOUGHT_SIGNATURE to signature,
            )
        }
        (node["functionResponse"] as? JsonObject)?.let {
            val parts = it["parts"].items.mapNotNull { entry -> (entry["inlineData"] as? JsonObject)?.let { wireList(inline(it)) } }
            return wire(
                PartSlot.FUNCTION_RESPONSE to wire(
                    0 to value(it["name"].text.orEmpty()),
                    1 to struct(it["response"]),
                    2 to value(it["id"].text?.takeIf(String::isNotEmpty)),
                    7 to JsonArray(parts).takeIf { parts.isNotEmpty() },
                ),
                PartSlot.THOUGHT_SIGNATURE to signature,
            )
        }
        (node["executableCode"] as? JsonObject)?.let {
            return wire(
                PartSlot.EXECUTABLE_CODE to wireList(
                    value(if (it["language"].text.equals("PYTHON", true)) 1 else 0),
                    value(it["code"].text.orEmpty()),
                ),
                PartSlot.THOUGHT_SIGNATURE to signature,
            )
        }
        (node["codeExecutionResult"] as? JsonObject)?.let {
            val outcome = when (it["outcome"].text?.uppercase()) {
                "OUTCOME_FAILED" -> 2
                "OUTCOME_DEADLINE_EXCEEDED" -> 3
                else -> 1
            }
            return wire(
                PartSlot.CODE_RESULT to wireList(value(outcome), value(it["output"].text.orEmpty())),
                PartSlot.THOUGHT_SIGNATURE to signature,
            )
        }
        val thought = node["thought"].boolean == true
        val text = node["text"].text
        if (text == null && signature == null && !thought) return null
        return wire(
            PartSlot.TEXT to value(text.orEmpty()),
            PartSlot.THOUGHT to value(1.takeIf { thought }),
            PartSlot.THOUGHT_SIGNATURE to signature,
        )
    }

    private fun inline(data: JsonObject) = wireList(value(data["mimeType"].text ?: data["mime_type"].text.orEmpty()), value(data["data"].text.orEmpty()))

    private fun struct(data: JsonElement?, depth: Int = 0): JsonArray = wireList(JsonArray(data.fields.toSortedMap().map { (key, field) ->
        wireList(value(key), scalar(field, depth + 1))
    }))

    private fun scalar(node: JsonElement, depth: Int = 0): JsonArray {
        if (depth >= 64) throw GatewayFailure(400, "Tool data is nested too deeply")
        return when (node) {
            JsonNull -> wireList(value(0))
            is JsonObject -> wire(4 to struct(node, depth))
            is JsonArray -> wire(5 to wireList(JsonArray(node.map { scalar(it, depth + 1) })))
            is JsonPrimitive -> when {
                node.isString -> wire(2 to node)
                node.content == "true" || node.content == "false" -> wire(3 to node)
                isValidStrictJsonNumber(node) -> wire(1 to node)
                else -> wire(2 to JsonPrimitive(node.content))
            }
        }
    }

    private val categories = listOf("HARASSMENT", "HATE_SPEECH", "SEXUALLY_EXPLICIT", "DANGEROUS_CONTENT")
    private val thresholds = listOf("BLOCK_LOW_AND_ABOVE", "BLOCK_MEDIUM_AND_ABOVE", "BLOCK_ONLY_HIGH", "BLOCK_NONE", "OFF")
    private fun safety(node: JsonElement): JsonArray? {
        val category = categories.indexOf(node["category"].text?.trim()?.uppercase()?.removePrefix("HARM_CATEGORY_"))
        val threshold = thresholds.indexOf(node["threshold"].text?.trim()?.uppercase())
        if (category < 0 || threshold < 0) return null
        return wire(2 to value(category + 7), 3 to value(threshold + 1))
    }

    private fun config(node: JsonElement?): JsonArray? {
        val stop = node["stopSequences"].items.filter { !it.text.isNullOrEmpty() }
        val schema = (node["responseSchema"] as? JsonObject) ?: (node["responseJsonSchema"] as? JsonObject)
        val modalities = node["responseModalities"].items.mapNotNull { it.text?.uppercase() }
        val image = if ("IMAGE" in modalities) wire(0 to value(1), 1 to value(1.takeIf { "TEXT" in modalities })) else null
        return wire(
            ConfigSlot.STOP to JsonArray(stop).takeIf { stop.isNotEmpty() },
            ConfigSlot.MAX_TOKENS to number(node["maxOutputTokens"]),
            ConfigSlot.TEMPERATURE to number(node["temperature"]),
            ConfigSlot.TOP_P to number(node["topP"]),
            ConfigSlot.TOP_K to number(node["topK"]),
            ConfigSlot.RESPONSE_MIME_TYPE to value(node["responseMimeType"].text?.takeIf(String::isNotEmpty)),
            ConfigSlot.RESPONSE_SCHEMA to schema?.takeIf { it.isNotEmpty() }?.let { schema(ToolSchema.clean(it)) },
            ConfigSlot.PRESENCE_PENALTY to number(node["presencePenalty"]),
            ConfigSlot.FREQUENCY_PENALTY to number(node["frequencyPenalty"]),
            ConfigSlot.IMAGE_OUTPUT to image,
            ConfigSlot.THINKING to thinking(node["thinkingConfig"].present ?: node["thinking_config"]),
            ConfigSlot.MEDIA_RESOLUTION to mediaResolution(node["mediaResolution"]),
        ).takeIf { it.isNotEmpty() }
    }

    private fun mediaResolution(node: JsonElement?): JsonElement? = number(node) ?: value(when (node.text?.trim()?.uppercase()) {
        "MEDIA_RESOLUTION_UNSPECIFIED" -> 0
        "MEDIA_RESOLUTION_LOW" -> 1
        "MEDIA_RESOLUTION_MEDIUM" -> 2
        "MEDIA_RESOLUTION_HIGH" -> 3
        else -> null
    })

    private val thinkingLevels = mapOf("LOW" to 1, "MEDIUM" to 2, "HIGH" to 3, "MINIMAL" to 4, "XHIGH" to 6)
    private fun thinking(node: JsonElement?): JsonArray? {
        val level = thinkingLevels[node["thinkingLevel"].text?.trim()?.uppercase() ?: node["thinking_level"].text?.trim()?.uppercase()]
        val budget = node["thinkingBudget"].wholeInt ?: node["thinking_budget"].wholeInt
        val include = node["includeThoughts"].boolean ?: node["include_thoughts"].boolean
        val mode = include?.let { if (it && (level != null || budget != 0)) 1 else 0 }
        return wire(0 to value(mode), 1 to value(budget?.takeIf { level == null && it >= -1 }), 3 to value(level)).takeIf { it.isNotEmpty() }
    }

    private fun encodeTools(tools: List<JsonElement>, configuration: JsonElement?): List<JsonElement> = buildList {
        val builtin = JsonArray(emptyList())
        val functions = mutableListOf<JsonArray>()
        for (tool in tools) {
            if (tool["codeExecution"].present != null) add(wire(0 to builtin))
            if (tool["googleSearch"].present != null) add(wire(3 to wire(1 to wireList(builtin))))
            if (tool["googleMaps"].present != null) add(wire(10 to builtin))
            if (tool["urlContext"].present != null) add(wire(7 to builtin))
            val declarations = (tool["functionDeclarations"] as? JsonArray) ?: (tool["function_declarations"] as? JsonArray)
            declarations?.mapNotNullTo(functions) { declaration ->
                val name = declaration["name"].text?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNullTo null
                val parameters = listOf("parameters", "parametersJsonSchema", "parameters_json_schema").firstNotNullOfOrNull {
                    declaration[it] as? JsonObject
                }
                wire(0 to value(name), 1 to value(declaration["description"].text?.takeIf(String::isNotEmpty)),
                    2 to parameters?.takeIf { it.isNotEmpty() }?.let { schema(ToolSchema.clean(it)) })
            }
        }
        val callConfig = configuration["functionCallingConfig"].present ?: configuration["function_calling_config"]
        val allowed = ((callConfig["allowedFunctionNames"] as? JsonArray) ?: callConfig["allowed_function_names"]).items.mapNotNull { it.text?.trim() }.toSet()
        val filtered = if (allowed.isEmpty()) functions else functions.filter { it.at(0).text in allowed }
        if (!callConfig["mode"].text.equals("NONE", true) && filtered.isNotEmpty()) add(wire(1 to JsonArray(filtered)))
    }

    private val types = listOf("", "STRING", "NUMBER", "INTEGER", "BOOLEAN", "ARRAY", "OBJECT", "NULL")
    private fun schema(node: JsonObject): JsonArray {
        val enums = node["enum"].items
        val type = node["type"].text?.let { types.indexOf(it.uppercase()).coerceAtLeast(0) } ?: when {
            node["properties"] is JsonObject -> 6
            node["items"] is JsonObject -> 5
            enums.isEmpty() -> 0
            enums.all { it.text == null && it.boolean != null } -> 4
            enums.all { it.text == null && it.long != null } -> 3
            enums.all { it.text == null && it.number != null } -> 2
            else -> 1
        }
        val properties = node["properties"].fields
        val order = node["propertyOrdering"].items.mapNotNull { it.text }.filter { it in properties }.distinct()
        val names = order + properties.keys.filterNot { it in order }.sorted()
        val encodedProperties = names.mapNotNull { name -> (properties[name] as? JsonObject)?.let { wireList(value(name), schema(it)) } }
        val items = (node["items"] as? JsonObject)?.let(::schema) ?: wireList(value(0)).takeIf { type == 5 }
        val alternatives = node["anyOf"].items.filterIsInstance<JsonObject>().map(::schema)
        return wire(
            SchemaSlot.TYPE to value(type),
            SchemaSlot.FORMAT to value(node["format"].text),
            SchemaSlot.DESCRIPTION to value(node["description"].text),
            SchemaSlot.NULLABLE to value(node["nullable"].boolean),
            SchemaSlot.ENUM_VALUES to JsonArray(enums.map { requireNotNull(value(it.text ?: it.toString())) }).takeIf { enums.isNotEmpty() },
            SchemaSlot.ITEMS to items,
            SchemaSlot.PROPERTIES to JsonArray(encodedProperties).takeIf { it.isNotEmpty() },
            SchemaSlot.REQUIRED to node["required"],
            SchemaSlot.MIN_PROPERTIES to number(node["minProperties"]),
            SchemaSlot.MAX_PROPERTIES to number(node["maxProperties"]),
            SchemaSlot.MINIMUM to number(node["minimum"]),
            SchemaSlot.MAXIMUM to number(node["maximum"]),
            SchemaSlot.MIN_LENGTH to number(node["minLength"]),
            SchemaSlot.MAX_LENGTH to number(node["maxLength"]),
            SchemaSlot.PATTERN to value(node["pattern"].text),
            SchemaSlot.EXAMPLE to node["example"].present?.let { scalar(it) },
            SchemaSlot.ANY_OF to JsonArray(alternatives).takeIf { it.isNotEmpty() },
            SchemaSlot.MAX_ITEMS to number(node["maxItems"]),
            SchemaSlot.MIN_ITEMS to number(node["minItems"]),
            SchemaSlot.PROPERTY_ORDERING to JsonArray(order.map(::JsonPrimitive)).takeIf { it.isNotEmpty() },
        )
    }

    private fun number(node: JsonElement?): JsonElement? = (node as? JsonPrimitive)?.takeIf(::isValidStrictJsonNumber)
}
