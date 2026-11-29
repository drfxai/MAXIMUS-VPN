package com.example.vpn.connections

import org.json.JSONObject
import kotlin.math.pow

/**
 * Build 184: a per-network score for each way automatic Aether (WARP) reached the internet: the tunnel type (the
 * ladder's method name: "h2", "h3", "wireguard", "wireguard-noize", "clean-h2"...) together with the noise setting
 * that ran with it ("auto", or the obfuscation profile a follow-up sends, such as "gfw").
 *
 * Every attempt's outcome on a network moves its score: verified HTTPS adds [WIN], an attempt that carried nothing
 * takes away [LOSS], and older evidence fades with a [HALF_LIFE_MS] half-life, so what worked here today outweighs what
 * worked here last week. The next automatic Aether run on the same network tries the methods with a positive score
 * first, best first ([reorder]), right after the method verified most recently ([BuiltinMethodMemory.preferred]); a
 * noise follow-up with the best score leads ([leadingFollowUp]) instead of waiting for the plain carrier to fail.
 * Methods without evidence keep the ladder's own order (the operator ladders, the cf=0 rules), and a negative score
 * never skips a method: only [BuiltinMethodMemory.recentlyFailed] puts one last.
 *
 * Kept per network key ([BuiltinMethodMemory.network]) in [BuiltinMethodMemory], method names, noise names, scores and
 * times only, for [TTL_MS]; at most [MAX_ROUTES] per network. The user's own carrier or noise choice is not scored
 * (the ladder is not automatic then). Pure apart from the memory calls.
 */
object AetherRouteScores {
    const val WIN = 1.0
    const val LOSS = 0.5
    const val HALF_LIFE_MS = 24 * 60 * 60_000L
    const val TTL_MS = 3 * 24 * 60 * 60_000L
    const val MAX_ROUTES = 16
    const val PREFIX = "aetherScore#"
    /** Scores this close to zero are dropped as no evidence. */
    private const val EPSILON = 0.05

    /** One tunnel type with the noise setting it ran with. */
    data class Route(val method: String, val noise: String) {
        val key: String get() = "$method|$noise"
    }

    data class Entry(val score: Double, val at: Long)

    private fun key(network: String) = "$PREFIX$network"

    /** [score] faded from [at] to [now]. Pure. */
    fun decayed(score: Double, at: Long, now: Long): Double {
        val age = (now - at).coerceAtLeast(0L)
        return score * 0.5.pow(age.toDouble() / HALF_LIFE_MS)
    }

    /** The scores of [network] at [now], faded, with expired or empty entries left out. Pure apart from the read. */
    fun scores(network: String?, now: Long = System.currentTimeMillis()): Map<String, Double> {
        if (network.isNullOrBlank()) return emptyMap()
        return load(network, now).mapValues { (_, e) -> decayed(e.score, e.at, now) }.filterValues { kotlin.math.abs(it) >= EPSILON }
    }

    /** Score of [method] run with [noise] on [network]; 0 without evidence. */
    fun score(network: String?, method: String, noise: String, now: Long = System.currentTimeMillis()): Double =
        scores(network, now)[Route(method, noise).key] ?: 0.0

    /** Records an attempt of [route] on [network]: [verified] HTTPS through it, or nothing carried. */
    @Synchronized
    fun record(network: String?, route: Route, verified: Boolean, now: Long = System.currentTimeMillis()) {
        if (network.isNullOrBlank() || route.method.isBlank()) return
        runCatching {
            val entries = load(network, now).toMutableMap()
            val before = entries[route.key]?.let { decayed(it.score, it.at, now) } ?: 0.0
            val after = if (verified) maxOf(before, 0.0) + WIN else before - LOSS
            entries.remove(route.key)
            entries[route.key] = Entry(after, now)
            save(network, entries.entries.sortedByDescending { it.value.at }.take(MAX_ROUTES).associate { it.key to it.value })
        }
    }

    /**
     * [order] (the ladder's method order) with the methods that scored positive on this network first, best first; the
     * rest keep their order. [preferred] (verified most recently) stays first; a method that failed here minutes ago
     * ([demoted]) is never moved up. [noiseOf] names the noise setting a method runs with. Pure.
     */
    fun reorder(order: List<String>, scores: Map<String, Double>, preferred: String?, noiseOf: (String) -> String,
                demoted: Set<String> = emptySet()): List<String> {
        if (scores.isEmpty()) return order
        val score = { m: String -> scores[Route(m, noiseOf(m)).key] ?: 0.0 }
        val lead = order.filter { it == preferred }
        val ranked = order.filter { it != preferred && it !in demoted && score(it) > 0.0 }
            .withIndex().sortedWith(compareByDescending<IndexedValue<String>> { score(it.value) }.thenBy { it.index }).map { it.value }
        return lead + ranked + order.filter { it != preferred && it !in ranked }
    }

    /**
     * The follow-up (of [followUps], such as the obfuscated WireGuard retry) that should lead this run: the one with the
     * best positive score, when it beats every base method's score. Null otherwise. Pure.
     */
    fun leadingFollowUp(followUps: List<String>, base: List<String>, scores: Map<String, Double>, noiseOf: (String) -> String): String? {
        val score = { m: String -> scores[Route(m, noiseOf(m)).key] ?: 0.0 }
        val best = followUps.filter { score(it) > 0.0 }.maxByOrNull(score) ?: return null
        return best.takeIf { b -> base.none { score(it) >= score(b) } }
    }

    /** A short line for the ladder log: "wireguard-noize/gfw 1.8, h2/auto 0.9". Pure. */
    fun describe(scores: Map<String, Double>, limit: Int = 4): String = scores.entries.filter { it.value > 0.0 }
        .sortedByDescending { it.value }.take(limit)
        .joinToString(", ") { "${it.key.replace('|', '/')} ${"%.1f".format(java.util.Locale.ROOT, it.value)}" }

    internal fun encode(entries: Map<String, Entry>): String = JSONObject().apply {
        entries.forEach { (k, e) -> put(k, JSONObject().put("s", e.score).put("at", e.at)) }
    }.toString()

    internal fun decode(value: String?, now: Long): Map<String, Entry> {
        val o = runCatching { JSONObject(value ?: return emptyMap()) }.getOrNull() ?: return emptyMap()
        val out = linkedMapOf<String, Entry>()
        o.keys().forEach { k ->
            val e = o.optJSONObject(k) ?: return@forEach
            val at = e.optLong("at", -1L)
            val s = e.optDouble("s", Double.NaN)
            if (!k.contains('|') || s.isNaN() || s.isInfinite() || now - at !in 0 until TTL_MS) return@forEach
            out[k] = Entry(s, at)
        }
        return out
    }

    private fun load(network: String, now: Long): Map<String, Entry> =
        runCatching { decode(BuiltinMethodMemory.read(key(network)), now) }.getOrDefault(emptyMap())

    private fun save(network: String, entries: Map<String, Entry>) {
        BuiltinMethodMemory.write(key(network), if (entries.isEmpty()) null else encode(entries))
    }
}
