package com.example.vpn.smart

/**
 * Throughput verification for Smart Connect: a tunnel that answers one tiny request (generate_204, a few packets) is
 * not yet proven to carry data. In Iran most failures are exactly that: HopFox's field data (30 Oct-5 Nov 2026) put
 * about 70 % of failures at "tunnel up, no data", and MahsaNet's November report saw graylisted hosting addresses
 * throttled after ~10 packets and Cloudflare streams stalling after some data (net4people/bbs#692). So after the small
 * request passes, a [PAYLOAD_BYTES] download goes through the engine (or the tunnel) within [BUDGET_MS] and [judge]
 * decides what it showed:
 *
 * | what arrived | verdict | |
 * |---|---|---|
 * | the reference was not reached (no SOCKS reply, name refused, HTTP error) | [Verdict.NOT_TESTED] | keeps the engine |
 * | all of it, or at least [MIN_PASS_BYTES] | [Verdict.PASSED] | |
 * | nothing at all | [Verdict.SILENT] | "connected but no data": the next engine is tried |
 * | at most [EARLY_CUTOFF_MAX_BYTES], then quiet for [QUIET_MS] | [Verdict.EARLY_CUTOFF] | the ~10 packet cutoff: next engine |
 * | more, then quiet | [Verdict.STALLED] | degraded: kept only when nothing better carries data |
 * | still arriving at the deadline | [Verdict.SLOW] | a slow path, not a dead one (the quality monitor judges it) |
 *
 * [StallWatch] keeps watching during the session: download counters that stop moving while apps keep sending trigger
 * the same check through the live tunnel. Pure.
 */
object ThroughputVerdict {
    /** Size of the verification download (within the 64-256 KB the check is meant to move). */
    const val PAYLOAD_BYTES = 131_072
    /** Bytes that prove the path carries data even when the whole payload did not arrive in time. */
    const val MIN_PASS_BYTES = 65_536
    /** Whole check per engine: connect through the engine, TLS, and the download, on up to two references. */
    const val BUDGET_MS = 12_000L
    /**
     * One reference's own deadline: two fit in [BUDGET_MS], so one reference that is silent or cut cannot condemn an
     * engine alone (2026-12-16 Iran test server, Shatel: 96 KB took 3.2 s straight out and 4.7 s through a tunnel).
     */
    const val STEP_MS = 5_000
    /** ~10-14 full-size packets: a read that stops at or below this is the per-flow packet cutoff. */
    const val EARLY_CUTOFF_MAX_BYTES = 20 * 1024
    /** A read with no new byte for this long before it ended stopped; one with a newer byte was still moving. */
    const val QUIET_MS = 2_500L

    enum class Verdict(val key: String, val title: String) {
        PASSED("passed", "carried data"),
        SLOW("slow", "slow but moving"),
        STALLED("stalled", "stalled part-way"),
        EARLY_CUTOFF("early_cutoff", "stopped within the first ~10 packets"),
        SILENT("silent", "connected but carried no data"),
        NOT_TESTED("not_tested", "not measured");

        /** The engine (or session) should be given up for the next one. */
        val dead: Boolean get() = this == SILENT || this == EARLY_CUTOFF
    }

    /**
     * One verification download. [reached]: the request went out through the route (the SOCKS CONNECT was accepted or
     * the TCP connection opened); [bytes] of body arrived in [elapsedMs]; the last of them [quietMs] before the end
     * (equal to [elapsedMs] when nothing arrived); [complete]: the whole body arrived.
     */
    data class Read(
        val reached: Boolean,
        val bytes: Long,
        val elapsedMs: Long,
        val quietMs: Long,
        val complete: Boolean,
        val note: String? = null
    ) {
        companion object {
            fun notReached(note: String) = Read(false, 0, 0, 0, false, note)
        }
    }

    fun judge(r: Read): Verdict = when {
        !r.reached -> Verdict.NOT_TESTED
        r.complete || r.bytes >= MIN_PASS_BYTES -> Verdict.PASSED
        r.bytes <= 0L -> Verdict.SILENT
        r.quietMs < QUIET_MS -> Verdict.SLOW
        r.bytes <= EARLY_CUTOFF_MAX_BYTES -> Verdict.EARLY_CUTOFF
        else -> Verdict.STALLED
    }

