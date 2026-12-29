package com.example.vpn.autopilot

import com.example.vpn.autopilot.AutopilotFixtures.IRANCELL
import com.example.vpn.netaware.ConnectBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests of the MAXIMUS Autopilot pieces: state machine timeouts, rotation policy, sampler, standby, core swap. */
class AutopilotUnitsTest {
    private var now = 0L

    // ---- State machine: no state without a hard timeout, Stop wins everywhere -------------------------------------

    @Test fun everyStateButIdleHasAHardTimeoutAndAnExit() {
        val m = AutopilotMachine({ now }, learned = { true })
        AutopilotMachine.State.entries.filter { it != AutopilotMachine.State.IDLE }.forEach { s ->
            val limit = m.limitMs(s)
            assertNotNull("$s has a deadline", limit)
            assertTrue("$s deadline $limit ms", limit!! in 1_000L..AutopilotMachine.RETRY_MAX_MS)
            assertNotNull("$s expires somewhere", m.onExpiry(s))
        }
        assertNull(m.limitMs(AutopilotMachine.State.IDLE))
        assertEquals(ConnectBudget.SAVED_PHASE_LEARNED_MS, m.limitMs(AutopilotMachine.State.RACE))
        assertEquals(ConnectBudget.SAVED_PHASE_UNKNOWN_MS, AutopilotMachine({ now }, learned = { false }).limitMs(AutopilotMachine.State.RACE))
        assertEquals(15_000L, m.limitMs(AutopilotMachine.State.FAILOVER))
    }

    @Test fun preparingCanNeverHang_theMachineAlwaysMovesOnOrKeepsTheRunningPath() {
        val m = AutopilotMachine({ now })
        assertTrue(m.enter(AutopilotMachine.State.FINGERPRINT, "connect"))
        // Nothing answers anywhere: walk virtual time and let only the deadlines move the machine.
        val seen = mutableListOf(m.state)
        repeat(12) {
            now += m.remainingMs()!!
            m.tick()?.let { seen += it }
        }
        assertEquals(AutopilotMachine.State.RACE, seen[1])
        assertEquals(AutopilotMachine.State.RESCUE, seen[2])
        assertEquals(AutopilotMachine.State.FAILED, seen[3])
        assertEquals("a clear failure retries with backoff, never stays", AutopilotMachine.State.RACE, seen[4])
        // Connected: a preparation that finds nothing in time goes back to watching the running path.
        val c = AutopilotMachine({ now })
        c.enter(AutopilotMachine.State.RACE, "x"); c.enter(AutopilotMachine.State.WATCH, "verified")
        c.enter(AutopilotMachine.State.PREPARE_NEXT, "rotation due")
        now += c.remainingMs()!!
        assertEquals(AutopilotMachine.State.WATCH, c.tick())
        // A switch whose check does not pass in time becomes a failover, then rescue.
        c.enter(AutopilotMachine.State.PREPARE_NEXT, "rotation due"); c.enter(AutopilotMachine.State.SWITCH, "verified next")
        now += c.remainingMs()!!
        assertEquals(AutopilotMachine.State.FAILOVER, c.tick())
        now += c.remainingMs()!!
        assertEquals(AutopilotMachine.State.RESCUE, c.tick())
    }

    @Test fun aManualStopWinsFromEveryStateAtOnce() {
        AutopilotMachine.State.entries.forEach { s ->
            val m = AutopilotMachine({ now })
            // Force the state through allowed transitions where needed.
            when (s) {
                AutopilotMachine.State.IDLE -> Unit
                AutopilotMachine.State.FINGERPRINT -> m.enter(s, "x")
                AutopilotMachine.State.RACE -> m.enter(s, "x")
                AutopilotMachine.State.WATCH -> { m.enter(AutopilotMachine.State.RACE, "x"); m.enter(s, "x") }
                AutopilotMachine.State.PREPARE_NEXT -> { m.enter(AutopilotMachine.State.RACE, "x"); m.enter(AutopilotMachine.State.WATCH, "x"); m.enter(s, "x") }
                AutopilotMachine.State.SWITCH -> { m.enter(AutopilotMachine.State.RACE, "x"); m.enter(AutopilotMachine.State.WATCH, "x")
                    m.enter(AutopilotMachine.State.PREPARE_NEXT, "x"); m.enter(s, "x") }
                AutopilotMachine.State.FAILOVER -> { m.enter(AutopilotMachine.State.RACE, "x"); m.enter(AutopilotMachine.State.WATCH, "x"); m.enter(s, "x") }
                AutopilotMachine.State.RESCUE -> { m.enter(AutopilotMachine.State.RACE, "x"); m.enter(s, "x") }
                AutopilotMachine.State.FAILED -> { m.enter(AutopilotMachine.State.RACE, "x"); m.enter(s, "x") }
            }
            assertEquals(s, m.state)
            m.stop()
            assertEquals("Stop from $s", AutopilotMachine.State.IDLE, m.state)
            assertEquals("manual stop", m.history().last().reason)
        }
    }

