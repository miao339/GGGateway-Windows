package com.gggateway.windows.signing

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Owns only the explicitly launched child. No restart, replay, logging or remote cancellation. */
internal class ProcessWindowsSignerChannel(
    command: List<String>,
    directory: Path? = null,
    /**
     * 直连模式下清掉签名器的代理环境变量探测来源（AISTUDIO_PROXY / HTTPS_PROXY / HTTP_PROXY / ALL_PROXY）。
     * 签名器在 `-proxy` 为空时会依次读这些变量、再探测常见本地端口；用户明确选直连时不该被它们改写。
     */
    private val clearProxyEnv: Boolean = false,
    private val maxFrameBytes: Int = 4 * 1024 * 1024,
    private val maxPending: Int = 32,
) : WindowsSignerChannel, AutoCloseable {
    private class Pending(
        val id: Long,
        val frame: ByteArray,
        val continuation: CancellableContinuation<JsonObject>,
    )

    private val lock = Any()
    private val pending = mutableMapOf<Long, Pending>()
    private val reserved = mutableSetOf<Long>()
    private val outbound = LinkedBlockingQueue<Pending>(maxPending)
    private val readyLatch = CountDownLatch(1)
    private val ready = CompletableDeferred<Unit>()
    private val json = Json { isLenient = false }
    private var lastId = 0L
    private var failure: String? = null
    private var readySeen = false
    private val process: Process
    private val workers: List<Thread>

    val processId: Long get() = process.pid()

    init {
        require(command.isNotEmpty() && command.first().isNotBlank())
        require(maxFrameBytes in 128..16 * 1024 * 1024 && maxPending in 1..1024)
        process = try {
            ProcessBuilder(command.toList()).apply {
                directory?.let { directory(it.toFile()) }
                if (clearProxyEnv) {
                    // 签名器在 -proxy 为空时会自己探测代理；直连模式必须把这些来源清掉。
                    listOf("AISTUDIO_PROXY", "HTTPS_PROXY", "https_proxy",
                        "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy")
                        .forEach { environment().remove(it) }
                }
                redirectInput(ProcessBuilder.Redirect.PIPE)
                redirectOutput(ProcessBuilder.Redirect.PIPE)
                redirectError(ProcessBuilder.Redirect.PIPE)
            }.start()
        } catch (_: Exception) {
            throw WindowsSignerProtocolException("Unable to start owned signer process")
        }
        // Construct every worker before starting any: a protocol failure can terminate immediately.
        workers = listOf(
            thread(start = false, isDaemon = true, name = "gg-signer-ipc-$processId-stdout") { readReplies() },
            thread(start = false, isDaemon = true, name = "gg-signer-ipc-$processId-stdin") { writeRequests() },
            thread(start = false, isDaemon = true, name = "gg-signer-ipc-$processId-stderr") { drainErrors() },
        )
        workers.forEach(Thread::start)
    }

    suspend fun awaitReady() = ready.await()

    override fun nextRequestId(): Long = synchronized(lock) {
        checkOpen()
        if (reserved.size + pending.size >= maxPending) {
            throw WindowsSignerProtocolException("Signer pending request limit reached")
        }
        if (lastId == Long.MAX_VALUE) throw WindowsSignerProtocolException("Signer request ID space exhausted")
        (++lastId).also(reserved::add)
    }

    override suspend fun exchange(request: JsonObject): JsonObject {
        val id = (request["id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            ?.takeIf { it > 0 } ?: throw WindowsSignerProtocolException("A positive numeric signer request ID is required")
        try {
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            synchronized(lock) { reserved.remove(id) }
            throw cancelled
        }
        val text = request.toString()
        if (text.length > maxFrameBytes) {
            synchronized(lock) { reserved.remove(id) }
            throw WindowsSignerProtocolException("Signer request frame limit exceeded")
        }
        val frame = text.toByteArray(Charsets.UTF_8)
        if (frame.size > maxFrameBytes) {
            synchronized(lock) { reserved.remove(id) }
            throw WindowsSignerProtocolException("Signer request frame limit exceeded")
        }
        return suspendCancellableCoroutine { continuation ->
            val item = Pending(id, frame, continuation)
            // Install cancellation before publication. A queued cancelled item must never be sent.
            continuation.invokeOnCancellation {
                synchronized(lock) {
                    if (pending[id] === item) {
                        pending.remove(id)
                        outbound.remove(item)
                    }
                }
            }
            synchronized(lock) {
                if (!continuation.isActive) {
                    reserved.remove(id)
                } else {
                    val rejection = when {
                        failure != null -> failure
                        !reserved.remove(id) -> "Signer request ID was not reserved or was already used"
                        pending.size >= maxPending -> "Signer pending request limit reached"
                        else -> null
                    }
                    if (rejection != null) {
                        reserved.remove(id)
                        continuation.resumeWithException(WindowsSignerProtocolException(rejection))
                    } else {
                        pending[id] = item
                        if (!outbound.offer(item)) {
                            pending.remove(id)
                            continuation.resumeWithException(WindowsSignerProtocolException("Signer write queue limit reached"))
                        }
                    }
                }
            }
        }
    }

    override fun abandon(requestId: Long) {
        val item = synchronized(lock) {
            reserved.remove(requestId)
            pending.remove(requestId)?.also(outbound::remove)
        }
        item?.continuation?.cancel()
    }

    private fun writeRequests() {
        try {
            readyLatch.await()
            while (true) {
                synchronized(lock) { if (failure != null) return }
                val item = outbound.take()
                val send = synchronized(lock) {
                    failure == null && pending[item.id] === item && item.continuation.isActive
                }
                if (!send) continue
                // This is the send boundary. Cancellation after it cannot retract bytes already written.
                process.outputStream.write(item.frame)
                process.outputStream.write(10)
                process.outputStream.flush()
            }
        } catch (_: Exception) {
            terminate("Signer input channel ended")
        }
    }

    private fun readReplies() {
        try {
            val input = BufferedInputStream(process.inputStream)
            while (true) {
                val bytes = readFrame(input) ?: throw WindowsSignerProtocolException("Signer output reached EOF")
                val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
                val reply = json.parseToJsonElement(text) as? JsonObject
                    ?: throw WindowsSignerProtocolException("Signer response is not an object")
                val id = (reply["id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                    ?: throw WindowsSignerProtocolException("Signer response ID is invalid")
                if (id == 0L) {
                    val ok = (reply["ok"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    val event = (reply["event"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    synchronized(lock) {
                        if (failure != null) return
                        if (readySeen || ok != true || event != "ready") {
                            throw WindowsSignerProtocolException("Signer startup event is invalid")
                        }
                        readySeen = true
                    }
                    ready.complete(Unit)
                    readyLatch.countDown()
                } else {
                    if (id < 0) throw WindowsSignerProtocolException("Signer response ID is invalid")
                    val item = synchronized(lock) {
                        if (!readySeen) throw WindowsSignerProtocolException("Signer replied before startup")
                        pending.remove(id)
                    }
                    // Unknown IDs include cancelled requests and duplicate late replies. Never retarget them.
                    item?.let {
                        outbound.remove(it)
                        it.continuation.resume(reply)
                    }
                }
            }
        } catch (_: Exception) {
            // Never retain a JSON parser exception: it may contain the source frame.
            terminate("Signer output channel ended or violated the JSONL protocol")
        }
    }

    private fun readFrame(input: BufferedInputStream): ByteArray? {
        val frame = ByteArrayOutputStream(minOf(maxFrameBytes, 8192))
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (frame.size() == 0) return null
                throw WindowsSignerProtocolException("Truncated signer response frame")
            }
            if (value == 10) {
                val result = frame.toByteArray()
                return if (result.lastOrNull() == 13.toByte()) result.copyOf(result.size - 1) else result
            }
            if (frame.size() >= maxFrameBytes) throw WindowsSignerProtocolException("Signer response frame limit exceeded")
            frame.write(value)
        }
    }

    private fun drainErrors() {
        try {
            val buffer = ByteArray(8192)
            while (process.errorStream.read(buffer) >= 0) { /* Content is deliberately discarded. */ }
        } catch (_: Exception) { /* stdout EOF is the authoritative failure path. */ }
    }

    private fun terminate(reason: String) {
        val waiting = synchronized(lock) {
            if (failure != null) return
            failure = reason
            reserved.clear()
            outbound.clear()
            pending.values.toList().also { pending.clear() }
        }
        ready.completeExceptionally(WindowsSignerProtocolException(reason))
        readyLatch.countDown()
        waiting.forEach { it.continuation.resumeWithException(WindowsSignerProtocolException(reason)) }
        // A channel-wide protocol failure or close may end only this channel's owned child.
        runCatching { process.destroyForcibly() }
        workers.forEach(Thread::interrupt)
    }

    private fun checkOpen() {
        failure?.let { throw WindowsSignerProtocolException(it) }
    }

    override fun close() {
        terminate("Signer channel closed")
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                throw WindowsSignerProtocolException("Owned signer process did not stop")
            }
        }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        workers.filter { it !== Thread.currentThread() }.forEach { worker -> runCatching { worker.join(1000) } }
    }

    override fun toString(): String = "ProcessWindowsSignerChannel(redacted)"
}
