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

    /** The cap of one watchdog request when the route's step limit is [stepMs]: [PROBE_CAP_MS], or longer for slow routes. */
    fun probeCapMs(stepMs: Int): Long = maxOf(PROBE_CAP_MS, stepMs.toLong())
}