    @Test fun illegalTransitionsAreRefused() {
        val m = AutopilotMachine({ now })
        assertFalse("no switch without a verified next path", m.enter(AutopilotMachine.State.SWITCH, "x"))
        m.enter(AutopilotMachine.State.RACE, "x")
        assertFalse(m.enter(AutopilotMachine.State.SWITCH, "x"))
        assertEquals(AutopilotMachine.State.RACE, m.state)
        assertEquals(30_000L, AutopilotMachine.retryBackoffMs(1))
        assertEquals(60_000L, AutopilotMachine.retryBackoffMs(2))
        assertEquals(AutopilotMachine.RETRY_MAX_MS, AutopilotMachine.retryBackoffMs(9))
    }

    // ---- Rotation policy -------------------------------------------------------------------------------------------

    @Test fun defaultRotationIs120To150sWithFifteenPercentJitter() {
        for (pick in listOf(0.0, 0.3, 1.0)) for (j in listOf(0.0, 0.5, 1.0)) {
            val p = RotationPolicy.plan(emptyList(), emptyList(), hard = true, lastDeathAt = 0, now = 1, pick = pick, jitter = j)
            assertEquals(RotationPolicy.Basis.DEFAULT, p.basis)
            val base = 120_000L + (30_000L * pick).toLong()
            assertEquals(RotationPolicy.jittered(base, j), p.intervalMs)
            assertTrue("$pick/$j -> ${p.intervalMs}", p.intervalMs!! in 102_000L..172_500L)
        }
        assertEquals(102_000L, RotationPolicy.jittered(120_000L, 0.0))
        assertEquals(172_500L, RotationPolicy.jittered(150_000L, 1.0))
    }

    @Test fun learnedRotationIsTheTenthPercentileMinusTwentyPercentWithinFloorAndCap() {
        val deaths = listOf(300_000L, 200_000L, 250_000L, 900_000L)
        val p = RotationPolicy.plan(deaths, emptyList(), hard = true, lastDeathAt = 0, now = 1, pick = 0.5, jitter = 0.5)
        assertEquals(160_000L, p.intervalMs)
        val tiny = RotationPolicy.plan(listOf(40_000L, 45_000L, 50_000L), emptyList(), hard = true, lastDeathAt = 0, now = 1, pick = 0.5, jitter = 1.0)
        assertEquals("floor", RotationPolicy.FLOOR_MS, tiny.intervalMs)
        val huge = RotationPolicy.plan(listOf(3_600_000L, 3_700_000L, 4_000_000L), emptyList(), hard = true, lastDeathAt = 0, now = 1, pick = 0.5, jitter = 1.0)
        assertEquals("cap", RotationPolicy.CAP_MS, huge.intervalMs)
        assertEquals(200_000L, RotationPolicy.quantile(deaths, 0.10))
    }

    @Test fun earlyTriggersFireOnThroughputDropRttSpikeAndTwoFailedProbes() {
        val base = RotationPolicy.Inputs(sessionMs = 60_000, bytes = 0)
        assertNull(RotationPolicy.early(base))
        assertEquals(RotationPolicy.Reason.THROUGHPUT_DROP, RotationPolicy.early(base.copy(throughputKbps = 300, baselineKbps = 1_600)))
        assertNull("a small drop is noise", RotationPolicy.early(base.copy(throughputKbps = 1_000, baselineKbps = 1_600)))
        assertEquals(RotationPolicy.Reason.RTT_SPIKE, RotationPolicy.early(base.copy(rttMs = 2_000, baselineRttMs = 300)))
        assertNull(RotationPolicy.early(base.copy(rttMs = 700, baselineRttMs = 300)))
        assertEquals(RotationPolicy.Reason.FAILED_PROBES, RotationPolicy.early(base.copy(failedProbes = 2)))
        assertNull("anti-flap gap", RotationPolicy.early(base.copy(failedProbes = 2, sinceLastRotationMs = 10_000)))
        assertNull("first seconds are noisy", RotationPolicy.early(base.copy(sessionMs = 5_000, throughputKbps = 10, baselineKbps = 1_600)))
        val plan = RotationPolicy.Plan(120_000L, 10_000_000L, RotationPolicy.Basis.DEFAULT)
        assertEquals(RotationPolicy.Reason.VOLUME, RotationPolicy.decide(plan, base.copy(bytes = 10_000_000)))
        assertEquals(RotationPolicy.Reason.SCHEDULED, RotationPolicy.decide(plan, base.copy(sessionMs = 120_000)))
        assertNull(RotationPolicy.decide(plan, base))
    }

