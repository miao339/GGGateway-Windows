package com.gggateway.windows.signing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.io.PrintWriter
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Real child processes, entirely synthetic JSONL; no production signer or network is used. */
class ProcessWindowsSignerChannelTest {
    private fun processTest(block: suspend CoroutineScope.() -> Unit): Unit = runBlocking {
        withTimeout(15_000) { block() }
    }

    private fun channel(
        mode: String = "echo",
        frameLimit: Int = 4 * 1024 * 1024,
        pendingLimit: Int = 32,
    ) = ProcessWindowsSignerChannel(
        fakeCommand(mode), maxFrameBytes = frameLimit, maxPending = pendingLimit,
    )

    private fun request(id: Long, operation: String = "echo", marker: String = "synthetic-marker") =
        buildJsonObject {
            put("id", id)
            put("operation", operation)
            put("marker", marker)
        }

    private suspend fun ProcessWindowsSignerChannel.ask(
        operation: String = "echo",
        marker: String = "synthetic-marker",
    ): JsonObject = exchange(request(nextRequestId(), operation, marker))

    private fun fakeCommand(mode: String): List<String> {
        // Gradle workers need not expose the test runtime through java.class.path alone.
        val explicitSources = listOf(
            FakeSignerMain::class.java,
            ProcessWindowsSignerChannel::class.java,
            Json::class.java,
            KSerializer::class.java,
            Unit::class.java,
        ).map { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
        val inherited = System.getProperty("java.class.path").split(File.pathSeparator)
        val classpath = (explicitSources + inherited).filter(String::isNotBlank).distinct()
            .joinToString(File.pathSeparator)
        val javaName = if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java"
        val executable = Path.of(System.getProperty("java.home"), "bin", javaName).toString()
        return listOf(executable, "-cp", classpath, FakeSignerMain::class.java.name, mode)
    }

    private suspend fun assertExited(pid: Long) {
        withTimeout(3_000) {
            while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) delay(10)
        }
    }

    private fun assertRedactedProtocolFailure(failure: WindowsSignerProtocolException) {
        // Coroutine stacktrace recovery may copy a sanitized exception and chain the original.
        // No parser, decoder or process exception containing a source payload may survive.
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = failure
        while (current != null && seen.add(current)) {
            assertIs<WindowsSignerProtocolException>(current)
            assertEquals("Signer output channel ended or violated the JSONL protocol", current.message)
            current = current.cause
        }
        assertFalse(failure.stackTraceToString().contains("synthetic-private-marker"))
    }

