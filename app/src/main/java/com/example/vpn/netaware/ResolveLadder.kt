package com.example.vpn.netaware

import org.json.JSONObject

/**
 * The DNS ladder for a server host (issue #463, section 3.4). DNS failure must never eliminate every candidate:
 *
 * 1. [Step.SYSTEM]: fresh system DNS on the physical network;
 * 2. [Step.DOH]: DNS-over-HTTPS (the configured resolvers, [com.example.vpn.EndpointResolver]);
 * 3. [Step.CACHE]: the address this host resolved to when a connect on this network last carried verified traffic
 *    ([ResolvedAddressBook], with TTL and last-verified time);
 * 4. [Step.CLEAN_IP]: a verified clean CDN edge for the same host / SNI, used with the host kept as SNI and Host header
 *    ([com.example.vpn.smart.RouteRecipe.pinEndpoint]) so TLS and REALITY validation still check the real name.
 *
 * The first step that answers wins. Logs name the step only ("cached address used"), never the address. Pure.
 */
object ResolveLadder {
    enum class Step(val label: String) {
        SYSTEM("system DNS"), DOH("DNS-over-HTTPS"), CACHE("cached address used"), CLEAN_IP("clean IP used"),
        /** MAXIMUS Autopilot: a mirror domain name of the same server (another name, same TLS identity). */
        MIRROR("mirror domain used"),
        /** MAXIMUS Autopilot: the subscription itself fetched through a DNS tunnel (subscription only). */
        DNSTT("DNS tunnel used")
    }

    /**
     * The Autopilot ladder order (P0 item 1): the verified per-network cache first (no network wait at all), then
     * DoH through several resolvers with the right SNI / Host, then the system DNS with poisoned answers rejected, then
     * a clean IP paired with the host's own SNI / Host, then a mirror domain, then (subscriptions only) a DNS tunnel.
     */
    val AUTOPILOT_ORDER: List<Step> = listOf(Step.CACHE, Step.DOH, Step.SYSTEM, Step.CLEAN_IP, Step.MIRROR, Step.DNSTT)

