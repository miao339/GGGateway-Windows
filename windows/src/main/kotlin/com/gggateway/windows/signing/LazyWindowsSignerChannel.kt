package com.gggateway.windows.signing

import kotlinx.serialization.json.JsonObject

/** Starts one owned signer only when a signing request needs it. Never retries a failed launch. */
internal class LazyWindowsSignerChannel(
    private val create: () -> ProcessWindowsSignerChannel,
) : WindowsSignerChannel, AutoCloseable {
    private val lock = Any()
    private var owned: ProcessWindowsSignerChannel? = null
    private var unavailable = false

    private fun current(): ProcessWindowsSignerChannel = synchronized(lock) {
        if (unavailable) throw WindowsSignerProtocolException("Owned signer is unavailable or closed")
        owned ?: try {
            create().also { owned = it }
        } catch (_: Exception) {
            unavailable = true
            throw WindowsSignerProtocolException("Unable to start owned signer")
        }
    }

    override fun nextRequestId(): Long = current().nextRequestId()
    override suspend fun exchange(request: JsonObject): JsonObject = current().exchange(request)
    override fun abandon(requestId: Long) { synchronized(lock) { owned }?.abandon(requestId) }

    override fun close() {
        val child = synchronized(lock) { unavailable = true; owned }
        child?.close()
        synchronized(lock) { if (owned === child) owned = null }
    }

    override fun toString(): String = "LazyWindowsSignerChannel(redacted)"
}
