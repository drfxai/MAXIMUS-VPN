package com.example.vpn.smart

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #463: two failed checks in a row (or one with nothing received) switch; the old "three failures in three
 * minutes" rule is gone. Build 150's intermittent case (lucky small requests between failures) still switches, now on
 * three strikes inside one minute.
 */
class StrikeWindowTest {
    private var now = 0L
    private fun window() = StrikeWindow(clock = { now })

    @Test fun twoConsecutiveFailuresSwitch() {
        val w = window()
        w.fail(); now += WatchPolicy.RECHECK_INTERVAL_MS
        assertFalse("one failed check alone is not enough", w.shouldSwitch())
        w.fail()
        assertTrue(w.shouldSwitch())
    }

    @Test fun oneFailureWithNothingReceivedNoLongerSwitchesAlone() {
        // Build 222: an idle phone receives nothing, so "one failure with nothing received" tore healthy paths down on a
        // single 4 s timeout. It now only asks for the next check at once; the second real failure decides.
        val w = window()
        w.fail(zeroThroughput = true)
        assertFalse(w.shouldSwitch())
        assertTrue(w.nothingReceivedOnFailure())
        now += WatchPolicy.RECHECK_INTERVAL_MS
        w.fail(zeroThroughput = true)
        assertTrue(w.shouldSwitch())
    }

    @Test fun threeIntermittentFailuresInsideAMinuteSwitchEvenWithPassesBetween() {
        val w = window()
        assertEquals(1, w.fail()); now += 5_000
        w.pass(); now += 5_000                        // one small request got through
        assertEquals(2, w.fail()); now += 5_000
        w.pass(); now += 5_000
        assertFalse(w.shouldSwitch())
        assertEquals("a pass never erases strikes inside the window", 3, w.fail())
        assertTrue(w.shouldSwitch())
    }

    @Test fun strikesAgeOutOfTheOneMinuteWindow() {
        val w = window()
        w.fail(); w.pass(); now += 31_000
        w.fail(); w.pass(); now += StrikeWindow.WINDOW_MS - 30_000   // the first strike is now older than the window
        assertEquals(2, w.fail())
        assertFalse(w.shouldSwitch())
    }

    @Test fun theOldThreeMinuteRuleIsGone() {
        val w = window()
        w.fail(); w.pass(); now += 70_000
        w.fail(); w.pass(); now += 70_000
        w.fail()
        assertFalse("three failures spread over three minutes no longer switch", w.shouldSwitch())
    }

    @Test fun aPassEndsTheRunOfFailuresForTheRecheckCadence() {
        val w = window()
        w.fail()
        assertEquals(1, w.consecutive())
        w.pass()
        assertEquals(0, w.consecutive())
        assertEquals(1, w.count())
    }

    @Test fun onlySustainedRealPassesClearTheWindow() {
        val w = window()
        w.fail()
        w.pass(); w.pass()
        assertEquals(1, w.count())
        w.pass()
        assertEquals(0, w.count())
    }

    @Test fun passiveSkipsAreAllowedOnlyWithNoStrikeInTheWindow() {
        val w = window()
        assertTrue(w.maySkip())
        w.fail()
        w.pass()
        assertFalse("a strike inside the window forces real checks", w.maySkip())
        now += StrikeWindow.WINDOW_MS
        assertTrue(w.maySkip())
    }

    @Test fun resetStartsOver() {
        val w = window()
        w.fail(zeroThroughput = true); w.fail()
        w.reset()
        assertEquals(0, w.count())
        assertEquals(0, w.consecutive())
        assertFalse(w.shouldSwitch())
        assertEquals("0/2 in a row, 0 in 1 min", w.describe())
    }
}
