package com.example.vpn.autopilot

/**
 * Per-network answers for server host names, resolved ahead of need (MAXIMUS Autopilot, P0 item 1).
 *
 * Build 221: 25 to 31 candidates were dropped with "address not resolved" because each was resolved one after another
 * inside a 6 s window (system DNS then DoH per host), and a failover gave up after "0 checked in 5006 ms" for the same
 * reason. Here every host of the pool is resolved in parallel when a connect starts and again after a verified connect
 * (so a failover or a rotation finds its answers ready), and the resolve path asks this cache first.
 *
 * An entry is the address one ladder step (system DNS or DoH) gave for a host on a network; it is fresh for
 * [FRESH_MS]. In memory only (the verified, persistent cache is [com.example.vpn.netaware.ResolvedAddressBook]); never
 * logged. Thread-safe. [clock] is virtual time in tests.
 */
class HostPrefetch(private val clock: () -> Long = System::currentTimeMillis) {
    data class Hit(val address: String, val step: com.example.vpn.netaware.ResolveLadder.Step, val at: Long)

    private val entries = LinkedHashMap<String, Hit>()

    @Synchronized
    fun put(network: String, host: String, address: String, step: com.example.vpn.netaware.ResolveLadder.Step) {
        if (network.isBlank() || host.isBlank() || address.isBlank()) return
        val k = key(network, host)
        entries.remove(k)
        entries[k] = Hit(address.trim(), step, clock())
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    /** The answer for [host] on [network] while younger than [maxAgeMs]; null otherwise. */
    @Synchronized
    fun fresh(network: String, host: String, maxAgeMs: Long = FRESH_MS): Hit? {
        val hit = entries[key(network, host)] ?: return null
        return hit.takeIf { clock() - it.at in 0 until maxAgeMs }
    }

    /** Forgets [host] on [network] (its address failed a real request). */
    @Synchronized
    fun drop(network: String, host: String) { entries.remove(key(network, host)) }

    @Synchronized
    fun clear() = entries.clear()

    companion object {
        const val FRESH_MS = 15L * 60 * 1000
        private const val MAX_ENTRIES = 256

        /** One for the app process: the connect, the race, failover, rotation and WARP registration share it. */
        val shared = HostPrefetch()

        fun normalize(host: String): String = host.trim().removePrefix("[").removeSuffix("]").lowercase()

        private fun key(network: String, host: String) = "$network|${normalize(host)}"

        /** The distinct host names of [hosts] (case and brackets ignored), in order; literal IPs left out. */
        fun distinctHosts(hosts: List<String>): List<String> =
            hosts.map(::normalize).filter { it.isNotEmpty() && !literalIp(it) }.distinct()

        fun literalIp(host: String): Boolean {
            val h = normalize(host)
            return h.contains(':') || (h.split('.').size == 4 && h.split('.').all { p -> p.isNotEmpty() && p.all(Char::isDigit) })
        }

        /** WARP's account API names: prefetched so its registration never depends on raw DNS. */
        val WARP_API_HOSTS = listOf("api.cloudflareclient.com", "api.devices.cloudflare.com")
    }
}

/**
 * The IP + SNI pairing rule for clean CDN addresses (MAXIMUS Autopilot, P0 item 1; Patt 2026-12-29: CDN edges now
 * pair IP and SNI, so a clean IP with an unrelated SNI is reset). Pure.
 *
 * A clean IP may replace a host's address only when the TLS name sent ([sniOf]) is the one the clean IP was found
 * and verified for, and the HTTP Host header (when set) names the same site: no fronting of one name on another's edge.
 */
object CleanIpPairing {
    /** The name the clean IP must have been verified for: the SNI, else the Host header, else the host. */
    fun sniOf(sni: String, hostHeader: String, host: String): String = sni.ifBlank { hostHeader }.ifBlank { host }.trim().lowercase()

    /** True when a clean IP verified for [verifiedFor] may carry a config with this [sni], [hostHeader] and [host]. */
    fun allowed(sni: String, hostHeader: String, host: String, verifiedFor: String): Boolean {
        val name = sniOf(sni, hostHeader, host)
        if (name.isEmpty() || !name.equals(verifiedFor.trim(), ignoreCase = true)) return false
        val header = hostHeader.trim().lowercase()
        return header.isEmpty() || header == name
    }
}
