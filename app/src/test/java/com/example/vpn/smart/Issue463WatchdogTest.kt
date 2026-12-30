package com.example.vpn.smart

import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.ConnectionVerification
import com.example.vpn.verify.LegResult
import com.example.vpn.diagnostics.FailureStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463 (build 222): watchdog timing, promotion while failing, the quick quality re-check and the bulk gate. */
class Issue463WatchdogTest {

    @Test fun theCapFollowsTheMeasuredLinkBetweenFourAndTenSeconds() {
        assertEquals(WatchPolicy.PROBE_CAP_MS, WatchPolicy.adaptiveProbeCapMs(1_000, null, null))
        assertEquals(7_000L, WatchPolicy.adaptiveProbeCapMs(1_000, 2_000L, null))          // 3 x 2 s + 1 s
        assertEquals(WatchPolicy.MAX_ADAPTIVE_CAP_MS, WatchPolicy.adaptiveProbeCapMs(1_000, 4_000L, 6L * 1024))
        assertEquals(6_000L, WatchPolicy.adaptiveProbeCapMs(1_000, null, 6L * 1024))       // slow link: +2 s
        assertEquals("a dead path gets no extra time", WatchPolicy.PROBE_CAP_MS,
            WatchPolicy.adaptiveProbeCapMs(1_000, 4_000L, 6L * 1024, nothingReceived = true))
        assertEquals("multi-hop routes keep their longer step", 25_000L, WatchPolicy.adaptiveProbeCapMs(25_000, 4_000L, null))
    }

    @Test fun theFirstCheckWaitsOutTheGraceAfterConnect() {
        // Build 222: the first strike came ~9 s after connect.
        assertEquals(WatchPolicy.GRACE_AFTER_CONNECT_MS, WatchPolicy.firstCheckDelayMs(10_000L, 10_000L))
        assertEquals(3_000L.coerceAtLeast(WatchPolicy.HEALTHY_INTERVAL_MS), WatchPolicy.firstCheckDelayMs(10_000L, 19_000L))
        assertEquals(WatchPolicy.HEALTHY_INTERVAL_MS, WatchPolicy.firstCheckDelayMs(10_000L, 60_000L))
    }

    @Test fun aFailureWithNothingReceivedIsRecheckedAtOnceButNeverSwitchesAlone() {
        var t = 0L
        val w = StrikeWindow(clock = { t })
        w.fail(zeroThroughput = true)
        assertFalse(w.shouldSwitch())
        assertEquals(WatchPolicy.IMMEDIATE_RECHECK_MS, WatchPolicy.nextCheckDelayMs(w.consecutive(), w.nothingReceivedOnFailure()))
        t += 250; w.fail(zeroThroughput = true)
        assertTrue(w.shouldSwitch())
        assertEquals(WatchPolicy.HEALTHY_INTERVAL_MS, WatchPolicy.nextCheckDelayMs(0, false))
    }

    @Test fun strikesBelongToOneAttempt() {
        // Build 222: "8 -> 1 -> 8" and "12 -> 2 -> 12" across attempts.
        var t = 0L
        val w = StrikeWindow(clock = { t })
        w.beginAttempt("a1"); w.fail()
        w.beginAttempt("a1")
        assertEquals("the same attempt keeps its strikes", 1, w.consecutive())
        w.beginAttempt("a2")
        assertEquals(0, w.consecutive()); assertEquals(0, w.count())
        w.fail(); w.onVerifiedConnection("a3")
        assertEquals(0, w.count()); assertEquals("a3", w.attempt)
    }

    @Test fun reportedErrorsNeverMakeOneFailedCheckTwoInARow() {
        var t = 0L
        val w = StrikeWindow(clock = { t })
        w.fail()                                   // one real failed check
        t += 500; w.fail(realCheck = false)        // a tunnel error about the same timeout
        t += 500; w.fail(realCheck = false)        // and the early degrade
        assertEquals(1, w.consecutive())
        assertFalse("three strikes but only one real check", w.shouldSwitch())
        t += 500; w.fail()
        assertTrue(w.shouldSwitch())
    }

    // ---- ConnectionVerification.afterCheck ---------------------------------------------------------------------------

