package com.gggateway.windows

import com.gggateway.windows.runtime.WINDOWS_GATEWAY_PORT
import com.gggateway.windows.runtime.WindowsManagementHooks
import com.gggateway.windows.runtime.WindowsRuntime
import com.gggateway.windows.runtime.WindowsRuntimeBinding
import com.gggateway.windows.runtime.windowsGatewayHome
import com.gggateway.windows.runtime.PortableSwap
import com.gggateway.windows.runtime.PortableUpdates
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.awt.Desktop
import java.net.URI
import java.nio.file.Path

internal enum class CandidateMode { CHECK, SERVE, PRODUCTION, OPEN_BROWSER, DATA_DIR }

/** Parse before loading preferences. Start.bat consumes --no-browser and passes only --serve. */
internal fun candidateMode(args: Array<String>): CandidateMode = when {
    args.isEmpty() || args.contentEquals(arrayOf("--check")) -> CandidateMode.CHECK
    args.contentEquals(arrayOf("--serve")) -> CandidateMode.SERVE
    args.contentEquals(arrayOf("--serve", "--production")) -> CandidateMode.PRODUCTION
    args.contentEquals(arrayOf("--serve", "--open-browser")) -> CandidateMode.OPEN_BROWSER
    args.size == 3 && args[0] == "--serve" && args[1] == "--data-dir" -> CandidateMode.DATA_DIR
    else -> throw IllegalArgumentException("Use --check or --serve [--production | --open-browser | --data-dir PATH]")
}

internal fun announceGateway(
    port: Int,
    mode: CandidateMode,
    browse: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
    output: (String) -> Unit = ::println,
) {
    val url = URI.create("http://127.0.0.1:$port/")
    output("GGGateway Windows: $url")
    if (mode != CandidateMode.OPEN_BROWSER) return
    try {
        browse(url)
    } catch (_: Exception) {
        // A missing browser or a headless desktop must not stop a healthy gateway.
        output("请在浏览器打开 $url")
    }
}

/** --check never loads preferences. --production adopts the standard port and installed signer. */
fun main(args: Array<String>) {
    require(Runtime.version().feature() >= 17) { "Java 17 or newer is required" }
    val mode = candidateMode(args)
    if (mode == CandidateMode.CHECK) {
        println("GGGateway Windows: offline entry check")
        println("upstream=d057b32eb87d740a045237dd8344ddee93be9a20")
        println("account-loading=disabled; model-generation=disabled; service-listener=disabled")
        return
    }
    val production = mode == CandidateMode.PRODUCTION
    val home = windowsGatewayHome()
    val root = if (mode == CandidateMode.DATA_DIR) Path.of(args[2]) else home.resolve("data")
    val binding = if (production) WindowsRuntimeBinding(WINDOWS_GATEWAY_PORT, home.resolve("bin/waa-signer.exe")) else null
    val switching = CompletableDeferred<Unit>()
    val portable = home.takeIf { mode == CandidateMode.SERVE || mode == CandidateMode.OPEN_BROWSER }
    runBlocking {
        val runtime = WindowsRuntime(root)
        val shutdown = Thread({ runBlocking { runtime.close() } }, "gggateway-candidate-shutdown")
        java.lang.Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            runtime.start(
                WindowsManagementHooks(runtime, root, portable) { switching.complete(Unit) }, binding, automaticAccountMaintenance = true,
                portableHome = portable,
            )
            val updated = System.getProperty("gggateway.updated")
            if (portable != null && updated in setOf("yes", "rollback") &&
                PortableUpdates.portableHome(portable, runtime.config.port) != null) {
                runCatching { PortableSwap(portable).finish(updated == "rollback") }
                    .onFailure { System.err.println("请保留 .gggateway-update，更新记录未能完全整理。") }
            }
            announceGateway(runtime.config.port, mode)
            switching.await()
        } finally {
            runtime.close()
            runCatching { java.lang.Runtime.getRuntime().removeShutdownHook(shutdown) }
        }
    }
    // The stable portable launcher, not an HTTP request parameter, selects the installer.
    if (switching.isCompleted) kotlin.system.exitProcess(73)
}
