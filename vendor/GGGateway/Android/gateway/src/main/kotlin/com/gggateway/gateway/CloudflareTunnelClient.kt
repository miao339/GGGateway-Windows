package com.gggateway.gateway

import io.netty.bootstrap.Bootstrap
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.channel.Channel
import io.netty.channel.ChannelFuture
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.ChannelOption
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.http2.DefaultHttp2DataFrame
import io.netty.handler.codec.http2.DefaultHttp2Headers
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame
import io.netty.handler.codec.http2.DefaultHttp2ResetFrame
import io.netty.handler.codec.http2.DefaultHttp2WindowUpdateFrame
import io.netty.handler.codec.http2.Http2DataFrame
import io.netty.handler.codec.http2.Http2Error
import io.netty.handler.codec.http2.Http2Frame
import io.netty.handler.codec.http2.Http2FrameCodecBuilder
import io.netty.handler.codec.http2.Http2FrameStream
import io.netty.handler.codec.http2.Http2FrameStreamEvent
import io.netty.handler.codec.http2.Http2HeadersFrame
import io.netty.handler.codec.http2.Http2ResetFrame
import io.netty.handler.codec.http2.Http2Settings
import io.netty.handler.codec.http2.Http2Stream
import io.netty.handler.codec.http2.Http2StreamFrame
import io.netty.handler.ssl.SslHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext

enum class CloudflareTunnelPhase(val label: String) {
    STOPPED("未启动"),
    CONNECTING("正在连接"),
    CONNECTED("已连接"),
    RECONNECTING("正在重连"),
    FAILED("连接失败"),
}

data class CloudflareTunnelStatus(
    val phase: CloudflareTunnelPhase = CloudflareTunnelPhase.STOPPED,
    val location: String = "",
    val hostnames: List<String> = emptyList(),
    val connectionId: String = "",
    val error: String? = null,
    val connectedSinceMs: Long? = null,
    val activeConnections: Int = 0,
    val targetConnections: Int = 0,
)