    @Test fun onePassingProbeNeverLiftsDegradedWhileTheWatchdogFails() {
        val degraded = ConnectionState(status = ConnectionStatus.DEGRADED, attemptId = "a1", probeFailures = 2)
        val held = ConnectionVerification.afterCheck(degraded, "a1", true, 300, now = 5_000, watchdogFailing = true)
        assertEquals(ConnectionStatus.DEGRADED, held.status)
        assertEquals(300L, held.pingMs)
        assertEquals(ConnectionStatus.CONNECTED,
            ConnectionVerification.afterCheck(degraded, "a1", true, 300, now = 5_000, watchdogFailing = false).status)
        // The first verification of a new attempt is not held back (the watchdog has not started for it).
        val verifying = ConnectionState(status = ConnectionStatus.VERIFYING, attemptId = "a1")
        assertEquals(ConnectionStatus.CONNECTED,
            ConnectionVerification.afterCheck(verifying, "a1", true, 300, now = 5_000, watchdogFailing = true).status)
    }

    // ---- QualityMonitor ----------------------------------------------------------------------------------------------

    private fun input(readings: List<Long?>, upload: Boolean? = null, lantern: Boolean = false, actions: Int = 0,
                      smart: Boolean = true) =
        QualityMonitor.Input(smart, false, lantern, readings, false, actions, null, uploadFailed = upload)

    @Test fun theRecheckFitsInsideTheFifteenSecondReplacementStart() {
        assertTrue(QualityMonitor.RECHECK_DELAY_MS + QualityMonitor.RECHECK_STEP_MS <=
            com.example.vpn.autopilot.QualityFloor.REPLACE_START_MS)
    }

    @Test fun aSlowDownloadWithAFailedUploadMovesAtOnce() {
        val slow = 7L * 1024
        assertEquals(QualityMonitor.Action.NEXT_CANDIDATE, QualityMonitor.decide(input(listOf(slow), upload = true)))
        assertEquals(QualityMonitor.Action.ROTATE_LANTERN_EXIT, QualityMonitor.decide(input(listOf(slow), upload = true, lantern = true)))
        assertEquals("a slow download alone is measured once more", QualityMonitor.Action.RECHECK,
            QualityMonitor.decide(input(listOf(slow), upload = false)))
        assertEquals(QualityMonitor.Action.STAY, QualityMonitor.decide(input(listOf(slow), upload = true, actions = QualityMonitor.MAX_ACTIONS)))
        assertEquals("the user's own pick never moves", QualityMonitor.Action.STAY,
            QualityMonitor.decide(input(listOf(slow), upload = true, smart = false)))
    }

    @Test fun theUploadLegMapsToFailedOrNot() {
        assertEquals(true, QualityMonitor.uploadFailed(LegResult.Failed(FailureStage.TIMEOUT, 0, false, "timeout")))
        assertEquals(false, QualityMonitor.uploadFailed(LegResult.Passed(65_536, 900)))
        assertNull(QualityMonitor.uploadFailed(LegResult.NotTested("x")))
        assertNull(QualityMonitor.uploadFailed(null))
    }

    // ---- BulkGate ----------------------------------------------------------------------------------------------------

    @Test fun zeroBytesFailsTheGateAndAnUnreachableReferenceFallsBack() {
        assertEquals(BulkGate.Verdict.FAILED, BulkGate.verdict(BulkGate.Read.Cut(0, 5_500, timedOut = true, elapsedMs = 5_500)))
        assertEquals(BulkGate.Verdict.FAILED, BulkGate.verdict(BulkGate.Read.Done(0, 300)))
        val unreachable = BulkGate.Read.NotTested("httpbingo.org: ConnectException")
        val measured = BulkGate.Read.Done(BulkGate.DOWNLOAD_BYTES, 900)
        assertFalse(BulkGate.measured(unreachable))
        assertTrue(BulkGate.measured(measured))
        assertEquals(measured, BulkGate.decisive(listOf(unreachable, measured)))
        assertEquals(unreachable, BulkGate.decisive(listOf(unreachable)))
        assertNull(BulkGate.decisive(emptyList()))
        assertTrue(com.example.vpn.verify.TrafficCheck.GATE_DOWNLOADS.size >= 2)
        assertTrue("Cloudflare is the last reference", com.example.vpn.verify.TrafficCheck.GATE_DOWNLOADS.last().cloudflare)
    }
}
