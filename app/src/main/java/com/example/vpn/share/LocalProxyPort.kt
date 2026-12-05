package com.example.vpn.share

import com.example.data.model.AppSettings
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The user-set port of proxy mode's local SOCKS5 entrance ([LoopbackSocksProxy], always on 127.0.0.1 and always
 * password-protected). [AUTO] keeps the old behaviour: a free port each start. The engines behind the entrance
 * (Xray, sing-box, Psiphon, Tor, Aether, DNS tunnels...) keep their own random loopback ports and credentials.
 */
object LocalProxyPort {
    const val AUTO = 0
    const val MIN = 1024
    const val MAX = 65535
    /** The port v2rayN, PattN and most clients use; shown as the example. */
    const val SUGGESTED = 10808

    /** Xray's metrics listener ([com.example.xray.XrayEngine]); keep in sync. */
    private const val XRAY_METRICS_PORT = 49227

    enum class Problem { OUT_OF_RANGE, RESERVED, IN_USE }

    /** Fixed ports the app itself listens on, which the entrance must not take. */
    fun reserved(settings: AppSettings): Set<Int> =
        setOf(settings.hotspotSharePort, settings.hotspotSharePort + 1, XRAY_METRICS_PORT)

    /** Blank = [AUTO]; digits only, else null. */
    fun parse(text: String): Int? {
        val t = text.trim()
        if (t.isEmpty()) return AUTO
        if (t.length > 5 || t.any { !it.isDigit() }) return null
        return t.toInt()
    }

    /** What is wrong with [port] as a setting (no socket is opened); null when it can be saved. */
    fun problem(port: Int, settings: AppSettings): Problem? = when {
        port == AUTO -> null
        port !in MIN..MAX -> Problem.OUT_OF_RANGE
        port in reserved(settings) -> Problem.RESERVED
        else -> null
    }

    /** Opens the entrance's listener on [port] ([AUTO] = any free port) on loopback only. */
    fun bind(port: Int): ServerSocket = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"))
}
