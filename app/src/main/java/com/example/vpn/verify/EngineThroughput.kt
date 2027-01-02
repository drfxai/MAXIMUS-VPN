package com.example.vpn.verify

import com.example.vpn.smart.BulkGate
import com.example.vpn.smart.ThroughputVerdict

/**
 * Runs [ThroughputVerdict]'s download along a route: through an engine's local SOCKS5 port during a Smart Connect test,
 * or through the live tunnel for the session's stall watchdog. References off Cloudflare first (a Worker or WARP exit
 * and Iran's Cloudflare throttling cannot make them look dead), then Cloudflare's speed test; each answer is counted
 * byte by byte with the time of its last byte ([TrafficCheck.gateDownload]).
 */
object EngineThroughput {
    /** httpbingo.org caps /bytes at 100 KB, so it serves 96 KB; speed.cloudflare.com serves the full payload. */
    val TARGETS = listOf(
        TrafficCheck.Target("httpbingo.org", 443, "/bytes/98304", 98_304),
        TrafficCheck.Target("speed.cloudflare.com", 443, "/__down?bytes=${ThroughputVerdict.PAYLOAD_BYTES}",
            ThroughputVerdict.PAYLOAD_BYTES, cloudflare = true)
    )

    /** Set from the user's setting at each Connect ([com.example.data.model.AppSettings.throughputCheck]). */
    @Volatile var enabled: Boolean = true

    /** Engines whose normal speed is far below the payload's: only a check that moved nothing counts against them. */
    val SLOW_ENGINES = setOf("dns-tunnel", "cotten-dns", "slipstream", "soar", "vaydns", "tor", "matrix-transport")

    /** Engines this check does not apply to (their SOCKS port is not the route: ByeDPI's desync proxy). */
    val SKIPPED_ENGINES = setOf("byedpi")

    /** One reference, converted to [ThroughputVerdict.Read]. Throws InterruptedException when the thread was stopped. */
    fun read(check: TrafficCheck, t: TrafficCheck.Target): ThroughputVerdict.Read {
        val r = check.gateDownload(t)
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        return when (r) {
            is BulkGate.Read.Done -> ThroughputVerdict.Read(reached = true, bytes = r.bytes.toLong(), elapsedMs = r.elapsedMs,
                // A body that ended short was cut by the far side or the path: it stopped, it was not still moving.
                quietMs = if (r.bytes >= t.expectBytes) 0 else ThroughputVerdict.QUIET_MS, complete = r.bytes >= t.expectBytes, note = t.host)
            is BulkGate.Read.Cut -> ThroughputVerdict.Read(reached = true, bytes = r.bytes.toLong(), elapsedMs = r.elapsedMs,
                quietMs = r.idleMs, complete = false, note = t.host)
            is BulkGate.Read.NotTested -> ThroughputVerdict.Read.notReached(r.reason)
        }
    }

    /**
     * The whole check within [budgetMs]: the references in turn until one passes; the second only when enough time is
     * left for it to say something. [dialer] is the route.
     */
    fun check(dialer: Dialer, budgetMs: Long = ThroughputVerdict.BUDGET_MS, targets: List<TrafficCheck.Target> = TARGETS,
              cloudflareWorkerExit: Boolean = false, clock: () -> Long = System::currentTimeMillis): Pair<ThroughputVerdict.Verdict, ThroughputVerdict.Read?> {
        val started = clock()
        val reads = mutableListOf<ThroughputVerdict.Read>()
        for (t in targets) {
            if (cloudflareWorkerExit && t.cloudflare) continue
            val left = budgetMs - (clock() - started)
            if (reads.isNotEmpty() && left < MIN_SECOND_MS) break
            val step = minOf(ThroughputVerdict.STEP_MS.toLong(), left).toInt().coerceAtLeast(1_000)
            val r = read(TrafficCheck(dialer, stepTimeoutMs = step, cloudflareWorkerExit = cloudflareWorkerExit), t)
            reads += r
            if (ThroughputVerdict.judge(r) == ThroughputVerdict.Verdict.PASSED) break
        }
        return ThroughputVerdict.combine(reads)
    }

    /** A second reference is only worth starting with at least this much of the budget left. */
    const val MIN_SECOND_MS = 3_000L
}
