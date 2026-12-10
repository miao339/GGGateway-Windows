package com.gggateway.gateway

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

@Serializable
data class ModelQuotaCap(
    val maxRequests: Int,
    val maxTokens: Long,
) {
    val isRequestsUnknown: Boolean get() = maxRequests < 0
    val isTokensUnknown: Boolean get() = maxTokens < 0L
    val isUnknown: Boolean get() = maxRequests < 0 && maxTokens < 0L
    val isUnavailable: Boolean get() = maxRequests == 0 && maxTokens == 0L

    fun normalized(): ModelQuotaCap = ModelQuotaCap(
        maxRequests = if (maxRequests < 0) -1 else maxRequests,
        maxTokens = if (maxTokens < 0L) -1L else maxTokens,
    )

    companion object {
        val UNKNOWN = ModelQuotaCap(-1, -1L)
        val UNAVAILABLE = ModelQuotaCap(0, 0L)
    }
}

enum class QuotaPeriod(val label: String) {
    CURRENT("本周期"),
    PREVIOUS("上一周期");

    val isPrevious: Boolean get() = this == PREVIOUS
}

enum class QuotaRestrictionKind {
    NONE, REQUESTS, TOKENS, BOTH
}

data class QuotaImportDiffItem(
    val tier: AccountTier,
    val upstreamModel: String,
    val displayModel: String,
    val metricLabel: String,
    val isTokenMetric: Boolean,
    val oldValue: Long,
    val newValue: Long,
) {
    val id: String get() = "${tier.name}|$upstreamModel|$metricLabel"
}

data class QuotaImportPreview(
    val parsedTiers: Map<String, Map<String, ModelQuotaCap>>,
    val changes: List<QuotaImportDiffItem>,
)

data class ModelCycleUsage(
    val calls: Int = 0,
    val tokens: Long = 0L,
    val hitRequestLimit: Boolean = false,
    val hitTokenLimit: Boolean = false,
    val lastSuccessAt: Long? = null,
    val lastRequestLimitAt: Long? = null,
    val lastTokenLimitAt: Long? = null,
    val lastKnownLabel: String = "",
    val lastKnownTier: AccountTier = AccountTier.UNKNOWN,
    val lastTierAt: Long? = null,
) {
    fun hasUnrecoveredRequestLimit(afterClearedAt: Long): Boolean {
        val limAt = lastRequestLimitAt ?: return false
        if (limAt <= afterClearedAt) return false
        val succAt = lastSuccessAt
        return succAt == null || limAt > succAt
    }

    fun hasUnrecoveredTokenLimit(afterClearedAt: Long): Boolean {
        val limAt = lastTokenLimitAt ?: return false
        if (limAt <= afterClearedAt) return false
        val succAt = lastSuccessAt
        return succAt == null || limAt > succAt
    }

    fun recordLegacy(item: InvocationRecord): ModelCycleUsage {
        val nextLabel = item.accountLabel.ifEmpty { lastKnownLabel }
        val updateTier = item.tier != AccountTier.UNKNOWN && (lastTierAt == null || item.startedAt >= lastTierAt)
        val nextTier = if (updateTier) item.tier else lastKnownTier
        val nextTierAt = if (updateTier) item.startedAt else lastTierAt
        if (item.httpStatus == 429) {
            val msg = item.error.orEmpty().lowercase(Locale.ROOT)
            if ("per minute" in msg) return copy(lastKnownLabel = nextLabel, lastKnownTier = nextTier, lastTierAt = nextTierAt)
            return when {
                "日 token" in msg || ("per day" in msg && "token" in msg) -> copy(
                    hitTokenLimit = true,
                    lastTokenLimitAt = maxOf(lastTokenLimitAt ?: Long.MIN_VALUE, item.startedAt),
                    lastKnownLabel = nextLabel,
                    lastKnownTier = nextTier,
                    lastTierAt = nextTierAt,
                )
                "日请求" in msg || ("per day" in msg && "token" !in msg) -> copy(
                    hitRequestLimit = true,
                    lastRequestLimitAt = maxOf(lastRequestLimitAt ?: Long.MIN_VALUE, item.startedAt),
                    lastKnownLabel = nextLabel,
                    lastKnownTier = nextTier,
                    lastTierAt = nextTierAt,
                )
                else -> copy(lastKnownLabel = nextLabel, lastKnownTier = nextTier, lastTierAt = nextTierAt)
            }
        }
        if (item.status != InvocationStatus.SUCCESS && item.inputTotal == null && item.outputTotal == null && item.totalTokens == null) {
            return copy(lastKnownLabel = nextLabel, lastKnownTier = nextTier, lastTierAt = nextTierAt)
        }
        return copy(
            calls = saturatingAddInt(calls, 1),
            tokens = saturatingAddLong(tokens, item.effectiveQuotaTokens),
            lastSuccessAt = maxOf(lastSuccessAt ?: Long.MIN_VALUE, item.startedAt),
            lastKnownLabel = nextLabel,
            lastKnownTier = nextTier,
            lastTierAt = nextTierAt,
        )
    }

    companion object {
        private fun tierRank(tier: AccountTier): Int = when (tier) {
            AccountTier.ULTRA -> 3
            AccountTier.PRO -> 2
            AccountTier.FREE -> 1
            AccountTier.UNKNOWN -> 0
        }

        fun latestTier(modelMap: Map<String, ModelCycleUsage>?): AccountTier? {
            if (modelMap.isNullOrEmpty()) return null
            return modelMap.entries
                .filter { it.value.lastKnownTier != AccountTier.UNKNOWN }
                .maxWithOrNull(
                    compareBy<Map.Entry<String, ModelCycleUsage>>(
                        { it.value.lastTierAt != null },
                        { it.value.lastTierAt ?: Long.MIN_VALUE },
                        { tierRank(it.value.lastKnownTier) },
                    ).thenByDescending { it.key },
                )?.value?.lastKnownTier
        }
    }
}