    // ---- Throughput sampler ------------------------------------------------------------------------------------------

    @Test fun samplerCountsOnlyBusyWindowsAndFlagsASustainedDrop() {
        val s = ThroughputSampler()
        var t = 0L; var rx = 0L
        fun step(bytesPerSec: Long) { t += 5_000; rx += bytesPerSec * 5; s.observe(t, rx) }
        s.observe(t, rx)
        repeat(3) { step(200_000) }
        assertEquals(1_600L, s.baselineKbps)
        step(1_000)                                   // idle: says nothing
        assertEquals(3, s.sampleCount)
        step(25_000)
        assertNull("one slow window is noise", s.droppedKbps())
        step(25_000)
        assertEquals(200L, s.droppedKbps())
        assertEquals(1_600L, s.best)
    }

    // ---- Warm standby -------------------------------------------------------------------------------------------------

    @Test fun standbyIsFreshPerNetworkAndClearedWhenItFails() {
        val w = WarmStandby<String> { now }
        assertTrue("nothing yet on a hard network: prove one", w.refreshDue(IRANCELL, hard = true))
        assertFalse("never on a healthy one", w.refreshDue(IRANCELL, hard = false))
        w.offer("w1", "w1@addr", IRANCELL, "w1", 900)
        assertEquals("w1", w.usable(IRANCELL, "r1")?.owner)
        assertNull("not the running path", w.usable(IRANCELL, "w1"))
        assertNull("per network", w.usable(AutopilotFixtures.MCI, "r1"))
        assertNotNull(w.direct(IRANCELL, "r1"))
        now += WarmStandby.DIRECT_SWITCH_MS
        assertNull("too old for a direct switch", w.direct(IRANCELL, "r1"))
        assertNotNull(w.usable(IRANCELL, "r1"))
        now += WarmStandby.REFRESH_MS
        assertTrue(w.refreshDue(IRANCELL, true))
        now += WarmStandby.FRESH_MS
        assertNull("stale", w.usable(IRANCELL, "r1"))
        w.offer("w1", "w1@addr", IRANCELL, "w1", 900)
        w.recheck("w1", null)
        assertNull(w.peek())
    }

    // ---- Core swap -----------------------------------------------------------------------------------------------------

    @Test fun onlyXrayToXrayOnTheSameMtuKeepsTheTun() {
        val running = CoreSwap.Running(tunOpen = true, nativeXray = true, engineProgram = false, chain = false, overlay = false, amnezia = false, mtu = 1400)
        val next = CoreSwap.Next(runsOnNativeXray = true, needsEngineProgram = false, needsChain = false, needsOverlay = false, mtu = 1400)
        assertEquals(CoreSwap.Mode.HOT_SWAP, CoreSwap.decide(running, next).mode)
        assertEquals(CoreSwap.Mode.REBUILD, CoreSwap.decide(running.copy(engineProgram = true), next).mode)
        assertEquals(CoreSwap.Mode.REBUILD, CoreSwap.decide(running, next.copy(needsEngineProgram = true)).mode)
        assertEquals(CoreSwap.Mode.REBUILD, CoreSwap.decide(running, next.copy(mtu = 1280)).mode)
        assertEquals(CoreSwap.Mode.REBUILD, CoreSwap.decide(running.copy(tunOpen = false), next).mode)
        assertEquals(CoreSwap.Mode.REBUILD, CoreSwap.decide(running.copy(nativeXray = false), next).mode)
        assertTrue(CoreSwap.HOT_SWAP_BUDGET_MS < AutopilotMachine.SWITCH_MS)
    }

    @Test fun rescueWindowKeepsTheLaterRoundsReserves() {
        val all = RescueLadder.Pending(light = true, heavy = true, deferred = true)
        assertEquals(18_000L, all.reserveMs)
        assertEquals(5_000L, RescueLadder.window(10_000L, 23_000L, all))
        assertNull("less than an engine needs: skipped, its time stays with the later rungs", RescueLadder.window(10_000L, 20_000L, all))
        assertEquals(10_000L, RescueLadder.window(10_000L, 25_000L, RescueLadder.Pending(false, false, false)))
    }
}
