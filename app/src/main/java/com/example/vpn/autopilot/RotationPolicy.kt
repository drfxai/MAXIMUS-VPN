package com.example.vpn.autopilot

import kotlin.math.ceil

/**
 * Adaptive proactive rotation (MAXIMUS Autopilot, P0 item 3). Pure.
 *
 * Evidence (build 221 and the Irancell / MCI tests): a flow is throttled and then cut about three minutes after it
 * starts (or after some volume); a fresh flow on another destination gets another three minutes. So under Smart
 * Connect, on a network that kills flows, the Autopilot switches to a verified next path *before* the kill window
 * instead of waiting for the death and a failover:
 *
 * - Default (nothing learned yet on a hard network): a base drawn in [DEFAULT_MIN_MS]..[DEFAULT_MAX_MS] (120–150 s),
 *   then a random jitter of ±[JITTER] (15 %) so no fixed, learnable pattern appears on the wire.
 * - Learned (at least [MIN_SAMPLES] deaths on this network): the 10th percentile of the time to death minus a
 *   [MARGIN] (20 %) safety margin, never under [FLOOR_MS] (60 s) nor over [CAP_MS] (10 min), with the same jitter.
 * - Volume: with learned bytes-to-death, a switch when the session reaches [VOLUME_SHARE] (70 %) of their 10th
 *   percentile.
 * - Early triggers ([early]): sampled throughput down more than [THROUGHPUT_DROP] (50 %) of this path's baseline, an
 *   RTT spike, or [FAILED_PROBES] failed real probes in a row.
 * - Healthy networks back off: with no death in [HEALTHY_AFTER_MS] and no heavy / UDP-filtered / DNS-broken verdict,
 *   there is no timed rotation at all ([Plan.intervalMs] null), only the early triggers.
 *
 * Never for a manual pick: the caller only plans rotation for Smart Connect sessions.
 */
object RotationPolicy {
    const val DEFAULT_MIN_MS = 120_000L
    const val DEFAULT_MAX_MS = 150_000L
    const val JITTER = 0.15
    const val FLOOR_MS = 60_000L
    const val CAP_MS = 10L * 60 * 1000
    const val MARGIN = 0.20
    const val MIN_SAMPLES = 3
    const val VOLUME_SHARE = 0.70
    const val THROUGHPUT_DROP = 0.50
    const val FAILED_PROBES = 2
    /** RTT counts as spiking above max(baseline × [RTT_FACTOR], baseline + [RTT_EXTRA_MS]). */
    const val RTT_FACTOR = 3.0
    const val RTT_EXTRA_MS = 800L
    /** Early triggers wait this long into a session (the first seconds are noisy). */
    const val EARLY_MIN_SESSION_MS = 20_000L
    /** A network with no death in this long, and no hard verdict, rotates only on early triggers. */
    const val HEALTHY_AFTER_MS = 24L * 60 * 60 * 1000
    /** When a planned rotation found no verified next path, the next try comes this much later. */
    const val RETRY_AFTER_FAILED_PREPARE_MS = 20_000L
    /** Least time between two rotations (anti-flap). */
    const val MIN_GAP_MS = 45_000L

    enum class Reason(val label: String) {
        SCHEDULED("before the kill window"),
        VOLUME("volume near the learned limit"),
        THROUGHPUT_DROP("throughput dropped by more than half"),
        RTT_SPIKE("round-trip time spiked"),
        FAILED_PROBES("two real probes failed")
    }

    enum class Basis { OFF, DEFAULT, LEARNED }

    /** One session's rotation plan: when (and at what volume) to switch, decided at connect. */
    data class Plan(val intervalMs: Long?, val volumeBytes: Long?, val basis: Basis) {
        fun describe(): String = when (basis) {
            Basis.OFF -> "no timed rotation (network looks healthy); early triggers only"
            Basis.DEFAULT -> "rotation in ${intervalMs!! / 1000} s (default 120-150 s, jittered)"
            Basis.LEARNED -> "rotation in ${intervalMs!! / 1000} s (learned from deaths here)"
        } + (volumeBytes?.let { " · or at ${it / 1024} KB" } ?: "")
    }