data class AccountModelQuotaStat(
    val accountId: String,
    val accountLabel: String,
    val accountTier: AccountTier,
    val isSchedulable: Boolean,
    val isEligible: Boolean,
    val calls: Int,
    val tokens: Long,
    val capRequests: Int,
    val capTokens: Long,
    val solidRequests: Int,
    val lockedRequests: Int,
    val solidTokens: Long,
    val lockedTokens: Long,
    val remainingRequests: Int,
    val restriction: QuotaRestrictionKind,
    val overCapWithoutRestriction: Boolean,
    val retryableAfterLimit: Boolean = false,
) {
    val isRestricted: Boolean get() = restriction != QuotaRestrictionKind.NONE
    val rawRequestRatio: Double get() = if (capRequests > 0) calls.toDouble() / capRequests.toDouble() else 0.0
    val rawTokenRatio: Double get() = if (capTokens > 0L) tokens.toDouble() / capTokens.toDouble() else 0.0
    val effectiveRequestRatio: Double get() = if (capRequests > 0) (solidRequests.toDouble() + lockedRequests.toDouble()) / capRequests.toDouble() else 0.0
    val effectiveTokenRatio: Double get() = if (capTokens > 0L) (solidTokens.toDouble() + lockedTokens.toDouble()) / capTokens.toDouble() else 0.0
}

data class ModelQuotaRowStat(
    val upstreamModel: String,
    val displayModel: String,
    val isSingleAccount: Boolean,
    val calls: Int,
    val tokens: Long,
    val capRequests: Int,
    val capTokens: Long,
    val solidRequests: Int,
    val lockedRequests: Int,
    val solidTokens: Long,
    val lockedTokens: Long,
    val exactCalls: Double,
    val exactTokens: Double,
    val exactCapRequests: Double,
    val exactCapTokens: Double,
    val exactSolidRequests: Double,
    val exactLockedRequests: Double,
    val exactSolidTokens: Double,
    val exactLockedTokens: Double,
    val remainingRequests: Int,
    val restriction: QuotaRestrictionKind,
    val overCapWithoutRestriction: Boolean,
    val perAccount: List<AccountModelQuotaStat>,
    val retryableAfterLimit: Boolean = false,
    val hasRestrictedScopedAccount: Boolean = false,
) {
    val isRestricted: Boolean get() = restriction != QuotaRestrictionKind.NONE
    val rawRequestRatio: Double get() = if (exactCapRequests > 0.0) exactCalls / exactCapRequests else 0.0
    val rawTokenRatio: Double get() = if (exactCapTokens > 0.0) exactTokens / exactCapTokens else 0.0
    val effectiveRequestRatio: Double get() = if (exactCapRequests > 0.0) (exactSolidRequests + exactLockedRequests) / exactCapRequests else 0.0
    val effectiveTokenRatio: Double get() = if (exactCapTokens > 0.0) (exactSolidTokens + exactLockedTokens) / exactCapTokens else 0.0
    val urgency: Double
        get() {
            if (isRestricted) return 2.0
            return if (isSingleAccount) maxOf(rawRequestRatio, rawTokenRatio * 0.85) else effectiveRequestRatio
        }
}

object ModelQuotaFormatting {
    fun compactTokens(count: Long): String {
        val sign = if (count < 0) "-" else ""
        val magnitude = if (count == Long.MIN_VALUE) Double.MAX_VALUE else abs(count).toDouble()
        if (magnitude < 1_000.0) return "$sign${abs(count)}"
        val units = arrayOf("K", "M", "B", "T")
        var scaled = magnitude / 1_000.0
        var unitIndex = 0
        while (scaled >= 999.5 && unitIndex < units.lastIndex) {
            scaled /= 1_000.0
            unitIndex += 1
        }
        val formatted = when {
            scaled >= 100.0 -> String.format(Locale.US, "%.0f", scaled)
            scaled >= 10.0 -> String.format(Locale.US, "%.1f", scaled).removeSuffix(".0")
            else -> String.format(Locale.US, "%.2f", scaled).trimEnd('0').trimEnd('.')
        }
        return "$sign$formatted${units[unitIndex]}"
    }
}

class QuotaImportException(message: String) : IllegalArgumentException(message)

class ModelQuotaStore(private val file: File? = null) {
    @Serializable
    data class PersistedState(
        val isImported: Boolean = false,
        val importedBaseline: Map<String, Map<String, ModelQuotaCap>> = emptyMap(),
        val overrides: Map<String, Map<String, ModelQuotaCap>> = emptyMap(),
    )

    private val lock = Any()
    private val prettyJson = Json { prettyPrint = true; encodeDefaults = true }
    private val updates = MutableStateFlow(loadInitial())
    val state = updates.asStateFlow()
    val snapshot: PersistedState get() = updates.value

    val sourceLabel: String
        get() = sourceLabelFor(snapshot)

    val canRestoreAll: Boolean
        get() = hasCustomizations(snapshot)

    fun hasCustomizations(current: PersistedState = snapshot): Boolean {
        for ((tierKey, map) in current.importedBaseline) {
            val tier = AccountTier.fromRawOrLegacy(tierKey)
            if (map.any { (m, c) ->
                val u = Catalog.canonicalUpstreamModel(m)
                u.isNotEmpty() && !Catalog.isExcludedAlias(u) && c.normalized() != builtInCap(u, tier)
            }) return true
        }
        for ((tierKey, map) in current.overrides) {
            val tier = AccountTier.fromRawOrLegacy(tierKey)
            if (map.any { (m, c) ->
                val u = Catalog.canonicalUpstreamModel(m)
                u.isNotEmpty() && !Catalog.isExcludedAlias(u) && c.normalized() != builtInCap(u, tier)
            }) return true
        }
        return false
    }

    fun configuredUpstreamModels(current: PersistedState = snapshot): List<String> {
        val set = linkedSetOf<String>()
        for (map in current.importedBaseline.values) {
            for (key in map.keys) {
                val u = Catalog.canonicalUpstreamModel(key)
                if (u.isNotEmpty() && !Catalog.isExcludedAlias(u)) set += u
            }
        }
        for (map in current.overrides.values) {
            for (key in map.keys) {
                val u = Catalog.canonicalUpstreamModel(key)
                if (u.isNotEmpty() && !Catalog.isExcludedAlias(u)) set += u
            }
        }
        return set.sorted()
    }

    fun sourceLabelFor(current: PersistedState = snapshot): String =
        if (hasCustomizations(current)) "自定义" else "默认"

    fun baselineCap(upstreamModel: String, tier: AccountTier, current: PersistedState = snapshot): ModelQuotaCap {
        val canonical = Catalog.canonicalUpstreamModel(upstreamModel)
        val effectiveTier = normalizeTier(tier)
        return builtInCap(canonical, effectiveTier)
    }

