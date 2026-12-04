package com.example.vpn.lab

import com.example.data.model.VlessProfile
import com.example.vpn.stealth.StealthPathFinder
import com.example.vpn.stealth.StealthVariants
import com.example.xray.RealDelayProbe

/**
 * Upkeep CONFIG_REVIVAL for the configs [ConfigRevival] does not cover (it works on CDN-fronted TLS): REALITY, direct
 * TLS, plain TCP, Hysteria2 and WireGuard servers that carried no traffic on this network. Each dead one gets its safe
 * client-side alternates ([StealthVariants]: a split or re-framed handshake, another browser fingerprint, ECH, the first
 * packets in pieces, junk datagrams before a WireGuard or QUIC handshake), each with a real request. The fastest that
 * carries one is kept as this network's alternate for the config, in the memory the connect reads first
 * ([StealthPathFinder.firstPath]), so the next connect here starts with it instead of spending a round "as saved".
 *
 * Saved configs are never changed. Two WireGuard paths with the same key never share a batch
 * ([StealthPathFinder.parallelSafeBatches]). At most [MAX_CONFIGS] configs and [MAX_VARIANTS] alternates each per run.
 */
class StealthRevival(
    private val probe: (List<VlessProfile>, Int) -> List<RealDelayProbe.Outcome>,
    private val timeoutSec: Int = TIMEOUT_SEC
) {
    /** Configs this revival works on: Xray profiles with alternates that [isCdnRevivable] leaves out. */
    fun eligible(profiles: List<VlessProfile>, isCdnRevivable: (VlessProfile) -> Boolean): List<VlessProfile> =
        profiles.filter { !isCdnRevivable(it) && runCatching { StealthVariants.of(it).isNotEmpty() }.getOrDefault(false) }
            .distinctBy { it.effectiveFingerprint }

    /**
     * Tests [profiles] (already [eligible]) as they are, then the dead ones' alternates. [memory] is the network's
     * profile id -> alternate map; a winner is written into it (the caller persists it). [cancelled] is checked
     * between configs.
     */
    fun run(profiles: List<VlessProfile>, memory: MutableMap<String, String>, cancelled: () -> Boolean = { false }): List<ConfigRevival.Result> {
        val pool = profiles.take(MAX_CONFIGS)
        if (pool.isEmpty()) return emptyList()
        val plain = HashMap<String, RealDelayProbe.Outcome>()
        for (batch in StealthPathFinder.parallelSafeBatches(pool) { it }) {
            if (cancelled()) break
            batch.zip(probe(batch, timeoutSec)).forEach { (p, o) -> plain[p.id] = o }
        }
        val results = mutableListOf<ConfigRevival.Result>()
        for (p in pool) {
            val name = p.name.ifBlank { "Config" }
            val before = plain[p.id]
            results += when {
                before == null || cancelled() -> ConfigRevival.Result(p.id, name, ConfigRevival.Outcome.NOT_TESTED, "stopped before this config")
                before is RealDelayProbe.Outcome.Delay ->
                    ConfigRevival.Result(p.id, name, ConfigRevival.Outcome.ALREADY_WORKING, "answers as it is; nothing was changed", before.latencyMs)
                before is RealDelayProbe.Outcome.NotRun -> ConfigRevival.Result(p.id, name, ConfigRevival.Outcome.NOT_TESTED, before.reason)
                else -> revive(p, name, memory)
            }
        }
        return results.sortedBy { it.outcome.ordinal }
    }

    private fun revive(p: VlessProfile, name: String, memory: MutableMap<String, String>): ConfigRevival.Result {
        val all = runCatching { StealthVariants.of(p) }.getOrDefault(emptyList())
        // The alternate remembered for it here goes first; it just failed as saved, so that is the likeliest to help.
        val ordered = (all.filter { it.key == memory[p.id] } + all.filter { it.key != memory[p.id] }).take(MAX_VARIANTS)
        if (ordered.isEmpty()) return ConfigRevival.Result(p.id, name, ConfigRevival.Outcome.NOT_REVIVED, "no safe alternate applies to this config")
        var tried = 0
        for (batch in StealthPathFinder.parallelSafeBatches(ordered) { it.profile }) {
            val outcomes = probe(batch.map { it.profile }, timeoutSec)
            tried += batch.size
            val win = batch.zip(outcomes).mapNotNull { (v, o) -> (o as? RealDelayProbe.Outcome.Delay)?.let { v to it.latencyMs } }
                .minByOrNull { it.second }
            if (win != null) {
                memory[p.id] = win.first.key
                return ConfigRevival.Result(p.id, name, ConfigRevival.Outcome.REVIVED,
                    "${win.first.label} · tried first next time it connects on this network", win.second, tried, "stealth:${win.first.key}")
            }
        }
        // Nothing carried a request: an alternate remembered for it here no longer helps either.
        memory[p.id]?.let { key -> if (ordered.any { it.key == key }) memory.remove(p.id) }
        return ConfigRevival.Result(p.id, name, ConfigRevival.Outcome.NOT_REVIVED,
            "no alternate got a request through ($tried tried); the server may be down or blocked by address", tried = tried)
    }

    companion object {
        const val MAX_CONFIGS = 8
        const val MAX_VARIANTS = 6
        const val TIMEOUT_SEC = 6
    }
}
