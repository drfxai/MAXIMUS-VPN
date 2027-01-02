package com.example.vpn.tunnels

/**
 * One row of the Tunnels tab (build 229): a path on the phone (a saved tunnel-type config, the running session) or a
 * path of the owner's relay autopilot. Pure data; [TunnelHealth] sums a list of them for the header card.
 */
data class TunnelItem(
    val id: String,
    val name: String,
    val source: Source,
    val carrier: CarrierType,
    val status: Status,
    val latencyMs: Long? = null,
    val throughputBps: Long? = null,
    /** Seconds this path has been in use (running) or up (relay), when known. */
    val uptimeS: Long? = null,
    /** Seconds left in quarantine, when quarantined. */
    val quarantineLeftS: Long? = null,
    val pinned: Boolean = false,
    val parked: Boolean = false,
    /** This path carries the traffic now (the phone's session, or the relay's current path). */
    val current: Boolean = false,
    val lastError: String? = null,
    /** Relay paths: the systemd unit behind it (the only unit the app may start, stop or restart). */
    val unit: String? = null,
    /** Local paths: the saved profile id. */
    val profileId: String? = null,
    /** Relay paths: reliability 0..1 from the autopilot's bulk history. */
    val reliability: Double? = null,
    val verdict: String? = null
) {
    enum class Source { PHONE, RELAY }

    enum class Status(val code: String, val weight: Int) {
        RUNNING("running", 100),
        STANDBY("standby", 80),
        DEGRADED("degraded", 50),
        TESTING("testing", 60),
        QUARANTINED("quarantined", 20),
        PARKED("parked", 40),
        CRASH("crash", 0),
        DOWN("down", 0),
        IDLE("idle", 70);

        val healthy: Boolean get() = this == RUNNING || this == STANDBY || this == IDLE
    }

    companion object {
        /** A relay path as the Tunnels tab shows it. [nowS] ages the state's numbers not at all (they are the relay's). */
        fun ofRelay(p: RelayPath, ap: RelayAutopilot): TunnelItem {
            val current = p.tag == ap.current
            val status = when {
                p.crashLooping -> Status.CRASH
                p.tierHold == "owner" || p.tag in ap.ownerParked -> Status.PARKED
                p.tierHold == "parked" -> Status.PARKED
                p.quarantinedS > 0 || p.familyHold -> Status.QUARANTINED
                p.live == false -> Status.DOWN
                p.tierHold == "standby" -> Status.STANDBY
                current && p.verdict == "degraded" -> Status.DEGRADED
                current -> Status.RUNNING
                else -> Status.STANDBY
            }
            return TunnelItem(
                id = "relay:${p.tag}", name = p.tag, source = Source.RELAY, carrier = p.carrier, status = status,
                latencyMs = (p.ttfbS * 1000).toLong().takeIf { it > 0 },
                throughputBps = p.ewmaBps.takeIf { it > 0 }?.let { it * 8 },
                uptimeS = if (current && ap.since > 0 && ap.ts >= ap.since) ap.ts - ap.since else null,
                quarantineLeftS = p.quarantinedS.takeIf { it > 0 },
                pinned = ap.pin == p.tag, parked = status == Status.PARKED, current = current,
                lastError = p.crashError ?: p.reason.takeIf { it.isNotBlank() && p.verdict != "ok" },
                unit = p.unit, reliability = p.reliability, verdict = p.verdict.ifBlank { null }
            )
        }
    }
}

/** The header card's summary of every tunnel: a 0..100 score and its level. Pure. */
data class TunnelHealth(val score: Int, val level: Level, val running: Int, val standby: Int, val impaired: Int, val total: Int) {
    enum class Level { HEALTHY, DEGRADED, DOWN, NONE }

    companion object {
        fun of(items: List<TunnelItem>): TunnelHealth {
            if (items.isEmpty()) return TunnelHealth(0, Level.NONE, 0, 0, 0, 0)
            val running = items.count { it.status == TunnelItem.Status.RUNNING }
            val standby = items.count { it.status == TunnelItem.Status.STANDBY || it.status == TunnelItem.Status.IDLE }
            val impaired = items.count { it.status in IMPAIRED }
            // The path in use counts half the score; the rest is how much of the pool could take over.
            val currentItems = items.filter { it.current }
            val currentPart = if (currentItems.isEmpty()) 0.0 else currentItems.map { it.status.weight }.average() / 100.0
            val poolPart = items.map { it.status.weight }.average() / 100.0
            val score = ((if (currentItems.isEmpty()) poolPart * 0.6 else currentPart * 0.5 + poolPart * 0.5) * 100).toInt().coerceIn(0, 100)
            val level = when {
                currentItems.any { it.status == TunnelItem.Status.RUNNING } && score >= 60 -> Level.HEALTHY
                running + standby > 0 -> Level.DEGRADED
                else -> Level.DOWN
            }
            return TunnelHealth(score, level, running, standby, impaired, items.size)
        }

        private val IMPAIRED = setOf(TunnelItem.Status.DEGRADED, TunnelItem.Status.QUARANTINED, TunnelItem.Status.CRASH,
            TunnelItem.Status.DOWN)
    }
}

/**
 * The last [capacity] samples of each key (throughput sparklines). Thread-safe; values are whatever unit the caller
 * records (bit/s here). Pure.
 */
class SampleRing(private val capacity: Int = 30) {
    private val data = HashMap<String, ArrayDeque<Long>>()

    @Synchronized
    fun add(key: String, value: Long) {
        val q = data.getOrPut(key) { ArrayDeque() }
        q.addLast(value.coerceAtLeast(0))
        while (q.size > capacity) q.removeFirst()
    }

    @Synchronized
    fun of(key: String): List<Long> = data[key]?.toList().orEmpty()

    @Synchronized
    fun clear() = data.clear()
}