    fun cap(upstreamModel: String, tier: AccountTier, current: PersistedState = snapshot): ModelQuotaCap {
        val canonical = Catalog.canonicalUpstreamModel(upstreamModel)
        val effectiveTier = normalizeTier(tier)
        return current.overrides[effectiveTier.name]?.get(canonical)?.normalized()
            ?: current.importedBaseline[effectiveTier.name]?.get(canonical)?.normalized()
            ?: builtInCap(canonical, effectiveTier)
    }

    fun isModified(upstreamModel: String, tier: AccountTier, current: PersistedState = snapshot): Boolean {
        val canonical = Catalog.canonicalUpstreamModel(upstreamModel)
        val effectiveTier = normalizeTier(tier)
        return cap(canonical, effectiveTier, current) != baselineCap(canonical, effectiveTier, current)
    }

    fun modifiedCount(tier: AccountTier, models: List<String>, current: PersistedState = snapshot): Int =
        models.count { isModified(it, tier, current) }

    fun setCap(newCap: ModelQuotaCap, upstreamModel: String, tier: AccountTier) = synchronized(lock) {
        val canonical = Catalog.canonicalUpstreamModel(upstreamModel)
        if (canonical.isEmpty() || Catalog.isExcludedAlias(canonical)) return@synchronized
        val effectiveTier = normalizeTier(tier)
        val clamped = newCap.normalized()
        val current = snapshot
        val base = baselineCap(canonical, effectiveTier, current)
        val nextImported = current.importedBaseline.mapValues { it.value.toMutableMap() }.toMutableMap()
        nextImported[effectiveTier.name]?.remove(canonical)
        if (nextImported[effectiveTier.name]?.isEmpty() == true) {
            nextImported.remove(effectiveTier.name)
        }
        val nextOverrides = current.overrides.mapValues { it.value.toMutableMap() }.toMutableMap()
        if (clamped == base) {
            nextOverrides[effectiveTier.name]?.remove(canonical)
            if (nextOverrides[effectiveTier.name]?.isEmpty() == true) {
                nextOverrides.remove(effectiveTier.name)
            }
        } else {
            val map = nextOverrides.getOrPut(effectiveTier.name) { linkedMapOf() }
            map[canonical] = clamped
        }
        saveLocked(
            PersistedState(
                isImported = nextImported.isNotEmpty(),
                importedBaseline = nextImported.mapValues { it.value.toMap() },
                overrides = nextOverrides.mapValues { it.value.toMap() },
            ),
        )
    }

    fun restoreDefault(upstreamModel: String, tier: AccountTier) = synchronized(lock) {
        val canonical = Catalog.canonicalUpstreamModel(upstreamModel)
        val effectiveTier = normalizeTier(tier)
        val current = snapshot
        val nextImported = current.importedBaseline.mapValues { it.value.toMutableMap() }.toMutableMap()
        nextImported[effectiveTier.name]?.remove(canonical)
        if (nextImported[effectiveTier.name]?.isEmpty() == true) {
            nextImported.remove(effectiveTier.name)
        }
        val nextOverrides = current.overrides.mapValues { it.value.toMutableMap() }.toMutableMap()
        nextOverrides[effectiveTier.name]?.remove(canonical)
        if (nextOverrides[effectiveTier.name]?.isEmpty() == true) {
            nextOverrides.remove(effectiveTier.name)
        }
        saveLocked(
            PersistedState(
                isImported = nextImported.isNotEmpty(),
                importedBaseline = nextImported.mapValues { it.value.toMap() },
                overrides = nextOverrides.mapValues { it.value.toMap() },
            ),
        )
    }

    fun restoreAllDefaults() = synchronized(lock) {
        saveLocked(PersistedState())
    }

    fun exportJson(models: List<String>, current: PersistedState = snapshot): String {
        val allModels = models + configuredUpstreamModels(current)
        val uniqueModels = allModels.map(Catalog::canonicalUpstreamModel)
            .filter { it.isNotEmpty() && !Catalog.isExcludedAlias(it) }
            .distinct()
            .sorted()
        val tiersObj = linkedMapOf<String, JsonElement>()
        for (tier in AccountTier.quotaTiers) {
            val modelMap = linkedMapOf<String, JsonElement>()
            for (upstream in uniqueModels) {
                val c = cap(upstream, tier, current)
                val displayKey = Catalog.canonicalDisplayModel(upstream)
                modelMap[displayKey] = JsonObject(
                    linkedMapOf(
                        "maxRequests" to JsonPrimitive(c.maxRequests),
                        "maxTokens" to JsonPrimitive(c.maxTokens),
                    ),
                )
            }
            tiersObj[tier.label] = JsonObject(modelMap)
        }
        val root = JsonObject(
            linkedMapOf(
                "version" to JsonPrimitive(1),
                "tiers" to JsonObject(tiersObj),
            ),
        )
        return prettyJson.encodeToString(JsonElement.serializer(), root)
    }

