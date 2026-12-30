package com.example.vpn.autopilot

/**
 * Autopilot v2: the DoH resolver an ECH config looks its key up with, per network.
 *
 * A Cloudflare-fronted ECH config (the MAXIMUS front `cdn.drfxai.top`, a Worker, any proxied domain) carries
 * `echConfigList` as a DoH URL on purpose: Cloudflare rotates its ECH keys, so a pasted base64 list goes stale within
 * hours. The URL is usually `https://1.1.1.1/dns-query`, optionally after `<name>+`. On a network where that resolver
 * does not answer, Xray cannot fetch the key and the config fails although the path itself is fine.
 *
 * The connect-time check ([LinkTimingProbe]) asks every resolver in [DohWire.RESOLVERS] one real question.
 * When the config's resolver is an IP literal that did not answer and another one did, [rewrite] swaps in the fastest
 * that answered (same `/dns-query` path). Nothing else changes: a base64 list, a resolver given by name, a resolver that
 * answered or was not measured, and `udp://` / `tcp://` lookups are left exactly as written. Pure apart from [current].
 */
object EchDoh {
    /** A measurement older than this (or from before a network change the service saw) is not used. */
    const val FRESH_MS = 10L * 60 * 1000

    data class Measured(val network: String, val reachable: List<String>, val tried: Set<String>, val at: Long)

    @Volatile var current: Measured? = null
        private set

    /** Records what [conditions] found on [network]; an unmeasured check clears the previous one. */
    fun record(network: String, conditions: NetworkConditions, tried: Collection<String> = DohWire.RESOLVERS) {
        current = if (!conditions.dohMeasured) null
            else Measured(network, conditions.dohReachable, tried.toSet(), conditions.measuredAt)
    }

    fun clear() { current = null }

    /** [value] as the config builder should write it now (see the type comment). */
    fun effective(value: String, now: Long = System.currentTimeMillis()): String {
        val m = current ?: return value
        if (now - m.at !in 0 until FRESH_MS) return value
        return rewrite(value, m.reachable, m.tried)
    }

    /**
     * [value] with its DoH resolver replaced by the first of [reachable] when the resolver is an IP literal in [tried]
     * that is not in [reachable]; otherwise [value] unchanged. Pure.
     */
    fun rewrite(value: String, reachable: List<String>, tried: Set<String>): String {
        val v = value.trim()
        if (v.isEmpty() || reachable.isEmpty()) return value
        val plus = v.indexOf('+')
        val name = if (plus > 0 && !v.substring(0, plus).contains("://")) v.substring(0, plus + 1) else ""
        val url = v.substring(name.length)
        if (!url.startsWith("https://", ignoreCase = true)) return value
        val rest = url.substring("https://".length)
        val hostPort = rest.substringBefore('/')
        val path = rest.substring(hostPort.length).ifEmpty { "/dns-query" }
        val host = hostPort.substringBefore(':')
        if (!isIpv4(host) || host !in tried || host in reachable) return value
        val port = hostPort.substringAfter(':', "").let { if (it.isEmpty()) "" else ":$it" }
        return name + "https://" + reachable.first() + port + path
    }

    private fun isIpv4(h: String): Boolean {
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p -> p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && p.toInt() <= 255 }
    }
}