    @Test fun startupEventIsSeparateAndConcurrentRepliesMayArriveInReverseOrder(): Unit = processTest {
        channel("reverse").use { signer ->
            val firstId = signer.nextRequestId()
            val secondId = signer.nextRequestId()
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                signer.exchange(request(firstId, marker = "synthetic-first"))
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                signer.exchange(request(secondId, marker = "synthetic-second"))
            }
            signer.awaitReady()
            val secondReply = second.await()
            val firstReply = first.await()
            assertEquals(secondId, secondReply.getValue("id").jsonPrimitive.long)
            assertEquals("synthetic-second", secondReply.getValue("marker").jsonPrimitive.content)
            assertEquals(1, secondReply.getValue("replyOrder").jsonPrimitive.int)
            assertEquals(firstId, firstReply.getValue("id").jsonPrimitive.long)
            assertEquals("synthetic-first", firstReply.getValue("marker").jsonPrimitive.content)
            assertEquals(2, firstReply.getValue("replyOrder").jsonPrimitive.int)
        }
    }

    @Test fun cancelledWaiterDiscardsItsLateReplyWithoutEndingTheProcess(): Unit = processTest {
        channel("hold").use { signer ->
            signer.awaitReady()
            val heldId = signer.nextRequestId()
            val held = async(start = CoroutineStart.UNDISPATCHED) {
                signer.exchange(request(heldId, "hold", "synthetic-cancelled"))
            }
            assertTrue(signer.ask("seen").getValue("held").jsonPrimitive.boolean)
            held.cancelAndJoin()
            val released = signer.ask("release", "synthetic-release")
            assertEquals("synthetic-release", released.getValue("marker").jsonPrimitive.content)
            assertTrue(held.isCancelled)
            assertEquals("synthetic-after-cancel", signer.ask(marker = "synthetic-after-cancel")
                .getValue("marker").jsonPrimitive.content)
            assertTrue(ProcessHandle.of(signer.processId).orElseThrow().isAlive)
        }
    }

    @Test fun cancellationBeforeReadyRemovesTheQueuedRequestBeforeItCanBeSent(): Unit = processTest {
        channel("delayed-ready").use { signer ->
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                signer.exchange(request(signer.nextRequestId(), marker = "synthetic-never-send"))
            }
            queued.cancelAndJoin()
            signer.awaitReady()
            assertEquals(0, signer.ask("inspect").getValue("observed").jsonPrimitive.int)
        }
    }

    @Test fun cancellationBeforeExchangeReleasesItsUnusedReservation(): Unit = processTest {
        channel(pendingLimit = 1).use { signer ->
            signer.awaitReady()
            val id = signer.nextRequestId()
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                signer.exchange(request(id, marker = "synthetic-never-send"))
            }
            cancelled.join()
            assertTrue(cancelled.isCancelled)
            val later = signer.ask(marker = "synthetic-capacity-recovered")
            assertTrue(later.getValue("id").jsonPrimitive.long > id)
            assertEquals("synthetic-capacity-recovered", later.getValue("marker").jsonPrimitive.content)
        }
    }

    @Test fun explicitAbandonCancelsOnlyItsOwnWaiter(): Unit = processTest {
        channel("hold").use { signer ->
            signer.awaitReady()
            val heldId = signer.nextRequestId()
            val held = async(start = CoroutineStart.UNDISPATCHED) {
                signer.exchange(request(heldId, "hold", "synthetic-abandoned"))
            }
            assertTrue(signer.ask("seen").getValue("held").jsonPrimitive.boolean)
            signer.abandon(heldId)
            held.join()
            assertTrue(held.isCancelled)
            assertEquals("synthetic-release", signer.ask("release", "synthetic-release")
                .getValue("marker").jsonPrimitive.content)
            assertTrue(signer.ask().getValue("ok").jsonPrimitive.boolean)
        }
    }

    @Test fun abnormalExitFailsEveryWaiterAndDoesNotRestartTheChild(): Unit = processTest {
        channel("exit-after-two").use { signer ->
            signer.awaitReady()
            val originalPid = signer.processId
            val first = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { signer.exchange(request(signer.nextRequestId())) }
            }
            val second = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { signer.exchange(request(signer.nextRequestId())) }
            }
            for (result in listOf(first.await(), second.await())) {
                val failure = assertIs<WindowsSignerProtocolException>(result.exceptionOrNull())
                assertRedactedProtocolFailure(failure)
            }
            assertExited(originalPid)
            assertFailsWith<WindowsSignerProtocolException> { signer.nextRequestId() }
            assertEquals(originalPid, signer.processId)
        }
    }

    @Test fun invalidTruncatedOversizedAndInvalidIdFramesFailWithoutLeakingTheirPayload(): Unit = processTest {
        val modes = listOf(
            "malformed", "truncated", "oversized", "string-id", "negative-id",
            "missing-id", "non-object", "invalid-utf8", "duplicate-ready",
        )
        for (mode in modes) {
            channel(mode, frameLimit = 256).use { signer ->
                signer.awaitReady()
                val failure = assertFailsWith<WindowsSignerProtocolException> { signer.ask() }
                assertFalse(failure.message.orEmpty().contains("synthetic-private-marker"))
                assertRedactedProtocolFailure(failure)
                assertFailsWith<WindowsSignerProtocolException> { signer.nextRequestId() }
            }
        }
    }

    @Test fun startupOkMustBeABooleanAndCannotBeAcceptedAsAnOrdinaryReply(): Unit = processTest {
        channel("bad-ready").use { signer ->
            val failure = assertFailsWith<WindowsSignerProtocolException> { signer.awaitReady() }
            assertRedactedProtocolFailure(failure)
            assertFailsWith<WindowsSignerProtocolException> { signer.nextRequestId() }
        }
    }

    @Test fun reservationsAreBoundedThreadSafeAndNeverReusedAfterAbandonOrExchange(): Unit = processTest {
        channel(pendingLimit = 2).use { signer ->
            signer.awaitReady()
            val ids = (1..2).map { async(Dispatchers.Default) { signer.nextRequestId() } }.awaitAll()
            assertEquals(2, ids.toSet().size)
            assertTrue(ids.all { it > 0 })
            assertFailsWith<WindowsSignerProtocolException> { signer.nextRequestId() }
            signer.abandon(ids[0])
            val laterId = signer.nextRequestId()
            assertTrue(laterId > ids.max())
            val surviving = signer.exchange(request(ids[1], marker = "synthetic-surviving"))
            assertEquals(ids[1], surviving.getValue("id").jsonPrimitive.long)
            assertFailsWith<WindowsSignerProtocolException> { signer.exchange(request(ids[1])) }
            signer.abandon(laterId)
            val lastId = signer.nextRequestId()
            assertTrue(lastId > laterId)
            signer.abandon(lastId)
        }
    }

    @Test fun requestLimitsCountUtf8BytesReleaseReservationsAndDoNotCancelAnExistingId(): Unit = processTest {
        channel(frameLimit = 256, pendingLimit = 1).use { signer ->
            signer.awaitReady()
            for (marker in listOf("x".repeat(300), "汉".repeat(100))) {
                assertFailsWith<WindowsSignerProtocolException> {
                    signer.exchange(request(signer.nextRequestId(), marker = marker))
                }
                assertTrue(signer.ask().getValue("ok").jsonPrimitive.boolean)
            }
        }
        channel("hold", frameLimit = 256).use { signer ->
            signer.awaitReady()
            val id = signer.nextRequestId()
            val held = async(start = CoroutineStart.UNDISPATCHED) {
                signer.exchange(request(id, "hold", "synthetic-original"))
            }
            assertTrue(signer.ask("seen").getValue("held").jsonPrimitive.boolean)
            assertFailsWith<WindowsSignerProtocolException> {
                signer.exchange(request(id, marker = "汉".repeat(100)))
            }
            assertTrue(held.isActive)
            signer.ask("release")
            assertEquals("synthetic-original", held.await().getValue("marker").jsonPrimitive.content)
        }
    }

    @Test fun stderrIsContinuouslyDrainedAndTheChannelDescriptionIsRedacted(): Unit = processTest {
        channel("stderr").use { signer ->
            signer.awaitReady()
            assertTrue(signer.ask().getValue("ok").jsonPrimitive.boolean)
            assertEquals("ProcessWindowsSignerChannel(redacted)", signer.toString())
        }
    }

    @Test fun closeFailsWaitersJoinsWorkersAndEndsOnlyTheOwnedChild(): Unit = processTest {
        channel().use { unrelated ->
            unrelated.awaitReady()
            val owned = channel("hold-all")
            try {
                owned.awaitReady()
                val pid = owned.processId
                val waiting = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { owned.exchange(request(owned.nextRequestId())) }
                }
                owned.close()
                assertIs<WindowsSignerProtocolException>(waiting.await().exceptionOrNull())
                assertExited(pid)
                assertFalse(Thread.getAllStackTraces().keys.any {
                    it.isAlive && it.name.startsWith("gg-signer-ipc-$pid-")
                })
                assertFailsWith<WindowsSignerProtocolException> { owned.nextRequestId() }
                owned.close()
                assertTrue(ProcessHandle.of(unrelated.processId).orElseThrow().isAlive)
                assertTrue(unrelated.ask().getValue("ok").jsonPrimitive.boolean)
            } finally {
                owned.close()
            }
        }
    }
}