    fun previewImport(jsonString: String, current: PersistedState = snapshot): QuotaImportPreview {
        val trimmed = jsonString.trim()
        if (trimmed.isEmpty()) throw QuotaImportException("剪贴板为空")
        val rootObj = runCatching { parseJson(trimmed) as? JsonObject }.getOrNull()
            ?: throw QuotaImportException("剪贴板内容不是有效的配额 JSON")
        val tiersNode = (rootObj["tiers"] as? JsonObject) ?: rootObj
        val parsedTiers = linkedMapOf<String, MutableMap<String, ModelQuotaCap>>()
        val diffs = mutableListOf<QuotaImportDiffItem>()

        for ((rawTierName, modelsValue) in tiersNode) {
            val tier = AccountTier.fromRawOrLegacy(rawTierName)
            if (tier !in AccountTier.quotaTiers) continue
            val modelsMap = modelsValue as? JsonObject ?: continue
            for ((rawModelKey, capValue) in modelsMap) {
                val upstream = Catalog.canonicalUpstreamModel(rawModelKey)
                if (upstream.isEmpty() || Catalog.isExcludedAlias(upstream)) continue
                val existing = cap(upstream, tier, current)
                var nextReq = existing.maxRequests
                var nextTok = existing.maxTokens
                var matched = false

                when (capValue) {
                    is JsonObject -> {
                        val reqElem = capValue["maxRequests"] ?: capValue["requests"] ?: capValue["rpd"]
                        importedQuotaValue(reqElem)?.let {
                            nextReq = if (it < 0L) -1 else it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            matched = true
                        }
                        val tokElem = capValue["maxTokens"] ?: capValue["tokens"] ?: capValue["tpd"]
                        importedQuotaValue(tokElem)?.let {
                            nextTok = if (it < 0L) -1L else it
                            matched = true
                        }
                    }
                    is JsonArray -> if (capValue.size >= 2) {
                        val r = importedQuotaValue(capValue[0])
                        val t = importedQuotaValue(capValue[1])
                        if (r != null && t != null) {
                            nextReq = if (r < 0L) -1 else r.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            nextTok = if (t < 0L) -1L else t
                            matched = true
                        }
                    }
                    else -> {}
                }
                if (!matched) continue

                val newCap = ModelQuotaCap(maxRequests = nextReq, maxTokens = nextTok)
                parsedTiers.getOrPut(tier.name) { linkedMapOf() }[upstream] = newCap
                val display = Catalog.canonicalDisplayModel(upstream)
                if (nextReq != existing.maxRequests) {
                    diffs += QuotaImportDiffItem(
                        tier = tier,
                        upstreamModel = upstream,
                        displayModel = display,
                        metricLabel = "次数",
                        isTokenMetric = false,
                        oldValue = existing.maxRequests.toLong(),
                        newValue = nextReq.toLong(),
                    )
                }
                if (nextTok != existing.maxTokens) {
                    diffs += QuotaImportDiffItem(
                        tier = tier,
                        upstreamModel = upstream,
                        displayModel = display,
                        metricLabel = "Token",
                        isTokenMetric = true,
                        oldValue = existing.maxTokens,
                        newValue = nextTok,
                    )
                }
            }
        }

        if (parsedTiers.isEmpty()) throw QuotaImportException("剪贴板内容不是有效的配额 JSON")
        diffs.sortWith(compareBy({ it.tier.ordinal }, { it.displayModel }, { it.metricLabel }))
        return QuotaImportPreview(
            parsedTiers = parsedTiers.mapValues { it.value.toMap() },
            changes = diffs,
        )
    }

    fun applyImport(preview: QuotaImportPreview) = synchronized(lock) {
        val current = snapshot
        val nextImported = current.importedBaseline.mapValues { it.value.toMutableMap() }.toMutableMap()
        val nextOverrides = current.overrides.mapValues { it.value.toMutableMap() }.toMutableMap()
        for ((tierKey, modelCaps) in preview.parsedTiers) {
            val tier = AccountTier.fromRawOrLegacy(tierKey)
            for ((upstream, importedCap) in modelCaps) {
                nextImported[tierKey]?.remove(upstream)
                if (importedCap == builtInCap(upstream, tier)) {
                    nextOverrides[tierKey]?.remove(upstream)
                } else {
                    nextOverrides.getOrPut(tierKey) { linkedMapOf() }[upstream] = importedCap
                }
            }
            if (nextImported[tierKey]?.isEmpty() == true) {
                nextImported.remove(tierKey)
            }
            if (nextOverrides[tierKey]?.isEmpty() == true) {
                nextOverrides.remove(tierKey)
            }
        }
        saveLocked(
            PersistedState(
                isImported = nextImported.isNotEmpty(),
                importedBaseline = nextImported.mapValues { it.value.toMap() },
                overrides = nextOverrides.mapValues { it.value.toMap() },
            ),
        )
    }

    fun computeModelStats(
        models: List<String>,
        catalog: Catalog? = null,
        accounts: List<Account>,
        unsupportedAccountIds: Set<String> = emptySet(),
        accountLabels: Map<String, String> = emptyMap(),
        accountTiers: Map<String, AccountTier> = emptyMap(),
        usageByAccount: Map<String, Map<String, ModelCycleUsage>>,
        period: QuotaPeriod,
        scopedAccountId: String?,
        now: Long = System.currentTimeMillis(),
        current: PersistedState = snapshot,
    ): Pair<List<ModelQuotaRowStat>, List<ModelQuotaRowStat>> {
        val catalogModels = catalog?.entries?.map { it.model.name }.orEmpty()
        val uniqueModels = orderedUniqueUpstreamModels(
            models + catalogModels,
            usageByAccount,
            accounts,
            now,
        )
        val targetAccounts = if (scopedAccountId != null) {
            accounts.filter { it.id == scopedAccountId }
        } else {
            accounts
        }

        val usedRows = mutableListOf<ModelQuotaRowStat>()
        val unusedRows = mutableListOf<ModelQuotaRowStat>()

        for (upstream in uniqueModels) {
            val row = buildRowStat(
                upstreamModel = upstream,
                targetAccounts = targetAccounts,
                allAccounts = accounts,
                catalog = catalog,
                unsupportedAccountIds = unsupportedAccountIds,
                accountLabels = accountLabels,
                accountTiers = accountTiers,
                usageByAccount = usageByAccount,
                period = period,
                scopedAccountId = scopedAccountId,
                isSingleAccount = scopedAccountId != null,
                now = now,
                current = current,
            )
            if (row.calls > 0 || row.tokens > 0L || row.isRestricted || row.hasRestrictedScopedAccount || row.lockedRequests > 0 || row.lockedTokens > 0L) {
                usedRows += row
            } else {
                unusedRows += row
            }
        }

        usedRows.sortWith { a, b ->
            when {
                a.isRestricted != b.isRestricted -> if (a.isRestricted) -1 else 1
                abs(a.urgency - b.urgency) > 0.0001 -> b.urgency.compareTo(a.urgency)
                a.calls != b.calls -> b.calls.compareTo(a.calls)
                else -> a.displayModel.compareTo(b.displayModel)
            }
        }
        return usedRows to unusedRows
    }

