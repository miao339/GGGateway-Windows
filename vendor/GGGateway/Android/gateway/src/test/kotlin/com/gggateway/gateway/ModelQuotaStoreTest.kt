package com.gggateway.gateway

import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelQuotaStoreTest {
    @Test fun quotaConservationAcrossEarly429CrossMetric429AndOverCap() {
        val store = ModelQuotaStore()
        val now = 1_796_150_000_000L
        val until = now + 3_600_000L

        val accEarly429 = Account(
            id = "a1", label = "提前429", signedIn = true, tier = AccountTier.PRO,
            cooldowns = mapOf("gemini-4-neon" to Cooldown(until, "日请求额度已用尽")),
        )
        val accTok429 = Account(
            id = "a2", label = "Token429", signedIn = true, tier = AccountTier.PRO,
            cooldowns = mapOf("gemini-4-neon" to Cooldown(until, "日 token 额度已用尽")),
        )
        val accOverCap = Account(id = "a3", label = "超预设未429", signedIn = true, tier = AccountTier.PRO)
        val accHealthy = Account(id = "a4", label = "正常账号", signedIn = true, tier = AccountTier.PRO)

        val usage = mapOf(
            accEarly429.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 12, tokens = 900_000L)),
            accTok429.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 19, tokens = 15_000_000L)),
            accOverCap.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 68, tokens = 2_800_000L)),
            accHealthy.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 20, tokens = 1_200_000L)),
        )

        val accounts = listOf(accEarly429, accTok429, accOverCap, accHealthy)
        val (used, _) = store.computeModelStats(
            models = listOf("gemini-4-neon"),
            accounts = accounts,
            usageByAccount = usage,
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
            now = now,
        )
        val poolRow = used.single()
        assertEquals(200, poolRow.capRequests)
        assertEquals(30, poolRow.remainingRequests)
        assertEquals(poolRow.capRequests, poolRow.solidRequests + poolRow.lockedRequests + poolRow.remainingRequests)
        assertFalse(poolRow.isRestricted)

        val overSingle = store.accountStat(accOverCap, "gemini-4-neon", usage[accOverCap.id]?.get("gemini-4-neon"), QuotaPeriod.CURRENT, now = now)
        assertFalse(overSingle.isRestricted)
        assertTrue(overSingle.overCapWithoutRestriction)
        assertEquals(0, overSingle.remainingRequests)
        assertEquals(0, overSingle.lockedRequests)
        assertEquals(50, overSingle.solidRequests)
    }

    @Test fun importPreviewApplyOverrideAndDiskPersistence() {
        val dir = Files.createTempDirectory("quota-store-test").toFile()
        try {
            val file = dir.resolve("model-quotas.json")
            val store = ModelQuotaStore(file)
            assertEquals("默认", store.sourceLabel)

            val json = """
                {
                  "version": 1,
                  "tiers": {
                    "Pro": {
                      "pg-gemini-4-neon": { "maxRequests": 220, "maxTokens": 6000000 }
                    }
                  }
                }
            """.trimIndent()
            val preview = store.previewImport(json)
            assertEquals(2, preview.changes.size)
            store.applyImport(preview)
            assertEquals("自定义", store.sourceLabel)
            assertTrue(store.isModified("gemini-4-neon", AccountTier.PRO))
            assertEquals(ModelQuotaCap(220, 6_000_000L), store.cap("pg-gemini-4-neon-xhigh", AccountTier.PRO))

            store.setCap(ModelQuotaCap(250, 6_000_000L), "gemini-4-neon", AccountTier.PRO)
            assertTrue(store.isModified("gemini-4-neon", AccountTier.PRO))
            assertEquals("自定义", store.sourceLabel)

            val reloaded = ModelQuotaStore(file)
            assertEquals(250, reloaded.cap("gemini-4-neon", AccountTier.PRO).maxRequests)

            reloaded.restoreDefault("gemini-4-neon", AccountTier.PRO)
            assertFalse(reloaded.isModified("gemini-4-neon", AccountTier.PRO))
            assertEquals(ModelQuotaCap(50, 15_000_000L), reloaded.cap("gemini-4-neon", AccountTier.PRO))
            assertEquals(ModelQuotaCap(0, 0L), reloaded.cap("gemini-4-neon", AccountTier.FREE))
            assertEquals(ModelQuotaCap(0, 0L), reloaded.cap("gemini-4-carbon", AccountTier.PRO))
            assertEquals("默认", reloaded.sourceLabel)

            reloaded.restoreAllDefaults()
            assertEquals("默认", reloaded.sourceLabel)
            assertEquals(50, reloaded.cap("gemini-4-neon", AccountTier.PRO).maxRequests)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun disabledAndIneligibleAccountsExcludedFromCurrentWhilePreservingPreviousCycle() {
        val store = ModelQuotaStore()
        val disabledFree = Account(id = "f1", label = "停用Free", enabled = false, signedIn = true, tier = AccountTier.FREE)
        val activeFree = Account(
            id = "f2", label = "正常Free", enabled = true, signedIn = true, tier = AccountTier.FREE,
            models = listOf(CatalogModel(name = "gemini-4-neon", minimumTier = AccountTier.PRO)),
        )
        val catalog = Catalog.merge(listOf(activeFree))

        val (_, unusedAllDisabled) = store.computeModelStats(
            models = listOf("gemini-4-neon"),
            accounts = listOf(disabledFree),
            usageByAccount = emptyMap(),
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
        )
        assertEquals(0, unusedAllDisabled.first { it.upstreamModel == "gemini-4-neon" }.remainingRequests)

        val (_, unusedIneligible) = store.computeModelStats(
            models = listOf("gemini-4-neon"),
            catalog = catalog,
            accounts = listOf(activeFree),
            usageByAccount = emptyMap(),
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
        )
        assertEquals(0, unusedIneligible.first { it.upstreamModel == "gemini-4-neon" }.remainingRequests)

        val prevUsage = mapOf(
            disabledFree.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 7, tokens = 10_000L)),
            activeFree.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 3, tokens = 5_000L)),
        )
        val (prevUsed, _) = store.computeModelStats(
            models = listOf("gemini-4-neon"),
            accounts = listOf(disabledFree, activeFree),
            usageByAccount = prevUsage,
            period = QuotaPeriod.PREVIOUS,
            scopedAccountId = null,
        )
        assertEquals(10, prevUsed.single().calls)
    }

    @Test fun transient500CooldownFailoverAttemptsUnknownModelExportAndDiskFailureRollback() = runBlocking {
        val dir = Files.createTempDirectory("quota-store-edge-test").toFile()
        try {
            val now = 1_796_150_000_000L
            val store = ModelQuotaStore()
            val acc500 = Account(
                id = "a500", label = "500临时", enabled = true, signedIn = true, tier = AccountTier.FREE,
                cooldowns = mapOf("gemini-4-hydrogen" to Cooldown(now + 15_000L, "上游服务异常 (HTTP 500)")),
            )
            val stat500 = store.accountStat(acc500, "gemini-4-hydrogen", null, QuotaPeriod.CURRENT, now = now)
            assertFalse(stat500.isRestricted)
            assertEquals(50, stat500.remainingRequests)
            assertEquals(0, store.accountStat(acc500, "gemini-4-neon", null, QuotaPeriod.CURRENT, now = now).remainingRequests)

            val preview = store.previewImport("""{"tiers":{"Free":{"pg-gemini-future-x":{"maxRequests":12345,"maxTokens":999999}}}}""")
            store.applyImport(preview)
            val exported = store.exportJson(listOf("gemini-4-neon"))
            assertTrue("pg-gemini-future-x" in exported)
            assertTrue("12345" in exported)

            val failoverRecord = InvocationRecord(
                accountId = "accB", model = "pg-gemini-4-neon", upstreamModel = "gemini-4-neon",
                status = InvocationStatus.SUCCESS, httpStatus = 200,
                quotaAttempts = listOf(
                    QuotaAttempt("accA", "gemini-4-neon", countedCall = false, tokens = 0L, hitRequestLimit = true),
                    QuotaAttempt("accB", "gemini-4-neon", countedCall = true, tokens = 550L),
                ),
            )
            val local502Record = InvocationRecord(
                accountId = "accB", model = "pg-gemini-4-neon", upstreamModel = "gemini-4-neon",
                status = InvocationStatus.ERROR, httpStatus = 502,
                quotaAttempts = emptyList(),
            )
            val aggregated = ModelQuotaStore.aggregateUsage(listOf(failoverRecord, local502Record))
            assertEquals(0, aggregated["accA"]?.get("gemini-4-neon")?.calls)
            assertEquals(true, aggregated["accA"]?.get("gemini-4-neon")?.hitRequestLimit)
            assertEquals(1, aggregated["accB"]?.get("gemini-4-neon")?.calls)
            assertEquals(550L, aggregated["accB"]?.get("gemini-4-neon")?.tokens)

            // Pointing store at an existing directory causes write failure and keeps memory state untouched
            val directoryAsFile = dir.resolve("unwritable-dir").apply { mkdirs() }
            val failingStore = ModelQuotaStore(directoryAsFile)
            assertFailsWith<IOException> {
                failingStore.setCap(ModelQuotaCap(452, 4_000_000L), "gemini-4-neon", AccountTier.PRO)
            }
            assertEquals(50, failingStore.cap("gemini-4-neon", AccountTier.PRO).maxRequests)

            // 1. Unknown imported model `pg-gemini-future-x` does NOT report 12,345 available calls in quota list
            val (_, unusedWithUnknown) = store.computeModelStats(
                models = listOf("gemini-4-neon"),
                catalog = Catalog.merge(listOf(acc500)),
                accounts = listOf(acc500),
                usageByAccount = emptyMap(),
                period = QuotaPeriod.CURRENT,
                scopedAccountId = null,
                now = now,
            )
            assertFalse(unusedWithUnknown.any { it.upstreamModel == "gemini-future-x" })
            assertEquals(0, store.accountStat(acc500, "gemini-future-x", null, QuotaPeriod.CURRENT, now = now).remainingRequests)

            // 2. Deleting Account A preserves current-cycle calls (7 + 3 = 10), even if all accounts are deleted
            val curUsage = mapOf(
                "deletedA" to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 7, tokens = 700L)),
                acc500.id to mapOf("gemini-4-neon" to ModelCycleUsage(calls = 3, tokens = 300L)),
            )
            val (curUsedAfterDelete, _) = store.computeModelStats(
                models = listOf("gemini-4-neon"),
                accounts = listOf(acc500),
                usageByAccount = curUsage,
                period = QuotaPeriod.CURRENT,
                scopedAccountId = null,
                now = now,
            )
            assertEquals(10, curUsedAfterDelete.single().calls)
            val (curUsedWhenEmptyAccounts, _) = store.computeModelStats(
                models = listOf("gemini-4-neon"),
                accounts = emptyList(),
                usageByAccount = curUsage,
                period = QuotaPeriod.CURRENT,
                scopedAccountId = null,
                now = now,
            )
            assertEquals(10, curUsedWhenEmptyAccounts.single().calls)

            // 3. Combined request + token cooldown marks BOTH in current cycle & two Long.MAX_VALUE accounts evaluate to ~50% (0.5)
            store.setCap(ModelQuotaCap(100, Long.MAX_VALUE), "gemini-4-hydrogen", AccountTier.FREE)
            val accDualMax = Account(
                id = "aMax", label = "双限极值", enabled = true, signedIn = true, tier = AccountTier.FREE,
                cooldowns = mapOf("gemini-4-hydrogen" to Cooldown(now + 3_600_000L, "日请求额度已用尽 · 日 token 额度已用尽")),
            )
            assertEquals(QuotaRestrictionKind.BOTH, store.accountStat(accDualMax, "gemini-4-hydrogen", null, QuotaPeriod.CURRENT, now = now).restriction)
            val (hugeRows, _) = store.computeModelStats(
                models = listOf("gemini-4-hydrogen"),
                accounts = listOf(accDualMax, acc500),
                usageByAccount = mapOf(acc500.id to mapOf("gemini-4-hydrogen" to ModelCycleUsage(calls = 1, tokens = 30L))),
                period = QuotaPeriod.CURRENT,
                scopedAccountId = null,
                now = now,
            )
            assertEquals(0.5, hugeRows.single().effectiveTokenRatio, 0.001)

            // 4. Deleted Ultra account preserves Ultra cap (150 + 50 = 200 on hydrogen) in previous cycle AND supports single-account scoping
            store.restoreDefault("gemini-4-hydrogen", AccountTier.FREE)
            val prevDeletedUsage = mapOf(
                "deletedUltra" to mapOf(
                    "gemini-4-hydrogen" to ModelCycleUsage(calls = 7, tokens = 1_000L, lastKnownLabel = "已删Ultra", lastKnownTier = AccountTier.ULTRA),
                ),
                acc500.id to mapOf(
                    "gemini-4-hydrogen" to ModelCycleUsage(calls = 3, tokens = 500L, lastKnownLabel = "正常Free", lastKnownTier = AccountTier.FREE),
                ),
            )
            val (prevPool, _) = store.computeModelStats(
                models = listOf("gemini-4-hydrogen"),
                accounts = listOf(acc500),
                usageByAccount = prevDeletedUsage,
                period = QuotaPeriod.PREVIOUS,
                scopedAccountId = null,
                now = now,
            )
            assertEquals(10, prevPool.single().calls)
            assertEquals(200, prevPool.single().capRequests)
            val (prevSingleDeleted, _) = store.computeModelStats(
                models = listOf("gemini-4-hydrogen"),
                accounts = listOf(acc500),
                usageByAccount = prevDeletedUsage,
                period = QuotaPeriod.PREVIOUS,
                scopedAccountId = "deletedUltra",
                now = now,
            )
            assertTrue(prevSingleDeleted.single().isSingleAccount)
            assertEquals(7, prevSingleDeleted.single().calls)
            assertEquals(150, prevSingleDeleted.single().capRequests)

            // Downgrading A from ULTRA to FREE today still preserves 150 + 50 = 200 in previous cycle
            val downgradedA = Account(id = "deletedUltra", label = "降级A", enabled = true, signedIn = true, tier = AccountTier.FREE)
            val (prevAfterDowngrade, _) = store.computeModelStats(
                models = listOf("gemini-4-hydrogen"),
                accounts = listOf(downgradedA, acc500),
                usageByAccount = prevDeletedUsage,
                period = QuotaPeriod.PREVIOUS,
                scopedAccountId = null,
                now = now,
            )
            assertEquals(10, prevAfterDowngrade.single().calls)
            assertEquals(200, prevAfterDowngrade.single().capRequests)

            // Missing-reset daily 429 stays restricted & retryableAfterLimit == true at t + 61s until cleared or succeeded
            val unrecUsage = ModelCycleUsage(calls = 0, tokens = 0L, hitRequestLimit = true, lastRequestLimitAt = now)
            val stat61s = store.accountStat(acc500, "gemini-4-hydrogen", unrecUsage, QuotaPeriod.CURRENT, now = now + 61_000L)
            assertEquals(0, stat61s.remainingRequests)
            assertEquals(QuotaRestrictionKind.REQUESTS, stat61s.restriction)
            assertTrue(stat61s.retryableAfterLimit)
            val statCleared = store.accountStat(
                acc500.copy(cooldownClearedAt = now + 65_000L),
                "gemini-4-hydrogen",
                unrecUsage,
                QuotaPeriod.CURRENT,
                now = now + 66_000L,
            )
            assertEquals(50, statCleared.remainingRequests)
            assertFalse(statCleared.retryableAfterLimit)

            // Out-of-order concurrent requests: earlier 429 recorded on a later-started request does NOT overwrite newer 200 success
            val recSuccessStartedEarlier = InvocationRecord(
                id = "conc-ok", startedAt = now + 10_000L, accountId = acc500.id, model = "pg-gemini-4-hydrogen", upstreamModel = "gemini-4-hydrogen",
                status = InvocationStatus.SUCCESS, httpStatus = 200,
                quotaAttempts = listOf(QuotaAttempt(acc500.id, "gemini-4-hydrogen", startedAt = now + 120_000L, countedCall = true, tokens = 100L)),
            )
            val rec429StartedLater = InvocationRecord(
                id = "conc-429", startedAt = now + 20_000L, accountId = acc500.id, model = "pg-gemini-4-hydrogen", upstreamModel = "gemini-4-hydrogen",
                status = InvocationStatus.ERROR, httpStatus = 429,
                quotaAttempts = listOf(QuotaAttempt(acc500.id, "gemini-4-hydrogen", startedAt = now + 25_000L, countedCall = false, hitRequestLimit = true)),
            )
            val concUsage = ModelQuotaStore.aggregateUsage(listOf(recSuccessStartedEarlier, rec429StartedLater))
            val concStat = store.accountStat(acc500, "gemini-4-hydrogen", concUsage[acc500.id]?.get("gemini-4-hydrogen"), QuotaPeriod.CURRENT, now = now + 130_000L)
            assertEquals(1, concStat.calls)
            assertEquals(49, concStat.remainingRequests)

            // Cross-model historical tier: A used Flash as ULTRA yesterday, downgraded to FREE today -> yesterday Hydrogen cap stays 200
            val crossModelPrevUsage = mapOf(
                downgradedA.id to mapOf("gemini-3.8-flash" to ModelCycleUsage(calls = 2, tokens = 100L, lastKnownLabel = "降级A", lastKnownTier = AccountTier.ULTRA)),
                acc500.id to mapOf("gemini-4-hydrogen" to ModelCycleUsage(calls = 10, tokens = 500L, lastKnownLabel = "正常Free", lastKnownTier = AccountTier.FREE)),
            )
            val (crossModelPrevRows, _) = store.computeModelStats(
                models = listOf("gemini-4-hydrogen"),
                accounts = listOf(downgradedA, acc500),
                usageByAccount = crossModelPrevUsage,
                period = QuotaPeriod.PREVIOUS,
                scopedAccountId = null,
                now = now,
            )
            assertEquals(200, crossModelPrevRows.first { it.upstreamModel == "gemini-4-hydrogen" }.capRequests)

            // Same-cycle mid-day upgrade: A called Flash as FREE first, then upgraded to ULTRA and called Carbon -> unused Hydrogen uses ULTRA (150 + 50 = 200)
            val midCycleUpgradeRecords = listOf(
                InvocationRecord(
                    id = "mid-free", startedAt = now + 10_000L, accountId = downgradedA.id, tier = AccountTier.FREE,
                    model = "pg-gemini-3.8-flash", upstreamModel = "gemini-3.8-flash", status = InvocationStatus.SUCCESS, httpStatus = 200,
                    quotaAttempts = listOf(QuotaAttempt(downgradedA.id, "gemini-3.8-flash", tier = AccountTier.FREE, startedAt = now + 10_000L, countedCall = true, tokens = 50L)),
                ),
                InvocationRecord(
                    id = "mid-ultra", startedAt = now + 60_000L, accountId = downgradedA.id, tier = AccountTier.ULTRA,
                    model = "pg-gemini-4-carbon", upstreamModel = "gemini-4-carbon", status = InvocationStatus.SUCCESS, httpStatus = 200,
                    quotaAttempts = listOf(QuotaAttempt(downgradedA.id, "gemini-4-carbon", tier = AccountTier.ULTRA, startedAt = now + 60_000L, countedCall = true, tokens = 80L)),
                ),
            )
            val midCycleUsage = ModelQuotaStore.aggregateUsage(midCycleUpgradeRecords)
            val (_, midCycleUnusedRows) = store.computeModelStats(
                models = listOf("gemini-4-hydrogen", "gemini-3.8-flash", "gemini-4-carbon"),
                accounts = listOf(downgradedA, acc500),
                usageByAccount = midCycleUsage,
                period = QuotaPeriod.PREVIOUS,
                scopedAccountId = null,
                now = now + 120_000L,
            )
            assertEquals(200, midCycleUnusedRows.first { it.upstreamModel == "gemini-4-hydrogen" }.capRequests)

            // 5. 1-day retention & >2h (121 min) cross-boundary request survives disk prune AND matches per-attempt queryRange
            val resetMs = QuotaDay.start(Instant.now()).toEpochMilli()
            val prevResetMs = QuotaDay.previousStart(Instant.now()).toEpochMilli()
            val storeDir = dir.resolve("inv-trace")
            val invStore = InvocationStore(storeDir) { GatewayConfig(retainInvocations = true, invocationDays = 1) }
            var wall = resetMs - 121 * 60_000L
            val trace = InvocationTrace(
                invStore,
                InvocationRecord(startedAt = wall, model = "pg-gemini-4-neon", upstreamModel = "gemini-4-neon", status = InvocationStatus.ACTIVE),
            ).also { it.wallClockMs = { wall } }
            trace.enableQuotaTracking()
            trace.select(Account(id = "accA", label = "A", tier = AccountTier.ULTRA), RoutingStrategy.STICKY)
            trace.recordDailyQuotaHit("accA", "gemini-4-neon", hitRequests = true, hitTokens = false, accountLabel = "A", tier = AccountTier.ULTRA)
            wall = resetMs + 2_000L
            trace.select(Account(id = "accB", label = "B", tier = AccountTier.FREE), RoutingStrategy.STICKY)
            trace.recordUpstreamCallAccepted("accB", "gemini-4-neon", accountLabel = "B", tier = AccountTier.FREE)
            trace.observe(GenerationChunk(parts = listOf(objectOf("text" to value("ok"))), finish = "STOP", usage = Usage(total = 550L)))
            trace.finish(InvocationStatus.SUCCESS, 200, null, null, 0)

            val savedRec = invStore.detail(trace.record.id)!!
            val queriedCurrB = invStore.queryRange(since = resetMs, accountId = "accB")
            assertEquals(listOf(savedRec.id), queriedCurrB.map { it.id })
            val queriedPrevA = invStore.queryRange(since = prevResetMs, untilExclusive = resetMs, accountId = "accA")
            assertEquals(listOf(savedRec.id), queriedPrevA.map { it.id })
            val queriedPrevB = invStore.queryRange(since = prevResetMs, untilExclusive = resetMs, accountId = "accB")
            assertTrue(queriedPrevB.isEmpty())
            val queriedCurrA = invStore.queryRange(since = resetMs, accountId = "accA")
            assertTrue(queriedCurrA.isEmpty())

            // Failover ending in 503 on B: A hits daily 429, switches to B which fails with 503 -> queryRange finds record for BOTH A and B
            var wall2 = resetMs + 10_000L
            val trace503 = InvocationTrace(
                invStore,
                InvocationRecord(startedAt = wall2, model = "pg-gemini-4-neon", upstreamModel = "gemini-4-neon", status = InvocationStatus.ACTIVE),
            ).also { it.wallClockMs = { wall2 } }
            trace503.enableQuotaTracking()
            trace503.select(Account(id = "failA", label = "A"), RoutingStrategy.STICKY)
            trace503.recordDailyQuotaHit("failA", "gemini-4-neon", hitRequests = true, hitTokens = false)
            wall2 = resetMs + 11_000L
            trace503.select(Account(id = "failB", label = "B"), RoutingStrategy.STICKY)
            trace503.finish(InvocationStatus.ERROR, 503, "Service Unavailable", null, 0)
            assertEquals(1, invStore.queryRange(since = resetMs, accountId = "failA").size)
            assertEquals(1, invStore.queryRange(since = resetMs, accountId = "failB").size)
            val failUsage = ModelQuotaStore.aggregateUsage(invStore.queryRange(since = resetMs, accountId = "failB"), since = resetMs)
            assertEquals(0, failUsage["failB"]?.get("gemini-4-neon")?.calls ?: 0)

            val prevWindow = ModelQuotaStore.aggregateUsage(queriedPrevA, since = prevResetMs, untilExclusive = resetMs)
            val currWindow = ModelQuotaStore.aggregateUsage(queriedCurrB, since = resetMs, untilExclusive = Long.MAX_VALUE)
            assertEquals(true, prevWindow["accA"]?.get("gemini-4-neon")?.hitRequestLimit)
            assertEquals(AccountTier.ULTRA, prevWindow["accA"]?.get("gemini-4-neon")?.lastKnownTier)
            assertEquals(null, prevWindow["accB"]?.get("gemini-4-neon"))
            assertEquals(1, currWindow["accB"]?.get("gemini-4-neon")?.calls)
            assertEquals(550L, currWindow["accB"]?.get("gemini-4-neon")?.tokens)

            // 6. GatewayState skips disk persistence when persist == false (used for pure success/failure counters)
            var persistedWrites = 0
            val state = GatewayState(GatewayPreferences(accounts = listOf(Account(id = "p1", label = "P", signedIn = true)))) {
                persistedWrites += 1
            }
            state.updateAccount("p1", persist = false) { it.copy(successes = it.successes + 1) }
            assertEquals(1, state.account("p1")?.successes)
            assertEquals(0, persistedWrites)
            state.updateAccount("p1", persist = true) { it.copy(cooldowns = mapOf("gemini-4-neon" to Cooldown(now + 60_000L, "429"))) }
            assertEquals(1, persistedWrites)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun unknownQuotaCapAggregationSortingRestrictionAndImportExport() {
        val store = ModelQuotaStore()
        val now = 1_796_150_000_000L

        for (model in listOf("gemma-4-26b-a4b-it", "gemma-4-31b-it", "gemini-robotics-er-2-preview", "gemini-5-unmeasured")) {
            for (tier in listOf(AccountTier.FREE, AccountTier.PRO, AccountTier.ULTRA)) {
                assertEquals(ModelQuotaCap.UNKNOWN, store.cap(model, tier))
            }
        }

        val modelsList = listOf(
            CatalogModel(name = "gemini-robotics-er-2-preview", displayName = "Robotics"),
            CatalogModel(name = "gemini-3.8-flash", displayName = "Flash"),
        )
        val accUltra = Account(
            id = "u1", label = "主力Ultra", enabled = true, signedIn = true, tier = AccountTier.ULTRA,
            models = modelsList,
        )
        val accFreeRestricted = Account(
            id = "f1", label = "受限Free", enabled = true, signedIn = true, tier = AccountTier.FREE,
            models = modelsList,
            cooldowns = mapOf("gemini-robotics-er-2-preview" to Cooldown(now + 3_600_000L, "日请求额度已用尽")),
        )
        val accounts = listOf(accUltra, accFreeRestricted)
        val catalog = Catalog.merge(accounts)
        val usage = mapOf(
            accUltra.id to mapOf(
                "gemini-robotics-er-2-preview" to ModelCycleUsage(calls = 3_876, tokens = 52_542_609L),
                "gemini-3.8-flash" to ModelCycleUsage(calls = 30, tokens = 1_000_000L),
            ),
            accFreeRestricted.id to mapOf(
                "gemini-robotics-er-2-preview" to ModelCycleUsage(calls = 20, tokens = 410_000L),
            ),
        )

        val (used, _) = store.computeModelStats(
            models = listOf("gemini-robotics-er-2-preview", "gemini-3.8-flash"),
            catalog = catalog,
            accounts = accounts,
            usageByAccount = usage,
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
            now = now,
        )
        assertEquals(listOf("gemini-3.8-flash", "gemini-robotics-er-2-preview"), used.map { it.upstreamModel })

        val robRow = used.first { it.upstreamModel == "gemini-robotics-er-2-preview" }
        assertFalse(robRow.isRestricted)
        assertEquals(3_896, robRow.calls)
        assertEquals(-1, robRow.capRequests)
        assertEquals(-1L, robRow.capTokens)
        assertEquals(-1, robRow.remainingRequests)
        assertEquals(0.0, robRow.urgency)

        val freeStat = robRow.perAccount.first { it.accountId == accFreeRestricted.id }
        assertTrue(freeStat.isRestricted)
        assertEquals(0, freeStat.remainingRequests)
        assertEquals(-1, freeStat.capRequests)

        // All restricted -> sorts first with remaining = 0 and capRequests = -1
        val onlyRestrictedCatalog = Catalog.merge(listOf(accFreeRestricted))
        val (allRestrUsed, _) = store.computeModelStats(
            models = listOf("gemini-robotics-er-2-preview", "gemini-3.8-flash"),
            catalog = onlyRestrictedCatalog,
            accounts = listOf(accFreeRestricted),
            usageByAccount = usage,
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
            now = now,
        )
        assertEquals("gemini-robotics-er-2-preview", allRestrUsed.first().upstreamModel)
        assertTrue(allRestrUsed.first().isRestricted)
        assertEquals(0, allRestrUsed.first().remainingRequests)
        assertEquals(-1, allRestrUsed.first().capRequests)

        store.setCap(ModelQuotaCap(500, 10_000_000L), "gemini-robotics-er-2-preview", AccountTier.ULTRA)
        assertTrue(store.isModified("gemini-robotics-er-2-preview", AccountTier.ULTRA))

        val preview = store.previewImport(
            """{"tiers":{"Ultra":{"pg-gemini-robotics-er-2-preview":{"maxRequests":null,"maxTokens":-1}}}}"""
        )
        assertEquals(2, preview.changes.size)
        store.applyImport(preview)
        assertFalse(store.isModified("gemini-robotics-er-2-preview", AccountTier.ULTRA))
        assertEquals(ModelQuotaCap.UNKNOWN, store.cap("gemini-robotics-er-2-preview", AccountTier.ULTRA))

        // 1. Single-account view for healthy accUltra does NOT pull in 0-call model restricted only on another account
        val zeroCallRestrictedFree = Account(
            id = "f-zero", label = "零调用受限Free", enabled = true, signedIn = true, tier = AccountTier.FREE,
            models = listOf(CatalogModel(name = "gemini-robotics-er-2-preview", displayName = "Robotics")),
            cooldowns = mapOf("gemini-robotics-er-2-preview" to Cooldown(now + 3_600_000L, "日请求额度已用尽")),
        )
        val (singleUsed, singleUnused) = store.computeModelStats(
            models = listOf("gemini-robotics-er-2-preview"),
            catalog = Catalog.merge(listOf(accUltra, zeroCallRestrictedFree)),
            accounts = listOf(accUltra, zeroCallRestrictedFree),
            usageByAccount = emptyMap(),
            period = QuotaPeriod.CURRENT,
            scopedAccountId = accUltra.id,
            now = now,
        )
        assertTrue(singleUsed.isEmpty())
        assertTrue(singleUnused.any { it.upstreamModel == "gemini-robotics-er-2-preview" })

        // 2. Disabled account with unknown cap and 3 completed calls does NOT turn active known-cap pool into unknown
        store.setCap(ModelQuotaCap(100, 5_000_000L), "gemini-robotics-er-2-preview", AccountTier.FREE)
        val activeKnownFree = Account(
            id = "f-known", label = "正常已知Free", enabled = true, signedIn = true, tier = AccountTier.FREE,
            models = modelsList,
        )
        val disabledUnknownUltra = Account(
            id = "u-dis", label = "停用未知Ultra", enabled = false, signedIn = true, tier = AccountTier.ULTRA,
            models = modelsList,
        )
        val (mixedUsed, _) = store.computeModelStats(
            models = listOf("gemini-robotics-er-2-preview"),
            catalog = Catalog.merge(listOf(activeKnownFree, disabledUnknownUltra)),
            accounts = listOf(activeKnownFree, disabledUnknownUltra),
            usageByAccount = mapOf(
                activeKnownFree.id to mapOf("gemini-robotics-er-2-preview" to ModelCycleUsage(calls = 10, tokens = 1_000L)),
                disabledUnknownUltra.id to mapOf("gemini-robotics-er-2-preview" to ModelCycleUsage(calls = 3, tokens = 500L)),
            ),
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
            now = now,
        )
        assertEquals(13, mixedUsed.single().calls)
        assertEquals(103, mixedUsed.single().capRequests)
        assertEquals(90, mixedUsed.single().remainingRequests)

        // 3. Half-unknown & fractional JSON import (both number and string) rounds half-away-from-zero (2.5 -> 3) and maps negatives (-0.2 -> -1)
        val fracPreview = store.previewImport(
            """{"tiers":{"Free":{"pg-gemini-robotics-er-2-preview":{"maxRequests":2.5,"maxTokens":-0.2},"pg-gemma-4-26b-a4b-it":{"maxRequests":"2.5","maxTokens":"2,500.5"}}}}"""
        )
        store.applyImport(fracPreview)
        assertEquals(ModelQuotaCap(3, -1L), store.cap("gemini-robotics-er-2-preview", AccountTier.FREE))
        assertEquals(ModelQuotaCap(3, 2_501L), store.cap("gemma-4-26b-a4b-it", AccountTier.FREE))

        // 4. -latest aliases are ignored by import/export and never resurrected into quota rows via cooldowns or old usage
        val aliasPreview = store.previewImport(
            """{"tiers":{"Pro":{"pg-gemini-flash-latest":{"maxRequests":999,"maxTokens":999999},"pg-gemini-4-neon":{"maxRequests":77,"maxTokens":15000000}}}}"""
        )
        assertEquals(listOf("gemini-4-neon"), aliasPreview.changes.map { it.upstreamModel })
        store.applyImport(aliasPreview)
        assertFalse("latest" in store.exportJson(listOf("gemini-4-neon", "gemini-flash-latest")))

        val accStaleAliasCd = Account(
            id = "u-alias", label = "旧别名冷却", enabled = true, signedIn = true, tier = AccountTier.ULTRA,
            cooldowns = mapOf("gemini-flash-latest" to Cooldown(now + 3_600_000L, "日请求额度已用尽")),
        )
        val (aliasUsed, aliasUnused) = store.computeModelStats(
            models = listOf("gemini-flash-latest"),
            accounts = listOf(accStaleAliasCd),
            usageByAccount = mapOf(accStaleAliasCd.id to mapOf("gemini-pro-latest" to ModelCycleUsage(calls = 5, tokens = 100L))),
            period = QuotaPeriod.CURRENT,
            scopedAccountId = null,
            now = now,
        )
        assertFalse((aliasUsed + aliasUnused).any { it.upstreamModel.endsWith("-latest") })
    }
}
