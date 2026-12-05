package com.drfxai.maximus.core.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Windows System Proxy mode's local port (the loopback mixed SOCKS5/HTTP inbound Windows' proxy settings point at).
 * [AUTO] keeps the old behaviour: a free port each Connect. A user-set port (for example 10808, the port v2rayN-style
 * apps use) stays on 127.0.0.1; it must not be the LAN Gateway's port while the gateway is on.
 */
object LocalProxyPort {
    const val AUTO = 0
    const val MIN = 1024
    const val MAX = 65535
    const val SUGGESTED = 10808

    enum class Problem { OUT_OF_RANGE, GATEWAY, IN_USE }

    /** Blank = [AUTO]; digits only (at most five), else null. */
    fun parse(text: String): Int? {
        val t = text.trim()
        if (t.isEmpty()) return AUTO
        if (t.length > 5 || t.any { !it.isDigit() }) return null
        return t.toInt()
    }

    /** What is wrong with [port] as a setting (no socket is opened); null when it can be used. */
    fun problem(port: Int, gatewayPort: Int?): Problem? = when {
        port == AUTO -> null
        port !in MIN..MAX -> Problem.OUT_OF_RANGE
        gatewayPort != null && port == gatewayPort -> Problem.GATEWAY
        else -> null
    }

    /**
     * True when nothing answers on 127.0.0.1:[port] and the port can be bound there now. The connect check comes first
     * because Windows lets a loopback bind succeed beside another program's wildcard listener on the same port.
     */
    fun bindable(port: Int): Boolean {
        if (port !in 1..65535) return false
        val loopback = InetAddress.getByName("127.0.0.1")
        val answers = runCatching { Socket().use { it.connect(InetSocketAddress(loopback, port), 300) } }.isSuccess
        if (answers) return false
        return runCatching { ServerSocket(port, 1, loopback).close() }.isSuccess
    }
}