    /**
     * Folds the reads of several references (tried in turn): any pass passes; otherwise the route is only called
     * dead when every reference that was reached died the same way, so one blocked or slow reference cannot condemn a
     * working engine. Nothing reached: not tested.
     */
    fun combine(reads: List<Read>): Pair<Verdict, Read?> {
        val judged = reads.map { it to judge(it) }
        judged.firstOrNull { it.second == Verdict.PASSED }?.let { return it.second to it.first }
        val reached = judged.filter { it.second != Verdict.NOT_TESTED }
        if (reached.isEmpty()) return Verdict.NOT_TESTED to reads.lastOrNull()
        // The most hopeful outcome among the references decides (slow beats stalled beats a cutoff beats silence).
        val order = listOf(Verdict.SLOW, Verdict.STALLED, Verdict.EARLY_CUTOFF, Verdict.SILENT)
        val best = reached.minByOrNull { order.indexOf(it.second) }!!
        return best.second to best.first
    }

    /**
     * Engines whose normal speed is far below the payload's (DNS tunnels: tens of kB/s) are not judged by a stall; only
     * a check that moved nothing at all counts against them.
     */
    fun fails(v: Verdict, slowEngine: Boolean): Boolean = if (slowEngine) v == Verdict.SILENT else v.dead

    /** Partial data then nothing: kept as a degraded result (pass then fail) rather than a failure. */
    fun degraded(v: Verdict, slowEngine: Boolean): Boolean = !slowEngine && v == Verdict.STALLED

    fun describe(v: Verdict, r: Read?): String = when {
        r == null -> v.title
        !r.reached -> "${v.title}${r.note?.let { ": $it" } ?: ""}"
        else -> "${v.title} (${r.bytes / 1024} KB in ${r.elapsedMs} ms" +
            (if (!r.complete && r.bytes > 0) ", last byte ${r.quietMs} ms before the end" else "") + ")"
    }

    /** Which pattern of [BlockSignature] a dead verdict is evidence for, or null. */
    fun pattern(v: Verdict): BlockSignature.Pattern? = when (v) {
        Verdict.SILENT -> BlockSignature.Pattern.SILENT_TUNNEL
        Verdict.EARLY_CUTOFF -> BlockSignature.Pattern.EARLY_FLOW_CUTOFF
        else -> null
    }
}

/**
 * The session's stall watchdog: fed the tunnel's total received and sent bytes about once a second, it signals
 * [Signal.CHECK] when nothing was received for [quietMs] while at least [minSentBytes] were sent meanwhile (apps keep
 * asking, nothing comes back). The caller then runs [ThroughputVerdict] through the live tunnel and reports back with
 * [checked]; a passing check (or any received byte) re-arms the watch, and checks are spaced at least [cooldownMs].
 * An idle phone (nothing sent) never triggers a check. Not thread-safe; one watcher per session. Pure.
 */
class StallWatch(
    val quietMs: Long = QUIET_MS,
    val minSentBytes: Long = MIN_SENT_BYTES,
    val cooldownMs: Long = COOLDOWN_MS
) {
    enum class Signal { NONE, CHECK }

    private var lastRx = -1L
    private var lastRxChangeAt = 0L
    private var txAtLastRxChange = 0L
    private var nextCheckAt = 0L
    private var checking = false

    /** Consecutive dead checks in this session (reset by any received data or a passing check). */
    var deadChecks: Int = 0
        private set

    fun observe(now: Long, rxTotal: Long, txTotal: Long): Signal {
        if (lastRx < 0 || rxTotal > lastRx || rxTotal < lastRx) {
            // First reading, new data, or a counter reset (new engine): the watch re-arms.
            if (lastRx >= 0 && rxTotal > lastRx) deadChecks = 0
            lastRx = rxTotal
            lastRxChangeAt = now
            txAtLastRxChange = txTotal
            return Signal.NONE
        }
        if (checking || now < nextCheckAt) return Signal.NONE
        val quiet = now - lastRxChangeAt
        val sent = txTotal - txAtLastRxChange
        if (quiet >= quietMs && sent >= minSentBytes) {
            checking = true
            return Signal.CHECK
        }
        return Signal.NONE
    }

    /** The check asked for by [observe] finished with [verdict] at [now]; true when the session should move on. */
    fun checked(now: Long, verdict: ThroughputVerdict.Verdict): Boolean {
        checking = false
        nextCheckAt = now + cooldownMs
        return if (verdict.dead) {
            deadChecks++
            true
        } else {
            if (verdict != ThroughputVerdict.Verdict.NOT_TESTED) deadChecks = 0
            false
        }
    }

    companion object {
        /** No received byte for this long while apps send: worth a check (MahsaNet: streams stall after some data). */
        const val QUIET_MS = 20_000L
        /** Apps sent at least this much meanwhile (a few TLS hellos or requests). */
        const val MIN_SENT_BYTES = 6_000L
        /** At most one check per this window. */
        const val COOLDOWN_MS = 45_000L
    }
}
