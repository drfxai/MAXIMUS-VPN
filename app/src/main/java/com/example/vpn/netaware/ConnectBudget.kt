package com.example.vpn.netaware

/**
 * Hard time and data budgets of the network-aware engine (issue #463, sections 3.3, 3.7 and the 2026-12-29 comment).
 * Pure.
 *
 * Time (Smart Connect only; a manual pick keeps its own limits):
 * - the saved phase (the first wave of the last good path plus the best scored TCP paths raced in parallel, then the
 *   rest of the saved-path search) ends within [SAVED_PHASE_LEARNED_MS] on a learned network and
 *   [SAVED_PHASE_UNKNOWN_MS] on any other one ([savedPhaseMs]). That is when the user gets a clear result: connected,
 *   or "no saved path answered here; rescue methods next". Each racer has [PER_RACER_MS]; no stage can sit in
 *   "preparing" for minutes;
 * - the rescue phase (clean IP held back for cf=0, DNS tunnels, no-config methods, then Psiphon / Tor / Lantern) has
 *   [RESCUE_MS] in all and [RESCUE_ENGINE_MS] per engine ([RescueBox]); it never starts before the saved phase ended,
 *   so it can never delay or block the saved-config race. Worst case of a whole automatic connect: [worstCaseMs].
 *
 * Data (metered links): a racer sends one small real request ([RACER_PROBE_BYTES] budgeted) and no bulk transfer; the
 * need-driven clean-IP scan uses the existing METERED budget ([com.example.vpn.cleanip.CleanScanBudget.METERED]). The
 * sum stays under [METERED_CONNECT_BUDGET_BYTES] per connect ([meteredBytes]).
 */
object ConnectBudget {
    const val PER_RACER_MS = 7_000L
    const val RACE_WIDTH = 4
    const val MIN_RACE_WIDTH = 3
    const val MAX_RACE_WIDTH = 5
    /** The first wave's own ceiling (it is part of the saved phase, so it never exceeds [SAVED_PHASE_LEARNED_MS]). */
    const val LEARNED_NETWORK_MS = 15_000L
    const val SAVED_PHASE_LEARNED_MS = 15_000L
    const val SAVED_PHASE_UNKNOWN_MS = 30_000L
    /** Kept for the report wording: the unknown heavy network's saved-phase ceiling. */
    const val UNKNOWN_HEAVY_MS = SAVED_PHASE_UNKNOWN_MS
    /** One DNS ladder walk for a first-wave candidate (system DNS, DoH, cache, clean IP). */
    const val RESOLVE_MS = 5_000L
    /** The whole rescue phase (DNS tunnels, no-config methods, Psiphon / Tor / Lantern), every network. */
    const val RESCUE_MS = 25_000L
    /** One recovery engine's start plus its real-traffic check inside the rescue phase. */
    const val RESCUE_ENGINE_MS = 10_000L

    /** One small HTTPS request through a candidate (request, TLS handshake and a short response), budgeted generously. */
    const val RACER_PROBE_BYTES = 12L * 1024
    /** One TLS handshake to a CDN edge during a clean-IP scan sample. */
    const val SCAN_SAMPLE_BYTES = 6L * 1024
    const val METERED_CONNECT_BUDGET_BYTES = 512L * 1024

    /** Per-racer timeout in whole seconds for the probe engine. */
    val PER_RACER_SEC: Int get() = (PER_RACER_MS / 1000).toInt()

    /**
     * The saved phase's ceiling under Smart Connect: [SAVED_PHASE_LEARNED_MS] on a learned network,
     * [SAVED_PHASE_UNKNOWN_MS] on any other (heavy or not).
     */
    fun savedPhaseMs(learned: Boolean): Long = if (learned) SAVED_PHASE_LEARNED_MS else SAVED_PHASE_UNKNOWN_MS

    /** What is left of the saved phase for the saved-path search after [elapsedMs] of it went (first wave): never negative. */
    fun savedSearchLeftMs(learned: Boolean, elapsedMs: Long): Long = (savedPhaseMs(learned) - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)

    /** The recovery engines' window: [RESCUE_MS] when time-boxed (Smart Connect, every network), [default] elsewhere. */
    fun recoveryMs(timeBoxed: Boolean, default: Long): Long = if (timeBoxed) minOf(default, RESCUE_MS) else default

    /** The longest an automatic connect can take before it either carries traffic or ends with a clear failure. */
    fun worstCaseMs(learned: Boolean): Long = savedPhaseMs(learned) + RESCUE_MS

    /** Racers in the first wave: [RACE_WIDTH], never under [MIN_RACE_WIDTH] or over [MAX_RACE_WIDTH] nor [available]. */
    fun width(available: Int, wanted: Int = RACE_WIDTH): Int = wanted.coerceIn(MIN_RACE_WIDTH, MAX_RACE_WIDTH).coerceAtMost(available)

    /** Bytes a race of [racers] plus a metered clean-IP scan of [scanSamples] handshakes and [scanVerifies] real requests may use. */
    fun meteredBytes(racers: Int, scanSamples: Int, scanVerifies: Int): Long =
        racers * RACER_PROBE_BYTES + scanSamples * SCAN_SAMPLE_BYTES + scanVerifies * RACER_PROBE_BYTES
}
