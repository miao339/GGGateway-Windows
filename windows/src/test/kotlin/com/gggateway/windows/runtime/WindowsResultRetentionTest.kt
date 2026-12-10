package com.gggateway.windows.runtime

import com.gggateway.gateway.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*

/** Disposable synthetic data only. No saved user records, credentials or model calls. */
class WindowsResultRetentionTest {
    private val day = TimeUnit.DAYS.toMillis(1)

    private fun seedGeneration(root: Path, created: Long): String {
        val id = UUID.randomUUID().toString()
        val directory = Files.createDirectory(root.resolve(id))
        Files.writeString(directory.resolve(".created-at"), created.toString())
        Files.writeString(directory.resolve("raw-1.bin"), "synthetic bytes")
        return id
    }

    @Test fun onlyFinishedGenerationsBeyondOneHundredExpireAfterTheirOwnFullDay() = temporary { root ->
        var now = 10 * day
        val originals = (1L..100L).map { seedGeneration(root, it) }
        val retention = WindowsResultRetention(root, nowMillis = { now })
        val store = WindowsResultStore(root, retention = retention)
        val diagnostic = assertNotNull(store.diagnostics.save(WindowsDiagnosticOperation.LocalPause, null, null, "synthetic"))
        val pending = UUID.randomUUID().toString()
        retention.begin(pending)
        now += 3 * day
        retention.maintain()
        assertEquals(100, store.page()["total"].integer)
        assertEquals(1, store.diagnostics.page()["total"].integer)
        assertTrue(originals.all { Files.exists(root.resolve(it).resolve("raw-1.bin")) })

        retention.finish(pending)
        val firstOverflow = now
        now += day / 4
        val next = UUID.randomUUID().toString()
        retention.begin(next)
        retention.finish(next)
        assertEquals(102, store.page()["total"].integer)
        store.close()

        WindowsResultRetention(root, nowMillis = { now }).use { restarted ->
            now = firstOverflow + day - 1
            assertTrue(originals.first() in restarted.visibleIds())
            now++
            restarted.maintain()
            assertFalse(Files.exists(root.resolve(originals[0])))
            assertTrue(originals[1] in restarted.visibleIds())
            now += day / 4
            restarted.maintain()
            assertFalse(Files.exists(root.resolve(originals[1])))
            now += 7 * day
            assertEquals((originals.drop(2) + pending + next + diagnostic).toSet(), restarted.visibleIds().toSet())
        }
    }

    @Test fun returningToTheNewestHundredCancelsThePreviousOverflowDeadline() = temporary { root ->
        var now = 10 * day
        val ids = (1L..101L).map { seedGeneration(root, it) }
        WindowsResultRetention(root, nowMillis = { now }).use { retention ->
            retention.maintain()
            now += day / 2
            // A newer record was explicitly cleared. It no longer occupies a visible slot.
            Files.writeString(root.resolve(ids.last()).resolve(".clear-after"), (now + day).toString())
            assertEquals(100, retention.visibleIds().size)
            now += day
            val next = UUID.randomUUID().toString()
            retention.begin(next)
            retention.finish(next)
            now += day - 1
            assertTrue(ids.first() in retention.visibleIds())
            now++
            assertEquals(100, retention.visibleIds().size)
            assertFalse(Files.exists(root.resolve(ids.first())))
        }
    }

    @Test fun releaseBudgetEvictsOldestEvenWhenFewerThanOneHundredRecordsExist() = temporary { root ->
        var now = 10_000L
        WindowsResultRetention(root, nowMillis = { now++ }).use { retention ->
            assertEquals(50_000_000L, retention.maxBytes)
            val old = seedGeneration(root, 1)
            java.io.RandomAccessFile(root.resolve(old).resolve("raw-1.bin").toFile(), "rw").use {
                it.setLength(49_999_000L)
            }
            val fresh = UUID.randomUUID().toString()
            retention.begin(fresh)
            retention.write(fresh, 2_000) { Files.write(root.resolve(fresh).resolve("raw.bin"), ByteArray(2_000)) }
            retention.finish(fresh)
            assertEquals(listOf(fresh), retention.visibleIds())
            assertFalse(Files.exists(root.resolve(old)))
            assertTrue(retention.usageBytes() <= retention.maxBytes)
        }
    }