    /**
     * Walks [order] for [host] with one lookup per step ([lookups]; a missing step is skipped, a throwing one counts as
     * no answer). A SYSTEM answer [poisoned] says is a block-page address is rejected (the ladder goes on). Null when
     * every step failed: the caller keeps the candidate for a later rung, it never drops it for this alone.
     */
    fun walk(host: String, lookups: Map<Step, (String) -> String?>, order: List<Step> = AUTOPILOT_ORDER,
             poisoned: (String) -> Boolean = { false }, onStep: (Step, Boolean) -> Unit = { _, _ -> }): Answer? {
        for (step in order) {
            val lookup = lookups[step] ?: continue
            val address = runCatching { lookup(host) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            val accepted = address != null && !(step == Step.SYSTEM && runCatching { poisoned(address) }.getOrDefault(true))
            onStep(step, accepted)
            if (accepted) return Answer(address!!, step)
        }
        return null
    }

    data class Answer(val address: String, val step: Step)

    /**
     * Walks the ladder for [host]. Each step returns an address or null, and may throw (a timeout, a blocked resolver):
     * a throwing step counts as no answer. Null when every step failed.
     */
    fun resolve(
        host: String,
        system: (String) -> String? = { null },
        doh: (String) -> String? = { null },
        cache: (String) -> String? = { null },
        cleanIp: (String) -> String? = { null }
    ): Answer? {
        val steps = listOf(Step.SYSTEM to system, Step.DOH to doh, Step.CACHE to cache, Step.CLEAN_IP to cleanIp)
        for ((step, lookup) in steps) {
            val address = runCatching { lookup(host) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            return Answer(address, step)
        }
        return null
    }

    /** Steps 3 and 4 only: what is used once system DNS and DoH both failed. */
    fun fallback(host: String, cache: (String) -> String?, cleanIp: (String) -> String?): Answer? =
        resolve(host, cache = cache, cleanIp = cleanIp)
}

/**
 * Addresses each server host resolved to when a connect on a network carried verified traffic (the DNS cache of
 * [ResolveLadder.Step.CACHE]). Per network, bounded, each entry valid for [TTL_MS] after it was last verified. Stored
 * on the phone only, never logged or reported. Thread-safe.
 */
class ResolvedAddressBook(
    private val load: () -> String?,
    private val save: (String) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private data class Entry(val address: String, val verifiedAt: Long)

    private val entries: LinkedHashMap<String, Entry> by lazy { parse(runCatching { load() }.getOrNull()) }

    /** The cached address of [host] on [network] while it is fresh, or null. */
    @Synchronized
    fun lookup(network: String, host: String): String? {
        val e = entries[key(network, host)] ?: return null
        return e.address.takeIf { clock() - e.verifiedAt in 0 until TTL_MS }
    }

    /** [host] resolved to [address] and a connect through it carried verified traffic on [network]. */
    @Synchronized
    fun recordVerified(network: String, host: String, address: String) {
        if (network.isBlank() || host.isBlank() || address.isBlank()) return
        val k = key(network, host)
        entries.remove(k)
        entries[k] = Entry(address.trim(), clock())
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        persist()
    }

    @Synchronized
    fun clear() { entries.clear(); persist() }

    private fun persist() {
        val o = JSONObject()
        entries.forEach { (k, e) -> o.put(k, JSONObject().put("a", e.address).put("t", e.verifiedAt)) }
        runCatching { save(o.toString()) }
    }

    companion object {
        const val TTL_MS = 3L * 24 * 60 * 60 * 1000
        const val MAX_ENTRIES = 128

        private fun key(network: String, host: String) = "$network|${host.trim().removePrefix("[").removeSuffix("]").lowercase()}"

        private fun parse(text: String?): LinkedHashMap<String, Entry> {
            val out = LinkedHashMap<String, Entry>()
            val o = runCatching { JSONObject(text ?: return out) }.getOrNull() ?: return out
            o.keys().forEach { k ->
                val e = o.optJSONObject(k) ?: return@forEach
                val a = e.optString("a")
                if (a.isNotBlank()) out[k] = Entry(a, e.optLong("t"))
            }
            return out
        }
    }
}

/**
 * Whether the clean-IP and resolver scans may skip as FRESH (issue #463, section 3.4 and comment item 5). Freshness may
 * only skip a scan when a working path already exists; when DNS failed or nothing works, the scan runs at once (bounded
 * by the metered budget). On a heavy network the freshness window is at most [HEAVY_MAX_AGE_MS]. Pure.
 */
object CleanScanNeed {
    /** Least gap between two need-driven scans of the same network, so a failing connect loop does not hammer it. */
    const val NEED_MIN_GAP_MS = 5L * 60 * 1000
    const val HEAVY_MAX_AGE_MS = 30L * 60 * 1000

    /**
     * The freshness window for a scan whose usual window is [usualMaxAgeMs]: [NEED_MIN_GAP_MS] when no path works
     * ([pathWorking] false), at most [HEAVY_MAX_AGE_MS] on a [heavy] network, [usualMaxAgeMs] otherwise.
     */
    fun maxAgeMs(usualMaxAgeMs: Long, pathWorking: Boolean, heavy: Boolean): Long = when {
        !pathWorking -> minOf(usualMaxAgeMs, NEED_MIN_GAP_MS)
        heavy -> minOf(usualMaxAgeMs, HEAVY_MAX_AGE_MS)
        else -> usualMaxAgeMs
    }

    /** True when a scan whose last success is [ageMs] old must run now despite a FRESH result. */
    fun overridesFresh(ageMs: Long, usualMaxAgeMs: Long, pathWorking: Boolean, heavy: Boolean): Boolean =
        ageMs >= maxAgeMs(usualMaxAgeMs, pathWorking, heavy) && ageMs < usualMaxAgeMs
}
