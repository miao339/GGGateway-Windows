package com.gggateway.windows.runtime

import com.gggateway.gateway.ApiProtocol
import com.gggateway.gateway.Catalog
import com.gggateway.gateway.CatalogEntry
import com.gggateway.gateway.ModelSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Catalog.parse already admits only text-output chat models; this adds the user's version floor. */
internal object WindowsModelSelection {
    private val geminiVersion = Regex("^gemini-(\\d+)(?:\\.(\\d+))?(?:[.-]|$)")
    private const val FAKE_PREFIX = "假流式-"

    private data class Choice(val entry: CatalogEntry, val fake: Boolean) {
        val id: String get() = (if (fake) FAKE_PREFIX else "") + entry.model.name
        val displayName: String get() = (if (fake) FAKE_PREFIX else "") + entry.model.displayName
    }

    fun isFakeStream(id: String): Boolean = id.trim().removePrefix("models/").startsWith(FAKE_PREFIX)

    fun canonicalId(id: String): String {
        val prefix = if (id.startsWith(FAKE_PREFIX)) FAKE_PREFIX else ""
        return prefix + id.removePrefix(prefix).removePrefix("pg-")
    }

    fun isAllowedId(id: String): Boolean {
        val name = canonicalId(id).removePrefix(FAKE_PREFIX)
        if (name.any { it !in 'a'..'z' && it !in '0'..'9' && it !in "._-" }) return false
        if (Catalog.canonicalUpstreamModel(name) != name || Catalog.isExcludedAlias(name)) return false
        // Upstream also ships unversioned chat names (e.g. gemini-helium).
        val version = geminiVersion.find(name) ?: return name.startsWith("gemini-") &&
            name.length > 7 && name[7] in 'a'..'z' && !name.startsWith("gemini-robotics-")
        val major = version.groupValues[1].toIntOrNull() ?: return false
        val minor = version.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return false
        return major > 3 || major == 3 && minor >= 1
    }

    private data class DisplayRank(val major: Int, val minor: Int, val tier: Int)

    private fun displayRank(name: String): DisplayRank {
        val version = geminiVersion.find(name) ?: return DisplayRank(4, 0, 1)
        val major = version.groupValues[1].toInt()
        val minor = version.groupValues[2].toIntOrNull() ?: 0
        val variant = name.substring(version.range.last + 1)
        val tier = if (major == 4) {
            when (variant.substringBefore('-').substringBefore('.')) {
                "hydrogen" -> 0
                "neon" -> 2
                "argon" -> 3
                "carbon" -> 4
                else -> 5
            }
        } else {
            when {
                variant.startsWith("flash-lite") -> 0
                variant.startsWith("flash") -> 1
                variant.startsWith("pro") -> 2
                else -> 3
            }
        }
        return DisplayRank(major, minor, tier)
    }

    private fun choices(catalog: Catalog): List<Choice> {
        val entries = catalog.entries.asSequence()
            .filter { isAllowedId(it.model.name) }
            .map { it to displayRank(it.model.name) }
            .sortedWith(compareBy({ it.second.major }, { it.second.tier }, { it.second.minor }, { it.first.model.name }))
            .map { it.first }.toList()
        return entries.map { Choice(it, true) } + entries.map { Choice(it, false) }
    }

    private fun selection(saved: Set<String>?): Set<String>? = saved?.let { ids ->
        val normal = ids.map(::canonicalId)
        // Previous selections only had pg- IDs. Include the new companion variants on first use.
        if (ids.all { it.startsWith("pg-") }) (normal + normal.map { FAKE_PREFIX + it }).toSet() else normal.toSet()
    }

    fun resolve(catalog: Catalog, raw: String): ModelSpec? {
        val requested = raw.trim().removePrefix("models/")
        val spec = catalog.resolve(requested.removePrefix(FAKE_PREFIX)) ?: return null
        if (isFakeStream(requested) && !isAllowedId(spec.model.name)) return null
        return spec.copy(requestId = requested)
    }

    fun knownIds(catalog: Catalog): Set<String> = choices(catalog).mapTo(mutableSetOf()) { it.id }

    fun list(catalog: Catalog, saved: Set<String>?, protocol: ApiProtocol, query: Map<String, String>): JsonObject {
        val selected = selection(saved)
        val visible = choices(catalog).filter { it.entry.requiresTier == null && (selected == null || it.id in selected) }
        fun details(choice: Choice): JsonObject {
            val fields = Catalog.details(choice.entry.model, protocol) as JsonObject
            return if (protocol == ApiProtocol.GEMINI) JsonObject(fields + mapOf(
                "name" to JsonPrimitive("models/" + choice.id), "displayName" to JsonPrimitive(choice.displayName),
            )) else JsonObject(fields + ("id" to JsonPrimitive(choice.id)))
        }
        if (protocol != ApiProtocol.GEMINI) return buildJsonObject {
            put("object", "list"); put("data", JsonArray(visible.map(::details)))
        }
        val start = query["pageToken"]?.let { pageToken ->
            val index = visible.indexOfFirst { it.id == canonicalId(pageToken) }
            require(index >= 0) { "Invalid model list pagination parameters" }
            index + 1
        } ?: 0
        val size = query["pageSize"]?.let { pageSize ->
            requireNotNull(pageSize.toIntOrNull()?.takeIf { it > 0 }) { "Invalid model list pagination parameters" }.coerceAtMost(1000)
        } ?: 50
        val page = visible.drop(start).take(size)
        return buildJsonObject {
            put("models", JsonArray(page.map(::details)))
            val next = page.lastOrNull()?.id?.takeIf { visible.size > start + page.size }
            put("nextPageToken", next?.let(::JsonPrimitive) ?: JsonNull)
        }
    }

    fun describe(catalog: Catalog, saved: Set<String>?): JsonObject = buildJsonObject {
        val selected = selection(saved)
        put("usesDefaults", catalog.usesDefaults)
        put("models", JsonArray(choices(catalog).map { choice -> buildJsonObject {
            val entry = choice.entry
            put("id", choice.id)
            put("baseId", entry.model.name)
            put("fakeStream", choice.fake)
            put("displayName", choice.displayName)
            put("selected", selected == null || choice.id in selected)
            put("available", entry.requiresTier == null)
            entry.requiresTier?.let { put("minimumTier", it.label) }
            put("thinkingLevels", JsonArray(entry.model.effectiveThinkingLevels.map(::JsonPrimitive)))
        } }))
    }
}