    fun buildRowStat(
        upstreamModel: String,
        targetAccounts: List<Account>,
        allAccounts: List<Account>,
        catalog: Catalog? = null,
        unsupportedAccountIds: Set<String> = emptySet(),
        accountLabels: Map<String, String> = emptyMap(),
        accountTiers: Map<String, AccountTier> = emptyMap(),
        usageByAccount: Map<String, Map<String, ModelCycleUsage>>,
        period: QuotaPeriod,
        scopedAccountId: String? = null,
        isSingleAccount: Boolean,
        now: Long = System.currentTimeMillis(),
        current: PersistedState = snapshot,
    ): ModelQuotaRowStat {
        val detailAccounts = (allAccounts.ifEmpty { targetAccounts }).toMutableList()
        val historicalIds = hashSetOf<String>()
        val existingIds = detailAccounts.mapTo(HashSet()) { it.id }
        for ((accId, modelMap) in usageByAccount) {
            if (accId !in existingIds && modelMap.isNotEmpty()) {
                historicalIds += accId
                val sample = modelMap[upstreamModel] ?: modelMap.values.firstOrNull()
                val restoredLabel = accountLabels[accId]?.takeIf { it.isNotBlank() }
                    ?: sample?.lastKnownLabel?.takeIf { it.isNotBlank() }
                    ?: "历史账号"
                val restoredTier = ModelCycleUsage.latestTier(modelMap)
                    ?: accountTiers[accId]?.takeIf { it != AccountTier.UNKNOWN }
                    ?: AccountTier.UNKNOWN
                detailAccounts += Account(
                    id = accId,
                    label = restoredLabel,
                    enabled = false,
                    signedIn = false,
                    tier = restoredTier,
                )
            }
        }

        val allPerAccount = detailAccounts.map { account ->
            val cycleAccountTier = ModelCycleUsage.latestTier(usageByAccount[account.id])
            accountStat(
                account = account,
                upstreamModel = upstreamModel,
                usage = usageByAccount[account.id]?.get(upstreamModel),
                historicalCycleTier = cycleAccountTier,
                period = period,
                catalog = catalog,
                unsupportedAccountIds = unsupportedAccountIds,
                now = now,
                current = current,
            )
        }.sortedWith { a, b ->
            val ua = maxOf(a.rawRequestRatio, a.rawTokenRatio * 0.85)
            val ub = maxOf(b.rawRequestRatio, b.rawTokenRatio * 0.85)
            when {
                a.isRestricted != b.isRestricted -> if (a.isRestricted) -1 else 1
                abs(ua - ub) > 0.0001 -> ub.compareTo(ua)
                else -> b.calls.compareTo(a.calls)
            }
        }

        val displayModel = Catalog.canonicalDisplayModel(upstreamModel)
        if (isSingleAccount) {
            val singleId = scopedAccountId ?: targetAccounts.firstOrNull()?.id
            val single = singleId?.let { id -> allPerAccount.firstOrNull { it.accountId == id } }
            if (single != null) {
                return ModelQuotaRowStat(
                    upstreamModel = upstreamModel,
                    displayModel = displayModel,
                    isSingleAccount = true,
                    calls = single.calls,
                    tokens = single.tokens,
                    capRequests = single.capRequests,
                    capTokens = single.capTokens,
                    solidRequests = single.solidRequests,
                    lockedRequests = single.lockedRequests,
                    solidTokens = single.solidTokens,
                    lockedTokens = single.lockedTokens,
                    exactCalls = single.calls.toDouble(),
                    exactTokens = single.tokens.toDouble(),
                    exactCapRequests = single.capRequests.toDouble(),
                    exactCapTokens = single.capTokens.toDouble(),
                    exactSolidRequests = single.solidRequests.toDouble(),
                    exactLockedRequests = single.lockedRequests.toDouble(),
                    exactSolidTokens = single.solidTokens.toDouble(),
                    exactLockedTokens = single.lockedTokens.toDouble(),
                    remainingRequests = single.remainingRequests,
                    restriction = single.restriction,
                    overCapWithoutRestriction = single.overCapWithoutRestriction,
                    perAccount = allPerAccount,
                    retryableAfterLimit = single.retryableAfterLimit,
                    hasRestrictedScopedAccount = single.isRestricted,
                )
            }
        }

        val scopedPerAccount = if (period.isPrevious) {
            allPerAccount
        } else {
            val targetIds = targetAccounts.mapTo(HashSet()) { it.id }.apply { addAll(historicalIds) }
            allPerAccount.filter { it.accountId in targetIds }
        }

        var calls = 0
        var tokens = 0L
        var capR = 0
        var capT = 0L
        var solidR = 0
        var lockedR = 0
        var solidT = 0L
        var lockedT = 0L
        var exactCalls = 0.0
        var exactTokens = 0.0
        var exactCapR = 0.0
        var exactCapT = 0.0
        var exactSolidR = 0.0
        var exactLockedR = 0.0
        var exactSolidT = 0.0
        var exactLockedT = 0.0
        var rem = 0
        var activeEligibleCount = 0
        var restrictedActiveCount = 0
        var retryableRestrictedCount = 0
        var hasUnknownCapReq = false
        var hasUnknownCapTok = false
        var hasUnknownRemReq = false

        for (item in scopedPerAccount) {
            calls = saturatingAddInt(calls, item.calls)
            tokens = saturatingAddLong(tokens, item.tokens)
            exactCalls += item.calls.toDouble()
            exactTokens += item.tokens.toDouble()
            if (period.isPrevious) {
                if (item.capRequests < 0) {
                    hasUnknownCapReq = true
                } else {
                    capR = saturatingAddInt(capR, item.capRequests)
                    solidR = saturatingAddInt(solidR, item.solidRequests)
                    lockedR = saturatingAddInt(lockedR, item.lockedRequests)
                    exactCapR += item.capRequests.toDouble()
                    exactSolidR += item.solidRequests.toDouble()
                    exactLockedR += item.lockedRequests.toDouble()
                }
                if (item.capTokens < 0L) {
                    hasUnknownCapTok = true
                } else {
                    capT = saturatingAddLong(capT, item.capTokens)
                    solidT = saturatingAddLong(solidT, item.solidTokens)
                    lockedT = saturatingAddLong(lockedT, item.lockedTokens)
                    exactCapT += item.capTokens.toDouble()
                    exactSolidT += item.solidTokens.toDouble()
                    exactLockedT += item.lockedTokens.toDouble()
                }
                if (item.capRequests != 0 || item.calls > 0 || item.isRestricted) {
                    activeEligibleCount += 1
                    if (item.isRestricted) restrictedActiveCount += 1
                }
            } else if (item.isSchedulable && item.isEligible) {
                if (item.capRequests < 0) {
                    hasUnknownCapReq = true
                    if (!item.isRestricted) hasUnknownRemReq = true
                } else {
                    capR = saturatingAddInt(capR, item.capRequests)
                    solidR = saturatingAddInt(solidR, item.solidRequests)
                    lockedR = saturatingAddInt(lockedR, item.lockedRequests)
                    exactCapR += item.capRequests.toDouble()
                    exactSolidR += item.solidRequests.toDouble()
                    exactLockedR += item.lockedRequests.toDouble()
                    rem = saturatingAddInt(rem, item.remainingRequests)
                }
                if (item.capTokens < 0L) {
                    hasUnknownCapTok = true
                } else {
                    capT = saturatingAddLong(capT, item.capTokens)
                    solidT = saturatingAddLong(solidT, item.solidTokens)
                    lockedT = saturatingAddLong(lockedT, item.lockedTokens)
                    exactCapT += item.capTokens.toDouble()
                    exactSolidT += item.solidTokens.toDouble()
                    exactLockedT += item.lockedTokens.toDouble()
                }
                activeEligibleCount += 1
                if (item.isRestricted) {
                    restrictedActiveCount += 1
                    if (item.retryableAfterLimit) retryableRestrictedCount += 1
                }
            } else if (item.calls > 0 || item.tokens > 0L) {
                capR = saturatingAddInt(capR, item.calls)
                capT = saturatingAddLong(capT, item.tokens)
                solidR = saturatingAddInt(solidR, item.calls)
                solidT = saturatingAddLong(solidT, item.tokens)
                exactCapR += item.calls.toDouble()
                exactCapT += item.tokens.toDouble()
                exactSolidR += item.calls.toDouble()
                exactSolidT += item.tokens.toDouble()
            }
        }

        val allRestricted = activeEligibleCount > 0 && restrictedActiveCount == activeEligibleCount
        val hasRestrictedInScope = scopedPerAccount.any { it.isRestricted }
        val restriction = if (allRestricted) QuotaRestrictionKind.BOTH else QuotaRestrictionKind.NONE
        val poolRetryable = allRestricted && retryableRestrictedCount > 0
        val finalCapR = if (hasUnknownCapReq) -1 else capR
        val finalCapT = if (hasUnknownCapTok) -1L else capT
        val finalExactCapR = if (hasUnknownCapReq) -1.0 else exactCapR
        val finalExactCapT = if (hasUnknownCapTok) -1.0 else exactCapT
        val finalRem = if (period.isPrevious || allRestricted) 0 else if (hasUnknownRemReq) -1 else rem
        val overCap = !allRestricted && finalExactCapR > 0.0 && finalRem == 0 && (exactCalls >= finalExactCapR || (finalExactCapT > 0.0 && exactTokens >= finalExactCapT))

        return ModelQuotaRowStat(
            upstreamModel = upstreamModel,
            displayModel = displayModel,
            isSingleAccount = false,
            calls = calls,
            tokens = tokens,
            capRequests = finalCapR,
            capTokens = finalCapT,
            solidRequests = solidR,
            lockedRequests = lockedR,
            solidTokens = solidT,
            lockedTokens = lockedT,
            exactCalls = exactCalls,
            exactTokens = exactTokens,
            exactCapRequests = finalExactCapR,
            exactCapTokens = finalExactCapT,
            exactSolidRequests = exactSolidR,
            exactLockedRequests = exactLockedR,
            exactSolidTokens = exactSolidT,
            exactLockedTokens = exactLockedT,
            remainingRequests = finalRem,
            restriction = restriction,
            overCapWithoutRestriction = overCap,
            perAccount = allPerAccount,
            retryableAfterLimit = poolRetryable,
            hasRestrictedScopedAccount = hasRestrictedInScope,
        )
    }

