package com.gggateway.gateway

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest

internal val gatewayJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; coerceInputValues = true }

internal open class StoredEnumSerializer<E : Enum<E>>(
    serialName: String,
    values: List<E>,
    private val fallback: E,
    private val name: (E) -> String = { it.name },
) : KSerializer<E> {
    private val byName = values.associateBy(name)
    override val descriptor = PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: E) = encoder.encodeString(name(value))
    override fun deserialize(decoder: Decoder): E = byName[decoder.decodeString()] ?: fallback
}

internal val JsonElement?.text: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
internal val JsonElement?.integer: Int? get() = (this as? JsonPrimitive)?.intOrNull
internal val JsonElement?.wholeInt: Int?
    get() {
        val primitive = this as? JsonPrimitive ?: return null
        val text = primitive.content.trim()
        if (text.isEmpty() || !strictJsonNumberRegex.matches(text)) return null
        text.toIntOrNull()?.let { return it }
        val value = text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        if (value % 1.0 != 0.0 || value < Int.MIN_VALUE.toDouble() || value > Int.MAX_VALUE.toDouble()) return null
        return value.toInt()
    }
internal val JsonElement?.long: Long? get() = (this as? JsonPrimitive)?.longOrNull
internal val JsonElement?.number: Double? get() = (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
internal val JsonElement?.boolean: Boolean? get() = (this as? JsonPrimitive)?.booleanOrNull
internal val JsonElement?.fields: Map<String, JsonElement> get() = (this as? JsonObject).orEmpty()
internal val JsonElement?.items: List<JsonElement> get() = (this as? JsonArray).orEmpty()
internal val JsonElement?.present: JsonElement? get() = takeUnless { it == JsonNull }
internal operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
internal operator fun JsonElement?.get(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)
internal fun JsonElement?.at(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)

internal fun value(text: String?) = text?.let(::JsonPrimitive)
internal fun value(number: Number?) = number?.let(::JsonPrimitive)
internal fun value(boolean: Boolean?) = boolean?.let(::JsonPrimitive)
internal fun objectOf(vararg fields: Pair<String, JsonElement?>) = JsonObject(buildMap {
    fields.forEach { (key, field) -> if (field != null) put(key, field) }
})
internal fun wire(vararg fields: Pair<Int, JsonElement?>): JsonArray {
    val last = fields.maxOfOrNull { (index, field) -> if (field.present != null) index else -1 } ?: -1
    val slots = MutableList<JsonElement>(last + 1) { JsonNull }
    for ((index, field) in fields) if (index <= last && field != null) slots[index] = field
    return JsonArray(slots)
}
internal fun wireList(vararg values: JsonElement?) = JsonArray(values.map { it ?: JsonNull })
internal const val MAX_JSON_NESTING_DEPTH = 256

internal fun exceedsJsonNestingDepth(
    bytes: ByteArray,
    length: Int = bytes.size,
    maxDepth: Int = MAX_JSON_NESTING_DEPTH,
): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    val limit = minOf(length, bytes.size)
    for (i in 0 until limit) {
        val b = bytes[i].toInt() and 0xFF
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (b == '\\'.code) {
                escaped = true
            } else if (b == '"'.code) {
                inString = false
            }
            continue
        }
        when (b) {
            '"'.code -> inString = true
            '{'.code, '['.code -> {
                depth++
                if (depth > maxDepth) return true
            }
            '}'.code, ']'.code -> {
                if (depth > 0) depth--
            }
        }
    }
    return false
}

internal fun exceedsJsonNestingDepth(
    text: CharSequence,
    maxDepth: Int = MAX_JSON_NESTING_DEPTH,
): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    for (i in 0 until text.length) {
        val c = text[i]
        if (inString) {
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                inString = false
            }
            continue
        }
        when (c) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > maxDepth) return true
            }
            '}', ']' -> {
                if (depth > 0) depth--
            }
        }
    }
    return false
}

