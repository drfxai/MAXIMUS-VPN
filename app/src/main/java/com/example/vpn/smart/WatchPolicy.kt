package com.example.vpn.smart

/**
 * When the failover watchdog checks a running connection (issue #463, section 3.5).
 *
 * A healthy connection is looked at every [HEALTHY_INTERVAL_MS]; flowing traffic (PassiveHealth) stands in for a real
 * check, so a busy tunnel gets no extra probes. When traffic stalls a real request goes through the tunnel, capped at
 * [PROBE_CAP_MS] on single-hop engines; after a failed check the next one follows in [RECHECK_INTERVAL_MS], and
 * [FAILURES_TO_SWITCH] failures in a row (or one failure while nothing was received, [StrikeWindow.fail]) switch.
 *
 * Worst case from a path's death to the switch decision on a single-hop engine is [WORST_CASE_DETECTION_MS]
 * (4 s + 4 s + 1 s + 4 s = 13 s). MAXIMUS Autopilot tightened it from 14.5 s (5 s healthy interval, 1.5 s recheck) so
 * the whole failover (detection plus the switch to a warm standby proven after the first failed check) stays under
 * 15 s. The old rule (three failures inside three minutes, 12 s
 * between healthy checks) is gone: in the 2026-12-29 Irancell report it let a dead Hysteria2 tunnel stand for most of
 * the outage. Multi-hop engines (Tor, Psiphon) and DNS tunnels keep their longer request steps
 * ([com.example.vpn.verify.RouteProbeSteps]).
 */
object WatchPolicy {
    const val HEALTHY_INTERVAL_MS = 4_000L
    const val RECHECK_INTERVAL_MS = 1_000L
    const val FAILURES_TO_SWITCH = 2
    /** Longest a watchdog request may take on a single-hop engine before it counts as failed. */
    const val PROBE_CAP_MS = 4_000L
    const val WORST_CASE_DETECTION_MS = HEALTHY_INTERVAL_MS + PROBE_CAP_MS + RECHECK_INTERVAL_MS + PROBE_CAP_MS

    fun nextCheckDelayMs(consecutiveFailures: Int): Long =
        if (consecutiveFailures > 0) RECHECK_INTERVAL_MS else HEALTHY_INTERVAL_MS

    /** The re-check after a failure with nothing received ([StrikeWindow.nothingReceivedOnFailure]) follows at once. */
    const val IMMEDIATE_RECHECK_MS = 250L

    /**
     * [nextCheckDelayMs], with the re-check after a failed check that came with nothing received at all shortened to
     * [IMMEDIATE_RECHECK_MS]: that one failure no longer switches on its own (build 222), so the deciding second check
     * comes at once. Pure.
     */
    fun nextCheckDelayMs(consecutiveFailures: Int, nothingReceived: Boolean): Long =
        if (consecutiveFailures > 0 && nothingReceived) IMMEDIATE_RECHECK_MS else nextCheckDelayMs(consecutiveFailures)

    /** The cap of one watchdog request when the route's step limit is [stepMs]: [PROBE_CAP_MS], or longer for slow routes. */
    fun probeCapMs(stepMs: Int): Long = maxOf(PROBE_CAP_MS, stepMs.toLong())

    /** Longest a single-hop watchdog request may take on a slow link ([adaptiveProbeCapMs]). */
    const val MAX_ADAPTIVE_CAP_MS = 10_000L

    /**
     * No watchdog check before this long after a verified connect (build 222: the first strike came ~9 s after connect,
     * while the post-connect transfer check still filled the link).
     */
    const val GRACE_AFTER_CONNECT_MS = 12_000L

    /**
     * Issue #463 (build 222): a fixed 4 s cap on a link whose own round trip is 2-4 s turns every check into a timeout.
     * The cap follows the measured link: at least [probeCapMs] for the route ([stepMs]); with a measured round trip
     * [rttMs], 3x it plus one second; on a link measured below the quality floor ([bytesPerSecond]) two seconds more;
     * never more than [MAX_ADAPTIVE_CAP_MS] on a single-hop route (multi-hop routes keep their longer step). A check
     * after a failure with nothing received ([nothingReceived]) uses the base cap: a dead path is not given more time.
     * Pure.
     */
    fun adaptiveProbeCapMs(stepMs: Int, rttMs: Long?, bytesPerSecond: Long?, nothingReceived: Boolean = false): Long =
        adaptiveCapFromBase(probeCapMs(stepMs), rttMs, bytesPerSecond, nothingReceived)

    /** [adaptiveProbeCapMs] from a route's base cap [base] (already [probeCapMs] of its step). Pure. */
    fun adaptiveCapFromBase(base: Long, rttMs: Long?, bytesPerSecond: Long?, nothingReceived: Boolean = false): Long {
        if (nothingReceived) return base
        var cap = base
        if (rttMs != null && rttMs > 0) cap = maxOf(cap, rttMs * 3 + 1_000L)
        if (bytesPerSecond != null && bytesPerSecond in 1 until com.example.vpn.autopilot.QualityFloor.FLOOR_BYTES_PER_SECOND) cap += 2_000L
        return cap.coerceAtMost(maxOf(MAX_ADAPTIVE_CAP_MS, base))
    }

    /** The first check after monitoring starts waits out [GRACE_AFTER_CONNECT_MS] since [verifiedAt]. Pure. */
    fun firstCheckDelayMs(verifiedAt: Long?, now: Long): Long {
        val since = if (verifiedAt == null || verifiedAt <= 0) 0L else (now - verifiedAt).coerceAtLeast(0L)
        return maxOf(HEALTHY_INTERVAL_MS, GRACE_AFTER_CONNECT_MS - since)
    }
}
