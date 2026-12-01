package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.net.LanAddress
import com.drfxai.maximus.core.net.TrafficFormat
import com.drfxai.maximus.core.singbox.StatsApi
import com.drfxai.maximus.desktop.win.Elevation
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URI

/** The Mobile/LAN Gateway's address as LAN devices see it. */
object LanGateway {
    /** Previews set maximus.preview.lanAddress to a documentation address so no real LAN address is ever rendered. */
    fun address(): String? = System.getProperty("maximus.preview.lanAddress") ?: runCatching {
        val list = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { ni -> ni.inetAddresses.toList().map { (ni.displayName ?: ni.name) to it } }
        LanAddress.pick(list)
    }.getOrNull()
}

/** A Windows Firewall rule letting private-network devices reach the gateway port; removed on disconnect. */
class GatewayFirewall(private val run: (List<String>) -> Pair<Int, String> = Elevation::run) {
    @Volatile private var port: Int? = null
    companion object { const val RULE = "MAXIMUS VPN LAN Gateway" }

    fun openCommand(p: Int) = listOf("netsh", "advfirewall", "firewall", "add", "rule", "name=$RULE", "dir=in", "action=allow",
        "protocol=TCP", "localport=$p", "profile=private")
    fun closeCommand() = listOf("netsh", "advfirewall", "firewall", "delete", "rule", "name=$RULE")

    fun open(p: Int) { close(); runCatching { run(openCommand(p)) }; port = p }
    fun close() { if (port != null) runCatching { run(closeCommand()) }; port = null }
}

/** Live totals from sing-box's Clash API (/connections). */
object StatsReader {
    fun totals(api: StatsApi, timeoutMs: Int = 1500): Pair<Long, Long>? = runCatching {
        val c = URI("http://127.0.0.1:${api.port}/connections").toURL().openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        c.setRequestProperty("Authorization", "Bearer ${api.secret}")
        c.inputStream.use { TrafficFormat.parseTotals(it.readNBytes(256 * 1024).toString(Charsets.UTF_8)) }
    }.getOrNull()
}

/** The Windows DNS client cache. */
object WindowsDns {
    fun flushCommand() = listOf("ipconfig", "/flushdns")

    /** Best effort; a no-op off Windows. */
    fun flush() {
        if (!com.drfxai.maximus.desktop.AppPaths.isWindows) return
        runCatching {
            val p = ProcessBuilder(flushCommand()).redirectErrorStream(true).start()
            p.inputStream.readBytes()
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        }
    }
}
