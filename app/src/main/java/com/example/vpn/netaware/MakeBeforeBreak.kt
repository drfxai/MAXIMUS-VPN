package com.example.vpn.netaware

/**
 * Make-before-break failover (issue #463, section 3.6): when the watchdog declares the running path dead, the
 * replacement is prepared and verified while the old tunnel still stands, and only a verified replacement is switched
 * to.
 *
 * 1. [prepare]: the replacement candidates (the failover's first pick, then the best scored saved TCP paths of this
 *    network, UDP left out where it is filtered) are resolved through the DNS ladder in parallel and then carry one real
 *    request each through a separate test core on its own local port (its sockets bypass the tunnel). The old core and
 *    the TUN are untouched meanwhile. Hard budgets: [ConnectBudget.RESOLVE_MS] for names, [PREPARE_MS] in all.
 * 2. [switchTo]: only then is the switch run: with a verified winner the connect adopts it directly, so the dead
 *    window is just the TUN rebuild, the core start and its check; with none, the ordinary failover search runs (and
 *    skips the first wave it just raced). Android gives a VPN app one TUN at a time and the core owns its file
 *    descriptor, so the rebuild itself cannot be avoided; it is kept to that one step and the status says what happens.
 *
 * A manual Stop (or a newer Connect) wins at once in every state: [stop] is polled throughout, a stopped preparation
 * never calls the switch, and the blocking request runs detached so a stuck socket never holds the Stop up.
 *
 * Generic over the path type so the simulated tests drive it with a fake network; the service passes VlessProfile.
 */