internal fun parseJson(body: String): JsonElement {
    val cleaned = body.trim().removePrefix(")]}'").trimStart()
    if (exceedsJsonNestingDepth(cleaned)) {
        throw IllegalArgumentException("JSON nesting depth exceeds limit")
    }
    return sanitizeJsonLoneSurrogates(gatewayJson.parseToJsonElement(cleaned))
}

private val strictJsonNumberRegex = Regex("""^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$""")

internal fun isValidStrictJsonNumber(primitive: JsonPrimitive): Boolean =
    !primitive.isString && strictJsonNumberRegex.matches(primitive.content) && primitive.doubleOrNull?.isFinite() == true

private fun isValidStrictJson(root: JsonElement): Boolean {
    val stack = ArrayDeque<JsonElement>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        when (val element = stack.removeLast()) {
            JsonNull -> Unit
            is JsonPrimitive -> {
                val ok = element.isString ||
                    element.content == "true" ||
                    element.content == "false" ||
                    isValidStrictJsonNumber(element)
                if (!ok) return false
            }
            is JsonArray -> element.forEach(stack::addLast)
            is JsonObject -> element.values.forEach(stack::addLast)
        }
    }
    return true
}

internal fun parseStrictJsonOrNull(body: String): JsonElement? {
    val trimmed = body.trim()
    if (trimmed.isEmpty() || exceedsJsonNestingDepth(trimmed)) return null
    val parsed = runCatching { gatewayJson.parseToJsonElement(trimmed) }.getOrNull() ?: return null
    return parsed.takeIf(::isValidStrictJson)?.let(::sanitizeJsonLoneSurrogates)
}

internal fun String.sanitizeLoneSurrogates(): String {
    var i = 0
    val n = length
    var out: StringBuilder? = null
    while (i < n) {
        val c = this[i]
        if (c.isHighSurrogate()) {
            if (i + 1 < n && this[i + 1].isLowSurrogate()) {
                out?.append(c)?.append(this[i + 1])
                i += 2
                continue
            }
            if (out == null) {
                out = StringBuilder(n)
                out.append(this, 0, i)
            }
            out.append('\uFFFD')
            i += 1
        } else if (c.isLowSurrogate()) {
            if (out == null) {
                out = StringBuilder(n)
                out.append(this, 0, i)
            }
            out.append('\uFFFD')
            i += 1
        } else {
            out?.append(c)
            i += 1
        }
    }
    return out?.toString() ?: this
}

private sealed class JsonSanitizeFrame {
    class Arr(
        val original: JsonArray,
        var index: Int = 0,
        var changed: Boolean = false,
        var items: ArrayList<JsonElement>? = null,
    ) : JsonSanitizeFrame() {
        fun record(child: JsonElement, cleaned: JsonElement) {
            if (!changed && cleaned !== child) {
                changed = true
                val copy = ArrayList<JsonElement>(original.size)
                for (j in 0 until index) copy.add(original[j])
                items = copy
            }
            if (changed) items!!.add(cleaned)
            index++
        }

        fun build(): JsonArray = if (changed) JsonArray(items!!) else original
    }

    class Obj(
        val original: JsonObject,
        val entries: List<Map.Entry<String, JsonElement>>,
        var index: Int = 0,
        var changed: Boolean = false,
        var map: LinkedHashMap<String, JsonElement>? = null,
        var pendingKey: String? = null,
    ) : JsonSanitizeFrame() {
        fun record(origKey: String, origVal: JsonElement, cleanKey: String, cleanVal: JsonElement) {
            if (!changed && (cleanKey !== origKey || cleanVal !== origVal)) {
                changed = true
                val copy = LinkedHashMap<String, JsonElement>(entries.size)
                for (j in 0 until index) {
                    val prev = entries[j]
                    copy[prev.key] = prev.value
                }
                map = copy
            }
            if (changed) map!![cleanKey] = cleanVal
            pendingKey = null
            index++
        }

        fun build(): JsonObject = if (changed) JsonObject(map!!) else original
    }
}

