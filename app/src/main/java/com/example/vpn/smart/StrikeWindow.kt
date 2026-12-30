package com.example.vpn.smart

/**
 * The failover watchdog's strikes (issue #463, section 3.5): failed real traffic checks and reported tunnel errors.
 *
 * A connection is left when ([shouldSwitch]):
 * - [toSwitch] (2) real checks fail in a row; or
 * - [INTERMITTENT_STRIKES] failures land inside [windowMs] (one minute) with passes between them, at least [toSwitch] of
 *   them real checks: build 150's filtered link answered one small request now and then while bulk transfers were dead.
 *
 * Never on one failed check (build 222 tore down on single 4 s timeouts): a failure with nothing received only makes
 * the next check come at once ([nothingReceivedOnFailure]). Strikes belong to one attempt ([beginAttempt]) and a new
 * verified connection starts from zero ([onVerifiedConnection]).
 *
 * The old rule (three failures inside three minutes) is gone: in the 2026-12-29 Irancell report it let a dead tunnel
 * stand for most of the outage.
 *
 * - [pass] is a real check that carried traffic: it ends the current run of failures ([consecutive], which sets the
 *   re-check cadence) but never erases strikes inside the window. Only [SUSTAINED_PASSES] real passes in a row with
 *   no failure between them clear the window.
 * - A skipped check (passive evidence: traffic was flowing) is neither: it is not a real check, so it never resets
 *   anything ([maySkip] says when a skip is allowed at all).
 *
 * Thread-safe. Pure apart from [clock].
 */
class StrikeWindow(
    private val clock: () -> Long = System::currentTimeMillis,
    val windowMs: Long = WINDOW_MS,
    val toSwitch: Int = WatchPolicy.FAILURES_TO_SWITCH
) {
    /** Each strike's time and whether it came from a real watchdog check (true) or a reported error (false). */
    private val strikes = ArrayDeque<Pair<Long, Boolean>>()
    private var passesInARow = 0
    private var consecutive = 0
    private var deadOnArrival = false
    /** The connection attempt these strikes belong to ([beginAttempt]); null before the first. */
    @Volatile var attempt: String? = null
        private set

    /**
     * A failed real check or tunnel error; returns the strikes now inside the window. [zeroThroughput]: nothing was
     * received through the tunnel since the previous check, so this one failure is enough to switch.
     */
    @Synchronized
    fun fail(zeroThroughput: Boolean = false, realCheck: Boolean = true): Int {
        val now = clock()
        prune(now)
        strikes.addLast(now to realCheck)
        passesInARow = 0
        // Only the watchdog's own real checks make a run "in a row": a tunnel error or an early-degrade report about the
        // same timeout must never turn one failed 4 s check into two (build 222, 14:06:06 -> 14:06:23).
        if (realCheck) {
            consecutive++
            if (zeroThroughput) deadOnArrival = true
        }
        return strikes.size
    }

    /**
     * Strikes belong to one connection attempt (build 222: "8 -> 1 -> 8" and "12 -> 2 -> 12" across attempts). A new
     * [attemptId] starts from zero; the same one keeps its window.
     */
    @Synchronized
    fun beginAttempt(attemptId: String?) {
        if (attemptId == attempt) return
        attempt = attemptId
        reset()
    }

    /** A new connection carried verified traffic: whatever was counted against the previous path is gone. */
    @Synchronized
    fun onVerifiedConnection(attemptId: String?) {
        attempt = attemptId
        reset()
    }

    /** A real check that carried traffic. */
    @Synchronized
    fun pass() {
        prune(clock())
        consecutive = 0
        deadOnArrival = false
        passesInARow++
        if (passesInARow >= SUSTAINED_PASSES) strikes.clear()
    }

    /** Strikes inside the window now. */
    @Synchronized
    fun count(): Int { prune(clock()); return strikes.size }

    /** Failures since the last real pass (the re-check cadence follows this). */
    @Synchronized
    fun consecutive(): Int = consecutive

    /** Real-check strikes inside the window now. */
    @Synchronized
    fun realCount(): Int { prune(clock()); return strikes.count { it.second } }

    /**
     * [toSwitch] (2) real checks failed in a row, or [INTERMITTENT_STRIKES] strikes inside the window of which at least
     * [toSwitch] were real checks. Never on a single failed check: build 222 switched on the first 4 s timeout (12:54:18,
     * 12:28:03) because one failure with nothing received (an idle phone receives nothing) was enough. That rule now
     * only shortens the re-check ([nothingReceivedOnFailure]); the second real failure decides.
     */
    @Synchronized
    fun shouldSwitch(): Boolean = consecutive >= toSwitch || (count() >= INTERMITTENT_STRIKES && realCount() >= toSwitch)

    /** The last real failure came with nothing received: the next check follows at once. */
    @Synchronized
    fun nothingReceivedOnFailure(): Boolean = consecutive >= 1 && deadOnArrival

    /** Passive evidence may stand in for a real check only while there is no strike inside the window. */
    @Synchronized
    fun maySkip(): Boolean = count() == 0

    /** A switch was made or monitoring stopped: start over. */
    @Synchronized
    fun reset() { strikes.clear(); passesInARow = 0; consecutive = 0; deadOnArrival = false }

    /** "1/2 in a row, 1 in 1 min" for the log line (the run is shown capped at the switch point plus a "+" past it). */
    fun describe(n: Int = count()): String {
        val c = consecutive()
        val run = if (c > toSwitch) "$toSwitch+" else c.toString()
        return "$run/$toSwitch in a row, $n in ${windowMs / 60_000} min"
    }

    private fun prune(now: Long) {
        while (strikes.isNotEmpty() && now - strikes.first().first !in 0 until windowMs) strikes.removeFirst()
    }

    companion object {
        /** [INTERMITTENT_STRIKES] failures inside this window leave the connection, with or without passes between them. */
        const val WINDOW_MS = 60_000L
        const val INTERMITTENT_STRIKES = 3
        /** Real passes in a row (about half a minute at the healthy cadence) that clear the window. */
        const val SUSTAINED_PASSES = 3

        /** A connection that degrades on timeouts this soon after it was verified was never really carrying traffic. */
        const val EARLY_DEGRADE_MS = 60_000L

        /**
         * Build 151 (16:42:39 → 16:43:09): a reconnect passed one request in 2.3 s and went CONNECTED → DEGRADED on
         * TIMEOUT 30 s later; the watchdog's window did not count it. A CONNECTED → DEGRADED change on [stage] TIMEOUT
         * within [EARLY_DEGRADE_MS] of [connectedAt] is one strike. Pure.
         */
        fun earlyDegradeStrike(stage: com.example.vpn.diagnostics.FailureStage?, connectedAt: Long?, now: Long): Boolean =
            stage == com.example.vpn.diagnostics.FailureStage.TIMEOUT && connectedAt != null && now - connectedAt in 0..EARLY_DEGRADE_MS
    }
}
