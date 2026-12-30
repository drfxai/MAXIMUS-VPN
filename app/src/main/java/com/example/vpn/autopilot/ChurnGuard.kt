package com.example.vpn.autopilot

/**
 * Switch-loop control (issue #463, build 222 items D and E). Thread-safe; [clock] is virtual time in tests.
 *
 * Build 222 Wi-Fi: in 15 minutes the session hopped 8 profiles that all ended on the same backend (`*.drfxai.top`).
 * The backend itself was slow (4-9 KB/s on every profile), so each new profile failed the same way and switching could
 * not help. And a profile that had just failed (VIP Tunnel Reality) was picked again as the next target.
 *
 * - [record] keeps every switch away from a path ([Swap]) with whether the path it landed on held ([Outcome]).
 * - [mayLeave]: after [MAX_FAILED_SWAPS] failed swaps inside [WINDOW_MS] the loop stops: the best measured path is kept
 *   and the next swap waits a back-off ([backoffMs], doubling from [BACKOFF_BASE_MS] up to [BACKOFF_MAX_MS]).
 * - [order] puts the targets in switch order: a path that failed within [JUST_FAILED_MS] is not a target while others
 *   exist (E), the last good path comes first unless it is the one that just failed (E), and when the running backend
 *   is slow, paths on other backends go ahead of paths on the same one (D).
 *
 * A backend ([backendOf]) is the registrable part of a host name (the last two labels; three for a few two-part public
 * suffixes such as `co.uk`), so `vip1.drfxai.top` and `edge.drfxai.top` are one backend. Nothing here is logged raw:
 * [redactedBackend] gives a short token.
 */
class ChurnGuard(private val clock: () -> Long = System::currentTimeMillis) {
    enum class Outcome { HELD, FAILED }

    data class Swap(val atMs: Long, val fromId: String, val toId: String?, val outcome: Outcome)

    private val swaps = ArrayDeque<Swap>()
    private val failedAt = HashMap<String, Long>()
    private var lastGoodId: String? = null
    private var backoffUntil = 0L
    private var backoffs = 0
    /** The switch under way: from the path left to the target, until the target holds or dies. */
    private var pending: Pair<String, String>? = null

    /** A switch from [fromId] to [toId] ended with [outcome]; [fromFailed]: the path left had failed (not a rotation). */
    @Synchronized
    fun record(fromId: String, toId: String?, outcome: Outcome, fromFailed: Boolean = true) {
        val now = clock()
        prune(now)
        swaps.addLast(Swap(now, fromId, toId, outcome))
        if (fromFailed) failedAt[fromId] = now
        if (outcome == Outcome.FAILED && toId != null) failedAt[toId] = now
        if (failedSwaps(now) >= MAX_FAILED_SWAPS && now >= backoffUntil) {
            backoffUntil = now + backoffMs(backoffs)
            backoffs++
        }
    }

    /** [id] carried verified bulk traffic above the floor: the last good path; the loop's back-off is over. */
    @Synchronized
    fun recordGood(id: String) {
        pending?.let { (from, to) -> if (to == id) swaps.addLast(Swap(clock(), from, to, Outcome.HELD)) }
        pending = null
        lastGoodId = id
        failedAt.remove(id)
        backoffs = 0
        backoffUntil = 0L
        swaps.clear()
    }

    /** [id] failed (a dead check, a failed switch, a quality-floor miss) without a swap of its own. */
    @Synchronized
    fun recordFailure(id: String) { failedAt[id] = clock() }

    /**
     * A switch away from [fromId] (which failed) to [toId] starts; its outcome is learnt later: [recordGood] for [toId]
     * (held) or [pathDied] for [toId] (failed). A switch still pending when the next one starts counts as failed.
     */
    @Synchronized
    fun beginSwap(fromId: String, toId: String) {
        pending?.let { (from, to) -> if (to == fromId) { pending = null; record(from, to, Outcome.FAILED) } }
        pending = fromId to toId
        failedAt[fromId] = clock()
    }

    /**
     * [id] was declared dead (the watchdog, a failed bulk check). When it was the target of the switch under way, that
     * switch failed (counted towards the loop stop); otherwise it only rests as just failed.
     */
    @Synchronized
    fun pathDied(id: String) {
        val p = pending
        if (p != null && p.second == id) {
            pending = null
            record(p.first, id, Outcome.FAILED)
        } else recordFailure(id)
    }