internal fun sanitizeJsonLoneSurrogates(element: JsonElement): JsonElement {
    when (element) {
        JsonNull -> return element
        is JsonPrimitive -> {
            if (!element.isString) return element
            val cleaned = element.content.sanitizeLoneSurrogates()
            return if (cleaned === element.content) element else JsonPrimitive(cleaned)
        }
        is JsonArray, is JsonObject -> Unit
    }

    val stack = ArrayDeque<JsonSanitizeFrame>()
    stack.addLast(
        when (element) {
            is JsonArray -> JsonSanitizeFrame.Arr(element)
            is JsonObject -> JsonSanitizeFrame.Obj(element, element.entries.toList())
            else -> return element
        },
    )

    var lastResult: JsonElement = element
    while (stack.isNotEmpty()) {
        when (val top = stack.last()) {
            is JsonSanitizeFrame.Arr -> {
                if (top.index >= top.original.size) {
                    stack.removeLast()
                    val built = top.build()
                    if (stack.isEmpty()) {
                        lastResult = built
                    } else {
                        when (val parent = stack.last()) {
                            is JsonSanitizeFrame.Arr -> parent.record(parent.original[parent.index], built)
                            is JsonSanitizeFrame.Obj -> {
                                val entry = parent.entries[parent.index]
                                parent.record(entry.key, entry.value, parent.pendingKey ?: entry.key, built)
                            }
                        }
                    }
                } else {
                    val child = top.original[top.index]
                    when (child) {
                        JsonNull -> top.record(child, child)
                        is JsonPrimitive -> {
                            val cleaned = if (child.isString) {
                                val s = child.content.sanitizeLoneSurrogates()
                                if (s === child.content) child else JsonPrimitive(s)
                            } else child
                            top.record(child, cleaned)
                        }
                        is JsonArray -> stack.addLast(JsonSanitizeFrame.Arr(child))
                        is JsonObject -> stack.addLast(JsonSanitizeFrame.Obj(child, child.entries.toList()))
                    }
                }
            }
            is JsonSanitizeFrame.Obj -> {
                if (top.index >= top.entries.size) {
                    stack.removeLast()
                    val built = top.build()
                    if (stack.isEmpty()) {
                        lastResult = built
                    } else {
                        when (val parent = stack.last()) {
                            is JsonSanitizeFrame.Arr -> parent.record(parent.original[parent.index], built)
                            is JsonSanitizeFrame.Obj -> {
                                val entry = parent.entries[parent.index]
                                parent.record(entry.key, entry.value, parent.pendingKey ?: entry.key, built)
                            }
                        }
                    }
                } else {
                    val entry = top.entries[top.index]
                    val cleanKey = entry.key.sanitizeLoneSurrogates()
                    val child = entry.value
                    when (child) {
                        JsonNull -> top.record(entry.key, child, cleanKey, child)
                        is JsonPrimitive -> {
                            val cleaned = if (child.isString) {
                                val s = child.content.sanitizeLoneSurrogates()
                                if (s === child.content) child else JsonPrimitive(s)
                            } else child
                            top.record(entry.key, child, cleanKey, cleaned)
                        }
                        is JsonArray -> {
                            top.pendingKey = cleanKey
                            stack.addLast(JsonSanitizeFrame.Arr(child))
                        }
                        is JsonObject -> {
                            top.pendingKey = cleanKey
                            stack.addLast(JsonSanitizeFrame.Obj(child, child.entries.toList()))
                        }
                    }
                }
            }
        }
    }
    return lastResult
}

internal fun String.takeUtf16Safe(limit: Int): String {
    if (length <= limit) return this
    val end = if (limit > 0 && this[limit - 1].isHighSurrogate() && this[limit].isLowSurrogate()) limit - 1 else limit
    return substring(0, end)
}

internal fun shaHex(algorithm: String, text: String): String = MessageDigest.getInstance(algorithm)
    .digest(text.toByteArray())
    .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