    @Test fun allFilesShareBudgetAndOldestRecordIsEvictedBeforeWriting() = temporary { root ->
        var now = 1_000L
        val retention = WindowsResultRetention(root, maxBytes = 2_100, nowMillis = { now++ })
        val old = UUID.randomUUID().toString(); retention.begin(old)
        retention.write(old, 1_000) { Files.write(root.resolve(old).resolve("raw.bin"), ByteArray(1_000)) }; retention.finish(old)
        val newer = UUID.randomUUID().toString(); retention.begin(newer)
        retention.write(newer, 1_000) { Files.write(root.resolve(newer).resolve("result.json"), ByteArray(1_000)) }; retention.finish(newer)
        val savedVersion = retention.version
        val active = UUID.randomUUID().toString(); retention.begin(active)
        assertEquals(savedVersion, retention.version)
        retention.write(active, 500) { Files.write(root.resolve(active).resolve(".result-tmp"), ByteArray(500)) }
        assertNotEquals(savedVersion, retention.version)
        assertFalse(Files.exists(root.resolve(old)))
        assertTrue(Files.exists(root.resolve(newer)))
        assertTrue(retention.usageBytes() <= 2_100)
        retention.finish(active); retention.close()
    }

    @Test fun activeWritersAreNeverEvictedAndARejectedWriteDoesNotExceedTheLimit() = temporary { root ->
        val retention = WindowsResultRetention(root, maxBytes = 1_000)
        val first = UUID.randomUUID().toString(); val second = UUID.randomUUID().toString()
        val emptyVersion = retention.version
        retention.begin(first); retention.begin(second)
        retention.write(first, 700) { Files.write(root.resolve(first).resolve("raw.bin"), ByteArray(700)) }
        assertEquals(emptyVersion, retention.version)
        var called = false
        assertFailsWith<WindowsResultBudgetExceeded> { retention.write(second, 400) { called = true } }
        assertFalse(called); assertTrue(Files.exists(root.resolve(first).resolve("raw.bin")))
        assertTrue(retention.usageBytes() <= 1_000)
        retention.finish(first); retention.finish(second); retention.close()
    }

    @Test fun clearingHidesImmediatelyAndPersistsThe24HourDeadlineAcrossRestart() = temporary { root ->
        var now = 5_000L; val id = UUID.randomUUID().toString()
        val before = WindowsResultRetention(root, nowMillis = { now }); before.begin(id)
        before.write(id, 40) { Files.write(root.resolve(id).resolve("raw.bin"), ByteArray(40)) }; before.finish(id)
        assertEquals(1, before.clearAll()); assertTrue(before.visibleIds().isEmpty())
        assertTrue(Files.exists(root.resolve(id)))
        assertEquals(404, assertFailsWith<GatewayFailure> { before.readVisible(id) { "forbidden" } }.status)
        before.close()
        val after = WindowsResultRetention(root, nowMillis = { now })
        now += 24L * 60 * 60 * 1_000 - 1; after.maintain(); assertTrue(Files.exists(root.resolve(id)))
        now++; after.maintain(); assertFalse(Files.exists(root.resolve(id))); after.close()
    }

    @Test fun clearedRetentionStillYieldsToTheHardBudgetAndActiveWritesSurviveClear() = temporary { root ->
        var now = 100L
        val retention = WindowsResultRetention(root, maxBytes = 1_000, nowMillis = { now++ })
        val old = UUID.randomUUID().toString(); retention.begin(old)
        retention.write(old, 700) { Files.write(root.resolve(old).resolve("raw.bin"), ByteArray(700)) }; retention.finish(old)
        val active = UUID.randomUUID().toString(); retention.begin(active)
        assertEquals(1, retention.clearAll()); assertTrue(Files.exists(root.resolve(active)))
        retention.write(active, 500) { Files.write(root.resolve(active).resolve("raw.bin"), ByteArray(500)) }
        assertFalse(Files.exists(root.resolve(old))); assertTrue(retention.usageBytes() <= 1_000)
        retention.finish(active); retention.close()
    }

    @Test fun quotaDisablesOnlyLocalArchiveAndStillAllowsEveryUpstreamByteToBeRead() = runBlocking {
        temporary { root ->
            val retention = WindowsResultRetention(root, maxBytes = 2_000)
            val store = WindowsResultStore(root, retention = retention)
            val writer = store.begin(UUID.randomUUID().toString(), ApiProtocol.OPENAI, JsonObject(emptyMap()), ModelSpec("pg-synthetic-model", CatalogModel("synthetic-model")))
            val upstream = ByteArray(6_000) { (it % 251).toByte() }
            val result = writer.wrap(ByteArrayInputStream(upstream)).use { it.readBytes() }
            assertContentEquals(upstream, result)
            val saved = writer.finish(InvocationStatus.SUCCESS, 200, null)
            assertFalse(saved.complete); assertTrue(saved.warning.orEmpty().contains("上游交付继续"))
            assertTrue(retention.usageBytes() <= 2_000)
            store.close()
        }
    }

