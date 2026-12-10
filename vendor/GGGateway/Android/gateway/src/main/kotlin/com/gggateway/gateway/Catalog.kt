package com.gggateway.gateway

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

@Serializable
data class CatalogModel(
    val name: String = "",
    val displayName: String = name,
    val version: String? = null,
    val description: String? = null,
    val inputLimit: Long? = null,
    val outputLimit: Long? = null,
    val continuationLimit: Long? = null,
    val minimumTier: AccountTier? = null,
    val thinkingLevels: List<String>? = null,
) {
    val id: String get() = "pg-$name"
    val totalOutput: Long? get() = continuationLimit ?: outputLimit

    val effectiveThinkingLevels: List<String>
        get() {
            val raw = thinkingLevels ?: Catalog.fallbackThinkingLevels(name)
            val allowed = raw.map { it.trim().uppercase() }.toSet()
            return canonicalThinkingLevels.filter { it in allowed }
        }

    val supportsThinkingLevelControl: Boolean
        get() = effectiveThinkingLevels.isNotEmpty()

    fun supportedThinkingVariants(): List<Pair<String, String>> =
        effectiveThinkingLevels.map { level -> "-${level.lowercase()}" to level }

    fun supportsThinkingVariant(level: String): Boolean =
        level.trim().uppercase() in effectiveThinkingLevels

    fun clampThinkingLevel(level: String): String? {
        val supported = effectiveThinkingLevels
        if (supported.isEmpty()) return null
        val normalized = level.trim().uppercase()
        if (normalized in supported) return normalized
        val rank = thinkingLevelRank(normalized) ?: return null
        val ranked = supported.mapNotNull { candidate -> thinkingLevelRank(candidate)?.let { candidate to it } }
        if (ranked.isEmpty()) return null
        val lowest = ranked.first()
        val highest = ranked.last()
        return when {
            rank < lowest.second -> lowest.first
            rank > highest.second -> highest.first
            else -> ranked.minBy { (_, candidateRank) -> kotlin.math.abs(candidateRank - rank) }.first
        }
    }

    fun availableTo(tier: AccountTier) = when (minimumTier) {
        null -> true
        AccountTier.UNKNOWN -> false
        else -> tier == AccountTier.UNKNOWN || tier >= minimumTier
    }

    companion object {
        val canonicalThinkingLevels = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH")

        internal fun thinkingLevelRank(level: String): Int? = when (level.trim().uppercase()) {
            "MINIMAL" -> 0
            "LOW" -> 1
            "MEDIUM" -> 2
            "HIGH" -> 3
            "XHIGH" -> 4
            "MAX" -> 5
            else -> null
        }
    }
}

data class CatalogEntry(val model: CatalogModel, val accountIds: Set<String>) {
    val requiresTier: AccountTier? get() = model.minimumTier.takeIf { accountIds.isEmpty() }
}

data class ModelSpec(val requestId: String, val model: CatalogModel, val thinking: String? = null)

enum class ModelFamily(val label: String) {
    ALL("全部"), GEMINI_3("Gemini 3"), GEMINI_4("Gemini 4"), GEMMA("Gemma");

    fun includes(model: CatalogModel): Boolean = when (this) {
        ALL -> true
        GEMINI_3 -> Regex("^gemini-3(?:[.-].*|$)").matches(model.name)
        GEMINI_4 -> Regex("^gemini-4(?:[.-].*|$)").matches(model.name)
        GEMMA -> model.name == "gemma" || model.name.startsWith("gemma-")
    }
}

data class Catalog(val entries: List<CatalogEntry>, val usesDefaults: Boolean) {
    val models: List<CatalogModel> get() = entries.filter { it.requiresTier == null }.map { it.model }

    fun accepts(account: Account, upstreamModel: String): Boolean {
        val canonical = canonicalUpstreamModel(upstreamModel)
        if (canonical.isEmpty() || resolve(canonical) == null) return false
        val entry = entries.firstOrNull { it.model.name == canonical }
        if (entry != null) return entry.accepts(account, usesDefaults)
        val directory = account.models?.filterNot { isExcludedAlias(it.name) }
        if (!directory.isNullOrEmpty()) {
            return directory.any { it.name == canonical && it.availableTo(account.tier) }
        }
        return builtInTierAllows(canonical, account.tier)
    }

    fun resolve(raw: String): ModelSpec? {
        val requested = raw.trim().removePrefix("models/")
        var name = requested.removePrefix("pg-")
        val suffix = thinkingSuffixes.firstOrNull { name.endsWith(it) }
        val thinking = suffix?.removePrefix("-")?.uppercase()
        if (suffix != null) name = name.removeSuffix(suffix)
        if (isExcludedAlias(name)) return null
        val known = entries.firstOrNull { it.model.name == name }?.model
            ?: return null
        if (thinking != null && !known.supportsThinkingVariant(thinking)) return null
        return ModelSpec(requested, known, thinking)
    }

