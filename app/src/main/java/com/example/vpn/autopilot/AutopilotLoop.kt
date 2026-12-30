package com.example.vpn.autopilot

import com.example.vpn.netaware.MakeBeforeBreak
import kotlinx.coroutines.delay

/**
 * The connected half of the MAXIMUS Autopilot (P0 items 2, 3 and 7): while a Smart Connect session carries traffic, it
 *
 * - samples throughput ([ThroughputSampler]) and feeds the best sample to the network profile;
 * - keeps a warm standby proven on hard networks ([WarmStandby]);
 * - decides proactive rotation ([RotationPolicy]: before the learned or default kill window, or on an early trigger);
 * - prepares the next path make-before-break: diverse ([DiversityGuard]), not resting ([BurnedRoutes]), resolved and
 *   proven by a real request through a separate test core while the running path still carries traffic
 *   ([MakeBeforeBreak.prepare]); only a verified one is switched to ([Hooks.switchTo]), and the route left rests ≥ 10 min;
 * - keeps the running path when nothing verified in time (retry after [RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS]).
 *
 * Generic over the path type so the simulation drives it on virtual time with a fake network; the service passes
 * VlessProfile and its own hooks. A Stop ([Hooks.stop]) ends it at once; it never tears the tunnel down itself.
 */
