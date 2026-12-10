package com.gggateway.gateway

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okhttp3.Call
import okhttp3.Response
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Dedicated elastic view over [Dispatchers.IO] reserved for socket cancellation, response close,
 * connection-pool eviction, and gateway/tunnel shutdown.
 *
 * Because `Dispatchers.IO.limitedParallelism(...)` has its own independent thread quota that is
 * NOT bounded by `Dispatchers.IO`'s default 64-thread limit, cancellation and shutdown can never
 * starve behind blocking upstream response reads occupying `Dispatchers.IO`.
 */
internal val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(4, "gg-cleanup")

/**
 * Offloads OkHttp socket close / cancel calls to [cleanupDispatcher].
 *
 * Closing an active or pooled TLS socket triggers `SSL_shutdown` writes on the calling thread,
 * which throws `android.os.NetworkOnMainThreadException` when invoked from the Android main thread
 * (including inside `CancellableContinuation.invokeOnCancellation` when cancelled from Main).
 */
internal fun cancelCallOffMain(call: Call) {
    cleanupDispatcher.dispatch(EmptyCoroutineContext, Runnable {
        runCatching { call.cancel() }
    })
}

internal fun cancelCallsOffMain(calls: List<Call>) {
    if (calls.isEmpty()) return
    cleanupDispatcher.dispatch(EmptyCoroutineContext, Runnable {
        calls.forEach { runCatching { it.cancel() } }
    })
}

internal fun closeResponseOffMain(response: Response) {
    cleanupDispatcher.dispatch(EmptyCoroutineContext, Runnable {
        runCatching { response.close() }
    })
}
