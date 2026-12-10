package com.gggateway.windows

import com.gggateway.windows.runtime.WINDOWS_GATEWAY_PORT
import com.gggateway.windows.runtime.WindowsManagementHooks
import com.gggateway.windows.runtime.WindowsRuntime
import com.gggateway.windows.runtime.WindowsRuntimeBinding
import com.gggateway.windows.runtime.windowsGatewayHome
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import java.awt.Desktop
import java.net.URI
import java.nio.file.Path

/** --check never loads preferences. --production adopts the standard port and installed signer. */
fun main(args: Array<String>) {
    require(Runtime.version().feature() >= 17) { "Java 17 or newer is required" }
    if (args.isEmpty() || args.contentEquals(arrayOf("--check"))) {
        println("GGGateway Windows: offline entry check")
        println("upstream=d057b32eb87d740a045237dd8344ddee93be9a20")
        println("account-loading=disabled; model-generation=disabled; service-listener=disabled")
        return
    }
    val production = args.contentEquals(arrayOf("--serve", "--production"))
    val openBrowser = args.contentEquals(arrayOf("--serve", "--open-browser"))
    require(args.first() == "--serve" && (args.size == 1 || production || openBrowser || args.size == 3 && args[1] == "--data-dir")) {
        "Use --check or --serve [--production | --open-browser | --data-dir PATH]"
    }
    val home = windowsGatewayHome()
    val root = if (args.size == 3) Path.of(args[2]) else home.resolve("data")
    val binding = if (production) WindowsRuntimeBinding(WINDOWS_GATEWAY_PORT, home.resolve("bin/waa-signer.exe")) else null
    runBlocking {
        val runtime = WindowsRuntime(root)
        val shutdown = Thread({ runBlocking { runtime.close() } }, "gggateway-candidate-shutdown")
        java.lang.Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            runtime.start(WindowsManagementHooks(runtime, root), binding, automaticAccountMaintenance = true)
            val url = URI.create("http://127.0.0.1:${runtime.config.port}/")
            println("GGGateway Windows: $url")
            if (openBrowser) {
                try {
                    Desktop.getDesktop().browse(url)
                } catch (_: Exception) {
                    println("请在浏览器打开 $url")
                }
            }
            awaitCancellation()
        } finally {
            runtime.close()
            runCatching { java.lang.Runtime.getRuntime().removeShutdownHook(shutdown) }
        }
    }
}
