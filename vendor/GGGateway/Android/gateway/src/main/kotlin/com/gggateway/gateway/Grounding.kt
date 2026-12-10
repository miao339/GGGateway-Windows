package com.gggateway.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal class Grounding {
    private data class Reference(val slot: Int, val confidence: Double?)
    private data class Support(val segment: JsonObject?, val references: List<Reference>)

    private val slots = mutableListOf<Int?>()
    private val sources = mutableListOf<JsonObject>()
    private val queries = linkedSetOf<String>()
    private val supports = linkedSetOf<Support>()
    private val emitted = mutableMapOf<JsonObject?, MutableSet<Int>>()
    private var entryPoint: JsonObject? = null
    val sourceCount: Int get() = sources.size

    fun add(wire: JsonArray): JsonObject? {
        val startingSource = sources.size
        val startingQuery = queries.size
        val entry = objectOf("renderedContent" to value(wire.at(0)[0].text?.takeIf(String::isNotBlank)),
            "sdkBlob" to value(wire.at(0)[1].text?.takeIf(String::isNotBlank))).takeIf { it.isNotEmpty() }
        val newEntry = entry?.takeUnless { it == entryPoint }
        if (entry != null) entryPoint = entry
        wire.at(1).items.take(4096 - slots.size).mapTo(slots) { raw ->
            val uri = raw[0][0].text?.takeIf(String::isNotBlank) ?: return@mapTo null
            val source = objectOf("web" to objectOf("uri" to value(uri), "title" to value(raw[0][1].text)))
            val previous = sources.indexOf(source)
            if (previous >= 0) previous else sources.size.also { sources.add(source) }
        }
        for (raw in wire.at(2).items.take(4096 - supports.size)) {
            val segment = objectOf("partIndex" to value(raw[0][0].integer), "startIndex" to value(raw[0][1].integer),
                "endIndex" to value(raw[0][2].integer), "text" to value(raw[0][3].text)).takeIf { it.isNotEmpty() }
            val references = raw[1].items.mapIndexedNotNull { index, entry ->
                val slot = entry.integer?.takeIf { it in 0..<4096 } ?: return@mapIndexedNotNull null
                Reference(slot, raw[2][index].number)
            }.distinct()
            if (references.isEmpty()) continue
            supports.add(Support(segment, references))
        }
        for (query in wire.at(4).items) {
            if (queries.size >= 1024) break
            query.text?.takeIf(String::isNotBlank)?.let(queries::add)
        }
        val ready = resolvedSupports().mapNotNull { (segment, references) ->
            val sent = emitted.getOrPut(segment) { mutableSetOf() }
            supportJson(segment, references.filterKeys(sent::add))
        }
        return payload(newEntry, sources.drop(startingSource), ready, queries.drop(startingQuery))
    }

    fun json(): JsonObject? = payload(entryPoint, sources,
        resolvedSupports().mapNotNull { (segment, references) -> supportJson(segment, references) }, queries.toList())

    private fun resolvedSupports(): Map<JsonObject?, Map<Int, Double?>> {
        val bySegment = linkedMapOf<JsonObject?, MutableMap<Int, Double?>>()
        for (support in supports) {
            val references = bySegment.getOrPut(support.segment) { linkedMapOf() }
            for (reference in support.references) {
                val index = slots.getOrNull(reference.slot) ?: continue
                if (references[index] == null) references[index] = reference.confidence
            }
        }
        return bySegment
    }

    private fun supportJson(segment: JsonObject?, references: Map<Int, Double?>): JsonObject? {
        if (references.isEmpty()) return null
        return objectOf("segment" to segment, "groundingChunkIndices" to JsonArray(references.keys.map { requireNotNull(value(it)) }),
            "confidenceScores" to JsonArray(references.values.mapNotNull(::value)).takeIf { it.size == references.size })
    }

    private fun payload(entry: JsonObject?, sources: List<JsonObject>, supports: List<JsonObject>, queries: List<String>) =
        objectOf("searchEntryPoint" to entry, "groundingChunks" to JsonArray(sources).takeIf { it.isNotEmpty() },
            "groundingSupports" to JsonArray(supports).takeIf { it.isNotEmpty() },
            "webSearchQueries" to JsonArray(queries.mapNotNull { value(it) }).takeIf { it.isNotEmpty() }).takeIf { it.isNotEmpty() }
}

internal fun annotations(grounding: JsonElement?, parts: List<JsonObject>): List<JsonObject> {
    val sources = grounding["groundingChunks"].items
    val supports = grounding["groundingSupports"].items
    var offset = 0
    val visible = parts.map { part ->
        val text = part["text"].text?.takeUnless { part["thought"].boolean == true }
        text?.let { (it to offset).also { _ -> offset += text.codePointCount(0, text.length) } }
    }
    return supports.flatMap { support ->
        val segment = support["segment"]
        val (text, partOffset) = visible.getOrNull(segment["partIndex"].integer ?: 0) ?: return@flatMap emptyList()
        val bytes = text.toByteArray()
        val start = segment["startIndex"].integer ?: 0
        val end = segment["endIndex"].integer ?: return@flatMap emptyList()
        if (start < 0 || start >= end || end > bytes.size) return@flatMap emptyList()
        val prefix = runCatching { bytes.decodeToString(0, start, throwOnInvalidSequence = true) }.getOrNull() ?: return@flatMap emptyList()
        val cited = runCatching { bytes.decodeToString(start, end, throwOnInvalidSequence = true) }.getOrNull() ?: return@flatMap emptyList()
        if (segment["text"].text?.let { it.isNotEmpty() && it != cited } == true) return@flatMap emptyList()
        val lower = partOffset + prefix.codePointCount(0, prefix.length)
        val upper = lower + cited.codePointCount(0, cited.length)
        support["groundingChunkIndices"].items.mapNotNull { idx ->
            val web = sources.getOrNull(idx.integer ?: -1)["web"]
            val uri = web["uri"].text ?: return@mapNotNull null
            objectOf("type" to value("url_citation"), "url_citation" to objectOf("url" to value(uri), "title" to value(web["title"].text.orEmpty()),
                "start_index" to value(lower), "end_index" to value(upper)))
        }
    }.distinct()
}