    /** What the session looks like now. */
    data class Inputs(
        val sessionMs: Long,
        val bytes: Long,
        val throughputKbps: Long? = null,
        val baselineKbps: Long? = null,
        val rttMs: Long? = null,
        val baselineRttMs: Long? = null,
        val failedProbes: Int = 0,
        val sinceLastRotationMs: Long = Long.MAX_VALUE
    )

    /** The [q]-quantile (0..1) of [values] (nearest rank); null when empty. */
    internal fun quantile(values: List<Long>, q: Double): Long? {
        if (values.isEmpty()) return null
        val sorted = values.sorted()
        val rank = ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /** [baseMs] with the ±[JITTER] jitter for [random] in 0..1 (0.5: none). */
    fun jittered(baseMs: Long, random: Double): Long =
        Math.round(baseMs * (1.0 + JITTER * (2 * random.coerceIn(0.0, 1.0) - 1)))

    /**
     * The plan for a session on a network with [deathMs] / [deathBytes] samples (time / bytes a path carried before it
     * died there), [hard] (heavy, UDP filtered or DNS broken), the last death at [lastDeathAt] and [now]. [pick] and
     * [jitter] are random numbers in 0..1 (seeded in tests).
     */
    fun plan(deathMs: List<Long>, deathBytes: List<Long>, hard: Boolean, lastDeathAt: Long, now: Long,
             pick: Double, jitter: Double): Plan {
        val recentDeath = lastDeathAt > 0 && now - lastDeathAt in 0 until HEALTHY_AFTER_MS
        val volume = if (deathBytes.size >= MIN_SAMPLES) quantile(deathBytes, 0.10)?.let { Math.round(it * VOLUME_SHARE) } else null
        if (deathMs.size >= MIN_SAMPLES && (recentDeath || hard)) {
            val p10 = quantile(deathMs, 0.10)!!
            val base = Math.round(p10 * (1 - MARGIN)).coerceIn(FLOOR_MS, CAP_MS)
            // The jitter may never push the switch past the learned 10th percentile (it would land in the kill window).
            val interval = jittered(base, jitter).coerceIn(FLOOR_MS, minOf(CAP_MS, maxOf(FLOOR_MS, Math.round(p10 * 0.95))))
            return Plan(interval, volume, Basis.LEARNED)
        }
        if (!hard && !recentDeath) return Plan(null, volume, Basis.OFF)
        val base = DEFAULT_MIN_MS + ((DEFAULT_MAX_MS - DEFAULT_MIN_MS) * pick.coerceIn(0.0, 1.0)).toLong()
        return Plan(jittered(base, jitter).coerceIn(FLOOR_MS, CAP_MS), volume, Basis.DEFAULT)
    }

    /** The early trigger that fires on [i], or null. Waits [EARLY_MIN_SESSION_MS] and respects [MIN_GAP_MS]. */
    fun early(i: Inputs): Reason? {
        if (i.sinceLastRotationMs < MIN_GAP_MS) return null
        if (i.failedProbes >= FAILED_PROBES) return Reason.FAILED_PROBES
        if (i.sessionMs < EARLY_MIN_SESSION_MS) return null
        val base = i.baselineKbps
        val now = i.throughputKbps
        if (base != null && now != null && base >= ThroughputSampler.MIN_BASELINE_KBPS && now < base * (1 - THROUGHPUT_DROP)) return Reason.THROUGHPUT_DROP
        val rtt = i.rttMs
        val baseRtt = i.baselineRttMs
        if (rtt != null && baseRtt != null && baseRtt > 0 && rtt > maxOf((baseRtt * RTT_FACTOR).toLong(), baseRtt + RTT_EXTRA_MS)) return Reason.RTT_SPIKE
        return null
    }

    /** Whether to switch now under [plan] given [i]: a scheduled or volume rotation, an early trigger, or null (stay). */
    fun decide(plan: Plan, i: Inputs): Reason? {
        early(i)?.let { return it }
        if (i.sinceLastRotationMs < MIN_GAP_MS) return null
        if (plan.volumeBytes != null && i.bytes >= plan.volumeBytes) return Reason.VOLUME
        if (plan.intervalMs != null && i.sessionMs >= plan.intervalMs) return Reason.SCHEDULED
        return null
    }

    /** When the next planned switch is due, in ms from the session start (null: none planned). For the UI countdown. */
    fun dueAtMs(plan: Plan): Long? = plan.intervalMs
}