    @Test fun pagesContainAtMostTenRecordsAndClearingRefusesDetailReads() = runBlocking {
        temporary { root ->
            var now = 10_000L; val store = WindowsResultStore(root, retention = WindowsResultRetention(root, nowMillis = { now++ }))
            val ids = (1..23).map {
                val id = UUID.randomUUID().toString()
                store.begin(id, ApiProtocol.OPENAI, JsonObject(emptyMap()), ModelSpec("pg-synthetic-model", CatalogModel("synthetic-model")))
                    .finish(InvocationStatus.ERROR, 502, "synthetic error")
                id
            }
            assertEquals(10, store.page(1)["records"]!!.jsonArray.size)
            assertEquals(10, store.page(2)["records"]!!.jsonArray.size)
            assertEquals(3, store.page(3)["records"]!!.jsonArray.size)
            assertEquals(3, store.page(Int.MAX_VALUE)["page"].integer)
            assertEquals(23, store.clearAll()["cleared"].integer)
            assertTrue(store.page(1)["records"]!!.jsonArray.isEmpty())
            assertEquals(404, assertFailsWith<GatewayFailure> { store.read(ids.first()) }.status)
            store.close()
        }
    }

    @Test fun snapshotPreventsConcurrentClearFromChangingItsVisibleIdsAndCounts() = temporary { root ->
        val retention = WindowsResultRetention(root)
        val id = UUID.randomUUID().toString(); retention.begin(id); retention.finish(id)
        val attempting = CountDownLatch(1); val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        lateinit var clearer: Thread
        retention.snapshot {
            val before = retention.visibleIds()
            clearer = Thread {
                attempting.countDown()
                try { retention.clearAll() } catch (error: Throwable) { failure.set(error) } finally { finished.countDown() }
            }.apply { start() }
            assertTrue(attempting.await(1, TimeUnit.SECONDS))
            assertFalse(finished.await(80, TimeUnit.MILLISECONDS))
            assertEquals(listOf(id), before)
            assertEquals(before, retention.visibleIds())
            assertEquals(0, retention.clearedCount())
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS)); clearer.join(1_000)
        assertNull(failure.get()); assertTrue(retention.visibleIds().isEmpty()); retention.close()
    }

    @Test fun evictionAndActiveCleanupFailureCannotInterruptAlreadyStartedUpstreamBytes() = runBlocking {
        temporary { root ->
            val retention = WindowsResultRetention(root, maxBytes = 2_500, deleteTree = { throw IOException("synthetic cleanup failure") })
            val old = UUID.randomUUID().toString(); retention.begin(old)
            retention.write(old, 1_000) { Files.write(root.resolve(old).resolve("raw.bin"), ByteArray(1_000)) }; retention.finish(old)
            val store = WindowsResultStore(root, retention = retention)
            val id = UUID.randomUUID().toString()
            val writer = store.begin(id, ApiProtocol.OPENAI, JsonObject(emptyMap()), ModelSpec("pg-synthetic-model", CatalogModel("synthetic-model")))
            val upstream = ByteArray(1_700) { (it % 251).toByte() }
            assertContentEquals(upstream, writer.wrap(ByteArrayInputStream(upstream)).use { it.readBytes() })
            val record = writer.finish(InvocationStatus.SUCCESS, 200, null)
            assertFalse(record.complete); assertTrue(record.warning.orEmpty().contains("不可回放"))
            assertTrue(Files.exists(root.resolve(old)))
            assertEquals(0L, Files.size(root.resolve(id).resolve("raw-1.bin")))
            assertTrue(retention.usageBytes() <= 2_500); store.close()
        }
    }

    @Test fun failedResultAndFailureManifestPublicationRemainNonReplayableAfterRestart() = runBlocking {
        temporary { root ->
            val store = WindowsResultStore(root, publish = { target, bytes ->
                if (target.fileName.toString() == "result.json") Files.write(target, bytes)
                throw IOException("synthetic publication failure")
            })
            val id = UUID.randomUUID().toString()
            val writer = store.begin(id, ApiProtocol.OPENAI, JsonObject(emptyMap()), ModelSpec("pg-synthetic-model", CatalogModel("synthetic-model")))
            writer.wrap(ByteArrayInputStream("synthetic raw".toByteArray())).use { it.readBytes() }
            val chunk = GenerationChunk(parts = listOf(objectOf("text" to value("synthetic output"))), finish = "STOP")
            writer.chunk(chunk); writer.delivered(chunk)
            assertFalse(writer.finish(InvocationStatus.SUCCESS, 200, null).complete)
            assertTrue(Files.exists(root.resolve(id).resolve("result.json")))
            assertFalse(Files.exists(root.resolve(id).resolve("archive-failure.json")))
            store.close()
            val restarted = WindowsResultStore(root)
            assertFalse(restarted.read(id).complete)
            assertFalse(restarted.list().single()["replayable"].boolean == true)
            restarted.close()
        }
    }

    private inline fun temporary(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("gg-record-retention-synthetic-")
        try { block(root) } finally { root.toFile().deleteRecursively() }
    }
}
