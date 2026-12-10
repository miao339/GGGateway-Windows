@file:OptIn(io.ktor.utils.io.InternalAPI::class)

package com.gggateway.gateway

import io.ktor.events.Events
import io.ktor.http.HttpHeaders
import io.ktor.http.cio.Request
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.isClosed
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.sockets.port
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationEnvironment
import io.ktor.server.application.ApplicationStopPreparing
import io.ktor.server.application.ServerReady
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.cio.backend.ServerRequestScope
import io.ktor.server.cio.backend.startServerConnectionPipeline
import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.server.engine.BaseApplicationCall
import io.ktor.server.engine.BaseApplicationEngine
import io.ktor.server.engine.handleFailure
import io.ktor.server.engine.withPort
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelinePhase
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.nio.channels.ClosedSelectorException
import kotlin.time.Duration.Companion.seconds

internal val ClientSocketReadJob = AttributeKey<Job>("ClientSocketReadJob")

internal object GatewayCio : ApplicationEngineFactory<GatewayCioEngine, CIOApplicationEngine.Configuration> {
    override fun configuration(configure: CIOApplicationEngine.Configuration.() -> Unit) =
        CIOApplicationEngine.Configuration().apply(configure)

    override fun create(
        environment: ApplicationEnvironment,
        monitor: Events,
        developmentMode: Boolean,
        configuration: CIOApplicationEngine.Configuration,
        applicationProvider: () -> Application,
    ) = GatewayCioEngine(environment, monitor, developmentMode, configuration, applicationProvider)
}

/** Wires the accepted socket's read job into calls while using the pinned CIO HTTP pipeline. */
internal class GatewayCioEngine(
    environment: ApplicationEnvironment,
    monitor: Events,
    developmentMode: Boolean,
    private val configuration: CIOApplicationEngine.Configuration,
    private val applicationProvider: () -> Application,
) : BaseApplicationEngine(environment, monitor, developmentMode) {
    private val selector = SelectorManager(Dispatchers.IO)
    private val connections = SupervisorJob()
    private var listener: ServerSocket? = null
    private var accepting: Job? = null

    override fun start(wait: Boolean): GatewayCioEngine = runBlocking {
        try {
            val scope = CoroutineScope(applicationProvider().parentCoroutineContext + Dispatchers.IO + connections)
            val connector = configuration.connectors.single()
            val socket = aSocket(selector).tcp().bind(connector.host, connector.port) {
                reuseAddress = configuration.reuseAddress
            }
            listener = socket
            val acceptJob = scope.launch {
                while (isActive) {
                    val client = try {
                        socket.accept()
                    } catch (_: ClosedSelectorException) {
                        break
                    } catch (error: IOException) {
                        if (!isActive || socket.isClosed) break
                        environment.log.trace("Failed to accept connection", error)
                        continue
                    }
                    scope.serve(client)
                }
            }
            accepting = acceptJob
            resolvedConnectorsDeferred.complete(listOf(connector.withPort(socket.port)))
            monitor.raise(ServerReady, environment)
            if (wait) acceptJob.join()
            this@GatewayCioEngine
        } catch (error: Throwable) {
            accepting?.cancel()
            listener?.close()
            connections.cancel()
            runCatching { selector.close() }
            throw error
        }
    }

    override fun stop(gracePeriodMillis: Long, timeoutMillis: Long) {
        accepting?.cancel()
        listener?.close()
        connections.complete()
        val grace = gracePeriodMillis.coerceIn(0, timeoutMillis.coerceAtLeast(0))
        runBlocking {
            try {
                withTimeoutOrNull(grace) { connections.join() }
                connections.cancel()
                withTimeoutOrNull(timeoutMillis - grace) { connections.join() }
            } finally {
                selector.close()
            }
        }
        monitor.raise(ApplicationStopPreparing, environment)
    }

    private fun CoroutineScope.serve(socket: Socket) {
        try {
            val input = ByteChannel(autoFlush = false)
            val reader = socket.attachForReading(input).job
            val transport = CioRequestBridge.connection(socket, input, socket.openWriteChannel())
            val connection = startServerConnectionPipeline(transport, configuration.connectionIdleTimeoutSeconds.seconds) { request ->
                handleRequest(request, reader)
            }
            connection.invokeOnCompletion { socket.close() }
        } catch (error: Throwable) {
            socket.close()
            throw error
        }
    }

    private suspend fun ServerRequestScope.handleRequest(request: Request, reader: Job) = withContext(Dispatchers.IO) {
        val call = CioRequestBridge.call(applicationProvider(), request, this@handleRequest, Dispatchers.IO, coroutineContext)
        call.attributes.put(ClientSocketReadJob, reader)
        try {
            sendContinueOnReceive(call, output)
            pipeline.execute(call, Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            handleFailure(call, error)
        } finally {
            CioRequestBridge.release(call)
        }
    }

    private fun sendContinueOnReceive(call: BaseApplicationCall, output: ByteWriteChannel) {
        val headers = call.request.headers
        val hasBody = headers[HttpHeaders.TransferEncoding] != null ||
            (headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0) > 0
        if (!hasBody || call.request.local.version != "HTTP/1.1" || !headers[HttpHeaders.Expect].equals("100-continue", true)) return

        val phase = PipelinePhase("ExpectContinue")
        call.request.pipeline.insertPhaseBefore(ApplicationReceivePipeline.Before, phase)
        call.request.pipeline.intercept(phase) {
            output.writeStringUtf8("HTTP/1.1 100 Continue\r\n\r\n")
            output.flush()
        }
    }
}