    fun list(protocol: ApiProtocol, query: Map<String, String>): JsonElement = when (protocol) {
        ApiProtocol.GEMINI -> {
            val start = query["pageToken"]?.let { cursor(it) + 1 } ?: 0
            val candidates = models.drop(start)
            val page = candidates.take(size(query["pageSize"], 50))
            objectOf("models" to JsonArray(page.map { details(it, protocol) }),
                "nextPageToken" to value(page.lastOrNull()?.id?.takeIf { candidates.size > page.size }))
        }
        else -> objectOf("object" to value("list"), "data" to JsonArray(models.map { details(it, protocol) }))
    }

    private fun cursor(id: String): Int = models.indexOfFirst { it.id == id }.also {
        require(it >= 0) { "Invalid model list pagination parameters" }
    }

    private fun size(raw: String?, default: Int): Int = raw?.let {
        requireNotNull(it.toIntOrNull()?.takeIf { it > 0 }) { "Invalid model list pagination parameters" }.coerceAtMost(1000)
    } ?: default

    companion object {
        // Capability codes from MakerSuite ListModels: 1 = text output, 21 = image output, 22 = audio/music output.
        private const val CAPABILITY_TEXT_OUTPUT = 1
        private const val CAPABILITY_IMAGE_OUTPUT = 21
        private const val CAPABILITY_AUDIO_OUTPUT = 22
        private val validId = Regex("[a-z0-9_.-]+")
        val thinkingSuffixes = listOf("-minimal", "-low", "-medium", "-high", "-xhigh")

        // ListModels field 72[6] thinking level enum codes (5 is EXTRA_HIGH, represented internally as XHIGH).
        private val listModelsThinkingLevelCodes = mapOf(
            1 to "LOW",
            2 to "MEDIUM",
            3 to "HIGH",
            4 to "MINIMAL",
            5 to "XHIGH",
        )

        fun fallbackThinkingLevels(model: String): List<String> {
            val lower = model.trim().lowercase()
            return when {
                lower == "gemini-4-hydrogen" || lower == "gemini-4-neon" ->
                    listOf("LOW", "MEDIUM", "HIGH", "XHIGH")
                lower in setOf("gemini-3-flash-preview", "gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-3.6-flash") ->
                    listOf("MINIMAL", "LOW", "MEDIUM", "HIGH")
                lower.startsWith("gemini-3") || lower.startsWith("gemini-4") ->
                    listOf("LOW", "MEDIUM", "HIGH")
                else -> emptyList()
            }
        }

        fun supportsThinkingVariant(model: String, level: String): Boolean =
            level.trim().uppercase() in fallbackThinkingLevels(model)

        val defaultUpstreamModels: List<String>
            get() = builtIn.map { it.name }

        fun canonicalUpstreamModel(raw: String): String {
            var name = raw.trim().removePrefix("models/")
            if (name.isEmpty()) return ""
            val suffix = thinkingSuffixes.firstOrNull { name.endsWith(it, ignoreCase = true) }
            if (suffix != null) name = name.dropLast(suffix.length)
            name = name.removePrefix("pg-")
            return name
        }

        fun canonicalDisplayModel(raw: String): String {
            val upstream = canonicalUpstreamModel(raw)
            if (upstream.isEmpty()) return ""
            return if (upstream.startsWith("pg-")) upstream else "pg-$upstream"
        }

        fun isExcludedAlias(upstreamModel: String): Boolean =
            upstreamModel.trim().lowercase().endsWith("-latest")

        fun isKnownBuiltInModel(upstreamModel: String): Boolean {
            val canonical = canonicalUpstreamModel(upstreamModel)
            return canonical in defaultUpstreamModels
        }

        fun builtInTierAllows(upstreamModel: String, tier: AccountTier): Boolean {
            if (tier == AccountTier.UNKNOWN) return true
            return when (canonicalUpstreamModel(upstreamModel)) {
                "gemini-4-argon", "gemini-4-neon", "gemini-3.1-pro-preview" -> tier == AccountTier.PRO || tier == AccountTier.ULTRA
                "gemini-4-carbon" -> tier == AccountTier.ULTRA
                else -> true
            }
        }

        private fun parseThinkingLevels(node: JsonElement?): List<String> {
            val codes = node.items.mapNotNull { it.integer }
            if (codes.isEmpty()) return emptyList()
            val mapped = codes.mapNotNull { listModelsThinkingLevelCodes[it] }.toSet()
            return CatalogModel.canonicalThinkingLevels.filter { it in mapped }
        }

        fun parse(body: String): List<CatalogModel> {
            val rows = parseJson(body)[0] as? JsonArray ?: error("ListModels 返回了无法识别的模型目录")
            require(rows.isEmpty() || rows.any { it[0].text?.startsWith("models/") == true && it[7] is JsonArray }) {
                "ListModels 返回了无法识别的模型目录"
            }
            return rows.mapNotNull { row ->
                val name = row[0].text?.takeIf { it.startsWith("models/") }?.removePrefix("models/") ?: return@mapNotNull null
                val capabilities = row[64].items.mapNotNull { it.integer }
                val hasNonChatPayload = row[66].items.isNotEmpty() || row[68].items.isNotEmpty() ||
                    row[75].items.isNotEmpty() || row[76].items.isNotEmpty() ||
                    row[78].present != null || row[89].items.isNotEmpty()
                if (!name.matches(validId) || isExcludedAlias(name) || row[7].items.none { it.text == "generateContent" } ||
                    CAPABILITY_TEXT_OUTPUT !in capabilities || CAPABILITY_IMAGE_OUTPUT in capabilities ||
                    CAPABILITY_AUDIO_OUTPUT in capabilities || hasNonChatPayload) return@mapNotNull null
                val limit = row[6].long
                val modes = row[82].items.mapNotNull { it.integer }
                // Capabilities: 25 = thinking, 52 = thinking_level.
                val thinkingLevels = if (52 in capabilities) {
                    parseThinkingLevels(row[71][6]).ifEmpty {
                        fallbackThinkingLevels(name).ifEmpty { listOf("LOW", "MEDIUM", "HIGH") }
                    }
                } else {
                    emptyList()
                }
                CatalogModel(name, row[3].text ?: name, row[2].text, row[4].text, row[5].long, limit,
                    listOfNotNull(row[85].long, limit).firstOrNull { it > 0 }.takeIf { 91 in capabilities },
                    if (3 in modes) AccountTier.PRO else AccountTier.ULTRA.takeIf { 4 in modes },
                    thinkingLevels)
            }.distinctBy { it.name }
        }

        fun merge(accounts: List<Account>): Catalog {
            val loggedIn = accounts.filter { it.enabled && it.signedIn && !it.loginRequired }
            val defaults = loggedIn.none { account ->
                account.models.orEmpty().any { it.name.matches(validId) && !isExcludedAlias(it.name) }
            }
            val entries = linkedMapOf<String, CatalogEntry>()
            for (account in loggedIn) {
                for (candidate in if (defaults) builtIn else account.models.orEmpty()) {
                    if (!candidate.name.matches(validId) || isExcludedAlias(candidate.name)) continue
                    val previous = entries[candidate.name]
                    val ids = previous?.accountIds.orEmpty()
                    val eligible = candidate.availableTo(account.tier)
                    val model = when {
                        previous == null || ids.isEmpty() && eligible -> candidate
                        ids.isEmpty() && candidate.minimumTier == AccountTier.PRO -> previous.model.copy(
                            minimumTier = AccountTier.PRO,
                            thinkingLevels = previous.model.thinkingLevels ?: candidate.thinkingLevels,
                        )
                        (eligible || ids.isEmpty()) &&
                            previous.model.thinkingLevels == null && candidate.thinkingLevels != null ->
                            previous.model.copy(thinkingLevels = candidate.thinkingLevels)
                        else -> previous.model
                    }
                    entries[candidate.name] = CatalogEntry(model, if (eligible) ids + account.id else ids)
                }
            }
            if (defaults && loggedIn.isEmpty()) return Catalog(builtIn.map { CatalogEntry(it.copy(minimumTier = null), emptySet()) }, true)
            return Catalog(entries.values.sortedBy { it.model.name }, defaults)
        }

        private val builtIn = listOf("gemini-3-flash-preview", "gemini-3.1-flash-lite", "gemini-3.1-pro-preview",
            "gemini-3.5-flash-lite", "gemini-3.6-flash", "gemini-3.8-flash", "gemini-4-argon", "gemini-4-carbon",
            "gemini-4-hydrogen", "gemini-4-neon").map { name ->
            val limit = when (name) {
                "gemini-4-argon", "gemini-4-carbon" -> 32_768L
                "gemini-4-hydrogen", "gemini-4-neon" -> 65_536L
                else -> null
            }
            val tier = when (name) {
                "gemini-4-argon", "gemini-4-neon", "gemini-3.1-pro-preview" -> AccountTier.PRO
                "gemini-4-carbon" -> AccountTier.ULTRA
                else -> null
            }
            CatalogModel(
                name = name,
                outputLimit = limit,
                continuationLimit = limit?.let { 1_048_576L },
                minimumTier = tier,
                thinkingLevels = fallbackThinkingLevels(name),
            )
        }

        fun details(model: CatalogModel, protocol: ApiProtocol): JsonElement = when (protocol) {
            ApiProtocol.GEMINI -> objectOf("name" to value("models/${model.id}"), "baseModelId" to value(model.name),
                "displayName" to value(model.displayName), "version" to value(model.version), "description" to value(model.description),
                "inputTokenLimit" to value(model.inputLimit), "outputTokenLimit" to value(model.totalOutput),
                "supportedGenerationMethods" to wireList(value("generateContent"), value("streamGenerateContent")))
            else -> objectOf("id" to value(model.id), "object" to value("model"), "created" to value(1_700_000_000),
                "owned_by" to value("google-aistudio-playground"))
        }
    }
}
