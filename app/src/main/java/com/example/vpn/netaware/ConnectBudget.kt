package com.example.vpn.netaware

/**
 * Hard time and data budgets of the network-aware engine (issue #463, sections 3.3, 3.7 and the 2026-12-29 comment).
 * Pure.
 *
 * Time:
 * - the first wave (last good path plus the best scored TCP paths, raced in parallel) gets [PER_RACER_MS] per racer and
 *   [LEARNED_NETWORK_MS] in total: a learned path that still works carries verified traffic within it;
 * - the rest of the saved-path search (remembered routes, the selected server, stealth forms, the other servers) then
 *   gets [SAVED_SEARCH_LEARNED_MS] on a learned network and [UNKNOWN_HEAVY_MS] on an unknown heavy one; elsewhere the
 *   existing stage limits apply ([savedSearchMs] returns null). No stage can sit in "preparing" for minutes;
 * - recovery engines (Psiphon, Tor, Lantern...) on a learned network get [RECOVERY_LEARNED_MS]: by then the learned
 *   paths and the saved TCP paths were raced, and a minute-scale recovery hides that nothing learned works.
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
    const val LEARNED_NETWORK_MS = 15_000L
    const val SAVED_SEARCH_LEARNED_MS = 20_000L
    const val UNKNOWN_HEAVY_MS = 30_000L
    /** One DNS ladder walk for a first-wave candidate (system DNS, DoH, cache, clean IP). */
    const val RESOLVE_MS = 5_000L
    const val RECOVERY_LEARNED_MS = 25_000L

    /** One small HTTPS request through a candidate (request, TLS handshake and a short response), budgeted generously. */
    const val RACER_PROBE_BYTES = 12L * 1024
    /** One TLS handshake to a CDN edge during a clean-IP scan sample. */
    const val SCAN_SAMPLE_BYTES = 6L * 1024
    const val METERED_CONNECT_BUDGET_BYTES = 512L * 1024

    /** Per-racer timeout in whole seconds for the probe engine. */
    val PER_RACER_SEC: Int get() = (PER_RACER_MS / 1000).toInt()

    /**
     * Time the saved-path search after the first wave may take before the rescue tiers run: [SAVED_SEARCH_LEARNED_MS] on a learned profile,
     * [UNKNOWN_HEAVY_MS] on a heavy one with nothing learned, null (existing limits) otherwise.
     */
    fun savedSearchMs(learned: Boolean, heavy: Boolean): Long? = when {
        learned -> SAVED_SEARCH_LEARNED_MS
        heavy -> UNKNOWN_HEAVY_MS
        else -> null
    }

    /** The recovery engines' window: [RECOVERY_LEARNED_MS] on a learned network, [default] elsewhere. */
    fun recoveryMs(learned: Boolean, default: Long): Long = if (learned) minOf(default, RECOVERY_LEARNED_MS) else default

    /** Racers in the first wave: [RACE_WIDTH], never under [MIN_RACE_WIDTH] or over [MAX_RACE_WIDTH] nor [available]. */
    fun width(available: Int, wanted: Int = RACE_WIDTH): Int = wanted.coerceIn(MIN_RACE_WIDTH, MAX_RACE_WIDTH).coerceAtMost(available)

    /** Bytes a race of [racers] plus a metered clean-IP scan of [scanSamples] handshakes and [scanVerifies] real requests may use. */
    fun meteredBytes(racers: Int, scanSamples: Int, scanVerifies: Int): Long =
        racers * RACER_PROBE_BYTES + scanSamples * SCAN_SAMPLE_BYTES + scanVerifies * RACER_PROBE_BYTES
}