    fun accountStat(
        account: Account,
        upstreamModel: String,
        usage: ModelCycleUsage?,
        period: QuotaPeriod,
        catalog: Catalog? = null,
        unsupportedAccountIds: Set<String> = emptySet(),
        now: Long = System.currentTimeMillis(),
        current: PersistedState = snapshot,
        historicalCycleTier: AccountTier? = null,
    ): AccountModelQuotaStat {
        val canonical = Catalog.canonicalUpstreamModel(upstreamModel)
        val schedulable = account.available && account.id !in unsupportedAccountIds
        val effectiveTier = if (period.isPrevious) {
            historicalCycleTier?.takeIf { it != AccountTier.UNKNOWN }
                ?: usage?.lastKnownTier?.takeIf { it != AccountTier.UNKNOWN }
                ?: account.tier
        } else {
            account.tier
        }
        val tierAdjustedAccount = if (effectiveTier == account.tier) account else account.copy(tier = effectiveTier)
        val eligible = isAccountEligible(tierAdjustedAccount, canonical, catalog)
        val calls = usage?.calls ?: 0
        val tokens = usage?.tokens ?: 0L

        val (restriction, retryableAfterLimit) = if (period.isPrevious) {
            val kind = when {
                usage?.hitRequestLimit == true && usage.hitTokenLimit -> QuotaRestrictionKind.BOTH
                usage?.hitTokenLimit == true -> QuotaRestrictionKind.TOKENS
                usage?.hitRequestLimit == true -> QuotaRestrictionKind.REQUESTS
                else -> QuotaRestrictionKind.NONE
            }
            kind to false
        } else {
            val cd = account.cooldowns[canonical]?.takeIf { it.until > now }
            val activeCdKind = if (cd != null) {
                val reason = cd.reason.lowercase(Locale.ROOT)
                val hasTok = "日 token" in reason
                val hasReq = "日请求" in reason
                when {
                    hasReq && hasTok -> QuotaRestrictionKind.BOTH
                    hasTok -> QuotaRestrictionKind.TOKENS
                    hasReq -> QuotaRestrictionKind.REQUESTS
                    else -> QuotaRestrictionKind.NONE
                }
            } else {
                QuotaRestrictionKind.NONE
            }
            if (activeCdKind != QuotaRestrictionKind.NONE) {
                activeCdKind to false
            } else {
                val clearedCut = account.cooldownClearedAt
                val unrecReq = usage?.hasUnrecoveredRequestLimit(clearedCut) == true
                val unrecTok = usage?.hasUnrecoveredTokenLimit(clearedCut) == true
                when {
                    unrecReq && unrecTok -> QuotaRestrictionKind.BOTH to true
                    unrecTok -> QuotaRestrictionKind.TOKENS to true
                    unrecReq -> QuotaRestrictionKind.REQUESTS to true
                    else -> QuotaRestrictionKind.NONE to false
                }
            }
        }

        val isRestricted = restriction != QuotaRestrictionKind.NONE
        if (!eligible && calls == 0 && tokens == 0L && !isRestricted) {
            return AccountModelQuotaStat(
                accountId = account.id,
                accountLabel = account.label,
                accountTier = effectiveTier,
                isSchedulable = schedulable,
                isEligible = false,
                calls = 0,
                tokens = 0L,
                capRequests = 0,
                capTokens = 0L,
                solidRequests = 0,
                lockedRequests = 0,
                solidTokens = 0L,
                lockedTokens = 0L,
                remainingRequests = 0,
                restriction = QuotaRestrictionKind.NONE,
                overCapWithoutRestriction = false,
                retryableAfterLimit = false,
            )
        }

        val modelCap = cap(canonical, effectiveTier, current)
        val solidR = if (modelCap.maxRequests < 0) 0 else minOf(modelCap.maxRequests, calls)
        val solidT = if (modelCap.maxTokens < 0L) 0L else minOf(modelCap.maxTokens, tokens)

        if (!period.isPrevious && (!schedulable || !eligible)) {
            val lockedR = if (isRestricted && modelCap.maxRequests >= 0) maxOf(0, modelCap.maxRequests - solidR) else 0
            val lockedT = if (isRestricted && modelCap.maxTokens >= 0L) maxOf(0L, modelCap.maxTokens - solidT) else 0L
            return AccountModelQuotaStat(
                accountId = account.id,
                accountLabel = account.label,
                accountTier = effectiveTier,
                isSchedulable = schedulable,
                isEligible = eligible,
                calls = calls,
                tokens = tokens,
                capRequests = modelCap.maxRequests,
                capTokens = modelCap.maxTokens,
                solidRequests = solidR,
                lockedRequests = lockedR,
                solidTokens = solidT,
                lockedTokens = lockedT,
                remainingRequests = 0,
                restriction = restriction,
                overCapWithoutRestriction = false,
                retryableAfterLimit = retryableAfterLimit,
            )
        }

        val lockedR = if (isRestricted && modelCap.maxRequests >= 0) maxOf(0, modelCap.maxRequests - solidR) else 0
        val lockedT = if (isRestricted && modelCap.maxTokens >= 0L) maxOf(0L, modelCap.maxTokens - solidT) else 0L
        val rem = when {
            period.isPrevious || isRestricted -> 0
            modelCap.maxRequests < 0 -> -1
            else -> maxOf(0, modelCap.maxRequests - calls)
        }
        val overCap = !period.isPrevious && !isRestricted && (
            (modelCap.maxRequests > 0 && calls >= modelCap.maxRequests) ||
                (modelCap.maxTokens > 0L && tokens >= modelCap.maxTokens)
        )

        return AccountModelQuotaStat(
            accountId = account.id,
            accountLabel = account.label,
            accountTier = effectiveTier,
            isSchedulable = schedulable,
            isEligible = eligible,
            calls = calls,
            tokens = tokens,
            capRequests = modelCap.maxRequests,
            capTokens = modelCap.maxTokens,
            solidRequests = solidR,
            lockedRequests = lockedR,
            solidTokens = solidT,
            lockedTokens = lockedT,
            remainingRequests = rem,
            restriction = restriction,
            overCapWithoutRestriction = overCap,
            retryableAfterLimit = retryableAfterLimit,
        )
    }

