package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.serialization.json.*
import java.time.Instant
import kotlin.test.*

class WindowsLocalBalanceTest {
    private val now = Instant.parse("2026-07-17T08:01:00Z")
    private val alpha = "synthetic-local-a"
    private val beta = "synthetic-local-b"
    private val model = "gemini-4-argon"
    private fun call(id: String = alpha, tokens: Long = 2_500L, time: Instant = now, name: String = model) =
        InvocationRecord(accountId = id, startedAt = time.toEpochMilli(), upstreamModel = name,
            status = InvocationStatus.SUCCESS, totalTokens = tokens)
    private fun row(summary: JsonObject, name: String = model) =
        summary.getValue("models").jsonArray.map { it.jsonObject }.single { it["model"]?.jsonPrimitive?.content == name }
    private fun JsonObject.number(name: String) = getValue(name).jsonPrimitive.long

    @Test fun fixedBeijingWindowDoesNotMoveWithDaylightSaving() {
        for (month in listOf("07", "12")) {
            val boundary = Instant.parse("2026-$month-17T08:00:00Z")
            assertEquals(boundary.minusSeconds(86_400), WindowsLocalBalance.start(boundary.minusMillis(1)))
            assertEquals(boundary, WindowsLocalBalance.start(boundary))
            val value = WindowsLocalBalance.estimate(boundary, mapOf(alpha to AccountTier.PRO),
                listOf(call(time = boundary.minusMillis(1)), call(time = boundary)))
            assertEquals(49L, row(value).number("remainingRequests"))
            assertEquals(boundary.plusSeconds(86_400).toEpochMilli(), value.number("resetAt"))
        }
    }

    @Test fun poolsAreCombinedAfterEachAccountAndModelIsCapped() {
        val tiers = mapOf(alpha to AccountTier.PRO, beta to AccountTier.ULTRA, "free" to AccountTier.FREE)
        val usage = List(50) { call() } + call(beta, 345L) + call("removed") + call(beta, 20_000_000, name = "gemini-4-carbon")
        val summary = WindowsLocalBalance.estimate(now, tiers, usage)
        assertEquals(10, summary.getValue("models").jsonArray.size)
        val argon = row(summary)
        assertEquals(2L, argon.number("included"))
        assertEquals(200L, argon.number("maxRequests")); assertEquals(35_000_000L, argon.number("maxTokens"))
        assertEquals(149L, argon.number("remainingRequests")); assertEquals(19_999_655L, argon.number("remainingTokens"))
        val carbon = row(summary, "gemini-4-carbon")
        assertEquals(1L, carbon.number("included"))
        assertEquals(0L, carbon.number("remainingRequests")); assertEquals(0L, carbon.number("remainingTokens"))
        val hydrogen = row(summary, "gemini-4-hydrogen")
        assertEquals(300L, hydrogen.number("remainingRequests")); assertEquals(70_000_000L, hydrogen.number("remainingTokens"))
        assertFalse(summary.toString().contains(alpha)); assertFalse(summary.toString().contains(beta))
    }

    @Test fun onlyCountedLocalCallsSpendUsageAndAttemptsDoNotDoubleCount() {
        val attempt = QuotaAttempt(accountId = alpha, upstreamModel = model, countedCall = true, tokens = 200)
        val records = listOf(
            call().copy(quotaAttempts = listOf(attempt, attempt.copy(countedCall = false))),
            call(name = "pg-$model-high"), call().copy(accountId = null), call().copy(quotaAttempts = emptyList()),
            call().copy(status = InvocationStatus.ACTIVE), call().copy(status = InvocationStatus.CANCELLED, totalTokens = null),
        )
        val value = WindowsLocalBalance.estimate(now, mapOf(alpha to AccountTier.PRO), records)
        assertEquals(1L, value.number("active"))
        assertEquals(48L, row(value).number("remainingRequests"))
        assertEquals(14_997_300L, row(value).number("remainingTokens"))
    }

    @Test fun missingTiersAndTokenCountersAreNotSoldAsKnownBalances() {
        val tiers = mapOf(alpha to AccountTier.PRO, beta to AccountTier.UNKNOWN)
        val stats = WindowsLocalBalance.estimate(now, tiers, listOf(call(tokens = 0)), retained = false)
        assertEquals(1L, stats.number("unknownTiers"))
        assertEquals(false, stats["retained"]?.jsonPrimitive?.boolean)
        assertEquals(1L, row(stats).number("missing"))
        assertNull(row(stats)["remainingTokens"])
        val partial = WindowsLocalBalance.estimate(now, tiers + ("third" to AccountTier.ULTRA), listOf(call(tokens = 0)))
        assertEquals(1L, row(partial).number("included")); assertEquals(150L, row(partial).number("remainingRequests"))
        assertNull(row(WindowsLocalBalance.estimate(now, emptyMap(), emptyList()))["remainingRequests"])
    }

    @Test fun aReadOnlySnapshotOmitsAccountIdentifiersAndAnythingExceptModelTotals() {
        val value = WindowsLocalBalance.estimate(now, mapOf(alpha to AccountTier.PRO), listOf(call()))
        assertEquals(setOf("asOf", "resetAt", "accounts", "unknownTiers", "retained", "active", "models"), value.keys)
        assertEquals(setOf("model", "included", "missing", "remainingRequests", "remainingTokens",
            "maxRequests", "maxTokens"), row(value).keys)
        assertFalse(value.toString().contains(alpha))
        assertEquals(setOf("model", "included", "missing"),
            row(WindowsLocalBalance.estimate(now, emptyMap(), emptyList())).keys)
    }
}
