package com.example.vpn.netaware

import kotlin.math.exp
import kotlin.math.min

/**
 * Scores every candidate config for the current network profile (issue #463, section 3.2). Pure.
 *
 * Inputs: connect successes and failures, time to verified traffic, latency, throughput, mid-session deaths and how
 * recent each was, the config's [PathFamily] against the network's UDP status, and whether it is this network's last
 * good path.
 *
 * - On a UDP-filtered profile a UDP config gets [SkipReason.UDP_FILTERED]: it is left out of automatic selection and of
 *   backup plans. The penalty is per network, never global: on a profile with UDP open (or unknown) it competes again.
 * - A mid-session death costs [DEATH_PENALTY], more than a connect failure ([FAILURE_PENALTY]): a path that verified and
 *   then died after 2.5 minutes hurt the user more than one that failed at once.
 * - Penalties and credit fade with age ([PENALTY_HALF_LIFE_MS], [CREDIT_HALF_LIFE_MS]), so an old failure does not
 *   bury a path forever.
 * - Order: the last good path on this network first (when eligible), then by score, then by the caller's order.
 * - MAXIMUS Autopilot (P0 item 5): UDP paths (Hysteria2, TUIC, ...) are manual or last only. On a UDP-filtered network
 *   they are skipped outright; where UDP has not been proven open, every eligible TCP path ranks before any UDP one,
 *   the last good included ([udpLast]). On a network whose profile says UDP is open they compete normally.
 * - A mid-session death that came early (under [EARLY_DEATH_MS], inside the observed kill window) costs extra
 *   ([EARLY_DEATH_PENALTY]): it is the failure the user feels most.
 */
object PathScorer {
    enum class SkipReason(val code: String) {
        /** A UDP-only config on a network whose profile says UDP is filtered. */
        UDP_FILTERED("udp filtered on this network"),
        /** Died mid-session on this network moments ago: not raced again until [RECENT_DEATH_HOLD_MS] passed. */
        DIED_HERE_RECENTLY("died mid-session here moments ago")
    }

    data class Candidate<T>(val item: T, val fingerprint: String, val family: PathFamily.Family, val label: String)

    data class Scored<T>(val candidate: Candidate<T>, val score: Double, val lastGood: Boolean, val skip: SkipReason?)

    data class Ranking<T>(val eligible: List<Scored<T>>, val skipped: List<Scored<T>>) {
        fun top(n: Int): List<Candidate<T>> = eligible.take(n).map { it.candidate }
    }

    const val BASE = 50.0
    const val LAST_GOOD_BONUS = 100.0
    const val FAILURE_PENALTY = 8.0
    const val DEATH_PENALTY = 20.0
    const val UDP_FILTERED_PENALTY = 1_000.0
    const val PENALTY_HALF_LIFE_MS = 6L * 60 * 60 * 1000
    const val CREDIT_HALF_LIFE_MS = 24L * 60 * 60 * 1000
    const val RECENT_DEATH_HOLD_MS = 2L * 60 * 1000
    const val EARLY_DEATH_MS = 4L * 60 * 1000
    const val EARLY_DEATH_PENALTY = 10.0

    /** True when a [family] path must rank behind every TCP path on [profile]: UDP not proven open here. */
    fun udpLast(family: PathFamily.Family, profile: NetworkProfileBook.Profile): Boolean =
        family == PathFamily.Family.UDP && profile.udp != NetworkProfileBook.UdpStatus.OPEN

    /** Weight of evidence that is [ageMs] old with [halfLifeMs]: 1 now, 0.5 after one half-life. */
    internal fun decay(ageMs: Long, halfLifeMs: Long): Double = exp(-ageMs.coerceAtLeast(0).toDouble() * Math.log(2.0) / halfLifeMs)

    /** Why [family] / [stats] may not be picked automatically on [profile] now, or null when it may. */
    fun automaticSkip(family: PathFamily.Family, stats: NetworkProfileBook.ConfigStats?,
                      profile: NetworkProfileBook.Profile, now: Long): SkipReason? = when {
        family == PathFamily.Family.UDP && profile.udpFiltered(now) -> SkipReason.UDP_FILTERED
        stats != null && stats.lastDeathAt > 0 && now - stats.lastDeathAt in 0 until RECENT_DEATH_HOLD_MS &&
            stats.lastDeathAt >= stats.lastSuccessAt -> SkipReason.DIED_HERE_RECENTLY
        else -> null
    }

