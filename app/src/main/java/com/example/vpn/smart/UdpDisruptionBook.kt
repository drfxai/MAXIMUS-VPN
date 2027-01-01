package com.example.vpn.smart

import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime evidence that UDP abroad is disrupted on a network (2027-01-01, Iranian UDP disruption since 2026-12-31):
 * a UDP carrier (WireGuard, MASQUE over HTTP/3, WARP-in-WARP, Snowflake's WebRTC) reached its connect deadline without
 * traffic here. [DISRUPTED_AFTER] such failures within [HOLD_MS] put the network in [SmartTiers.Tier.UDP_DISRUPTED] for
 * the rest of the hold, so the next Smart Connect goes to TCP transports at once instead of paying every UDP window
 * again. A UDP carrier that carries traffic here clears it ([recordWorked]).
 *
 * In memory only (a new network or an app restart measures again); keyed by the salted network key, never a name.
 */
object UdpDisruptionBook {
    const val HOLD_MS = 30 * 60_000L
    const val DISRUPTED_AFTER = 1

    private data class Entry(val failures: List<Long>)

    private val book = ConcurrentHashMap<String, Entry>()

    fun recordNoTraffic(network: String?, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank()) return
        book.compute(network) { _, old -> Entry((old?.failures.orEmpty() + now).filter { now - it in 0 until HOLD_MS }.takeLast(8)) }
    }

    fun recordWorked(network: String?) {
        if (!network.isNullOrBlank()) book.remove(network)
    }

    fun disrupted(network: String?, now: Long = System.currentTimeMillis()): Boolean {
        if (network.isNullOrBlank()) return false
        val e = book[network] ?: return false
        return e.failures.count { now - it in 0 until HOLD_MS } >= DISRUPTED_AFTER
    }

    /** Whether [builtinId] is a config-free method whose data rides UDP ([SmartTiers.UDP_CARRIERS]). Pure. */
    fun isUdpCarrier(builtinId: String?): Boolean = builtinId != null && builtinId in SmartTiers.UDP_CARRIERS

    internal fun clear() = book.clear()
}