/** A test-classpath-only signer. Its synthetic protocol cannot mint a proof or contact a service. */
object FakeSignerMain {
    @JvmStatic fun main(args: Array<String>) {
        val mode = args.single()
        val writer = PrintWriter(System.out, true, Charsets.UTF_8)
        fun startup(ok: JsonPrimitive = JsonPrimitive(true)) {
            writer.println(buildJsonObject {
                put("id", 0)
                put("event", "ready")
                put("ok", ok)
            })
        }
        fun reply(request: JsonObject, extra: JsonObject = JsonObject(emptyMap())) {
            writer.println(buildJsonObject {
                put("id", request.getValue("id"))
                put("ok", true)
                put("marker", request.getValue("marker"))
                extra.forEach { (key, value) -> put(key, value) }
            })
        }
        if (mode == "bad-ready") {
            startup(JsonPrimitive("true"))
            return
        }
        if (mode == "delayed-ready") Thread.sleep(800)
        startup()
        val input = System::class.java.getField("in").get(null) as InputStream
        val reader = input.bufferedReader(Charsets.UTF_8)
        var held: JsonObject? = null
        var received = 0
        for (line in reader.lineSequence()) {
            val request = Json.parseToJsonElement(line).jsonObject
            when (mode) {
                "malformed" -> {
                    writer.println("{synthetic-private-marker:}")
                    continue
                }
                "truncated" -> {
                    writer.print("{\"synthetic-private-marker\":")
                    writer.flush()
                    return
                }
                "oversized" -> {
                    writer.println("synthetic-private-marker".repeat(64))
                    continue
                }
                "string-id" -> {
                    writer.println(buildJsonObject {
                        put("id", request.getValue("id").jsonPrimitive.content)
                        put("marker", "synthetic-private-marker")
                    })
                    continue
                }
                "negative-id" -> {
                    writer.println("{\"id\":-1,\"marker\":\"synthetic-private-marker\"}")
                    continue
                }
                "missing-id" -> {
                    writer.println("{\"marker\":\"synthetic-private-marker\"}")
                    continue
                }
                "non-object" -> {
                    writer.println("[\"synthetic-private-marker\"]")
                    continue
                }
                "invalid-utf8" -> {
                    System.out.write(byteArrayOf(0xc3.toByte(), 0x28, 10))
                    System.out.flush()
                    continue
                }
                "duplicate-ready" -> {
                    startup()
                    continue
                }
                "exit-after-two" -> {
                    received++
                    if (received == 2) exitProcess(23)
                    continue
                }
                "hold-all" -> continue
                "reverse" -> {
                    val previous = held
                    if (previous == null) {
                        held = request
                    } else {
                        reply(request, buildJsonObject { put("replyOrder", 1) })
                        reply(previous, buildJsonObject { put("replyOrder", 2) })
                        held = null
                    }
                    continue
                }
                "stderr" -> {
                    System.err.write("synthetic-stderr-discarded\n".repeat(16_384).toByteArray(Charsets.UTF_8))
                    System.err.flush()
                }
            }
            when (request.getValue("operation").jsonPrimitive.content) {
                "hold" -> held = request
                "seen" -> reply(request, buildJsonObject { put("held", held != null) })
                "release" -> {
                    held?.let { reply(it, buildJsonObject { put("late", true) }) }
                    held = null
                    reply(request)
                }
                "inspect" -> reply(request, buildJsonObject { put("observed", received) })
                else -> {
                    received++
                    reply(request)
                }
            }
        }
    }
}