    /** The score of one config on [profile]; higher is better. */
    fun score(family: PathFamily.Family, stats: NetworkProfileBook.ConfigStats?,
              profile: NetworkProfileBook.Profile, now: Long, lastGood: Boolean = false): Double {
        var s = BASE
        if (family == PathFamily.Family.UDP && profile.udpFiltered(now)) s -= UDP_FILTERED_PENALTY
        // TCP tunnels are what survives heavy filtering; DNS tunnels are a slow last resort elsewhere.
        if (profile.heavyNow(now) && family == PathFamily.Family.TCP) s += 5.0
        if (!profile.heavyNow(now) && family == PathFamily.Family.DNS_TUNNEL) s -= 5.0
        if (stats != null) {
            val credit = if (stats.lastSuccessAt > 0) decay(now - stats.lastSuccessAt, CREDIT_HALF_LIFE_MS) else 0.0
            val attempts = stats.successes + stats.connectFailures + stats.midSessionDeaths
            if (attempts > 0) s += 20.0 * stats.successes / attempts * credit
            s += min(stats.successes, 5) * 2.0 * credit
            stats.timeToTrafficMs?.let { s -= min(it / 1000.0, 30.0) * 0.8 }
            stats.latencyMs?.let { s -= min(it / 100.0, 30.0) * 0.5 }
            stats.throughputKbps?.let { s += min(it / 200.0, 10.0) }
            if (stats.lastFailureAt > 0) s -= stats.connectFailures.coerceAtMost(5) * FAILURE_PENALTY *
                decay(now - stats.lastFailureAt, PENALTY_HALF_LIFE_MS)
            if (stats.lastDeathAt > 0) s -= stats.midSessionDeaths.coerceAtMost(5) * DEATH_PENALTY *
                decay(now - stats.lastDeathAt, PENALTY_HALF_LIFE_MS)
            val lived = stats.sessionMsBeforeDeath
            if (stats.lastDeathAt > 0 && lived != null && lived < EARLY_DEATH_MS) s -= EARLY_DEATH_PENALTY *
                decay(now - stats.lastDeathAt, PENALTY_HALF_LIFE_MS)
        }
        if (lastGood) s += LAST_GOOD_BONUS
        return s
    }

    /**
     * [candidates] ranked for an automatic pick on [profile]: eligible ones (last good first, then score, then the
     * given order) and skipped ones with their reason. Pure.
     */
    fun <T> rank(candidates: List<Candidate<T>>, profile: NetworkProfileBook.Profile, now: Long,
                 /** Autopilot v2: points added to each candidate's score ([com.example.vpn.autopilot.AutopilotScore]); 0 = off. */
                 bonus: (Candidate<T>) -> Double = { 0.0 }): Ranking<T> {
        val scored = candidates.mapIndexed { index, c ->
            val stats = profile.configs[c.fingerprint]
            val lastGood = profile.lastGood != null && profile.lastGood == c.fingerprint
            val extra = runCatching { bonus(c) }.getOrDefault(0.0).takeIf { it.isFinite() } ?: 0.0
            index to Scored(c, score(c.family, stats, profile, now, lastGood) + extra, lastGood, automaticSkip(c.family, stats, profile, now))
        }
        val eligible = scored.filter { it.second.skip == null }
            .sortedWith(compareBy<Pair<Int, Scored<T>>> { udpLast(it.second.candidate.family, profile) }
                .thenByDescending { it.second.lastGood }
                .thenByDescending { it.second.score }.thenBy { it.first })
            .map { it.second }
        return Ranking(eligible, scored.filter { it.second.skip != null }.map { it.second })
    }

    /** One report line per scored candidate: "Tunnel XHTTP: 141.2 (last good)" or "Hysteria2 Fast: skipped (udp filtered…)". */
    fun <T> describe(r: Ranking<T>, limit: Int = 5): List<String> =
        r.eligible.take(limit).map { "${it.candidate.label}: ${"%.1f".format(java.util.Locale.US, it.score)}" + if (it.lastGood) " (last good)" else "" } +
            r.skipped.take(limit).map { "${it.candidate.label}: skipped (${it.skip?.code})" }
}