data class TunnelEdgeEndpoint(
    val host: String,
    val port: Int,
    val addresses: List<InetAddress> = emptyList(),
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CloudflareTunnelClient(
    private val localPortProvider: () -> Int?,
    private val apiKeyProvider: (() -> String)? = null,
    private val tunnelOriginToken: String? = null,
    private val logs: RuntimeLogStore? = null,
    private val clientVersion: String = CloudflareCapnpRpc.DEFAULT_CLIENT_VERSION,
    private val clientArch: String = "android_arm64",
    internal val enforceIngressPort: Boolean = true,
    internal val maxConcurrentStreams: Long = 64L,
    internal val maxStreamBodyBytes: Int = 32 * 1024 * 1024,
    internal val maxTotalBufferBytes: Long = 32L * 1024 * 1024,
    internal val responseBackpressureTimeoutMs: Long = 60_000L,
    internal val registrationTimeoutMs: Long = 15_000L,
    internal val edgeDiscoveryOverride: (suspend () -> List<TunnelEdgeEndpoint>)? = null,
    internal val sslContextOverride: SSLContext? = null,
    internal val sniHostOverride: String? = null,
    internal val verifyHostname: Boolean = true,
    internal val onDebug: ((String) -> Unit)? = null,
    internal val connectFutureOverride: ((InetSocketAddress) -> ChannelFuture)? = null,
) {
    private val _status = MutableStateFlow(CloudflareTunnelStatus())
    val status: StateFlow<CloudflareTunnelStatus> = _status.asStateFlow()

    private val localHttp = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(1_800, TimeUnit.SECONDS)
        .writeTimeout(1_800, TimeUnit.SECONDS)
        .callTimeout(1_800, TimeUnit.SECONDS)
        .build()

    private val dohHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(6, TimeUnit.SECONDS)
        .build()

    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val desiredGeneration = AtomicLong(0L)
    private val lock = Any()
    private var activeDiscoveryJob: Job? = null
    private var runnerScope: CoroutineScope? = null
    private var runnerJobs: MutableList<Job> = mutableListOf()
    private val activeSessions = LinkedHashMap<Int, TunnelSession>()
    private val activeSlotAddresses = LinkedHashMap<Int, String>()
    private var activeEventLoop: NioEventLoopGroup? = null
    private val reconnectWakeups = LinkedHashMap<Int, CoroutineChannel<Unit>>()
    private val slotStates = LinkedHashMap<Int, SlotState>()
    private var targetConnectionCount: Int = 0

    private val configLock = Any()
    private var appliedVersion: Int = -1
    @Volatile private var appliedIngress: CloudflareIngressConfig? = null

    private val totalBufferedBytes = AtomicLong(0L)
    internal val currentBufferedBytes: Long get() = totalBufferedBytes.get()

    private fun newClientIdBytes(): ByteArray = UUID.randomUUID().let { u ->
        ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putLong(u.mostSignificantBits)
            .putLong(u.leastSignificantBits)
            .array()
    }

    fun start(rawToken: String, connectionCount: Int = 1) {
        val token = CloudflareTunnelToken.parse(rawToken)
        val count = connectionCount.coerceIn(MIN_CONNECTIONS, MAX_CONNECTIONS)
        val runClientId = newClientIdBytes()
        val gen = desiredGeneration.incrementAndGet()
        val previousDiscovery = synchronized(lock) {
            if (desiredGeneration.get() == gen) {
                _status.value = CloudflareTunnelStatus(
                    phase = CloudflareTunnelPhase.CONNECTING,
                    activeConnections = 0,
                    targetConnections = count,
                )
            }
            val d = activeDiscoveryJob
            activeDiscoveryJob = null
            d
        }
        previousDiscovery?.cancel()
        lifecycleScope.launch {
            lifecycleMutex.withLock {
                if (desiredGeneration.get() != gen) return@withLock
                stopLocked(updateStatus = false, expectedGeneration = gen)
            }
            if (desiredGeneration.get() != gen) return@launch
            val discovery = async(Dispatchers.IO) { discoverEdgeEndpoints() }
            val registered = synchronized(lock) {
                if (desiredGeneration.get() == gen) {
                    activeDiscoveryJob = discovery
                    true
                } else {
                    false
                }
            }
            if (!registered) {
                discovery.cancel()
                return@launch
            }
            val discoveredInitial = try {
                discovery.await()
            } catch (_: CancellationException) {
                return@launch
            } finally {
                synchronized(lock) {
                    if (activeDiscoveryJob === discovery) activeDiscoveryJob = null
                }
            }
            if (desiredGeneration.get() != gen) return@launch
            val initialEndpoints = discoveredInitial.ifEmpty {
                CloudflareEdgeTls.FALLBACK_EDGE_HOSTS.map { TunnelEdgeEndpoint(it, CloudflareEdgeTls.DEFAULT_EDGE_PORT) }
            }
            val effectiveCount = effectiveConnectionCount(count, initialEndpoints)
            if (effectiveCount < count) {
                logs?.log("Tunnel", "当前可用边缘地址为 $effectiveCount 个，已将隧道连接数调整为 $effectiveCount 条")
            }
            val sslContext = sslContextOverride ?: CloudflareEdgeTls.createSslContext().first
            if (desiredGeneration.get() != gen) return@launch
            lifecycleMutex.withLock {
                if (desiredGeneration.get() != gen) return@withLock
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val group = NioEventLoopGroup(2)
                val wakeups = LinkedHashMap<Int, CoroutineChannel<Unit>>()
                synchronized(lock) {
                    if (desiredGeneration.get() != gen) {
                        scope.cancel()
                        runCatching { group.shutdownGracefully(0, 200, TimeUnit.MILLISECONDS) }
                        return@withLock
                    }
                    runnerScope = scope
                    activeEventLoop = group
                    activeSlotAddresses.clear()
                    targetConnectionCount = effectiveCount
                    slotStates.clear()
                    reconnectWakeups.clear()
                    runnerJobs.clear()
                    for (idx in 0 until effectiveCount) {
                        slotStates[idx] = SlotState(phase = CloudflareTunnelPhase.CONNECTING)
                        val ch = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)
                        reconnectWakeups[idx] = ch
                        wakeups[idx] = ch
                    }
                    _status.value = aggregateSlotStates(
                        slots = slotStates,
                        targetConnections = targetConnectionCount,
                        hostnames = appliedIngress?.forwardHostnames.orEmpty(),
                    )
                }
                val jobs = (0 until effectiveCount).map { connIndex ->
                    val wakeup = requireNotNull(wakeups[connIndex])
                    scope.launch {
                        if (connIndex > 0) delay(connIndex * 150L)
                        runSlotLoop(
                            token = token,
                            clientId = runClientId,
                            connIndex = connIndex,
                            totalSlots = effectiveCount,
                            sslContext = sslContext,
                            initialEndpoints = initialEndpoints,
                            group = group,
                            scope = scope,
                            wakeup = wakeup,
                            generation = gen,
                        )
                    }
                }
                synchronized(lock) {
                    runnerJobs.addAll(jobs)
                }
            }
        }
    }

    fun triggerReconnect() {
        val (sessions, wakeups) = synchronized(lock) {
            activeSessions.values.toList() to reconnectWakeups.values.toList()
        }
        wakeups.forEach { it.trySend(Unit) }
        sessions.forEach { it.closeForReconnect() }
    }

    suspend fun stop() {
        val stopGen = desiredGeneration.incrementAndGet()
        val discovery = synchronized(lock) {
            val d = activeDiscoveryJob
            activeDiscoveryJob = null
            d
        }
        discovery?.cancel()
        withContext(NonCancellable + cleanupDispatcher) {
            lifecycleMutex.withLock {
                stopLocked(updateStatus = true, expectedGeneration = stopGen)
            }
        }
    }

    private suspend fun stopLocked(updateStatus: Boolean, expectedGeneration: Long) = withContext(NonCancellable) {
        val sessions: List<TunnelSession>
        val jobs: List<Job>
        val scope: CoroutineScope?
        val group: NioEventLoopGroup?
        val wakeups: List<CoroutineChannel<Unit>>
        synchronized(lock) {
            sessions = activeSessions.values.toList()
            activeSessions.clear()
            activeSlotAddresses.clear()
            jobs = runnerJobs.toList()
            runnerJobs.clear()
            scope = runnerScope
            runnerScope = null
            group = activeEventLoop
            activeEventLoop = null
            wakeups = reconnectWakeups.values.toList()
            reconnectWakeups.clear()
            slotStates.clear()
            targetConnectionCount = 0
        }
        wakeups.forEach { it.close() }
        if (sessions.isNotEmpty()) {
            coroutineScope {
                sessions.map { session ->
                    async { runCatching { session.gracefulClose() } }
                }.awaitAll()
            }
        }
        jobs.forEach { it.cancel() }
        scope?.cancel()
        withTimeoutOrNull(800L) {
            jobs.forEach { runCatching { it.join() } }
        }
        runCatching {
            if (group != null) {
                val future = group.shutdownGracefully(0, 500, TimeUnit.MILLISECONDS)
                withTimeoutOrNull(800L) {
                    val done = CompletableDeferred<Unit>()
                    future.addListener { done.complete(Unit) }
                    done.await()
                }
            }
        }
        synchronized(configLock) {
            appliedVersion = -1
            appliedIngress = null
        }
        if (updateStatus) {
            synchronized(lock) {
                if (desiredGeneration.get() == expectedGeneration) {
                    _status.value = CloudflareTunnelStatus(phase = CloudflareTunnelPhase.STOPPED)
                }
            }
        }
    }

    private fun updateSlotState(generation: Long, connIndex: Int, state: SlotState) {
        if (desiredGeneration.get() != generation) return
        synchronized(lock) {
            if (desiredGeneration.get() != generation || connIndex !in slotStates) return
            slotStates[connIndex] = state
            _status.value = aggregateSlotStates(
                slots = slotStates,
                targetConnections = targetConnectionCount,
                hostnames = appliedIngress?.forwardHostnames.orEmpty(),
            )
        }
    }

    private fun publishAggregatedStatus(generation: Long? = null) {
        if (generation != null && desiredGeneration.get() != generation) return
        synchronized(lock) {
            if (generation != null && desiredGeneration.get() != generation) return
            val hostnames = appliedIngress?.forwardHostnames.orEmpty()
            _status.value = if (targetConnectionCount <= 0) {
                if (generation != null) return
                _status.value.copy(hostnames = hostnames)
            } else {
                aggregateSlotStates(
                    slots = slotStates,
                    targetConnections = targetConnectionCount,
                    hostnames = hostnames,
                )
            }
        }
    }

    private suspend fun runSlotLoop(
        token: CloudflareTunnelToken,
        clientId: ByteArray,
        connIndex: Int,
        totalSlots: Int,
        sslContext: SSLContext,
        initialEndpoints: List<TunnelEdgeEndpoint>,
        group: NioEventLoopGroup,
        scope: CoroutineScope,
        wakeup: CoroutineChannel<Unit>,
        generation: Long,
    ) {
        var attempt = 0
        var duplicateRetries = 0
        val hostAttempts = HashMap<String, Int>()
        val excludedAddresses = HashSet<String>()
        var cachedEndpoints: List<TunnelEdgeEndpoint> = initialEndpoints
        val slotTag = if (totalSlots > 1) "[${connIndex + 1}/$totalSlots] " else ""

        while (scope.isActive && desiredGeneration.get() == generation) {
            // Drain any stale wakeup signal before opening a fresh connection.
            while (wakeup.tryReceive().isSuccess) Unit

            if (cachedEndpoints.isEmpty() || (attempt > 0 && attempt % 4 == 0)) {
                val refreshed = discoverEdgeEndpoints()
                if (!scope.isActive || desiredGeneration.get() != generation) break
                if (refreshed.isNotEmpty()) {
                    cachedEndpoints = refreshed
                    excludedAddresses.clear()
                }
            }
            if (cachedEndpoints.isEmpty()) {
                cachedEndpoints = CloudflareEdgeTls.FALLBACK_EDGE_HOSTS.map {
                    TunnelEdgeEndpoint(it, CloudflareEdgeTls.DEFAULT_EDGE_PORT)
                }
            }
            if (!scope.isActive || desiredGeneration.get() != generation) break
            val (endpoint, ipIndex) = selectEndpointAndIpIndex(
                endpoints = cachedEndpoints,
                connIndex = connIndex,
                attempt = attempt,
                hostAttempts = hostAttempts,
            )
            val candidates = endpoint.addresses.ifEmpty { resolveEndpointCandidates(endpoint) }
            val fallbackPool = cachedEndpoints.flatMap { it.addresses }
            val (resolvedAddr, reservedKey) = synchronized(lock) {
                val inUse = activeSlotAddresses.entries
                    .asSequence()
                    .filter { it.key != connIndex }
                    .mapTo(HashSet()) { it.value }
                val chosen = selectEdgeAddress(
                    candidates = candidates,
                    fallbackCandidates = fallbackPool,
                    startIndex = ipIndex,
                    inUseAddresses = inUse,
                    excludedAddresses = excludedAddresses,
                )
                val key = chosen?.hostAddress ?: endpoint.host
                activeSlotAddresses[connIndex] = key
                val socketAddr = if (chosen != null) {
                    InetSocketAddress(chosen, endpoint.port)
                } else {
                    InetSocketAddress(endpoint.host, endpoint.port)
                }
                socketAddr to key
            }
            val resolvedIp = resolvedAddr.address?.hostAddress
            if (attempt > 0) {
                updateSlotState(
                    generation = generation,
                    connIndex = connIndex,
                    state = SlotState(phase = CloudflareTunnelPhase.RECONNECTING),
                )
            }
            val addrLabel = if (resolvedIp != null && resolvedIp != endpoint.host) {
                "${endpoint.host} ($resolvedIp):${endpoint.port}"
            } else {
                "${endpoint.host}:${endpoint.port}"
            }
            logs?.log("Tunnel", "正在连接 Cloudflare 边缘节点 ${slotTag}$addrLabel（第 ${attempt + 1} 次尝试）")
            onDebug?.invoke("Connecting ${slotTag}to $addrLabel (attempt ${attempt + 1})")

            val session = TunnelSession(
                token = token,
                clientId = clientId,
                connIndex = connIndex,
                totalSlots = totalSlots,
                generation = generation,
                endpoint = endpoint,
                connectAddress = resolvedAddr,
                sslContext = sslContext,
                sniHost = sniHostOverride ?: CloudflareEdgeTls.HTTP2_SNI,
                verifyHostname = verifyHostname,
                group = group,
                scope = scope,
                attempt = attempt,
            )
            synchronized(lock) { activeSessions[connIndex] = session }

            val outcome = try {
                session.run()
            } catch (error: CancellationException) {
                withContext(NonCancellable) { session.gracefulClose() }
                throw error
            } catch (error: Exception) {
                SessionOutcome.Failed(classifyConnectError(error, endpoint), retryable = true)
            } finally {
                session.forceCloseChannel()
                synchronized(lock) {
                    if (activeSessions[connIndex] === session) activeSessions.remove(connIndex)
                    if (activeSlotAddresses[connIndex] == reservedKey) activeSlotAddresses.remove(connIndex)
                }
            }

            if (!scope.isActive || desiredGeneration.get() != generation) break

            when (outcome) {
                is SessionOutcome.Stopped -> break
                is SessionOutcome.Failed -> {
                    val slotPrefix = if (slotTag.isNotEmpty()) " $slotTag" else ""
                    if (outcome.duplicateEdge) {
                        excludedAddresses.add(reservedKey)
                        duplicateRetries++
                        logs?.log("Tunnel", "隧道连接${slotPrefix}命中有同隧道连接的边缘节点，切换其他边缘地址重试")
                        onDebug?.invoke("Session ${slotTag}duplicate edge $reservedKey; rotating address")
                        attempt++
                        val backoffMs = minOf(3_000L, 500L * duplicateRetries)
                        updateSlotState(
                            generation = generation,
                            connIndex = connIndex,
                            state = SlotState(phase = CloudflareTunnelPhase.RECONNECTING),
                        )
                        val woken = select<Boolean> {
                            wakeup.onReceiveCatching { it.isSuccess }
                            onTimeout(backoffMs) { false }
                        }
                        if (woken) {
                            attempt = 0
                            duplicateRetries = 0
                            excludedAddresses.clear()
                            cachedEndpoints = emptyList()
                        }
                        continue
                    }
                    duplicateRetries = 0
                    logs?.log("Tunnel", "隧道连接中断${slotPrefix}：${outcome.message}", LogLevel.WARN)
                    onDebug?.invoke("Session ${slotTag}failed (retryable=${outcome.retryable}): ${outcome.message}")
                    if (!outcome.retryable) {
                        updateSlotState(
                            generation = generation,
                            connIndex = connIndex,
                            state = SlotState(phase = CloudflareTunnelPhase.FAILED, error = outcome.message),
                        )
                        break
                    }
                    attempt = if (session.wasConnected) 0 else attempt + 1
                    if (session.wasConnected) {
                        excludedAddresses.clear()
                    }
                    val backoffMs = outcome.retryAfterMs
                        ?: minOf(30_000L, 1_000L shl minOf(attempt, 5))
                    updateSlotState(
                        generation = generation,
                        connIndex = connIndex,
                        state = SlotState(phase = CloudflareTunnelPhase.RECONNECTING, error = outcome.message),
                    )
                    // Sleep for backoffMs, or wake immediately if network switch triggers reconnect.
                    val woken = select<Boolean> {
                        wakeup.onReceiveCatching { it.isSuccess }
                        onTimeout(backoffMs) { false }
                    }
                    if (woken) {
                        attempt = 0
                        excludedAddresses.clear()
                        cachedEndpoints = emptyList()
                    }
                }
            }
        }
    }

    private suspend fun discoverEdgeEndpoints(): List<TunnelEdgeEndpoint> {
        edgeDiscoveryOverride?.let { return it() }
        val discovered = try {
            queryDohSrv()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            emptyList()
        }
        val baseEndpoints = discovered.ifEmpty {
            CloudflareEdgeTls.FALLBACK_EDGE_HOSTS.map { TunnelEdgeEndpoint(it, CloudflareEdgeTls.DEFAULT_EDGE_PORT) }
        }
        return coroutineScope {
            baseEndpoints.map { ep ->
                async(Dispatchers.IO) {
                    val addrs = ep.addresses.ifEmpty { resolveEndpointCandidates(ep) }
                    ep.copy(addresses = addrs)
                }
            }.awaitAll()
        }
    }

    private suspend fun queryDohSrv(): List<TunnelEdgeEndpoint> = withContext(Dispatchers.IO) {
        val url = "https://cloudflare-dns.com/dns-query?name=${CloudflareEdgeTls.SRV_RECORD}&type=SRV"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()
        val body = suspendCancellableCoroutine<String?> { cont ->
            val call = dohHttp.newCall(req)
            cont.invokeOnCancellation { cancelCallOffMain(call) }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!cont.isActive) return
                            if (!resp.isSuccessful) {
                                cont.resume(null)
                            } else {
                                cont.resume(resp.body?.string().orEmpty())
                            }
                        }
                    } catch (error: Throwable) {
                        if (cont.isActive) cont.resumeWithException(error)
                    }
                }
            })
        } ?: return@withContext emptyList()
        val root = parseJson(body) as? JsonObject ?: return@withContext emptyList()
        val answers = root["Answer"] as? JsonArray ?: return@withContext emptyList()
        answers.mapNotNull { item ->
            val data = (item as? JsonObject)?.get("data").text?.trim() ?: return@mapNotNull null
            val parts = data.split(Regex("\\s+"))
            if (parts.size < 4) return@mapNotNull null
            val port = parts[2].toIntOrNull() ?: CloudflareEdgeTls.DEFAULT_EDGE_PORT
            val target = parts[3].trimEnd('.')
            if (target.isEmpty()) null else TunnelEdgeEndpoint(target, port)
        }.distinct()
    }

    private suspend fun resolveEndpointCandidates(endpoint: TunnelEdgeEndpoint): List<InetAddress> =
        withContext(Dispatchers.IO) {
            val host = endpoint.host
            val isIpLiteral = ipv4LiteralRegex.matches(host) || ':' in host
            if (isIpLiteral) {
                return@withContext runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
            }
            val system = runCatching { InetAddress.getAllByName(host).toList() }.getOrDefault(emptyList())
            val systemOrdered = orderAddressesPreferringIpv4(system)
            val systemIpv4Count = systemOrdered.count { it is Inet4Address }
            if (systemIpv4Count >= MAX_CONNECTIONS) {
                return@withContext systemOrdered
            }
            val dohIpv4 = try {
                queryDohA(host)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                emptyList()
            }
            if (dohIpv4.isEmpty()) return@withContext systemOrdered
            orderAddressesPreferringIpv4(dohIpv4 + systemOrdered)
        }

    private suspend fun queryDohA(host: String): List<InetAddress> = withContext(Dispatchers.IO) {
        val url = "https://cloudflare-dns.com/dns-query?name=$host&type=A"
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .get()
            .build()
        val body = suspendCancellableCoroutine<String?> { cont ->
            val call = dohHttp.newCall(req)
            cont.invokeOnCancellation { cancelCallOffMain(call) }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!cont.isActive) return
                            if (!resp.isSuccessful) {
                                cont.resume(null)
                            } else {
                                cont.resume(resp.body?.string().orEmpty())
                            }
                        }
                    } catch (error: Throwable) {
                        if (cont.isActive) cont.resumeWithException(error)
                    }
                }
            })
        } ?: return@withContext emptyList()
        val root = parseJson(body) as? JsonObject ?: return@withContext emptyList()
        val answers = root["Answer"] as? JsonArray ?: return@withContext emptyList()
        answers.mapNotNull { item ->
            val ip = (item as? JsonObject)?.get("data").text?.trim() ?: return@mapNotNull null
            if (!ipv4LiteralRegex.matches(ip)) return@mapNotNull null
            runCatching { InetAddress.getByName(ip) }.getOrNull()
        }
    }

    private fun classifyConnectError(error: Throwable, endpoint: TunnelEdgeEndpoint, stage: String? = null): String {
        val parts = mutableListOf<String>()
        val seen = HashSet<Throwable>()
        fun collect(t: Throwable?) {
            var cur = t
            var depth = 0
            while (cur != null && depth < 6 && seen.add(cur)) {
                val label = cur.message?.takeIf(String::isNotBlank)?.let { "${cur.javaClass.simpleName}: $it" }
                    ?: cur.javaClass.simpleName
                if (label !in parts) parts.add(label)
                for (sup in cur.suppressed) {
                    if (seen.add(sup)) {
                        val supLabel = sup.message?.takeIf(String::isNotBlank)?.let { "${sup.javaClass.simpleName}: $it" }
                            ?: sup.javaClass.simpleName
                        if (supLabel !in parts) parts.add(supLabel)
                    }
                }
                cur = cur.cause
                depth++
            }
        }
        collect(error)
        val detail = parts.joinToString(" | ").ifBlank { error.javaClass.simpleName }
        val lower = detail.lowercase(Locale.ROOT)
        logs?.log("Tunnel", "连接诊断（stage=${stage ?: "unknown"}）：$detail", LogLevel.DEBUG)
        return when {
            "timed out" in lower || "timeout" in lower || "connection refused" in lower || "unreachable" in lower ->
                "无法连接 Cloudflare 边缘节点（TCP ${endpoint.port}），请检查网络或代理分流"
            "closedchannelexception" in lower || (stage == "TLS" && ("closed" in lower || "reset" in lower || "eof" in lower)) ->
                "与 Cloudflare 边缘握手中断（TCP ${endpoint.port}）。若使用 v2rayNG / Clash，请开启「仅用于路由（routeOnly）」、关闭流量探测，或在跳过探测域名中加入 h2.cftunnel.com"
            "ssl" in lower || "tls" in lower || "certificate" in lower || "handshake" in lower ->
                "Cloudflare 边缘 TLS 握手失败。若使用 v2rayNG / Clash，请开启「仅用于路由（routeOnly）」或在跳过探测域名中加入 h2.cftunnel.com，同时检查系统时间"
            else -> error.message?.takeIf(String::isNotBlank) ?: "与 Cloudflare 边缘连接失败（${error.javaClass.simpleName}）"
        }
    }

    private fun reserveBufferBytes(delta: Int): Boolean {
        if (delta <= 0) return true
        while (true) {
            val current = totalBufferedBytes.get()
            val next = current + delta
            if (next > maxTotalBufferBytes) return false
            if (totalBufferedBytes.compareAndSet(current, next)) return true
        }
    }

    private fun releaseBufferBytes(delta: Int) {
        if (delta <= 0) return
        totalBufferedBytes.updateAndGet { current -> (current - delta).coerceAtLeast(0L) }
    }

    private class DirectByteArrayOutputStream : ByteArrayOutputStream() {
        fun rawBuffer(): ByteArray = buf
    }

    internal class ReleasingRequestBody(
        private val mediaType: MediaType?,
        initialBuffer: ByteArray,
        private val length: Int,
        private val onRelease: () -> Unit,
    ) : RequestBody() {
        private val state = AtomicInteger(STATE_PENDING)
        private var buffer: ByteArray? = initialBuffer

        internal val isReleased: Boolean get() = state.get() == STATE_RELEASED

        override fun contentType(): MediaType? = mediaType
        override fun contentLength(): Long = length.toLong()
        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            if (!state.compareAndSet(STATE_PENDING, STATE_WRITING)) {
                throw IOException("Request body already released")
            }
            val bytes = buffer ?: throw IOException("Request body already released")
            try {
                sink.write(bytes, 0, length)
                sink.flush()
            } finally {
                buffer = null
                state.set(STATE_RELEASED)
                onRelease()
            }
        }

        fun releaseIfNotWriting(): Boolean {
            if (!state.compareAndSet(STATE_PENDING, STATE_RELEASED)) {
                return false
            }
            buffer = null
            onRelease()
            return true
        }

        companion object {
            private const val STATE_PENDING = 0
            private const val STATE_WRITING = 1
            private const val STATE_RELEASED = 2
        }
    }

    internal fun createFrameRouterForTest(
        scope: CoroutineScope,
        group: NioEventLoopGroup,
    ): io.netty.channel.ChannelInboundHandler {
        val dummyToken = CloudflareTunnelToken("test-account", UUID.randomUUID(), ByteArray(32))
        val session = TunnelSession(
            token = dummyToken,
            clientId = newClientIdBytes(),
            connIndex = 0,
            totalSlots = 1,
            generation = 0L,
            endpoint = TunnelEdgeEndpoint("127.0.0.1", 7844),
            connectAddress = InetSocketAddress("127.0.0.1", 7844),
            sslContext = SSLContext.getDefault(),
            sniHost = "127.0.0.1",
            verifyHostname = false,
            group = group,
            scope = scope,
            attempt = 1,
        )
        return session.createFrameRouterForTest()
    }

    internal data class SlotState(
        val phase: CloudflareTunnelPhase = CloudflareTunnelPhase.CONNECTING,
        val location: String = "",
        val connectionId: String = "",
        val error: String? = null,
        val connectedSinceMs: Long? = null,
    )

    private interface StreamActor {
        fun onFrame(ctx: ChannelHandlerContext, frame: Http2StreamFrame)
        fun onClose()
    }

    private sealed class SessionOutcome {
        data object Stopped : SessionOutcome()
        data class Failed(
            val message: String,
            val retryable: Boolean = true,
            val retryAfterMs: Long? = null,
            val duplicateEdge: Boolean = false,
        ) : SessionOutcome()
    }

    private inner class TunnelSession(
        private val token: CloudflareTunnelToken,
        private val clientId: ByteArray,
        private val connIndex: Int,
        private val totalSlots: Int,
        private val generation: Long,
        private val endpoint: TunnelEdgeEndpoint,
        private val connectAddress: InetSocketAddress,
        private val sslContext: SSLContext,
        private val sniHost: String,
        private val verifyHostname: Boolean,
        private val group: NioEventLoopGroup,
        private val scope: CoroutineScope,
        private val attempt: Int,
    ) {
        @Volatile var wasConnected: Boolean = false
            private set

        @Volatile private var stage: String = "init"
        @Volatile private var initFailure: Throwable? = null
        private val closed = AtomicBoolean(false)
        private val manualStop = AtomicBoolean(false)
        private val reconnectRequested = AtomicBoolean(false)
        private val finished = CompletableDeferred<SessionOutcome>()
        @Volatile private var parentChannel: Channel? = null
        @Volatile private var pendingConnectFuture: ChannelFuture? = null
        @Volatile private var controlStream: ControlStreamHandler? = null
        @Volatile private var registrationTimeoutJob: Job? = null

        suspend fun run(): SessionOutcome {
            val bootstrap = Bootstrap()
                .group(group)
                .channel(NioSocketChannel::class.java)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15_000)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(object : ChannelInitializer<SocketChannel>() {
                    override fun initChannel(ch: SocketChannel) {
                        try {
                            val engine = sslContext.createSSLEngine(sniHost, endpoint.port).apply {
                                useClientMode = true
                                sslParameters = sslParameters.apply {
                                    serverNames = listOf(SNIHostName(sniHost))
                                    if (verifyHostname) {
                                        endpointIdentificationAlgorithm = "HTTPS"
                                    }
                                }
                            }
                            val sslHandler = SslHandler(engine).apply {
                                handshakeTimeoutMillis = 15_000
                            }
                            ch.pipeline().addLast("ssl", sslHandler)
                            sslHandler.handshakeFuture().addListener { f ->
                                if (f.isSuccess) {
                                    stage = "h2_register"
                                    onDebug?.invoke("TLS OK remote=${ch.remoteAddress()} proto=${engine.session.protocol} cipher=${engine.session.cipherSuite}")
                                    logs?.log(
                                        "Tunnel",
                                        "TLS 握手成功 remote=${ch.remoteAddress()} proto=${engine.session.protocol}",
                                        LogLevel.DEBUG,
                                    )
                                    val h2Codec = Http2FrameCodecBuilder.forServer()
                                        .initialSettings(
                                            Http2Settings()
                                                .maxConcurrentStreams(maxConcurrentStreams)
                                                .initialWindowSize(INITIAL_STREAM_WINDOW_SIZE),
                                        )
                                        .autoAckPingFrame(true)
                                        .autoAckSettingsFrame(true)
                                        .build()
                                    ch.pipeline().addBefore("lifecycle", "h2codec", h2Codec)
                                    ch.pipeline().addBefore("lifecycle", "h2dispatch", ConnectionFrameRouter())
                                    // Guard the entire post-TLS registration phase, including waiting for edge to open control-stream.
                                    registrationTimeoutJob?.cancel()
                                    registrationTimeoutJob = scope.launch {
                                        delay(registrationTimeoutMs)
                                        if (!wasConnected && !finished.isCompleted) {
                                            finished.complete(SessionOutcome.Failed("Cloudflare 隧道注册超时。", retryable = true))
                                            ch.close()
                                        }
                                    }
                                } else {
                                    val cause = f.cause() ?: IllegalStateException("TLS handshake failed")
                                    onDebug?.invoke("TLS FAILED remote=${ch.remoteAddress()}: $cause")
                                    if (!finished.isCompleted) {
                                        finished.complete(SessionOutcome.Failed(classifyConnectError(cause, endpoint, stage = "TLS"), retryable = true))
                                    }
                                    ch.close()
                                }
                            }
                            ch.pipeline().addLast("lifecycle", object : ChannelInboundHandlerAdapter() {
                                override fun channelActive(ctx: ChannelHandlerContext) {
                                    stage = "tls_handshake"
                                    onDebug?.invoke("TCP connected remote=${ctx.channel().remoteAddress()}")
                                    logs?.log("Tunnel", "TCP 已连接 remote=${ctx.channel().remoteAddress()}，开始 TLS 握手", LogLevel.DEBUG)
                                    super.channelActive(ctx)
                                }

                                override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                                    onDebug?.invoke("Channel event: $evt")
                                    super.userEventTriggered(ctx, evt)
                                }

                                override fun channelInactive(ctx: ChannelHandlerContext) {
                                    if (!finished.isCompleted) {
                                        if (manualStop.get()) {
                                            finished.complete(SessionOutcome.Stopped)
                                        } else {
                                            finished.complete(SessionOutcome.Failed("与 Cloudflare 边缘连接已断开", retryable = true))
                                        }
                                    }
                                    super.channelInactive(ctx)
                                }

                                override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
                                    onDebug?.invoke("Channel exception: $cause")
                                    if (!finished.isCompleted) {
                                        finished.complete(SessionOutcome.Failed(classifyConnectError(cause, endpoint, stage = stage), retryable = true))
                                    }
                                    ctx.close()
                                }
                            })
                        } catch (error: Throwable) {
                            initFailure = error
                            onDebug?.invoke("initChannel failed: $error")
                            if (!finished.isCompleted) {
                                finished.complete(SessionOutcome.Failed(classifyConnectError(error, endpoint, stage = "init"), retryable = true))
                            }
                            throw error
                        }
                    }

                    override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
                        if (initFailure == null) initFailure = cause
                        if (!finished.isCompleted) {
                            finished.complete(SessionOutcome.Failed(classifyConnectError(cause, endpoint, stage = "init"), retryable = true))
                        }
                        super.exceptionCaught(ctx, cause)
                    }
                })

            if (closed.get() || manualStop.get()) return SessionOutcome.Stopped
            if (reconnectRequested.get()) return SessionOutcome.Failed("检测到网络切换，正在重连", retryable = true)

            stage = "tcp_connect"
            val connectFuture: ChannelFuture = connectFutureOverride?.invoke(connectAddress)
                ?: bootstrap.connect(connectAddress)
            pendingConnectFuture = connectFuture
            parentChannel = connectFuture.channel()
            val ch = try {
                if (closed.get() || manualStop.get()) {
                    connectFuture.cancel(false)
                    connectFuture.channel().close()
                    return SessionOutcome.Stopped
                }
                if (reconnectRequested.get()) {
                    connectFuture.cancel(false)
                    connectFuture.channel().close()
                    return SessionOutcome.Failed("检测到网络切换，正在重连", retryable = true)
                }
                awaitChannelFuture(connectFuture)
            } catch (error: CancellationException) {
                connectFuture.cancel(false)
                connectFuture.channel().close()
                if (!currentCoroutineContext().isActive) throw error
                if (closed.get() || manualStop.get()) return SessionOutcome.Stopped
                if (reconnectRequested.get()) return SessionOutcome.Failed("检测到网络切换，正在重连", retryable = true)
                return SessionOutcome.Failed("连接已取消，正在重连", retryable = true)
            } catch (error: Throwable) {
                if (closed.get() || manualStop.get()) return SessionOutcome.Stopped
                if (reconnectRequested.get()) return SessionOutcome.Failed("检测到网络切换，正在重连", retryable = true)
                val real = initFailure ?: error
                return SessionOutcome.Failed(classifyConnectError(real, endpoint, stage = if (initFailure != null) "init" else "TCP"), retryable = true)
            } finally {
                if (pendingConnectFuture === connectFuture) pendingConnectFuture = null
            }
            parentChannel = ch
            try {
                if (closed.get() || manualStop.get()) {
                    ch.close()
                    return SessionOutcome.Stopped
                }
                if (reconnectRequested.get()) {
                    ch.close()
                    return SessionOutcome.Failed("检测到网络切换，正在重连", retryable = true)
                }
                return finished.await()
            } finally {
                registrationTimeoutJob?.cancel()
                ch.close()
            }
        }

        fun closeForReconnect() {
            reconnectRequested.set(true)
            registrationTimeoutJob?.cancel()
            pendingConnectFuture?.cancel(false)
            if (!finished.isCompleted) {
                finished.complete(SessionOutcome.Failed("检测到网络切换，正在重连", retryable = true))
            }
            parentChannel?.close()
        }

        fun forceCloseChannel() {
            registrationTimeoutJob?.cancel()
            pendingConnectFuture?.cancel(false)
            parentChannel?.close()
        }

        suspend fun gracefulClose() {
            manualStop.set(true)
            registrationTimeoutJob?.cancel()
            pendingConnectFuture?.cancel(false)
            if (!closed.compareAndSet(false, true)) {
                parentChannel?.close()
                return
            }
            val ctrl = controlStream
            if (ctrl != null) {
                runCatching { ctrl.sendUnregisterAndAwait() }
            }
            parentChannel?.close()
            if (!finished.isCompleted) {
                finished.complete(SessionOutcome.Stopped)
            }
        }

        private suspend fun awaitChannelFuture(future: ChannelFuture): Channel {
            val deferred = CompletableDeferred<Channel>()
            future.addListener { f ->
                if (f.isSuccess) deferred.complete(future.channel())
                else deferred.completeExceptionally(f.cause() ?: IllegalStateException("连接失败"))
            }
            return deferred.await()
        }

        fun createFrameRouterForTest(): io.netty.channel.ChannelInboundHandler = ConnectionFrameRouter()

        private inner class ConnectionFrameRouter : SimpleChannelInboundHandler<Http2Frame>() {
            private val actors = ConcurrentHashMap<Int, StreamActor>()

            override fun channelRead0(ctx: ChannelHandlerContext, msg: Http2Frame) {
                if (msg !is Http2StreamFrame) return
                val stream = msg.stream() ?: return
                val streamId = stream.id()

                val existing = actors[streamId]
                if (existing != null) {
                    existing.onFrame(ctx, msg)
                    if (msg is Http2DataFrame && msg.initialFlowControlledBytes() > 0) {
                        // Always settle Netty's local flow-control window (including discarded DATA on
                        // rejected/cancelled streams) so uncredited bytes never starve the shared connection window.
                        ctx.writeAndFlush(DefaultHttp2WindowUpdateFrame(msg.initialFlowControlledBytes()).stream(stream))
                    }
                    if (msg is Http2ResetFrame) {
                        actors.remove(streamId, existing)
                    }
                    return
                }

                if (msg is Http2DataFrame) {
                    if (msg.initialFlowControlledBytes() > 0) {
                        ctx.writeAndFlush(DefaultHttp2WindowUpdateFrame(msg.initialFlowControlledBytes()).stream(stream))
                    }
                    return
                }

                if (msg !is Http2HeadersFrame) return
                val headers = msg.headers()
                val upgrade = headers.get(CloudflareHeaderCodec.INTERNAL_UPGRADE_HEADER)?.toString()?.lowercase(Locale.ROOT)
                onDebug?.invoke("Incoming H2 stream #$streamId: method=${headers.method()} path=${headers.path()} upgrade=$upgrade")
                when {
                    upgrade == CloudflareHeaderCodec.CONTROL_STREAM_UPGRADE -> {
                        val ctrl = ControlStreamHandler(ctx, stream)
                        controlStream = ctrl
                        actors[streamId] = ctrl
                        ctrl.start()
                    }
                    upgrade == CloudflareHeaderCodec.CONFIGURATION_UPDATE_UPGRADE -> {
                        val cfg = ConfigUpdateStreamHandler(stream) { actors.remove(streamId) }
                        actors[streamId] = cfg
                        cfg.onFrame(ctx, msg)
                    }
                    headers.contains(CloudflareHeaderCodec.INTERNAL_TCP_PROXY_SRC_HEADER) ||
                        upgrade == CloudflareHeaderCodec.WEBSOCKET_UPGRADE -> {
                        val resp = DefaultHttp2Headers().apply {
                            status("501")
                            set(CloudflareHeaderCodec.RESPONSE_META_HEADER, CloudflareHeaderCodec.RESPONSE_META_CFD)
                        }
                        ctx.writeAndFlush(DefaultHttp2HeadersFrame(resp, true).stream(stream))
                    }
                    else -> {
                        val proxy = HttpProxyStreamHandler(stream) { actors.remove(streamId) }
                        actors[streamId] = proxy
                        proxy.onFrame(ctx, msg)
                    }
                }
            }

            override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
                if (evt is Http2FrameStreamEvent && evt.type() == Http2FrameStreamEvent.Type.State) {
                    val stream = evt.stream()
                    if (stream != null && stream.state() == Http2Stream.State.CLOSED) {
                        actors.remove(stream.id())?.onClose()
                    }
                }
                super.userEventTriggered(ctx, evt)
            }

            override fun channelInactive(ctx: ChannelHandlerContext) {
                actors.values.forEach(StreamActor::onClose)
                actors.clear()
                super.channelInactive(ctx)
            }

            override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
                onDebug?.invoke("Router exception: $cause")
                actors.values.forEach(StreamActor::onClose)
                actors.clear()
                super.exceptionCaught(ctx, cause)
            }
        }

        private inner class ControlStreamHandler(
            private val ctx: ChannelHandlerContext,
            private val stream: Http2FrameStream,
        ) : StreamActor {
            private val rxBuffer = ByteArrayOutputStream()
            @Volatile private var importedCapId: Int? = null
            private val unregisterAck = CompletableDeferred<Unit>()

            fun start() {
                val headers = DefaultHttp2Headers().status("200")
                ctx.write(DefaultHttp2HeadersFrame(headers, false).stream(stream))

                val bootBytes = CloudflareCapnpRpc.encodeBootstrap(questionId = 0)
                val regBytes = CloudflareCapnpRpc.encodeRegisterConnection(
                    questionId = 1,
                    bootstrapQuestionId = 0,
                    token = token,
                    clientId = clientId,
                    connIndex = connIndex,
                    numPreviousAttempts = attempt,
                    version = clientVersion,
                    arch = clientArch,
                )
                ctx.write(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(bootBytes), false).stream(stream))
                ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(regBytes), false).stream(stream))
                onDebug?.invoke("Sent Bootstrap (${bootBytes.size}B) + RegisterConnection (${regBytes.size}B) on stream #${stream.id()}")
            }

            override fun onFrame(ctx: ChannelHandlerContext, frame: Http2StreamFrame) {
                when (frame) {
                    is Http2DataFrame -> {
                        val buf: ByteBuf = frame.content()
                        if (buf.isReadable) {
                            val bytes = ByteArray(buf.readableBytes())
                            buf.readBytes(bytes)
                            rxBuffer.write(bytes)
                            drainMessages(ctx)
                        }
                        if (frame.isEndStream) {
                            onClose()
                        }
                    }
                    is Http2ResetFrame -> onClose()
                    else -> Unit
                }
            }

            private fun drainMessages(ctx: ChannelHandlerContext) {
                while (true) {
                    val snapshot = rxBuffer.toByteArray()
                    val decoded = try {
                        CloudflareCapnpRpc.tryDecodeNext(snapshot)
                    } catch (error: Exception) {
                        if (!finished.isCompleted) {
                            finished.complete(SessionOutcome.Failed("控制流解析失败：${error.message}", retryable = true))
                        }
                        parentChannel?.close()
                        return
                    } ?: return
                    val (msg, consumed) = decoded
                    onDebug?.invoke("Control RPC decoded ($consumed B): $msg")
                    rxBuffer.reset()
                    if (consumed < snapshot.size) {
                        rxBuffer.write(snapshot, consumed, snapshot.size - consumed)
                    }
                    handleRpcMessage(ctx, msg)
                }
            }

            private fun handleRpcMessage(ctx: ChannelHandlerContext, msg: TunnelRpcMessage) {
                when (msg) {
                    is TunnelRpcMessage.BootstrapReturn -> {
                        importedCapId = msg.importedCapId
                        val finish = CloudflareCapnpRpc.encodeFinish(msg.answerId, releaseResultCaps = false)
                        ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(finish), false).stream(stream))
                    }
                    is TunnelRpcMessage.RegisterSuccess -> {
                        registrationTimeoutJob?.cancel()
                        wasConnected = true
                        val finish = CloudflareCapnpRpc.encodeFinish(msg.answerId, releaseResultCaps = false)
                        ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(finish), false).stream(stream))
                        updateSlotState(
                            generation = generation,
                            connIndex = connIndex,
                            state = SlotState(
                                phase = CloudflareTunnelPhase.CONNECTED,
                                location = msg.locationName,
                                connectionId = msg.connectionUuid,
                                error = null,
                                connectedSinceMs = System.currentTimeMillis(),
                            ),
                        )
                        val connTag = if (totalSlots > 1) "连接 ${connIndex + 1}/$totalSlots · " else ""
                        logs?.log("Tunnel", "Cloudflare 隧道已连接（${connTag}节点 ${msg.locationName}，ID ${msg.connectionUuid.take(8)}）")
                    }
                    is TunnelRpcMessage.RegisterRejected -> {
                        registrationTimeoutJob?.cancel()
                        val finish = CloudflareCapnpRpc.encodeFinish(msg.answerId, releaseResultCaps = true)
                        ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(finish), false).stream(stream))
                        val duplicateEdge = isDuplicateConnectionCause(msg.cause)
                        val retryMs = if (msg.retryAfterNanos > 0) (msg.retryAfterNanos / 1_000_000L).coerceAtLeast(1_000L) else null
                        if (!finished.isCompleted) {
                            finished.complete(
                                SessionOutcome.Failed(
                                    message = "Cloudflare 隧道注册被拒绝：${msg.cause}",
                                    retryable = duplicateEdge || msg.shouldRetry,
                                    retryAfterMs = retryMs,
                                    duplicateEdge = duplicateEdge,
                                ),
                            )
                        }
                        parentChannel?.close()
                    }
                    is TunnelRpcMessage.UnregisterAck -> {
                        val finish = CloudflareCapnpRpc.encodeFinish(msg.answerId, releaseResultCaps = true)
                        ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(finish), true).stream(stream))
                        unregisterAck.complete(Unit)
                    }
                    is TunnelRpcMessage.RpcException -> {
                        registrationTimeoutJob?.cancel()
                        if (!finished.isCompleted) {
                            finished.complete(SessionOutcome.Failed("Cloudflare 控制流异常：${msg.reason}", retryable = true))
                        }
                        parentChannel?.close()
                    }
                    is TunnelRpcMessage.Other -> Unit
                }
            }

            suspend fun sendUnregisterAndAwait() {
                registrationTimeoutJob?.cancel()
                if (!wasConnected || !ctx.channel().isActive) return
                val bytes = CloudflareCapnpRpc.encodeUnregisterConnection(
                    questionId = 2,
                    bootstrapQuestionId = 0,
                    importedCapId = importedCapId,
                )
                ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(bytes), false).stream(stream))
                withTimeoutOrNull(1_500L) { unregisterAck.await() }
            }

            override fun onClose() {
                registrationTimeoutJob?.cancel()
                unregisterAck.complete(Unit)
                if (!finished.isCompleted) {
                    if (manualStop.get()) {
                        finished.complete(SessionOutcome.Stopped)
                    } else {
                        finished.complete(SessionOutcome.Failed("Cloudflare 隧道控制流已关闭", retryable = true))
                    }
                }
                parentChannel?.close()
            }
        }

        private inner class ConfigUpdateStreamHandler(
            private val stream: Http2FrameStream,
            private val onDone: () -> Unit,
        ) : StreamActor {
            private val body = ByteArrayOutputStream()
            private var handled = false

            override fun onFrame(ctx: ChannelHandlerContext, frame: Http2StreamFrame) {
                when (frame) {
                    is Http2HeadersFrame -> if (frame.isEndStream) finish(ctx)
                    is Http2DataFrame -> {
                        val buf = frame.content()
                        if (buf.isReadable && body.size() < 1024 * 1024) {
                            val toRead = minOf(buf.readableBytes(), 1024 * 1024 - body.size())
                            buf.readBytes(body, toRead)
                        }
                        if (frame.isEndStream) finish(ctx)
                    }
                    else -> Unit
                }
            }

            override fun onClose() { onDone() }

            private fun finish(ctx: ChannelHandlerContext) {
                if (handled) return
                handled = true
                try {
                    val raw = body.toByteArray().decodeToString()
                    onDebug?.invoke("ConfigUpdate received: $raw")
                    val replyJson = applyRemoteConfig(raw, generation = generation)
                    val replyBytes = replyJson.toByteArray(Charsets.UTF_8)
                    val headers = DefaultHttp2Headers().apply {
                        status("200")
                        set("content-type", "application/json")
                        setInt("content-length", replyBytes.size)
                    }
                    ctx.write(DefaultHttp2HeadersFrame(headers, false).stream(stream))
                    ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(replyBytes), true).stream(stream))
                } finally {
                    onDone()
                }
            }
        }

        private inner class HttpProxyStreamHandler(
            private val stream: Http2FrameStream,
            private val onDone: () -> Unit,
        ) : StreamActor {
            private var method: String = "GET"
            private var resolvedUrl: HttpUrl? = null
            private var targetPort: Int = 0
            private var connectTimeoutMs: Long = 10_000L
            private val requestHeaders = mutableListOf<Pair<String, String>>()
            private var requestBody: DirectByteArrayOutputStream? = DirectByteArrayOutputStream()
            @Volatile private var activeRequestBody: ReleasingRequestBody? = null
            private val reservedBodyBytes = AtomicInteger(0)
            private var headersReceived = false
            private var rejected = false
            private var started = false
            private val cancelled = AtomicBoolean(false)
            @Volatile private var activeCall: Call? = null
            @Volatile private var proxyJob: Job? = null

            override fun onFrame(ctx: ChannelHandlerContext, frame: Http2StreamFrame) {
                try {
                    handleFrame(ctx, frame)
                } catch (error: Exception) {
                    onDebug?.invoke("HTTP proxy stream #${stream.id()} error: $error")
                    if (!started && !rejected && !cancelled.get()) {
                        val end = (frame is Http2HeadersFrame && frame.isEndStream) ||
                            (frame is Http2DataFrame && frame.isEndStream)
                        rejectStream(ctx, 400, error.message ?: "Invalid HTTP request", end)
                    } else if (!cancelled.get()) {
                        ctx.writeAndFlush(DefaultHttp2ResetFrame(Http2Error.INTERNAL_ERROR).stream(stream))
                        onClose()
                    }
                }
            }

            private fun handleFrame(ctx: ChannelHandlerContext, frame: Http2StreamFrame): Boolean {
                when (frame) {
                    is Http2HeadersFrame -> {
                        if (rejected || started || cancelled.get()) return false
                        if (headersReceived) {
                            // RFC 9113 §8.1: trailing HEADERS (trailers) must end the stream
                            // and must not overwrite initial request method, target, or headers.
                            if (frame.isEndStream) {
                                dispatch(ctx)
                                return true
                            }
                            rejectStream(ctx, 400, "Malformed trailing HEADERS frame", false)
                            return false
                        }
                        headersReceived = true
                        val h = frame.headers()
                        method = h.method()?.toString()?.uppercase(Locale.ROOT) ?: "GET"
                        val rawPath = h.path()?.toString()?.ifEmpty { "/" } ?: "/"
                        val normalizedRawPath = if (rawPath.startsWith("/")) rawPath else "/$rawPath"
                        // Parse once with OkHttp HttpUrl so Ingress matching and loopback forwarding see the exact same canonical path.
                        val parsedUrl = "http://127.0.0.1:18080$normalizedRawPath".toHttpUrlOrNull()
                        if (parsedUrl == null || parsedUrl.host != "127.0.0.1" || parsedUrl.port != 18080) {
                            rejectStream(ctx, 400, "Invalid request path", frame.isEndStream)
                            return false
                        }
                        resolvedUrl = parsedUrl
                        var incomingHost = h.authority()?.toString()?.trim().orEmpty()
                        var headerBytes = 0
                        var declaredContentLength: Long? = null

                        fun acceptUserHeader(name: String, value: String): Boolean {
                            val lower = name.lowercase(Locale.ROOT)
                            if (lower == "host") {
                                if (incomingHost.isEmpty()) incomingHost = value.trim()
                                return true
                            }
                            if (lower == "content-length") {
                                val parsed = value.trim().toLongOrNull()
                                if (parsed == null || parsed < 0L) {
                                    rejectStream(ctx, 400, "Invalid Content-Length", frame.isEndStream)
                                    return false
                                }
                                declaredContentLength = parsed
                                return true
                            }
                            if (lower.startsWith(":") || lower == "connection" || lower == "transfer-encoding" ||
                                lower == "keep-alive" || lower == "proxy-connection" || lower == "upgrade" || lower == "te" ||
                                lower == LocalGateway.TUNNEL_ORIGIN_HEADER.lowercase(Locale.ROOT) ||
                                CloudflareHeaderCodec.isControlHeader(lower)
                            ) return true
                            headerBytes += name.toByteArray().size + value.toByteArray().size + 4
                            if (headerBytes > MAX_REQUEST_HEADER_BYTES) {
                                rejectStream(ctx, 431, "Request headers exceed 64 KiB", frame.isEndStream)
                                return false
                            }
                            requestHeaders.add(name to value)
                            return true
                        }

                        for (entry in h) {
                            val name = entry.key.toString()
                            val value = entry.value.toString()
                            val lower = name.lowercase(Locale.ROOT)
                            if (lower == CloudflareHeaderCodec.REQUEST_USER_HEADERS) {
                                for ((uName, uVal) in CloudflareHeaderCodec.deserializeHeaders(value)) {
                                    if (!acceptUserHeader(uName, uVal)) return false
                                }
                                continue
                            }
                            if (!acceptUserHeader(name, value)) return false
                        }

                        // 1. Match applied Cloudflare ingress rules on the canonical OkHttp-parsed path before buffering any body.
                        val ingress = appliedIngress
                        if (ingress == null) {
                            rejectStream(ctx, 503, "Tunnel ingress configuration is not loaded yet", frame.isEndStream)
                            return false
                        }
                        val matchedRule = ingress.matchRuleCanonicalEncodedPath(incomingHost, parsedUrl.encodedPath)
                        connectTimeoutMs = matchedRule.connectTimeoutMs ?: 10_000L
                        when (val action = matchedRule.action) {
                            is CloudflareIngressAction.HttpStatus -> {
                                sendPlainStatus(ctx, action.code, "", CloudflareHeaderCodec.RESPONSE_META_ORIGIN, frame.isEndStream)
                                rejected = true
                                releaseBodyBudget()
                                if (frame.isEndStream) onDone()
                                return false
                            }
                            is CloudflareIngressAction.HelloWorld -> {
                                sendPlainStatus(ctx, 200, "Hello World", CloudflareHeaderCodec.RESPONSE_META_ORIGIN, frame.isEndStream)
                                rejected = true
                                releaseBodyBudget()
                                if (frame.isEndStream) onDone()
                                return false
                            }
                            is CloudflareIngressAction.ForwardLocal -> {
                                val localPort = localPortProvider()
                                if (localPort == null || localPort !in 1..65535) {
                                    rejectStream(ctx, 503, "Local gateway is not running", frame.isEndStream)
                                    return false
                                }
                                if (enforceIngressPort && action.port != localPort) {
                                    logs?.log(
                                        "Tunnel",
                                        "Cloudflare 路由端口 ${action.port} 与当前本地服务端口 $localPort 不一致，已拒绝转发",
                                        LogLevel.WARN,
                                    )
                                    rejectStream(
                                        ctx,
                                        502,
                                        "Configured ingress port (${action.port}) does not match local gateway port ($localPort)",
                                        frame.isEndStream,
                                    )
                                    return false
                                }
                                targetPort = localPort
                            }
                        }

                        // 2. Authenticate at tunnel layer BEFORE accepting request body bytes.
                        val expectedKey = apiKeyProvider?.invoke()
                        val authPath = parsedUrl.encodedQuery?.let { "${parsedUrl.encodedPath}?$it" } ?: parsedUrl.encodedPath
                        if (expectedKey != null && !isAuthorizedTunnelRequest(method, authPath, requestHeaders, expectedKey)) {
                            rejectStream(ctx, 401, "Invalid API key", frame.isEndStream)
                            return false
                        }

                        // 3. Reject forbidden method+body or oversized bodies up front using Content-Length.
                        val contentLength = declaredContentLength
                        if (contentLength != null) {
                            if (method !in BODY_METHODS && contentLength > 0L) {
                                rejectStream(ctx, 400, "Method $method must not include a request body", frame.isEndStream)
                                return false
                            }
                            if (contentLength > maxStreamBodyBytes.toLong()) {
                                rejectStream(ctx, 413, "Request body exceeds tunnel proxy limit", frame.isEndStream)
                                return false
                            }
                        }

                        if (frame.isEndStream) dispatch(ctx)
                        return true
                    }
                    is Http2DataFrame -> {
                        if (rejected || started || cancelled.get()) {
                            if (frame.isEndStream) onDone()
                            return false
                        }
                        if (!headersReceived) {
                            rejectStream(ctx, 400, "DATA received before request HEADERS", frame.isEndStream)
                            return false
                        }
                        val buf = frame.content()
                        val readable = buf.readableBytes()
                        if (readable > 0) {
                            if (method !in BODY_METHODS) {
                                rejectStream(ctx, 400, "Method $method must not include a request body", frame.isEndStream)
                                return false
                            }
                            val currentStreamBytes = reservedBodyBytes.get()
                            if (currentStreamBytes.toLong() + readable.toLong() > maxStreamBodyBytes.toLong()) {
                                rejectStream(ctx, 413, "Request body exceeds tunnel proxy limit", frame.isEndStream)
                                return false
                            }
                            if (!reserveBufferBytes(readable)) {
                                rejectStream(ctx, 503, "Tunnel request buffer budget exceeded", frame.isEndStream)
                                return false
                            }
                            reservedBodyBytes.addAndGet(readable)
                            val out = requestBody
                            if (out != null) {
                                buf.readBytes(out, readable)
                            }
                        }
                        if (frame.isEndStream) dispatch(ctx)
                        return true
                    }
                    is Http2ResetFrame -> {
                        onClose()
                        return false
                    }
                    else -> return true
                }
            }

            override fun onClose() {
                if (!cancelled.compareAndSet(false, true)) return
                onDebug?.invoke("HTTP proxy stream #${stream.id()} cancelled/closed")
                activeCall?.cancel()
                proxyJob?.cancel()
                releaseBodyBudget()
                onDone()
            }

            private fun releaseBudgetOnly() {
                val reserved = reservedBodyBytes.getAndSet(0)
                if (reserved > 0) {
                    releaseBufferBytes(reserved)
                }
            }

            private fun releaseBodyBudget() {
                requestBody = null
                val body = activeRequestBody
                if (body != null) {
                    // Ownership belongs to ReleasingRequestBody: only release directly if writeTo() has not started;
                    // if writeTo() is in progress, its finally block will drop the buffer and release the budget once it exits.
                    body.releaseIfNotWriting()
                } else {
                    releaseBudgetOnly()
                }
            }

            private fun rejectStream(ctx: ChannelHandlerContext, code: Int, message: String, requestEnded: Boolean) {
                if (rejected) return
                rejected = true
                releaseBodyBudget()
                sendGatewayError(ctx, code, message)
                if (requestEnded) onDone()
            }

            private fun sendPlainStatus(
                ctx: ChannelHandlerContext,
                code: Int,
                text: String,
                meta: String,
                requestEnded: Boolean,
            ) {
                val payload = text.toByteArray(Charsets.UTF_8)
                val headers = DefaultHttp2Headers().apply {
                    status(code.toString())
                    set(CloudflareHeaderCodec.RESPONSE_META_HEADER, meta)
                    if (payload.isNotEmpty()) {
                        set(
                            CloudflareHeaderCodec.RESPONSE_USER_HEADERS,
                            CloudflareHeaderCodec.serializeResponseHeaders(listOf("content-type" to "text/plain; charset=utf-8")),
                        )
                        setInt("content-length", payload.size)
                    } else {
                        setInt("content-length", 0)
                    }
                }
                if (payload.isEmpty()) {
                    ctx.writeAndFlush(DefaultHttp2HeadersFrame(headers, true).stream(stream))
                } else {
                    ctx.write(DefaultHttp2HeadersFrame(headers, false).stream(stream))
                    ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(payload), true).stream(stream))
                }
                if (requestEnded) onDone()
            }

            private fun dispatch(ctx: ChannelHandlerContext) {
                if (started || rejected || cancelled.get()) return
                started = true
                val port = targetPort.takeIf { it in 1..65535 } ?: localPortProvider()
                if (port == null || port !in 1..65535) {
                    releaseBodyBudget()
                    sendGatewayError(ctx, 503, "Local gateway is not running")
                    onDone()
                    return
                }
                val bodyOut = requestBody
                requestBody = null
                val bodyLength = bodyOut?.size() ?: 0
                val allowsBody = method in BODY_METHODS
                if (!allowsBody && bodyLength > 0) {
                    releaseBodyBudget()
                    sendGatewayError(ctx, 400, "Method $method must not include a request body")
                    onDone()
                    return
                }

                val call = try {
                    val baseUrl = resolvedUrl ?: throw IllegalArgumentException("Invalid request URL")
                    val forwardUrl = baseUrl.newBuilder().port(port).build()
                    val contentType = requestHeaders.firstOrNull { it.first.equals("content-type", ignoreCase = true) }?.second
                    val mediaType = contentType?.toMediaTypeOrNull()
                    val reqBuilder = Request.Builder()
                        .url(forwardUrl)
                        .header("Host", "127.0.0.1:$port")
                    if (!tunnelOriginToken.isNullOrEmpty()) {
                        reqBuilder.header(LocalGateway.TUNNEL_ORIGIN_HEADER, tunnelOriginToken)
                    }
                    for ((name, value) in requestHeaders) {
                        reqBuilder.addHeader(name, value)
                    }
                    val okBody: RequestBody? = when {
                        bodyOut != null && bodyLength > 0 -> ReleasingRequestBody(
                            mediaType = mediaType,
                            initialBuffer = bodyOut.rawBuffer(),
                            length = bodyLength,
                            onRelease = {
                                activeRequestBody = null
                                releaseBudgetOnly()
                            },
                        ).also { activeRequestBody = it }
                        allowsBody -> ByteArray(0).toRequestBody(mediaType)
                        else -> null
                    }
                    reqBuilder.method(method, okBody)
                    val dialClient = if (connectTimeoutMs == 10_000L) {
                        localHttp
                    } else {
                        localHttp.newBuilder().connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS).build()
                    }
                    dialClient.newCall(reqBuilder.build())
                } catch (error: IllegalArgumentException) {
                    releaseBodyBudget()
                    sendGatewayError(ctx, 400, error.message ?: "Invalid HTTP request")
                    onDone()
                    return
                } catch (error: Exception) {
                    releaseBodyBudget()
                    sendGatewayError(ctx, 502, error.message ?: "Failed to build loopback request")
                    onDone()
                    return
                }
                activeCall = call

                proxyJob = scope.launch {
                    var headersSent = false
                    try {
                        runInterruptible(Dispatchers.IO) {
                            call.execute().use { response ->
                                // Ensure ReleasingRequestBody drops its byte[] reference before releasing any remaining budget.
                                releaseBodyBudget()
                                if (cancelled.get() || !ctx.channel().isActive) return@use
                                val respHeaderPairs = buildList {
                                    for (i in 0 until response.headers.size) {
                                        add(response.headers.name(i) to response.headers.value(i))
                                    }
                                }
                                val h2RespHeaders = DefaultHttp2Headers().apply {
                                    status(response.code.toString())
                                    set(CloudflareHeaderCodec.RESPONSE_META_HEADER, CloudflareHeaderCodec.RESPONSE_META_ORIGIN)
                                    val serialized = CloudflareHeaderCodec.serializeResponseHeaders(respHeaderPairs)
                                    if (serialized.isNotEmpty()) {
                                        set(CloudflareHeaderCodec.RESPONSE_USER_HEADERS, serialized)
                                    }
                                    response.header("Content-Length")?.let { set("content-length", it) }
                                }
                                val bodyStream = if (method != "HEAD" && response.code != 204 && response.code != 304) {
                                    response.body?.byteStream()
                                } else null
                                headersSent = true
                                val hdrFuture = ctx.writeAndFlush(DefaultHttp2HeadersFrame(h2RespHeaders, bodyStream == null).stream(stream))
                                if (!awaitStreamWrite(ctx, hdrFuture, call)) return@use
                                if (bodyStream == null) return@use

                                val chunk = ByteArray(16 * 1024)
                                while (!cancelled.get() && ctx.channel().isActive) {
                                    val n = bodyStream.read(chunk)
                                    if (n < 0) {
                                        val endFuture = ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.EMPTY_BUFFER, true).stream(stream))
                                        awaitStreamWrite(ctx, endFuture, call)
                                        break
                                    }
                                    if (n == 0) continue
                                    val slice = Unpooled.copiedBuffer(chunk, 0, n)
                                    // Awaiting each DATA frame's ChannelFuture enforces per-stream HTTP/2 remote flow control.
                                    val writeFuture = ctx.writeAndFlush(DefaultHttp2DataFrame(slice, false).stream(stream))
                                    if (!awaitStreamWrite(ctx, writeFuture, call)) break
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        call.cancel()
                    } catch (error: Exception) {
                        if (!cancelled.get() && ctx.channel().isActive) {
                            if (headersSent) {
                                ctx.writeAndFlush(DefaultHttp2ResetFrame(Http2Error.INTERNAL_ERROR).stream(stream))
                            } else {
                                sendGatewayError(ctx, 502, error.message ?: "Bad Gateway")
                            }
                        }
                    } finally {
                        releaseBodyBudget()
                        onDone()
                    }
                }
            }

            private fun awaitStreamWrite(ctx: ChannelHandlerContext, future: ChannelFuture, call: Call): Boolean {
                val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(responseBackpressureTimeoutMs)
                while (!future.isDone) {
                    if (cancelled.get() || !ctx.channel().isActive) {
                        call.cancel()
                        return false
                    }
                    if (System.nanoTime() >= deadlineNanos) {
                        logs?.log("Tunnel", "隧道响应写入超时，已取消当前请求", LogLevel.WARN)
                        call.cancel()
                        ctx.writeAndFlush(DefaultHttp2ResetFrame(Http2Error.CANCEL).stream(stream))
                        return false
                    }
                    future.await(250, TimeUnit.MILLISECONDS)
                }
                if (!future.isSuccess) {
                    call.cancel()
                    return false
                }
                return true
            }

            private fun sendGatewayError(ctx: ChannelHandlerContext, code: Int, message: String) {
                val payload = """{"error":{"message":${value(message)},"type":"api_error"}}""".toByteArray(Charsets.UTF_8)
                val userHeaders = mutableListOf("content-type" to "application/json; charset=utf-8")
                val origin = requestHeaders.firstOrNull { it.first.equals("origin", ignoreCase = true) }?.second?.trim()
                if (!origin.isNullOrEmpty() && isValidCorsOrigin(origin)) {
                    userHeaders.add("access-control-allow-origin" to origin)
                    userHeaders.add("vary" to "Origin")
                }
                val headers = DefaultHttp2Headers().apply {
                    status(code.toString())
                    set(CloudflareHeaderCodec.RESPONSE_META_HEADER, CloudflareHeaderCodec.RESPONSE_META_CFD)
                    set(
                        CloudflareHeaderCodec.RESPONSE_USER_HEADERS,
                        CloudflareHeaderCodec.serializeResponseHeaders(userHeaders),
                    )
                    setInt("content-length", payload.size)
                }
                ctx.write(DefaultHttp2HeadersFrame(headers, false).stream(stream))
                ctx.writeAndFlush(DefaultHttp2DataFrame(Unpooled.wrappedBuffer(payload), true).stream(stream))
            }
        }
    }

    internal fun currentIngressConfig(): CloudflareIngressConfig? = synchronized(configLock) { appliedIngress }

    internal fun applyRemoteConfig(rawJson: String, generation: Long? = null): String {
        val root = runCatching { parseJson(rawJson) as? JsonObject }.getOrNull()
        var updated = false
        val reply = synchronized(configLock) {
            if (generation != null && desiredGeneration.get() != generation) {
                return@synchronized """{"lastAppliedVersion":$appliedVersion,"err":"Tunnel session superseded"}"""
            }
            if (root == null) {
                val msg = "Invalid configuration JSON"
                logs?.log("Tunnel", "已拒绝无效的 Cloudflare 路由配置：$msg", LogLevel.WARN)
                return@synchronized """{"lastAppliedVersion":$appliedVersion,"err":${value(msg)}}"""
            }
            val incomingVersion = root["version"].integer ?: 0
            if (appliedVersion >= incomingVersion) {
                return@synchronized """{"lastAppliedVersion":$appliedVersion}"""
            }
            val parsed = try {
                CloudflareIngressConfig.parse(rawJson)
            } catch (error: IllegalArgumentException) {
                val msg = error.message ?: "Unsupported ingress configuration"
                logs?.log("Tunnel", "已拒绝不支持的 Cloudflare 路由配置（v$incomingVersion）：$msg", LogLevel.WARN)
                return@synchronized """{"lastAppliedVersion":$appliedVersion,"err":${value(msg)}}"""
            }
            appliedVersion = incomingVersion
            appliedIngress = parsed
            updated = true
            val hostnames = parsed.forwardHostnames
            if (hostnames.isNotEmpty()) {
                logs?.log("Tunnel", "已应用 Cloudflare 路由配置（v$incomingVersion）：${hostnames.joinToString(", ")}")
            } else {
                logs?.log("Tunnel", "已应用 Cloudflare 路由配置（v$incomingVersion），当前无已发布公网域名")
            }
            """{"lastAppliedVersion":$appliedVersion}"""
        }
        if (updated) {
            publishAggregatedStatus(generation)
        }
        return reply
    }

    companion object {
        const val MIN_CONNECTIONS = 1
        const val MAX_CONNECTIONS = 4
        private const val INITIAL_STREAM_WINDOW_SIZE = 262_144
        private const val MAX_REQUEST_HEADER_BYTES = 64 * 1024
        private val BODY_METHODS = setOf("POST", "PUT", "PATCH", "DELETE")
        private val ipv4LiteralRegex = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

        internal fun effectiveConnectionCount(
            requested: Int,
            endpoints: List<TunnelEdgeEndpoint>,
        ): Int {
            val clamped = requested.coerceIn(MIN_CONNECTIONS, MAX_CONNECTIONS)
            val distinct = endpoints.flatMapTo(HashSet()) { ep -> ep.addresses.mapNotNull { it.hostAddress } }
            if (distinct.isEmpty()) return clamped
            return minOf(clamped, distinct.size).coerceAtLeast(MIN_CONNECTIONS)
        }

        internal fun isDuplicateConnectionCause(cause: String): Boolean {
            val lower = cause.lowercase(Locale.ROOT)
            return "edupconn" in lower || "duplicate connection" in lower || "already connected" in lower
        }

        internal fun selectEdgeAddress(
            candidates: List<InetAddress>,
            startIndex: Int,
            inUseAddresses: Set<String>,
            excludedAddresses: Set<String>,
            fallbackCandidates: List<InetAddress> = emptyList(),
        ): InetAddress? {
            fun pick(pool: List<InetAddress>, allowExcluded: Boolean): InetAddress? {
                if (pool.isEmpty()) return null
                val base = Math.floorMod(startIndex, pool.size)
                for (offset in pool.indices) {
                    val candidate = pool[(base + offset) % pool.size]
                    val hostAddr = candidate.hostAddress
                    if (hostAddr !in inUseAddresses && (allowExcluded || hostAddr !in excludedAddresses)) {
                        return candidate
                    }
                }
                return null
            }

            pick(candidates, allowExcluded = false)?.let { return it }
            pick(fallbackCandidates, allowExcluded = false)?.let { return it }
            pick(candidates, allowExcluded = true)?.let { return it }
            pick(fallbackCandidates, allowExcluded = true)?.let { return it }
            val fallback = candidates.ifEmpty { fallbackCandidates }
            if (fallback.isEmpty()) return null
            return fallback[Math.floorMod(startIndex, fallback.size)]
        }

        internal fun selectEndpointAndIpIndex(
            endpoints: List<TunnelEdgeEndpoint>,
            connIndex: Int,
            attempt: Int,
            hostAttempts: MutableMap<String, Int>,
        ): Pair<TunnelEdgeEndpoint, Int> {
            val endpoint = endpoints[(connIndex + attempt) % endpoints.size]
            val hostTry = hostAttempts[endpoint.host] ?: 0
            hostAttempts[endpoint.host] = hostTry + 1
            return endpoint to (connIndex + hostTry)
        }

        internal fun aggregateSlotStates(
            slots: Map<Int, SlotState>,
            targetConnections: Int,
            hostnames: List<String>,
        ): CloudflareTunnelStatus {
            if (targetConnections <= 0 || slots.isEmpty()) {
                return CloudflareTunnelStatus(phase = CloudflareTunnelPhase.STOPPED)
            }
            val ordered = (0 until targetConnections).mapNotNull { slots[it] }
            if (ordered.isEmpty()) {
                return CloudflareTunnelStatus(phase = CloudflareTunnelPhase.STOPPED)
            }
            val connected = ordered.filter { it.phase == CloudflareTunnelPhase.CONNECTED }
            if (connected.isNotEmpty()) {
                val locations = connected.mapNotNull { it.location.takeIf(String::isNotBlank) }.distinct().joinToString(", ")
                val earliest = connected.mapNotNull { it.connectedSinceMs }.minOrNull()
                return CloudflareTunnelStatus(
                    phase = CloudflareTunnelPhase.CONNECTED,
                    location = locations,
                    hostnames = hostnames,
                    connectionId = connected.first().connectionId,
                    error = null,
                    connectedSinceMs = earliest,
                    activeConnections = connected.size,
                    targetConnections = targetConnections,
                )
            }
            if (ordered.all { it.phase == CloudflareTunnelPhase.FAILED }) {
                return CloudflareTunnelStatus(
                    phase = CloudflareTunnelPhase.FAILED,
                    hostnames = hostnames,
                    error = ordered.firstNotNullOfOrNull { it.error },
                    activeConnections = 0,
                    targetConnections = targetConnections,
                )
            }
            if (ordered.any { it.phase == CloudflareTunnelPhase.RECONNECTING }) {
                return CloudflareTunnelStatus(
                    phase = CloudflareTunnelPhase.RECONNECTING,
                    hostnames = hostnames,
                    error = ordered.firstNotNullOfOrNull { it.error },
                    activeConnections = 0,
                    targetConnections = targetConnections,
                )
            }
            return CloudflareTunnelStatus(
                phase = CloudflareTunnelPhase.CONNECTING,
                hostnames = hostnames,
                activeConnections = 0,
                targetConnections = targetConnections,
            )
        }

        internal fun orderAddressesPreferringIpv4(addresses: List<InetAddress>): List<InetAddress> {
            val v4 = addresses.filterIsInstance<Inet4Address>()
            val v6 = addresses.filterIsInstance<Inet6Address>()
            val other = addresses.filter { it !is Inet4Address && it !is Inet6Address }
            return (v4 + v6 + other).distinct()
        }

        private fun isValidCorsOrigin(origin: String): Boolean {
            if (origin == "null") return true
            val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return false
            return uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.userInfo == null && uri.path.isNullOrEmpty() && uri.query == null && uri.fragment == null
        }

        internal fun isAuthorizedTunnelRequest(
            method: String,
            rawPath: String,
            headers: List<Pair<String, String>>,
            expectedApiKey: String,
        ): Boolean {
            if (method.equals("OPTIONS", ignoreCase = true)) return true
            val normalizedExpected = LocalApiKey.normalize(expectedApiKey)
            if (!LocalApiKey.valid(normalizedExpected)) return false
            for ((name, value) in headers) {
                when {
                    name.equals("authorization", ignoreCase = true) && value.startsWith("Bearer ", ignoreCase = true) ->
                        if (LocalApiKey.matches(normalizedExpected, value.substring(7))) return true
                    name.equals("x-api-key", ignoreCase = true) ->
                        if (LocalApiKey.matches(normalizedExpected, value)) return true
                    name.equals("x-goog-api-key", ignoreCase = true) ->
                        if (LocalApiKey.matches(normalizedExpected, value)) return true
                }
            }
            val query = rawPath.substringAfter('?', "").substringBefore('#')
            if (query.isNotEmpty()) {
                for (part in query.split('&')) {
                    if (part.isEmpty()) continue
                    val eq = part.indexOf('=')
                    if (eq <= 0) continue
                    val keyName = decodeQueryComponent(part.substring(0, eq))
                    if (keyName == "key") {
                        val keyVal = decodeQueryComponent(part.substring(eq + 1))
                        if (LocalApiKey.matches(normalizedExpected, keyVal)) return true
                    }
                }
            }
            return false
        }

        private fun decodeQueryComponent(raw: String): String =
            runCatching { URLDecoder.decode(raw, Charsets.UTF_8.name()) }.getOrDefault(raw)
    }
}
