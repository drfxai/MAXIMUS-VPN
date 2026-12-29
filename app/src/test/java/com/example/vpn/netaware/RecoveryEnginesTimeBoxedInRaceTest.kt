package com.example.vpn.netaware

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #463, section 3.7 (gap left by the first pass): Psiphon / Tor / Lantern held a 300 s window on unknown and heavy
 * networks, and a remembered engine route could run before the saved configs. Each test is named after the failure mode
 * it guards against. The rescue phase is simulated on virtual time with the real [RescueBox], [BudgetedRace],
 * [RescuePlan] and [ConnectBudget].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryEnginesTimeBoxedInRaceTest {

    /** A recovery engine of the fake network: the engines it runs, and whether / when it carries a request. */
    private data class Engine(val id: String, val engines: Set<String>, val carriesAfterMs: Long? = null, val parallel: Boolean = true)

    private val dnstt = Engine("saved-dnstt", setOf("dnstt"))
    private val masque = Engine("recovery-masque", setOf("masque"))
    private val psiphon = Engine("recovery-psiphon", setOf("psiphon"))
    private val lantern = Engine("recovery-radiance", setOf("radiance"))
    private val psiphonOverMasque = Engine("recovery-psiphon-masque", setOf("psiphon", "masque"))
    private val tor = Engine("recovery-tor-snowflake", setOf("tor"), parallel = false)

    private data class Run(val winner: String?, val started: List<String>, val laps: List<BudgetedRace.Lap>, val endedAt: Long)

    /**
     * The rescue phase as LabController runs it in the box: round 1 (DNS tunnels, no-config), round 2 (Psiphon / Tor /
     * Lantern), each cut to the box's round window, then the engines left (Tor runs alone) one by one in their own window.
     * An engine that never answers takes [slowMs] (Psiphon on a heavy filter).
     */
    private suspend fun rescue(box: RescueBox, engines: List<Engine>, clock: () -> Long, slowMs: Long = 120_000L,
                               stop: () -> Boolean = { false }): Run {
        val started = mutableListOf<String>()
        val laps = mutableListOf<BudgetedRace.Lap>()
        val tried = mutableSetOf<String>()
        suspend fun test(e: Engine): String? {
            started += e.id
            val after = e.carriesAfterMs
            return if (after == null) { delay(slowMs); null } else { delay(after); e.id }
        }
        for (round in RescueBox.rounds(engines.filter { it.parallel }) { it.engines }) {
            val window = box.roundWindow(60_000L, clock()) ?: break
            val result = BudgetedRace<String>(perRacerMs = window, totalMs = window, clock = clock)
                .run(round.map { e -> BudgetedRace.Racer<String>(e.id) { test(e) } }, stop)
            laps += result.laps
            tried += round.map { it.id }
            if (result.stopped) return Run(null, started, laps, clock())
            result.winner?.let { return Run(it, started, laps, clock()) }
        }
        for (e in engines.filter { it.id !in tried }) {
            val window = box.engineWindow(if ("tor" in e.engines) 180_000L else 120_000L, clock()) ?: break
            val result = BudgetedRace<String>(perRacerMs = window, totalMs = window, clock = clock)
                .run(listOf(BudgetedRace.Racer<String>(e.id) { test(e) }), stop)
            laps += result.laps
            if (result.stopped) return Run(null, started, laps, clock())
            result.winner?.let { return Run(it, started, laps, clock()) }
        }
        return Run(null, started, laps, clock())
    }

    @Test fun psiphonTorLanternNeverHoldTheOld300sWindowOnAnUnknownNetwork() {
        // Smart Connect time-boxes the rescue on every network, learned or not.
        assertEquals(ConnectBudget.RESCUE_MS, ConnectBudget.recoveryMs(timeBoxed = true, default = 300_000L))
        assertEquals("a manual flow keeps its window", 300_000L, ConnectBudget.recoveryMs(timeBoxed = false, default = 300_000L))
        val box = RescueBox(startedAt = 0L)
        assertTrue(box.totalMs <= 25_000L)
        // Tor's 180 s and Psiphon's long-search window are cut to the per-engine box.
        assertEquals(ConnectBudget.RESCUE_ENGINE_MS, box.engineWindow(180_000L, now = 0L))
        assertEquals(ConnectBudget.RESCUE_ENGINE_MS, box.engineWindow(120_000L, now = 5_000L))
    }

    @Test fun everyRecoveryEngineIsCutToItsBoxAndTheWholeRescueEndsWithin25s() = runTest {
        val clock = { testScheduler.currentTime }
        val box = RescueBox(startedAt = clock())
        val run = rescue(box, listOf(dnstt, masque, psiphon, lantern, psiphonOverMasque, tor), clock)
        assertNull("nothing carries on this network", run.winner)
        assertTrue("rescue phase took ${run.endedAt - box.startedAt} ms", run.endedAt - box.startedAt <= ConnectBudget.RESCUE_MS)
        run.laps.forEach { lap ->
            assertTrue("${lap.label} held ${lap.elapsedMs} ms", lap.elapsedMs <= ConnectBudget.RESCUE_ENGINE_MS)
        }
    }

    @Test fun heavyEnginesNeverStartBeforeTheDnsTunnelAndNoConfigRound() = runTest {
        val clock = { testScheduler.currentTime }
        val rounds = RescueBox.rounds(listOf(psiphon, lantern, masque, psiphonOverMasque, dnstt)) { it.engines }
        assertEquals("light round first, DNS tunnel at its head", listOf("saved-dnstt", "recovery-masque"), rounds[0].map { it.id })
        assertEquals("a chain through Psiphon counts as heavy",
            setOf("recovery-psiphon", "recovery-radiance", "recovery-psiphon-masque"), rounds[1].map { it.id }.toSet())
        val run = rescue(RescueBox(clock()), listOf(psiphon, lantern, masque, dnstt, tor), clock)
        val tiers = run.started.mapNotNull { id ->
            listOf(dnstt, masque, psiphon, lantern, tor).first { it.id == id }.let { RescueBox.tierOf(it.engines) }
        }
        // The saved phase came first (SAVED_TCP, CLEAN_IP), then the rescue tiers in order: no violation.
        assertNull(RescuePlan.violation(listOf(RescuePlan.Tier.SAVED_TCP, RescuePlan.Tier.CLEAN_IP) + tiers))
        assertEquals(RescuePlan.Tier.HEAVY_RECOVERY, tiers.last())
    }

    @Test fun aWorkingLighterMethodEndsTheRescueBeforePsiphonStarts() = runTest {
        val clock = { testScheduler.currentTime }
        val run = rescue(RescueBox(clock()), listOf(psiphon, lantern, masque.copy(carriesAfterMs = 2_000L), dnstt, tor), clock)
        assertEquals("recovery-masque", run.winner)
        assertFalse("Psiphon never started", "recovery-psiphon" in run.started)
        assertEquals(2_000L, run.endedAt)
    }

    @Test fun aRememberedLanternRouteStillWinsInsideTheBoxAfterTheLightRound() = runTest {
        // The route that worked here before is no longer replayed ahead of the saved servers; it wins in round 2.
        val clock = { testScheduler.currentTime }
        val run = rescue(RescueBox(clock()), listOf(dnstt, masque, lantern.copy(carriesAfterMs = 6_000L), psiphon), clock)
        assertEquals("recovery-radiance", run.winner)
        assertTrue(run.endedAt <= ConnectBudget.RESCUE_ENGINE_MS + 6_000L)
    }

    @Test fun stopDuringTheRescueRoundEndsItAtOnce() = runTest {
        val clock = { testScheduler.currentTime }
        var stopped = false
        launch { delay(1_000L); stopped = true }
        val run = rescue(RescueBox(clock()), listOf(dnstt, masque, psiphon), clock, stop = { stopped })
        assertNull(run.winner)
        assertTrue("stopped at ${run.endedAt} ms", run.endedAt <= 1_000L + 2 * BudgetedRace.STOP_POLL_MS)
        assertFalse("no heavy engine started after Stop", "recovery-psiphon" in run.started)
    }

    @Test fun noEngineStartsWithLessThanItsMinimumLeftInTheBox() {
        val box = RescueBox(startedAt = 0L)
        assertEquals(5_000L, box.engineWindow(120_000L, now = 20_000L))
        assertNull(box.engineWindow(120_000L, now = 22_000L))
        assertTrue(box.expired(now = 22_000L))
        assertNull("clean IP / WARP / revival also stop at the box", box.stepWindow(60_000L, now = 24_000L))
        assertEquals(RescueBox.PREP_MS, box.prepWindow(12_000L))
    }

    @Test fun savedPathsAreRacedFirstAndTheUserGetsAClearResultWithinTheConnectBudget() = runTest {
        val clock = { testScheduler.currentTime }
        // Learned network, nothing answers: the saved phase (first wave + saved search) ends by 15 s.
        val learnedPhase = ConnectBudget.savedPhaseMs(learned = true)
        assertTrue(learnedPhase <= 15_000L)
        val wave = BudgetedRace<String>(ConnectBudget.PER_RACER_MS, minOf(ConnectBudget.LEARNED_NETWORK_MS, learnedPhase), clock)
            .run(listOf("Tunnel XHTTP", "Tunnel Reality", "Tunnel WS", "gRPC").map { n -> BudgetedRace.Racer<String>(n) { delay(60_000L); null } })
        assertNull(wave.winner)
        val left = ConnectBudget.savedSearchLeftMs(learned = true, elapsedMs = clock())
        delay(left)                                                // the saved search uses what is left, then stops
        val clearResultAt = clock()
        assertTrue("clear result after $clearResultAt ms on a learned network", clearResultAt <= 15_000L)
        // Unknown heavy network: the clear result comes by 30 s.
        assertTrue(ConnectBudget.savedPhaseMs(learned = false) <= 30_000L)
        assertEquals(0L, ConnectBudget.savedSearchLeftMs(learned = false, elapsedMs = 31_000L))
        // Only then the rescue box opens: it can never delay or block the saved-config race.
        val box = RescueBox(startedAt = clock())
        assertTrue(box.startedAt >= clearResultAt)
        val run = rescue(box, listOf(dnstt, masque, psiphon, tor), clock)
        assertNull(run.winner)
        assertTrue(clock() - clearResultAt <= ConnectBudget.RESCUE_MS)
        assertTrue("whole automatic connect ${clock()} ms", clock() <= ConnectBudget.worstCaseMs(learned = true))
        assertEquals(40_000L, ConnectBudget.worstCaseMs(learned = true))
        assertEquals(55_000L, ConnectBudget.worstCaseMs(learned = false))
    }
}
