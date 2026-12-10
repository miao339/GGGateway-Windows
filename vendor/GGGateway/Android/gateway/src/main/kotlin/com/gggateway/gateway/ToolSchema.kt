package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

internal object ToolSchema {
    private val schemaFields = setOf("type", "format", "description", "nullable", "enum", "items", "properties", "required",
        "minProperties", "maxProperties", "minimum", "maximum", "minLength", "maxLength", "minItems", "maxItems", "pattern",
        "example", "anyOf", "oneOf", "allOf", "propertyOrdering")

    fun clean(root: JsonObject): JsonObject = filterRequired(Resolver(root).clean(root, 0, emptySet()))

    private fun filterRequired(schema: JsonObject): JsonObject {
        val result = schema.toMutableMap()
        val properties = schema["properties"] as? JsonObject
        if (properties != null) {
            result["properties"] = JsonObject(properties.mapValues { filterRequired(it.value as JsonObject) })
        }
        val required = schema["required"].items.filter { it.text in properties.orEmpty() }.distinct()
        if (required.isEmpty()) result.remove("required") else result["required"] = JsonArray(required)
        (schema["items"] as? JsonObject)?.let { result["items"] = filterRequired(it) }
        (schema["anyOf"] as? JsonArray)?.let { result["anyOf"] = JsonArray(it.map { branch -> filterRequired(branch as JsonObject) }) }
        return JsonObject(result)
    }

    private class Resolver(val root: JsonObject) {
        private var remaining = 4096

        fun clean(node: JsonObject, depth: Int, references: Set<String>): JsonObject {
            if (depth >= 24 || remaining-- <= 0) return JsonObject(emptyMap())
            val ref = node["\$ref"].text
            val refTarget = ref?.takeIf { it.startsWith("#/") && it !in references }?.let(::resolve)
            val branchRefs = if (refTarget != null) references + ref else references
            val result = node.filterKeys { it in schemaFields }.toMutableMap()
            val properties = result.remove("properties") as? JsonObject
            if (properties != null) {
                result["properties"] = JsonObject(buildMap {
                    for ((name, property) in properties) {
                        if (remaining <= 0) break
                        if (property is JsonObject) put(name, clean(property, depth + 1, references))
                    }
                })
            }
            if (node["items"] is JsonObject) result["items"] = clean(node["items"] as JsonObject, depth + 1, references)
            else result.remove("items")

            val anyOf = result.remove("anyOf")
            val union = (result.remove("oneOf").present ?: anyOf).items
            val branches = buildList {
                for (option in union) {
                    if (remaining <= 0) break
                    if (option is JsonObject) add(clean(option, depth + 1, references))
                }
            }
            val types = result["type"].items.mapNotNull { it.text?.uppercase() }
            if (types.isNotEmpty()) {
                val concrete = types.filter { it != "NULL" }.distinct()
                if ("NULL" in types && concrete.isNotEmpty()) result["nullable"] = requireNotNull(value(true))
                when (concrete.size) {
                    0 -> result["type"] = requireNotNull(value("NULL"))
                    1 -> result["type"] = requireNotNull(value(concrete.first()))
                    else -> {
                        result.remove("type")
                        result["anyOf"] = JsonArray(concrete.map { objectOf("type" to value(it)) })
                    }
                }
            } else {
                result["type"].text?.uppercase()?.let { result["type"] = requireNotNull(value(it)) }
            }

            if (branches.isNotEmpty()) {
                val concrete = branches.filterNot { it["type"].text == "NULL" }
                if (concrete.size < branches.size && concrete.isNotEmpty()) result["nullable"] = requireNotNull(value(true))
                when (concrete.size) {
                    0 -> result.putIfAbsent("type", requireNotNull(value("NULL")))
                    1 -> merge(result, concrete.first())
                    else -> result["anyOf"] = JsonArray(concrete)
                }
            }
            result.values.removeAll { it == JsonNull }
            if (refTarget != null && remaining > 0) merge(result, clean(refTarget, depth + 1, branchRefs))
            for (option in result.remove("allOf").items) {
                if (remaining <= 0) break
                if (option is JsonObject) merge(result, clean(option, depth + 1, references))
            }
            return JsonObject(result)
        }

        private fun resolve(pointer: String): JsonObject? = pointer.removePrefix("#/").split('/').fold(root as JsonElement?) { parent, component ->
            val key = component.replace("~1", "/").replace("~0", "~")
            if (parent is JsonArray) key.toIntOrNull()?.let { parent.getOrNull(it) } else parent[key]
        } as? JsonObject

        private fun merge(target: MutableMap<String, JsonElement>, branch: JsonObject) {
            for ((key, field) in branch) {
                when (key) {
                    "properties" -> {
                        val properties = target[key].fields.toMutableMap()
                        for ((name, property) in field.fields) {
                            val current = properties[name] as? JsonObject
                            properties[name] = if (current == null) property else JsonObject(current.toMutableMap().apply {
                                merge(this, property as JsonObject)
                            })
                        }
                        target[key] = JsonObject(properties)
                    }
                    "items" -> {
                        val current = target[key] as? JsonObject
                        target[key] = if (current == null) field else JsonObject(current.toMutableMap().apply { merge(this, field as JsonObject) })
                    }
                    "required" -> target[key] = JsonArray((target[key].items + field.items).distinct())
                    else -> target.putIfAbsent(key, field)
                }
            }
        }
    }
}