class AutopilotLoop<P : Any>(
    private val network: String,
    private val hard: Boolean,
    private val clock: () -> Long,
    private val burned: BurnedRoutes,
    private val standby: WarmStandby<P>,
    private val routeId: (P) -> String,
    private val signature: (P) -> DiversityGuard.Signature,
    private val label: (P) -> String,
    /** The rotation plan for a fresh path (a new jitter every time). */
    private val planFor: () -> RotationPolicy.Plan,
    private val tickMs: Long = TICK_MS,
    /**
     * Autopilot v2: keep the standby proven on this network even when it is not hard (the Autopilot setting is on). The
     * rotation plan still follows [hard]; only the standby's upkeep (one small request a minute) widens.
     */
    private val keepWarm: Boolean = hard,
    /** How often the standby is re-proved (the on-device agent tunes it per network, within 30–120 s). */
    private val standbyRefreshMs: () -> Long = { WarmStandby.REFRESH_MS }
) {
    enum class SwitchResult {
        /** The new path carries traffic behind the same TUN; the loop goes on with it. */
        SWAPPED,
        /** The switch was handed to the connect path (TUN rebuild); this loop ends, the new session starts its own. */
        HANDED_OFF,
        /** The switch did not carry traffic; the old path is back (or the failover takes over). */
        FAILED
    }

    class Hooks<P : Any>(
        val running: () -> P?,
        val rxBytes: () -> Long,
        val totalBytes: () -> Long,
        val rttMs: () -> Long? = { null },
        val failedProbes: () -> Int = { 0 },
        /** The saved pool for this network, best scored first (UDP, plain and frozen paths already left out). */
        val candidates: suspend () -> List<P>,
        val resolve: suspend (P) -> P?,
        val verify: suspend (List<P>) -> List<Long?>,
        val switchTo: suspend (owner: P, path: P, latencyMs: Long, reason: RotationPolicy.Reason) -> SwitchResult,
        val onThroughput: (P, Long) -> Unit = { _, _ -> },
        val log: (String) -> Unit = {},
        val stop: () -> Boolean,
        /** Issue #463: false while the switch-loop back-off holds ([ChurnGuard.mayLeave]); no rotation starts then. */
        val mayLeave: () -> Boolean = { true },
        /** Autopilot v2: the warm standby became ready (true) or was lost (false), for the status line. */
        val onStandby: (Boolean) -> Unit = {}
    )

    data class Rotation(val atMs: Long, val sessionMs: Long, val from: String, val to: String?, val reason: RotationPolicy.Reason,
                        val prepareMs: Long, val result: SwitchResult?)

    /** Every rotation attempt of this loop (for the report and the tests). */
    val rotations = mutableListOf<Rotation>()

    var plan: RotationPolicy.Plan = planFor()
        private set

    /** Runs until [Hooks.stop], a hand-off, or the running path disappears. */
    suspend fun run(h: Hooks<P>) {
        var current = h.running() ?: return
        var previousSig: DiversityGuard.Signature? = null
        var pathStartedAt = clock()
        var bytesAtStart = h.totalBytes()
        var sampler = ThroughputSampler()
        var lastRotationAt = 0L
        var holdUntil = 0L
        var baselineRtt: Long? = null
        h.log("autopilot: ${plan.describe()}")
        while (!h.stop()) {
            delay(tickMs)
            if (h.stop()) return
            val now = clock()
            val running = h.running() ?: return
            if (routeId(running) != routeId(current)) {
                // Someone else (the failover) switched: start over on the new path.
                current = running; pathStartedAt = now; bytesAtStart = h.totalBytes(); sampler = ThroughputSampler(); plan = planFor()
                baselineRtt = null
                continue
            }
            sampler.observe(now, h.rxBytes())?.let { h.onThroughput(current, it) }
            val rtt = h.rttMs()
            if (rtt != null && rtt > 0 && (baselineRtt == null || rtt < baselineRtt!!)) baselineRtt = rtt
            val inputs = RotationPolicy.Inputs(
                sessionMs = now - pathStartedAt,
                bytes = (h.totalBytes() - bytesAtStart).coerceAtLeast(0),
                throughputKbps = sampler.droppedKbps(),
                baselineKbps = sampler.baselineKbps,
                rttMs = rtt, baselineRttMs = baselineRtt,
                failedProbes = h.failedProbes(),
                sinceLastRotationMs = if (lastRotationAt == 0L) Long.MAX_VALUE else now - lastRotationAt
            )
            val reason = if (now < holdUntil) null else RotationPolicy.decide(plan, inputs)
            if (reason == null) {
                // One failed real check: the watchdog may declare the path dead within seconds, so the standby is proven
                // now and the failover can switch to it at once (WarmStandby.direct) instead of preparing from cold.
                val suspect = inputs.failedProbes > 0 && standby.direct(network, routeId(current)) == null
                if (suspect || standby.refreshDue(network, keepWarm, standbyRefreshMs().coerceIn(30_000L, 120_000L))) refreshStandby(h, current)
                continue
            }
            if (!h.mayLeave()) {
                h.log("autopilot: ${reason.label}, but recent switches did not hold on this network; staying on ${label(current)} " +
                    "for now (switch-loop back-off)")
                rotations += Rotation(clock(), inputs.sessionMs, label(current), null, reason, 0, null)
                holdUntil = clock() + RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS
                continue
            }
            val began = clock()
            val pool = nextCandidates(h, current, previousSig)
            if (pool.isEmpty()) {
                h.log("autopilot: ${reason.label}, but no other path is free on this network; staying")
                rotations += Rotation(began, inputs.sessionMs, label(current), null, reason, 0, null)
                holdUntil = clock() + RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS
                continue
            }
            val prepared = MakeBeforeBreak<P>(clock = clock).prepare(pool, label, h.resolve, h.verify, h.stop)
            if (prepared.stopped || h.stop()) return
            val win = prepared.winner
            if (win == null && prepared.notRun != null) {
                // Build 222 logged "1 checked in 5-8 ms" when the check never ran: a non-run is never reported as a check.
                h.log("autopilot: ${reason.label}; the replacement check did not run (${prepared.notRun}); nothing was " +
                    "verified, keeping ${label(current)}")
                rotations += Rotation(began, inputs.sessionMs, label(current), null, reason, prepared.elapsedMs, null)
                holdUntil = clock() + RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS
                continue
            }
            if (win == null) {
                h.log("autopilot: ${reason.label}; no next path verified in ${prepared.elapsedMs} ms (${prepared.tried} checked); " +
                    "keeping ${label(current)}")
                rotations += Rotation(began, inputs.sessionMs, label(current), null, reason, prepared.elapsedMs, SwitchResult.FAILED)
                holdUntil = clock() + RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS
                continue
            }
            prepared.runnersUp.firstOrNull()?.let { standby.offer(it.owner, it.path, network, routeId(it.owner), it.latencyMs) }
            h.log("autopilot: ${reason.label} after ${inputs.sessionMs / 1000} s; ${label(win.owner)} verified in ${win.latencyMs} ms " +
                "while ${label(current)} still carried traffic; switching")
            val result = h.switchTo(win.owner, win.path, win.latencyMs, reason)
            rotations += Rotation(began, inputs.sessionMs, label(current), label(win.owner), reason, prepared.elapsedMs, result)
            when (result) {
                SwitchResult.SWAPPED -> {
                    lastRotationAt = clock()
                    burned.burn(network, routeId(current), BurnedRoutes.Why.ROTATED)
                    if (standby.peek()?.id == routeId(win.owner)) standby.clear()
                    previousSig = signature(current)
                    current = win.owner
                    pathStartedAt = clock(); bytesAtStart = h.totalBytes(); sampler = ThroughputSampler(); plan = planFor()
                    baselineRtt = null
                    h.log("autopilot: now on ${label(current)}; ${plan.describe()}")
                }
                SwitchResult.HANDED_OFF -> {
                    burned.burn(network, routeId(current), BurnedRoutes.Why.ROTATED)
                    return
                }
                SwitchResult.FAILED -> {
                    burned.burn(network, routeId(win.owner), BurnedRoutes.Why.FAILED_SWITCH)
                    holdUntil = clock() + RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS
                }
            }
        }
    }

    /** The next-path pool: not the running path, not resting here, diverse from the running and the previous path. */
    private suspend fun nextCandidates(h: Hooks<P>, current: P, previousSig: DiversityGuard.Signature?): List<P> {
        val all = runCatching { h.candidates() }.getOrDefault(emptyList()).filter { routeId(it) != routeId(current) }
        // Resting routes stay out; when every other route rests, the one free soonest comes back (better than a death).
        val free = burned.usable(network, all, routeId)
        val ordered = DiversityGuard.order(free, signature(current), previousSig, signature)
        val warm = standby.usable(network, routeId(current))?.owner?.takeIf { w -> ordered.any { routeId(it) == routeId(w) } }
        return (listOfNotNull(warm) + ordered).distinctBy(routeId).take(MakeBeforeBreak.WIDTH)
    }

    private suspend fun refreshStandby(h: Hooks<P>, current: P) {
        val next = nextCandidates(h, current, null).firstOrNull() ?: return
        val path = runCatching { h.resolve(next) }.getOrNull() ?: return
        val latency = try { h.verify(listOf(path)).firstOrNull() } catch (e: MakeBeforeBreak.NotRun) {
            // The check could not run: no evidence either way, the standby is neither offered nor marked failed.
            return
        } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
        if (latency != null) standby.offer(next, path, network, routeId(next), latency)
        else standby.recheck(routeId(next), null)
        runCatching { h.onStandby(standby.usable(network, routeId(current)) != null) }
    }

    companion object {
        /** Fast enough to prove the standby between the watchdog's first failed check and its verdict. */
        const val TICK_MS = 2_000L
    }
}
