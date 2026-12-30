package com.example.vpn.autopilot

/**
 * Warm standby (MAXIMUS Autopilot, P0 item 2): on a hard network one more path is kept resolved and proven by a light
 * real request through a separate test core, so a failover or a rotation starts from a path that worked seconds ago
 * instead of from a cold search. Generic over the path type so the simulation drives it; thread-safe.
 *
 * - [offer] keeps a verified path (the runner-up of a race, the loser of a switch check) as the standby.
 * - [usable] returns it while it is fresher than [FRESH_MS], on the same network, and not the running path.
 * - [refreshDue] tells the session loop when to re-prove it: every [REFRESH_MS] on a hard network, never elsewhere
 *   (the battery and data cost is one small request per minute, only in Autopilot on networks that kill flows).
 * - A failed re-check, a network change or using it clears it.
 */
class WarmStandby<P : Any>(private val clock: () -> Long = System::currentTimeMillis) {
    data class Entry<P : Any>(val owner: P, val path: P, val network: String, val id: String, val latencyMs: Long, val verifiedAt: Long)

    private var entry: Entry<P>? = null

    @Synchronized
    fun offer(owner: P, path: P, network: String, id: String, latencyMs: Long) {
        entry = Entry(owner, path, network, id, latencyMs, clock())
    }

    /** The standby for [network] unless it is [runningId] or stale; null otherwise. */
    @Synchronized
    fun usable(network: String, runningId: String?): Entry<P>? {
        val e = entry ?: return null
        if (e.network != network || e.id == runningId) return null
        if (clock() - e.verifiedAt !in 0 until FRESH_MS) return null
        return e
    }

    /**
     * The standby when it was proven within [DIRECT_SWITCH_MS]: a failover may switch to it at once (its switch checks
     * real traffic again behind the TUN), without another preparation round.
     */
    @Synchronized
    fun direct(network: String, runningId: String?): Entry<P>? =
        usable(network, runningId)?.takeIf { clock() - it.verifiedAt in 0 until DIRECT_SWITCH_MS }

    /**
     * True when the standby on [network] should be re-proved now ([hard] network, older than [refreshMs]: [REFRESH_MS] unless
     * the on-device agent tuned it for this network, within 30–120 s).
     */
    @Synchronized
    fun refreshDue(network: String, hard: Boolean, refreshMs: Long = REFRESH_MS): Boolean {
        if (!hard) return false
        val e = entry ?: return true
        return e.network != network || clock() - e.verifiedAt >= refreshMs
    }

    /** A re-check of the standby passed ([latencyMs]) or failed (null: it is dropped). */
    @Synchronized
    fun recheck(id: String, latencyMs: Long?) {
        val e = entry ?: return
        if (e.id != id) return
        entry = if (latencyMs == null) null else e.copy(latencyMs = latencyMs, verifiedAt = clock())
    }

    /** The standby was used for a switch, or the network changed: it is gone. */
    @Synchronized
    fun clear() { entry = null }

    @Synchronized
    fun peek(): Entry<P>? = entry

    companion object {
        /** A standby older than this is not trusted for a switch without a new check. */
        const val FRESH_MS = 90_000L
        /** Re-prove interval on a hard network. */
        const val REFRESH_MS = 60_000L
        /** A standby this fresh is switched to without a new preparation round (the failover's fast path). */
        const val DIRECT_SWITCH_MS = 10_000L
    }
}
