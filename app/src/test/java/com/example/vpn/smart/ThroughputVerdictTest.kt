package com.example.vpn.smart

import com.example.vpn.smart.ThroughputVerdict.Read
import com.example.vpn.smart.ThroughputVerdict.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThroughputVerdictTest {
    private fun read(bytes: Long, quiet: Long, complete: Boolean = false, elapsed: Long = 10_000) =
        Read(reached = true, bytes = bytes, elapsedMs = elapsed, quietMs = quiet, complete = complete)

    @Test fun aWholeOrLargeEnoughDownloadPasses() {
        assertEquals(Verdict.PASSED, ThroughputVerdict.judge(read(ThroughputVerdict.PAYLOAD_BYTES.toLong(), 0, complete = true, elapsed = 900)))
        assertEquals(Verdict.PASSED, ThroughputVerdict.judge(read(70_000, 5_000)))
    }

    @Test fun nothingAfterTheTunnelAnsweredIsASilentTunnel() {
        val v = ThroughputVerdict.judge(read(0, 10_000))
        assertEquals(Verdict.SILENT, v)
        assertTrue(v.dead)
        assertTrue(ThroughputVerdict.fails(v, slowEngine = false))
        // Even a DNS tunnel that moved nothing at all failed.
        assertTrue(ThroughputVerdict.fails(v, slowEngine = true))
    }

    @Test fun aReadThatStopsWithinTenPacketsIsTheEarlyCutoff() {
        // ~10 full-size packets then nothing: MahsaNet's graylist throttle.
        val v = ThroughputVerdict.judge(read(14_480, 6_000))
        assertEquals(Verdict.EARLY_CUTOFF, v)
        assertTrue(ThroughputVerdict.fails(v, slowEngine = false))
        assertFalse(ThroughputVerdict.fails(v, slowEngine = true))
        assertEquals(BlockSignature.Pattern.EARLY_FLOW_CUTOFF, ThroughputVerdict.pattern(v))
    }

    @Test fun moreThenQuietIsAStallKeptAsDegraded() {
        val v = ThroughputVerdict.judge(read(40_000, 4_000))
        assertEquals(Verdict.STALLED, v)
        assertFalse(v.dead)
        assertTrue(ThroughputVerdict.degraded(v, slowEngine = false))
        assertFalse(ThroughputVerdict.degraded(v, slowEngine = true))
    }

    @Test fun bytesStillArrivingAtTheDeadlineAreSlowNotDead() {
        assertEquals(Verdict.SLOW, ThroughputVerdict.judge(read(9_000, 300)))
        assertFalse(ThroughputVerdict.fails(Verdict.SLOW, slowEngine = false))
    }

    @Test fun anUnreachedReferenceIsNotTested() {
        assertEquals(Verdict.NOT_TESTED, ThroughputVerdict.judge(Read.notReached("SOCKS reply 4")))
        assertFalse(ThroughputVerdict.fails(Verdict.NOT_TESTED, slowEngine = false))
    }

    @Test fun oneBlockedReferenceCannotCondemnAWorkingEngine() {
        val silent = read(0, 7_000)
        val passed = read(ThroughputVerdict.PAYLOAD_BYTES.toLong(), 0, complete = true)
        assertEquals(Verdict.PASSED, ThroughputVerdict.combine(listOf(silent, passed)).first)
        // Silence on one, a stall on the other: the more hopeful one decides.
        assertEquals(Verdict.STALLED, ThroughputVerdict.combine(listOf(silent, read(30_000, 3_000))).first)
        // Silence on every reference that was reached.
        assertEquals(Verdict.SILENT, ThroughputVerdict.combine(listOf(silent, Read.notReached("refused"), silent)).first)
        assertEquals(Verdict.NOT_TESTED, ThroughputVerdict.combine(listOf(Read.notReached("a"), Read.notReached("b"))).first)
        assertEquals(Verdict.NOT_TESTED, ThroughputVerdict.combine(emptyList()).first)
    }

    @Test fun describeNamesBytesAndTiming() {
        val r = read(14_480, 6_000)
        val line = ThroughputVerdict.describe(ThroughputVerdict.judge(r), r)
        assertTrue(line, line.contains("14 KB") && line.contains("6000 ms"))
    }
}

class StallWatchTest {
    @Test fun anIdlePhoneNeverTriggersACheck() {
        val w = StallWatch(quietMs = 20_000, minSentBytes = 6_000, cooldownMs = 45_000)
        assertEquals(StallWatch.Signal.NONE, w.observe(0, 1_000, 1_000))
        // Nothing received and nothing sent for a minute.
        for (t in 1..60) assertEquals(StallWatch.Signal.NONE, w.observe(t * 1_000L, 1_000, 1_200))
    }

    @Test fun appsSendingWhileNothingComesBackTriggersOneCheck() {
        val w = StallWatch(quietMs = 20_000, minSentBytes = 6_000, cooldownMs = 45_000)
        w.observe(0, 50_000, 10_000)
        var signals = 0
        for (t in 1..30) if (w.observe(t * 1_000L, 50_000, 10_000 + t * 500L) == StallWatch.Signal.CHECK) signals++
        assertEquals(1, signals)
    }

    @Test fun aDeadCheckMovesOnAndCooldownSpacesTheNext() {
        val w = StallWatch(quietMs = 20_000, minSentBytes = 6_000, cooldownMs = 45_000)
        w.observe(0, 50_000, 10_000)
        assertEquals(StallWatch.Signal.CHECK, w.observe(21_000, 50_000, 30_000))
        assertTrue(w.checked(25_000, ThroughputVerdict.Verdict.SILENT))
        assertEquals(1, w.deadChecks)
        // Within the cooldown: no new check.
        assertEquals(StallWatch.Signal.NONE, w.observe(60_000, 50_000, 60_000))
        assertEquals(StallWatch.Signal.CHECK, w.observe(71_000, 50_000, 70_000))
    }

    @Test fun aPassingCheckOrNewDataReArms() {
        val w = StallWatch(quietMs = 20_000, minSentBytes = 6_000, cooldownMs = 45_000)
        w.observe(0, 50_000, 10_000)
        assertEquals(StallWatch.Signal.CHECK, w.observe(21_000, 50_000, 30_000))
        assertFalse(w.checked(22_000, ThroughputVerdict.Verdict.PASSED))
        assertEquals(0, w.deadChecks)
        // New data restarts the quiet clock.
        assertEquals(StallWatch.Signal.NONE, w.observe(70_000, 60_000, 40_000))
        assertEquals(StallWatch.Signal.NONE, w.observe(80_000, 60_000, 60_000))
        assertEquals(StallWatch.Signal.CHECK, w.observe(91_000, 60_000, 60_000))
    }

    @Test fun aCounterResetIsANewSession() {
        val w = StallWatch(quietMs = 20_000, minSentBytes = 6_000, cooldownMs = 45_000)
        w.observe(0, 50_000, 10_000)
        assertEquals(StallWatch.Signal.NONE, w.observe(19_000, 0, 0))
        assertEquals(StallWatch.Signal.NONE, w.observe(30_000, 0, 20_000))
        assertEquals(StallWatch.Signal.CHECK, w.observe(40_000, 0, 20_000))
    }
}
