package com.gggateway.windows.runtime

import com.gggateway.gateway.AccountTier
import com.gggateway.gateway.Catalog
import com.gggateway.gateway.InvocationRecord
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.ModelQuotaStore
import com.gggateway.gateway.ModelQuotaCap
import kotlinx.serialization.json.*
import java.time.Instant
import java.time.ZoneOffset

/** Read-only estimate. It never queries a provider or passes a budget to request routing. */
internal object WindowsLocalBalance {
    private val beijing = ZoneOffset.ofHours(8)
    private val models = listOf(
        "gemini-4-carbon", "gemini-4-neon", "gemini-helium", "gemini-4-hydrogen",
        "gemini-3.1-pro-preview", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3-flash-preview",
        "gemini-3.5-flash-lite", "gemini-3.1-flash-lite",
    )

    // This display explicitly uses a fixed 16:00 Beijing window, including during US daylight saving.
    fun start(now: Instant): Instant {
        val today = now.atOffset(beijing).toLocalDate().atTime(16, 0).toInstant(beijing)
        return if (today > now) today.minusSeconds(86_400) else today
    }

    suspend fun snapshot(runtime: WindowsRuntime): JsonObject {
        val now = Instant.now()
        val accounts = runtime.state.snapshot.accounts.filter { it.enabled && it.signedIn && !it.loginRequired }
        val catalog = runtime.upstream.catalog()
        val available = catalog.entries.filter {
            WindowsModelSelection.isAllowedId(it.model.name) || it.model.name == "gemini-3-flash-preview"
        }.associate { it.model.name to it.accountIds }
        val records = runtime.records.queryRange(start(now).toEpochMilli(), now.toEpochMilli() + 1)
        return estimate(now, accounts.associate { it.id to it.tier }, records, runtime.state.snapshot.config.retainInvocations,
            if (catalog.usesDefaults) null else available)
    }

    internal fun estimate(now: Instant, tiers: Map<String, AccountTier>, records: List<InvocationRecord>,
        retained: Boolean = true, available: Map<String, Set<String>>? = null): JsonObject {
        val since = start(now).toEpochMilli()
        val endExclusive = now.toEpochMilli() + 1
        val completed = records.filter { it.status != InvocationStatus.ACTIVE }
        val usage = ModelQuotaStore.aggregateUsage(completed, since, endExclusive)
        val known = tiers.filterValues { it != AccountTier.UNKNOWN }
        // A missing counter is not a known zero. Exclude that pool rather than inflate its balance.
        val uncertain = mutableSetOf<Pair<String, String>>()
        for (record in completed) {
            val fallback = record.upstreamModel.ifBlank { record.model }
            val attempts = record.quotaAttempts
            if (attempts == null) {
                val account = record.accountId ?: continue
                if (record.startedAt in since until endExclusive && record.status == InvocationStatus.SUCCESS &&
                    record.effectiveQuotaTokens <= 0L) uncertain += account to Catalog.canonicalUpstreamModel(fallback)
            } else for (attempt in attempts) {
                if ((attempt.startedAt ?: record.startedAt) !in since until endExclusive || !attempt.countedCall || attempt.tokens > 0L) continue
                uncertain += attempt.accountId to Catalog.canonicalUpstreamModel(attempt.upstreamModel.ifBlank { fallback })
            }
        }
        return buildJsonObject {
            put("asOf", now.toEpochMilli()); put("resetAt", since + 86_400_000L)
            put("accounts", tiers.size); put("unknownTiers", tiers.size - known.size)
            put("retained", retained); put("active", records.count { it.status == InvocationStatus.ACTIVE })
            put("models", buildJsonArray {
                val names = if (available == null) models else models.filter { it in available } + (available.keys - models)
                for (model in names) {
                    var included = 0; var missing = 0
                    var requests = 0L; var tokens = 0L; var requestCap = 0L; var tokenCap = 0L
                    for ((id, tier) in known) {
                        if (available != null && id !in available.getValue(model)) continue
                        val cap = when {
                            model == "gemini-helium" -> ModelQuotaStore.builtInCap("gemini-4-hydrogen", tier)
                            model == "gemini-4-neon" && tier == AccountTier.ULTRA -> ModelQuotaCap(100, 13_330_000L)
                            else -> ModelQuotaStore.builtInCap(model, tier)
                        }
                        if (cap.isUnavailable) continue
                        if (cap.isRequestsUnknown || cap.isTokensUnknown || (id to model) in uncertain) {
                            missing++; continue
                        }
                        included++
                        requestCap += cap.maxRequests; tokenCap += cap.maxTokens
                        val used = usage[id]?.get(model)
                        val leftCalls = cap.maxRequests - (used?.calls ?: 0)
                        val leftTokens = cap.maxTokens - (used?.tokens ?: 0L)
                        // Compute per account first. Unspent tokens cannot refill a different account's exhausted calls.
                        if (leftCalls > 0 && leftTokens > 0L) {
                            requests += leftCalls; tokens += leftTokens
                        }
                    }
                    add(buildJsonObject {
                        put("model", model); put("included", included); put("missing", missing)
                        if (included > 0) {
                            put("remainingRequests", requests); put("remainingTokens", tokens)
                            put("maxRequests", requestCap); put("maxTokens", tokenCap)
                        }
                    })
                }
            })
        }
    }
}
