package com.example.vpn.antisanction

import com.example.data.model.VlessProfile
import com.example.vpn.connections.FirstVerifiedRace

/**
 * How "رفع تحریم سریع" finds its path: a race, not a ladder of 8-second steps.
 *
 * Iran rig, builds 196/197: MASQUE HTTP/2 took 34-110 s, Psiphon over Lantern 25 s at best and 96 s at worst, a
 * FreeSocks-style VLESS node either answers in seconds or not at all. So, at the same time:
 *  - [Path.DIRECT]: the FreeSocks nodes straight from the phone (WebSocket/CDN first, then REALITY);
 *  - [Path.CHAIN]: the same nodes through a MASQUE HTTP/2 (WARP) entry, which gets up to [Plan.chainMs];
 *  - [Path.PSIPHON], started only after [Plan.psiphonDelayMs] if nothing has won yet: the nodes through Psiphon over
 *    Lantern. When even that cannot reach a node but Psiphon itself carries traffic, its own exit ([Path.PSIPHON_EXIT])
 *    is the last resort, taken only once every other lane has finished.
 * The first lane with a node that carried a real request wins; every other lane is aborted and its engines stopped.
 * The user's own servers only; never a shared Maximus Tunnel, never a bare WARP exit (WARP is only ever an entry).
 */
object AntiSanctionRace {
    enum class Path { DIRECT, CHAIN, PSIPHON, PSIPHON_EXIT }

    /** A started entry hop: its loopback SOCKS5 port, and how to stop it. */
    interface Carrier {
        val socks: AntiSanctionXray.Socks
        fun stop()
    }

    data class Result(val path: Path, val node: VlessProfile?, val carrier: Carrier?, val detail: String = "") {
        val usable: Boolean get() = node != null || (path == Path.PSIPHON_EXIT && carrier != null)
    }

    data class Plan(
        val chainMs: Long = 90_000L,
        val psiphonDelayMs: Long = 45_000L,
        val totalMs: Long = 130_000L,
        val psiphon: Boolean = true
    )

    /** What one lane needs from the app: start an entry hop, and test nodes through it (null: directly). */
    interface Lanes {
        /** Starts the entry for [path] (CHAIN or PSIPHON); null when it did not become ready. [lane] aborts it. */
        fun startCarrier(path: Path, lane: FirstVerifiedRace.Lane, budgetMs: Long): Carrier?
        /** The first of [nodes] that carried a real request through [carrier] (directly when null), or null. */
        fun probe(nodes: List<VlessProfile>, carrier: Carrier?, lane: FirstVerifiedRace.Lane): VlessProfile?
        fun log(message: String) {}
        /** A lane began ([running]) or ended its real work, for the stop log ([AntiSanctionChain.stopLabel]). */
        fun laneState(path: Path, running: Boolean) {}
    }

    data class Outcome(val winner: Result?, val tried: List<String>)

    fun run(nodes: List<VlessProfile>, plan: Plan, lanes: Lanes, cancelled: () -> Boolean = { false },
            sleep: (Long) -> Unit = Thread::sleep): Outcome {
        val release: (Result) -> Unit = { r -> r.carrier?.let { c -> runCatching { c.stop() } } }
        val race = FirstVerifiedRace(release)
        val entrants = buildList<Pair<String, (FirstVerifiedRace.Lane) -> Result>> {
            add(Path.DIRECT.name to { lane -> direct(nodes, lanes, lane) })
            add(Path.CHAIN.name to { lane -> carried(Path.CHAIN, nodes, lanes, lane, plan.chainMs) })
            if (plan.psiphon) add(Path.PSIPHON.name to { lane ->
                if (!waitUnlessAborted(plan.psiphonDelayMs, lane, sleep)) Result(Path.PSIPHON, null, null, "not needed")
                else carried(Path.PSIPHON, nodes, lanes, lane, plan.totalMs - plan.psiphonDelayMs)
            })
        }
        val outcome = race.run(entrants, plan.totalMs, verified = { it.node != null }, cancelled = cancelled)
        val tried = (outcome.losers.values.map { "${it.path.name.lowercase()}: ${it.detail}" } +
            outcome.unfinished.map { "${it.lowercase()}: unfinished" })
        if (outcome.winner != null) {
            // A finished loser may still hold an entry (Psiphon kept as the last resort): stop it now.
            outcome.losers.values.forEach(release)
            return Outcome(outcome.value, tried)
        }
        // Last resort: Psiphon's own exit, once every lane has finished (it never beats a FreeSocks exit).
        val fallback = outcome.losers.values.firstOrNull { it.usable }
        outcome.losers.values.filter { it !== fallback }.forEach(release)
        return Outcome(fallback, tried)
    }

    private fun direct(nodes: List<VlessProfile>, lanes: Lanes, lane: FirstVerifiedRace.Lane): Result {
        if (nodes.isEmpty()) return Result(Path.DIRECT, null, null, "no usable node")
        val node = working(Path.DIRECT, lanes) { lanes.probe(nodes, null, lane) }
        return Result(Path.DIRECT, node, null, if (node == null) "no node answered" else "ok")
    }

    private fun <T> working(path: Path, lanes: Lanes, body: () -> T): T {
        runCatching { lanes.laneState(path, true) }
        try { return body() } finally { runCatching { lanes.laneState(path, false) } }
    }

    private fun carried(path: Path, nodes: List<VlessProfile>, lanes: Lanes, lane: FirstVerifiedRace.Lane, budgetMs: Long): Result {
        if (lane.aborted) return Result(path, null, null, "aborted")
        return working(path, lanes) { carriedWork(path, nodes, lanes, lane, budgetMs) }
    }

    private fun carriedWork(path: Path, nodes: List<VlessProfile>, lanes: Lanes, lane: FirstVerifiedRace.Lane, budgetMs: Long): Result {
        val carrier = lanes.startCarrier(path, lane, budgetMs) ?: return Result(path, null, null, "entry not ready")
        // Stopped when the lane is aborted while it still owns the entry; once handed back in a result the race owns it.
        val handedBack = java.util.concurrent.atomic.AtomicBoolean(false)
        lane.onAbort { if (!handedBack.get()) runCatching { carrier.stop() } }
        val node = if (nodes.isEmpty()) null else lanes.probe(nodes, carrier, lane)
        if (node != null) return Result(path, node, carrier, "ok").also { handedBack.set(!lane.aborted) }
        // Psiphon still carries traffic: keep it as the last resort; any other entry without a node is stopped now.
        if (path == Path.PSIPHON && !lane.aborted) {
            handedBack.set(true)
            return Result(Path.PSIPHON_EXIT, null, carrier, "no node through Psiphon")
        }
        runCatching { carrier.stop() }
        return Result(path, null, null, "no node answered through the entry")
    }

    /** Sleeps [ms] in short slices; false when the lane was aborted first (another lane won). */
    internal fun waitUnlessAborted(ms: Long, lane: FirstVerifiedRace.Lane, sleep: (Long) -> Unit): Boolean {
        var left = ms
        while (left > 0) {
            if (lane.aborted) return false
            val step = minOf(left, 250L)
            sleep(step)
            left -= step
        }
        return !lane.aborted
    }
}