class MakeBeforeBreak<P : Any>(
    private val resolveMs: Long = ConnectBudget.RESOLVE_MS,
    private val totalMs: Long = PREPARE_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** A replacement that carried a real request: [owner] is the saved config, [path] the resolved form that was tested. */
    data class Verified<P : Any>(val owner: P, val path: P, val latencyMs: Long)

    enum class Switch {
        /** A replacement carried traffic before anything was stopped: the connect adopts it directly. */
        VERIFIED_SWAP,
        /** Nothing verified within the budget: the ordinary failover search runs after the teardown. */
        SEARCH_AFTER_TEARDOWN,
        /** Stop or a newer Connect ended the preparation: nothing is switched. */
        STOPPED
    }

    data class Prepared<P : Any>(
        val winner: Verified<P>?,
        /** Other replacements that also carried traffic, fastest first. */
        val runnersUp: List<Verified<P>>,
        /** Candidates that reached the real-request check. */
        val tried: Int,
        val elapsedMs: Long,
        val stopped: Boolean,
        /** Redacted labels with what came of each, for the decision log. */
        val laps: List<String>,
        /**
         * Issue #463 (build 222): the real-request check could not run at all ([NotRun], e.g. libXray refuses a probe
         * while the VPN's own core runs). Nothing was checked: [tried] is 0 and the log never calls it a check.
         */
        val notRun: String? = null
    ) {
        val switch: Switch get() = when {
            stopped -> Switch.STOPPED
            winner != null -> Switch.VERIFIED_SWAP
            else -> Switch.SEARCH_AFTER_TEARDOWN
        }

        fun describe(label: (P) -> String): String = when (switch) {
            Switch.VERIFIED_SWAP -> "replacement ${label(winner!!.owner)} verified in ${winner.latencyMs} ms through a separate test " +
                "core while the old tunnel was still up ($tried checked, $elapsedMs ms); switching to it"
            Switch.SEARCH_AFTER_TEARDOWN -> if (notRun != null) "replacement check not run ($notRun): nothing was verified before " +
                "the switch; the failover search runs" else "no replacement verified before the switch ($tried checked, $elapsedMs ms); the failover search runs"
            Switch.STOPPED -> "preparation stopped after $elapsedMs ms (Stop or a newer Connect); nothing switched"
        } + laps.takeIf { it.isNotEmpty() }?.joinToString("; ", prefix = " [", postfix = "]").orEmpty()
    }

    /**
     * Resolves and verifies [candidates] (best first) without touching the running tunnel. [resolve] returns the path to
     * test (null: no address on any ladder step); [verify] runs one batch of real requests and returns each latency, or
     * null for a failure, in order.
     */
    suspend fun prepare(
        candidates: List<P>,
        label: (P) -> String,
        resolve: suspend (P) -> P?,
        verify: suspend (List<P>) -> List<Long?>,
        stop: () -> Boolean
    ): Prepared<P> {
        val started = clock()
        fun elapsed() = clock() - started
        if (stop()) return Prepared(null, emptyList(), 0, 0, stopped = true, laps = emptyList())
        if (candidates.isEmpty()) return Prepared(null, emptyList(), 0, 0, stopped = false, laps = emptyList())
        val resolved = BudgetedRace<P>(perRacerMs = resolveMs, totalMs = minOf(totalMs, resolveMs + RESOLVE_SLACK_MS), clock = clock)
            .settle(candidates.map { c -> BudgetedRace.Racer<P>(label(c)) { resolve(c) } }, stop)
        if (stop()) return Prepared(null, emptyList(), 0, elapsed(), stopped = true, laps = emptyList())
        val pairs = candidates.zip(resolved).mapNotNull { (owner, path) -> path?.let { owner to it } }
        val unresolved = candidates.zip(resolved).filter { it.second == null }.map { "${label(it.first)} unresolved" }
        if (pairs.isEmpty()) return Prepared(null, emptyList(), 0, elapsed(), stopped = false, laps = unresolved)
        val left = (totalMs - elapsed()).coerceAtLeast(MIN_VERIFY_MS)
        val batch = BudgetedRace<Latencies>(perRacerMs = left, totalMs = left, clock = clock)
            .run(listOf(BudgetedRace.Racer<Latencies>("real-request batch") {
                try { Latencies(verify(pairs.map { it.second })) } catch (e: NotRun) { Latencies(emptyList(), e.reason) }
            }), stop)
        if (batch.stopped || stop()) return Prepared(null, emptyList(), pairs.size, elapsed(), stopped = true, laps = unresolved)
        batch.winner?.notRun?.let { why ->
            // Never logged as a check: nothing went through any candidate.
            return Prepared(null, emptyList(), 0, elapsed(), stopped = false, laps = unresolved, notRun = why)
        }
        val latencies = batch.winner?.values?.takeIf { it.size == pairs.size } ?: List(pairs.size) { null }
        val verified = pairs.zip(latencies).mapNotNull { (pair, ms) -> ms?.let { Verified(pair.first, pair.second, it) } }
            .sortedBy { it.latencyMs }
        val laps = unresolved + pairs.zip(latencies).map { (pair, ms) ->
            label(pair.first) + if (ms != null) " verified in $ms ms" else if (batch.winner == null) " not verified in time" else " failed"
        }
        return Prepared(verified.firstOrNull(), verified.drop(1), pairs.size, elapsed(), stopped = false, laps = laps)
    }

    /**
     * [prepare], then [switchTo] with the result unless the preparation was stopped. The old tunnel is torn down only
     * inside [switchTo], never before a replacement was verified or the budget ran out. Returns what was prepared.
     */
    suspend fun run(
        candidates: List<P>,
        label: (P) -> String,
        resolve: suspend (P) -> P?,
        verify: suspend (List<P>) -> List<Long?>,
        stop: () -> Boolean,
        switchTo: suspend (Prepared<P>) -> Unit
    ): Prepared<P> {
        val prepared = prepare(candidates, label, resolve, verify, stop)
        if (prepared.switch != Switch.STOPPED && !stop()) switchTo(prepared)
        return prepared
    }

    private class Latencies(val values: List<Long?>, val notRun: String? = null)

    /**
     * Thrown by a `verify` hook when the real-request check could not run at all (not a failed check): the preparation
     * reports [Prepared.notRun] instead of "N checked".
     */
    class NotRun(val reason: String) : Exception(reason)

    companion object {
        /** The whole preparation (names plus the real-request batch); the watchdog's detection is before it. */
        const val PREPARE_MS = 8_000L
        /** Replacements checked before the switch: the failover's own pick plus the best scored others. */
        const val WIDTH = 4
        private const val RESOLVE_SLACK_MS = 500L
        private const val MIN_VERIFY_MS = 1_000L

        /**
         * The replacement candidates: [first] (the failover's pick) and then [scored] (best first), without [exclude],
         * without paths [skip] rules out (engine programs, which a test core cannot check; UDP on a UDP-filtered network),
         * at most [width]. [id] names a path.
         */
        fun <P : Any> candidates(first: P?, scored: List<P>, exclude: Set<String>, id: (P) -> String,
                                 skip: (P) -> Boolean, width: Int = WIDTH): List<P> =
            (listOfNotNull(first) + scored).distinctBy(id).filter { id(it) !in exclude && !skip(it) }.take(width)
    }
}
