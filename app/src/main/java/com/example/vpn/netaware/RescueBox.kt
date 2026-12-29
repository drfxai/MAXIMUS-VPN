package com.example.vpn.netaware

/**
 * The rescue phase's time box (issue #463, sections 3.3 and 3.7): after the saved phase (saved TCP configs raced, clean
 * IP for unresolved names) found nothing, Smart Connect's rescue tiers share one hard window of [totalMs]
 * ([ConnectBudget.RESCUE_MS]) and each recovery engine gets at most [engineMs] ([ConnectBudget.RESCUE_ENGINE_MS]) of it
 * to start and carry a real request. Psiphon, Tor and Lantern can no longer hold a 300 s window, on a learned network
 * or an unknown one.
 *
 * Order inside the box ([rounds]): the DNS tunnels and the no-config methods are raced first, then Psiphon / Tor /
 * Lantern (and every chain through one of them); a heavy engine never starts before the lighter tiers had their round.
 * The box starts when the saved phase ended, so it can never delay or block the saved-config race.
 *
 * Pure: the caller passes the clock reading ([now]); tests drive it on virtual time.
 */
class RescueBox(
    val startedAt: Long,
    val totalMs: Long = ConnectBudget.RESCUE_MS,
    val engineMs: Long = ConnectBudget.RESCUE_ENGINE_MS
) {
    val deadlineMs: Long get() = startedAt + totalMs

    fun remaining(now: Long): Long = (deadlineMs - now).coerceAtLeast(0L)

    fun expired(now: Long): Boolean = remaining(now) < MIN_ENGINE_MS

    /**
     * One engine's window: its usual window [normalMs] cut to [engineMs] and to what is left of the box; null when less
     * than [MIN_ENGINE_MS] is left (no engine starts and carries a request in less, so none is started).
     */
    fun engineWindow(normalMs: Long, now: Long): Long? =
        minOf(normalMs, engineMs, remaining(now)).takeIf { it >= MIN_ENGINE_MS }

    /** A parallel round's window (every engine of the round at once): the same cut as [engineWindow]. */
    fun roundWindow(normalMs: Long, now: Long): Long? = engineWindow(normalMs, now)

    /** A non-engine rescue step (a clean-IP retry, WARP, config revival): [wantedMs] cut to what is left; null when spent. */
    fun stepWindow(wantedMs: Long, now: Long): Long? = minOf(wantedMs, remaining(now)).takeIf { it >= MIN_ENGINE_MS }

    /** How long preparation work before the first engine (candidate lists, decoy lookups) may take. */
    fun prepWindow(normalMs: Long): Long = minOf(normalMs, PREP_MS)

    /** A one-line description for the decision log. */
    fun describe(): String = "rescue phase ${totalMs / 1000} s in all, ${engineMs / 1000} s per engine; " +
        "DNS tunnels and no-config methods first, Psiphon / Tor / Lantern last"

    companion object {
        /** No engine is started with less than this left. */
        const val MIN_ENGINE_MS = 4_000L
        /** Preparation before the first engine (fake-SNI candidates and the like). */
        const val PREP_MS = 2_000L

        /**
         * [items] split into the box's rounds, each in the given order: first the DNS tunnels and no-config methods,
         * then the heavy recovery engines. An item's tier is the heaviest tier of the engines it runs ([enginesOf]): a
         * chain through Psiphon counts as heavy. Items of no known tier go with the lighter round. Empty rounds are
         * dropped.
         */
        fun <T> rounds(items: List<T>, enginesOf: (T) -> Collection<String>): List<List<T>> {
            val (heavy, light) = items.partition { tierOf(enginesOf(it)) == RescuePlan.Tier.HEAVY_RECOVERY }
            val lightOrdered = light.sortedBy { if (tierOf(enginesOf(it)) == RescuePlan.Tier.DNS_TUNNEL) 0 else 1 }
            return listOf(lightOrdered, heavy).filter { it.isNotEmpty() }
        }

        /** The heaviest rescue tier among [engines] (engine program ids), or null when none has a tier. */
        fun tierOf(engines: Collection<String>): RescuePlan.Tier? =
            engines.mapNotNull { RescuePlan.tierOfEngine(it) }.maxByOrNull { it.ordinal }
    }
}