    /** The switch under way (from, to), or null. */
    @Synchronized
    fun pendingSwap(): Pair<String, String>? = pending

    /** A new Connect by the user: the loop state of the previous session is gone (the just-failed marks stay). */
    @Synchronized
    fun onUserConnect() {
        pending = null
        swaps.clear()
        backoffs = 0
        backoffUntil = 0L
    }

    /** Failed swaps inside the window now. */
    @Synchronized
    fun failedSwaps(now: Long = clock()): Int { prune(now); return swaps.count { it.outcome == Outcome.FAILED } }

    /** Whether a swap may start now; false while the loop backs off (the best measured path is kept meanwhile). */
    @Synchronized
    fun mayLeave(): Boolean = clock() >= backoffUntil

    /** How long the current back-off still lasts (0: none). */
    @Synchronized
    fun backoffRemainingMs(): Long = (backoffUntil - clock()).coerceAtLeast(0L)

    @Synchronized
    fun justFailed(id: String): Boolean = failedAt[id]?.let { clock() - it in 0 until JUST_FAILED_MS } == true

    @Synchronized
    fun lastGood(): String? = lastGoodId

    /**
     * [candidates] (best first) in switch order away from [runningHost] ([runningSlow]: the running backend measured below
     * the floor). Never empties a non-empty list: when every target just failed, they are kept in their order.
     */
    @Synchronized
    fun <T> order(candidates: List<T>, id: (T) -> String, host: (T) -> String, runningHost: String?, runningSlow: Boolean): List<T> {
        if (candidates.isEmpty()) return candidates
        val fresh = candidates.filterNot { justFailed(id(it)) }.ifEmpty { candidates }
        val good = lastGoodId
        val lastGoodFirst = fresh.sortedBy { if (good != null && id(it) == good) 0 else 1 }
        if (!runningSlow || runningHost == null) return lastGoodFirst
        val runningBackend = backendOf(runningHost)
        val (other, same) = lastGoodFirst.partition { backendOf(host(it)) != runningBackend }
        return other + same
    }

    private fun prune(now: Long) {
        while (swaps.isNotEmpty() && now - swaps.first().atMs !in 0 until WINDOW_MS) swaps.removeFirst()
        failedAt.entries.removeAll { now - it.value !in 0 until JUST_FAILED_MS }
    }

    companion object {
        const val WINDOW_MS = 5L * 60 * 1000
        const val MAX_FAILED_SWAPS = 3
        const val JUST_FAILED_MS = 3L * 60 * 1000
        const val BACKOFF_BASE_MS = 60_000L
        const val BACKOFF_MAX_MS = 8L * 60 * 1000

        /** Back-off after the [n]th loop stop (0-based): 60 s, doubling, at most 8 minutes. */
        fun backoffMs(n: Int): Long = (BACKOFF_BASE_MS shl n.coerceIn(0, 4)).coerceAtMost(BACKOFF_MAX_MS)

        private val TWO_PART_SUFFIXES = setOf("co.uk", "org.uk", "ac.uk", "co.ir", "ac.ir", "org.ir", "com.au", "co.jp", "com.br", "com.tr")

        /** The backend a host belongs to (see the class comment); a literal address stands for itself. Pure. */
        fun backendOf(host: String): String {
            val h = host.trim().removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
            if (h.isEmpty() || h.any { it == ':' } || h.all { it.isDigit() || it == '.' }) return h
            val labels = h.split('.').filter { it.isNotEmpty() }
            if (labels.size <= 2) return labels.joinToString(".")
            val lastTwo = labels.takeLast(2).joinToString(".")
            return if (lastTwo in TWO_PART_SUFFIXES) labels.takeLast(3).joinToString(".") else lastTwo
        }

        /** A short one-way token for logs. */
        fun redactedBackend(host: String): String = Integer.toHexString(backendOf(host).hashCode())

        /** How many distinct backends [hosts] span. */
        fun distinctBackends(hosts: Collection<String>): Int = hosts.map(::backendOf).toSet().size

        /** The process-wide guard (a switch creates a new service attempt, never a new guard). */
        val shared = ChurnGuard()
    }
}
