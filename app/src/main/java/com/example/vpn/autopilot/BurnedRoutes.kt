package com.example.vpn.autopilot

/**
 * Cooldown of burned routes, per network (P0 item 3): a path the Autopilot rotated away from, or one that died
 * mid-session, rests at least [MIN_COOLDOWN_MS] (10 minutes) on that network before it is raced again. A mid-session
 * death rests longer ([DEATH_COOLDOWN_MS]) than a planned rotation: it hurt the user more. A second burn of the same
 * route doubles its rest, up to [MAX_COOLDOWN_MS].
 *
 * Keys are the path's one-way fingerprint (never an address); routes burned on one network are free on another.
 * In memory for the app process; thread-safe. [clock] is virtual time in tests.
 */
class BurnedRoutes(private val clock: () -> Long = System::currentTimeMillis) {
    enum class Why(val label: String) { ROTATED("rotated before the kill window"), DIED("died mid-session"), FAILED_SWITCH("failed the switch check") }

    private data class Entry(val until: Long, val times: Int, val why: Why)

    private val entries = HashMap<Pair<String, String>, Entry>()

    /** [route] on [network] burned for [why]; returns the rest it got in ms. */
    @Synchronized
    fun burn(network: String, route: String, why: Why): Long {
        val key = network to route
        val now = clock()
        val prior = entries[key]?.takeIf { now - it.until < RESET_AFTER_MS }
        val times = (prior?.times ?: 0) + 1
        val base = when (why) { Why.DIED -> DEATH_COOLDOWN_MS; Why.ROTATED, Why.FAILED_SWITCH -> MIN_COOLDOWN_MS }
        val rest = (base shl (times - 1).coerceAtMost(4)).coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS)
        entries[key] = Entry(now + rest, times, why)
        prune(now)
        return rest
    }

    /** True while [route] rests on [network]. */
    @Synchronized
    fun cooling(network: String, route: String): Boolean {
        val e = entries[network to route] ?: return false
        return clock() < e.until
    }

    /** What is left of [route]'s rest on [network] in ms (0 when free). */
    @Synchronized
    fun remainingMs(network: String, route: String): Long = entries[network to route]?.let { (it.until - clock()).coerceAtLeast(0L) } ?: 0L

    /** Every route resting on [network] now. */
    @Synchronized
    fun resting(network: String): Set<String> {
        val now = clock()
        return entries.filter { it.key.first == network && now < it.value.until }.keys.mapTo(HashSet()) { it.second }
    }

    /**
     * [candidates] without routes resting on [network]; when every one rests, the one whose rest ends first comes back
     * (never down to nothing: a rested-too-little path is better than no path in rescue).
     */
    fun <T> usable(network: String, candidates: List<T>, route: (T) -> String): List<T> {
        val free = candidates.filter { !cooling(network, route(it)) }
        if (free.isNotEmpty() || candidates.isEmpty()) return free
        return listOf(candidates.minBy { remainingMs(network, route(it)) })
    }

    @Synchronized
    fun clear() = entries.clear()

    private fun prune(now: Long) {
        if (entries.size < MAX_ENTRIES) return
        entries.entries.removeAll { now - it.value.until > RESET_AFTER_MS }
    }

    companion object {
        /** The least rest of a burned route (the design's "at least 10 minutes"). */
        const val MIN_COOLDOWN_MS = 10L * 60 * 1000
        const val DEATH_COOLDOWN_MS = 20L * 60 * 1000
        const val MAX_COOLDOWN_MS = 2L * 60 * 60 * 1000
        /** A route that stayed healthy this long after its rest ended starts over at the base rest. */
        const val RESET_AFTER_MS = 6L * 60 * 60 * 1000
        private const val MAX_ENTRIES = 256

        /** One instance for the app process (failover, rotation and the race share it). */
        val shared = BurnedRoutes()
    }
}
