package com.gggateway.windows.runtime

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * 出站代理的三种模式。国内用户连 Google 的方式各不相同，必须都覆盖：
 *
 * - [AUTO]（默认）：先读 Windows 系统代理，没有就直接连。
 *   这样 Clash / v2rayN 开了「系统代理」的用户开箱即用；
 *   开了 TUN 的用户系统代理通常为空，于是走直连，TUN 在网卡层接管，同样能通。
 * - [DIRECT]：永远直连。给不想被系统代理打扰、或 TUN 用户手动钉死的场景。
 * - [MANUAL]：只用配置里填的地址，忽略系统代理。
 *
 * 为什么不能只依赖 `java.net.useSystemProxies`：那需要启动参数开启，
 * 且只认 Java 自己的属性；下面直接读注册表，才是 Clash「系统代理」开关真正写的地方。
 */
internal enum class ProxyMode { AUTO, DIRECT, MANUAL }

internal data class ResolvedProxy(
    val proxy: Proxy?,
    /** 给日志和诊断用的说明；不含任何凭据。 */
    val description: String,
) {
    val isDirect: Boolean get() = proxy == null || proxy.type() == Proxy.Type.DIRECT
}

/**
 * 解析出站代理。
 *
 * @param mode 配置的模式
 * @param manualUrl 手动模式下的代理地址（`http://host:port`）
 * @param systemProxyProbe 读取系统代理的回调，返回 null 表示未启用；
 *   单独抽出来是为了让自动模式在没有注册表的平台（以及测试）上退化为直连。
 */
internal fun resolveOutboundProxy(
    mode: ProxyMode,
    manualUrl: String,
    systemProxyProbe: () -> String? = ::readWindowsSystemProxy,
): ResolvedProxy {
    if (mode == ProxyMode.DIRECT) return ResolvedProxy(null, "直连")

    if (mode == ProxyMode.MANUAL) {
        val uri = runCatching { URI(manualUrl) }.getOrNull()
            ?: return ResolvedProxy(null, "手动模式未配置代理，回退直连")
        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: return ResolvedProxy(null, "手动模式地址缺少主机，回退直连")
        val port = if (uri.port in 1..65_535) uri.port else 8080
        return ResolvedProxy(
            Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)),
            "手动模式 http://$host:$port",
        )
    }

    // AUTO：系统代理优先，读不到就直连（TUN 用户在网卡层已经接管，无需再设代理）。
    val system = systemProxyProbe()?.trim()?.takeIf { it.isNotEmpty() }
        ?: return ResolvedProxy(null, "直连（未检测到系统代理；使用 TUN 时这是预期行为）")

    val uri = runCatching { URI(if (system.contains("://")) system else "http://$system") }.getOrNull()
        ?: return ResolvedProxy(null, "系统代理格式无法解析，回退直连")
    val host = uri.host?.takeIf { it.isNotBlank() }
        ?: return ResolvedProxy(null, "系统代理缺少主机，回退直连")
    val port = if (uri.port in 1..65_535) uri.port else 8080
    return ResolvedProxy(
        Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)),
        "系统代理 http://$host:$port",
    )
}

/**
 * 读取 Windows 的「系统代理」开关（Clash / v2rayN 的「系统代理」就写这里）。
 *
 * 只在显式开启代理时返回地址。PAC（AutoConfigURL）不在支持范围：解析 PAC 需要执行脚本，
 * 这里不做；PAC 用户请改用 TUN 或手动模式。
 */
internal fun readWindowsSystemProxy(): String? {
    if (!System.getProperty("os.name", "").lowercase().contains("win")) return null
    return runCatching {
        val process = ProcessBuilder(
            "reg", "query",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings",
            "/v", "ProxyEnable",
        ).redirectErrorStream(true).start()
        val enabled = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor()
        if (!enabled.contains("0x1")) return@runCatching null

        val serverProcess = ProcessBuilder(
            "reg", "query",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings",
            "/v", "ProxyServer",
        ).redirectErrorStream(true).start()
        val server = serverProcess.inputStream.bufferedReader().use { it.readText() }
        serverProcess.waitFor()
        // 形如 "    ProxyServer    REG_SZ    127.0.0.1:7897"
        Regex("""ProxyServer\s+REG_SZ\s+(\S+)""").find(server)?.groupValues?.get(1)
    }.getOrNull()
}

/** OkHttp 的 ProxySelector：同时覆盖 http 与 https，避免只代理其中一种。 */
internal class FixedProxySelector(private val proxy: Proxy?) : ProxySelector() {
    override fun select(uri: URI): List<Proxy> =
        listOf(proxy ?: Proxy.NO_PROXY)

    override fun connectFailed(uri: URI, sa: java.net.SocketAddress, ioe: java.io.IOException) = Unit
}