    private fun isAccountEligible(account: Account, upstreamModel: String, catalog: Catalog?): Boolean {
        if (Catalog.isExcludedAlias(upstreamModel)) return false
        if (catalog != null) return catalog.accepts(account, upstreamModel)
        val directory = account.models?.filterNot { Catalog.isExcludedAlias(it.name) }
        if (!directory.isNullOrEmpty()) {
            return directory.any { it.name == upstreamModel && it.availableTo(account.tier) }
        }
        return Catalog.isKnownBuiltInModel(upstreamModel) && Catalog.builtInTierAllows(upstreamModel, account.tier)
    }

    private fun loadInitial(): PersistedState {
        val src = file?.takeIf { it.isFile } ?: return PersistedState()
        return runCatching { gatewayJson.decodeFromString<PersistedState>(src.readText()) }
            .getOrDefault(PersistedState())
    }

    private fun saveLocked(next: PersistedState) {
        val dest = file
        if (dest != null) {
            val parent = dest.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                throw IOException("无法创建配额存储目录。")
            }
            if (dest.isDirectory) {
                throw IOException("配额存储路径不可写。")
            }
            val tmp = File(parent ?: File("."), "${dest.name}.tmp")
            try {
                tmp.writeText(gatewayJson.encodeToString(next))
                atomicReplace(tmp, dest)
            } finally {
                tmp.delete()
            }
        }
        updates.value = next
    }

    companion object {
        fun normalizeTier(tier: AccountTier): AccountTier =
            if (tier == AccountTier.PRO || tier == AccountTier.ULTRA) tier else AccountTier.FREE

        fun builtInCap(upstreamModel: String, tier: AccountTier): ModelQuotaCap {
            val m = Catalog.canonicalUpstreamModel(upstreamModel).lowercase(Locale.ROOT)
            val effective = normalizeTier(tier)
            fun pick(
                free: Pair<Int, Long>,
                pro: Pair<Int, Long>,
                ultra: Pair<Int, Long>,
            ): ModelQuotaCap {
                val chosen = when (effective) {
                    AccountTier.ULTRA -> ultra
                    AccountTier.PRO -> pro
                    AccountTier.FREE, AccountTier.UNKNOWN -> free
                }
                return ModelQuotaCap(chosen.first, chosen.second)
            }

            when (m) {
                "gemini-4-argon", "gemini-4-neon" ->
                    return pick(0 to 0L, 50 to 15_000_000L, 150 to 20_000_000L)
                "gemini-4-carbon" ->
                    return pick(0 to 0L, 0 to 0L, 150 to 20_000_000L)
                "gemini-4-hydrogen" ->
                    return pick(50 to 10_000_000L, 100 to 25_000_000L, 150 to 35_000_000L)
                "gemini-3.1-pro-preview" ->
                    return pick(0 to 0L, 50 to 13_000_000L, 100 to 16_000_000L)
                "gemini-3.8-flash", "gemini-3.6-flash" ->
                    return pick(50 to 5_000_000L, 100 to 25_000_000L, 150 to 30_000_000L)
                "gemini-3-flash-preview" ->
                    return pick(50 to 5_000_000L, 100 to 11_000_000L, 150 to 15_000_000L)
                "gemini-3.5-flash-lite" ->
                    return pick(100 to 11_000_000L, 100 to 25_000_000L, 150 to 30_000_000L)
                "gemini-3.1-flash-lite" ->
                    return pick(100 to 5_000_000L, 100 to 11_000_000L, 150 to 15_000_000L)
                else ->
                    return ModelQuotaCap.UNKNOWN
            }
        }

        fun aggregateUsage(
            records: List<InvocationRecord>,
            since: Long = Long.MIN_VALUE,
            untilExclusive: Long = Long.MAX_VALUE,
        ): Map<String, Map<String, ModelCycleUsage>> {
            val out = linkedMapOf<String, MutableMap<String, ModelCycleUsage>>()
            for (record in records.sortedBy { it.startedAt }) {
                val attempts = record.quotaAttempts
                if (attempts != null) {
                    for (attempt in attempts) {
                        val ts = attempt.startedAt ?: record.startedAt
                        if (ts < since || ts >= untilExclusive) continue
                        if (attempt.accountId.isBlank()) continue
                        val rawModel = attempt.upstreamModel.ifBlank { record.upstreamModel.ifBlank { record.model } }
                        val upstream = Catalog.canonicalUpstreamModel(rawModel)
                        if (upstream.isEmpty()) continue
                        val map = out.getOrPut(attempt.accountId) { linkedMapOf() }
                        val prev = map[upstream] ?: ModelCycleUsage()
                        val label = attempt.accountLabel.ifEmpty {
                            if (record.accountId == attempt.accountId) record.accountLabel else ""
                        }.ifEmpty { prev.lastKnownLabel }
                        val candidateTier = when {
                            attempt.tier != AccountTier.UNKNOWN -> attempt.tier
                            record.accountId == attempt.accountId && record.tier != AccountTier.UNKNOWN -> record.tier
                            else -> AccountTier.UNKNOWN
                        }
                        val updateTier = candidateTier != AccountTier.UNKNOWN && (prev.lastTierAt == null || ts >= prev.lastTierAt)
                        val tier = if (updateTier) candidateTier else prev.lastKnownTier
                        val nextTierAt = if (updateTier) ts else prev.lastTierAt
                        val nextSuccAt = if (attempt.countedCall) maxOf(prev.lastSuccessAt ?: Long.MIN_VALUE, ts) else prev.lastSuccessAt
                        val nextReqLimAt = if (attempt.hitRequestLimit) maxOf(prev.lastRequestLimitAt ?: Long.MIN_VALUE, ts) else prev.lastRequestLimitAt
                        val nextTokLimAt = if (attempt.hitTokenLimit) maxOf(prev.lastTokenLimitAt ?: Long.MIN_VALUE, ts) else prev.lastTokenLimitAt
                        map[upstream] = prev.copy(
                            calls = if (attempt.countedCall) saturatingAddInt(prev.calls, 1) else prev.calls,
                            tokens = if (attempt.countedCall) saturatingAddLong(prev.tokens, attempt.tokens.coerceAtLeast(0L)) else prev.tokens,
                            hitRequestLimit = prev.hitRequestLimit || attempt.hitRequestLimit,
                            hitTokenLimit = prev.hitTokenLimit || attempt.hitTokenLimit,
                            lastSuccessAt = nextSuccAt,
                            lastRequestLimitAt = nextReqLimAt,
                            lastTokenLimitAt = nextTokLimAt,
                            lastKnownLabel = label,
                            lastKnownTier = tier,
                            lastTierAt = nextTierAt,
                        )
                    }
                    continue
                }
                if (record.startedAt < since || record.startedAt >= untilExclusive) continue
                val accId = record.accountId?.takeIf { it.isNotBlank() } ?: continue
                val rawModel = record.upstreamModel.ifBlank { record.model }
                val upstream = Catalog.canonicalUpstreamModel(rawModel)
                if (upstream.isEmpty()) continue
                val map = out.getOrPut(accId) { linkedMapOf() }
                map[upstream] = (map[upstream] ?: ModelCycleUsage()).recordLegacy(record)
            }
            return out
        }

        fun orderedUniqueUpstreamModels(
            catalogModels: List<String>,
            usageByAccount: Map<String, Map<String, ModelCycleUsage>>,
            accounts: List<Account>,
            now: Long = System.currentTimeMillis(),
            excludeAliases: Boolean = true,
        ): List<String> {
            val seen = linkedSetOf<String>()
            fun add(raw: String) {
                val u = Catalog.canonicalUpstreamModel(raw)
                if (u.isNotEmpty() && (!excludeAliases || !Catalog.isExcludedAlias(u))) seen += u
            }
            for (model in catalogModels) add(model)
            for (base in Catalog.defaultUpstreamModels) add(base)
            for (map in usageByAccount.values) {
                for (key in map.keys.sorted()) add(key)
            }
            for (account in accounts) {
                for ((model, cd) in account.cooldowns) {
                    if (model.isNotBlank() && cd.until > now) add(model)
                }
            }
            return seen.toList()
        }

        private fun importedQuotaValue(element: JsonElement?): Long? {
            if (element == null) return null
            if (element is kotlinx.serialization.json.JsonNull) return -1L
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) {
                val cleaned = primitive.content.replace(",", "").trim().lowercase(Locale.ROOT)
                if (cleaned == "unknown" || cleaned == "未知" || cleaned == "-") return -1L
                cleaned.toLongOrNull()?.let { return if (it < 0L) -1L else it }
                cleaned.toDoubleOrNull()?.takeIf { it.isFinite() }?.let {
                    if (it < 0.0) return -1L
                    if (it >= 9223372036854775807.5) return null
                    return it.roundToLong()
                }
                return null
            }
            primitive.longOrNull?.let { return if (it < 0L) -1L else it }
            primitive.doubleOrNull?.takeIf { it.isFinite() }?.let {
                if (it < 0.0) return -1L
                if (it >= 9223372036854775807.5) return null
                return it.roundToLong()
            }
            return null
        }
    }
}

private fun saturatingAddInt(a: Int, b: Int): Int {
    val sum = a.toLong() + b.toLong()
    return sum.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
}

private fun saturatingAddLong(a: Long, b: Long): Long {
    if (b > 0 && a > Long.MAX_VALUE - b) return Long.MAX_VALUE
    if (b < 0 && a < Long.MIN_VALUE - b) return Long.MIN_VALUE
    return a + b
}
