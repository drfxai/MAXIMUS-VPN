package com.example.vpn.autopilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463 (build 222): the quality floor, switch-loop control and the honest hot-swap / rescue rules. */
class Issue463QualityAndChurnTest {

    // ---- QualityFloor -------------------------------------------------------------------------------------------------

    @Test fun aSevenKbPerSecondDownloadIsDegradedNotHealthy() {
        // VIP XHTTP Fast on Mokhaberat Wi-Fi: 7 KB/s, the session stayed "healthy" for minutes.
        val a = QualityFloor.classify(QualityFloor.Proof(bytes = 64 * 1024, durationMs = 9_100), upload64kOk = true)
        assertEquals(QualityFloor.Verdict.DEGRADED, a.verdict)
        assertTrue(a.reason, a.reason.contains("below the 50 KB/s floor"))
    }

    @Test fun aFailedUploadAloneIsDegradedAndBothLegsAreConclusive() {
        val fast = QualityFloor.Proof(bytes = 256 * 1024, durationMs = 1_000)
        assertEquals(QualityFloor.Verdict.DEGRADED, QualityFloor.classify(fast, upload64kOk = false).verdict)
        val slow = QualityFloor.Proof(bytes = 64 * 1024, durationMs = 10_000)
        val both = QualityFloor.classify(slow, upload64kOk = false)
        assertTrue(QualityFloor.conclusive(both, upload64kOk = false))
        assertFalse(QualityFloor.conclusive(QualityFloor.classify(slow, upload64kOk = true), upload64kOk = true))
    }

    @Test fun nothingMeasuredOrATinyBodyIsNeverHealthy() {
        assertEquals(QualityFloor.Verdict.UNKNOWN, QualityFloor.classify(null, null).verdict)
        assertEquals(QualityFloor.Verdict.UNKNOWN, QualityFloor.classify(QualityFloor.Proof(0, 5), null).verdict)
        // A 204 answered in 5 ms is not a bulk transfer (build 222: "1 checked in 5-8 ms").
        assertEquals(QualityFloor.Verdict.UNKNOWN, QualityFloor.classify(QualityFloor.Proof(1_024, 5), true).verdict)
        assertEquals(QualityFloor.Verdict.HEALTHY,
            QualityFloor.classify(QualityFloor.Proof(64 * 1024, 500), upload64kOk = true).verdict)
        assertEquals("65536 B in 1000 ms (64 KB/s)", QualityFloor.Proof(65_536, 1_000).describe())
    }

    // ---- ChurnGuard ----------------------------------------------------------------------------------------------------

    private data class Path(val id: String, val host: String)

    @Test fun threeFailedSwapsStopTheLoopWithADoublingBackoff() {
        var t = 1_000_000L
        val g = ChurnGuard(clock = { t })
        assertTrue(g.mayLeave())
        g.beginSwap("a", "b"); t += 20_000; g.pathDied("b")
        g.beginSwap("b", "c"); t += 20_000; g.pathDied("c")
        assertTrue("two failed swaps do not stop the loop", g.mayLeave())
        g.beginSwap("c", "d"); t += 20_000; g.pathDied("d")
        assertEquals(3, g.failedSwaps())
        assertFalse("the third failed swap stops the loop", g.mayLeave())
        assertEquals(ChurnGuard.BACKOFF_BASE_MS, g.backoffRemainingMs())
        t += ChurnGuard.BACKOFF_BASE_MS
        assertTrue(g.mayLeave())
        assertEquals(120_000L, ChurnGuard.backoffMs(1))
        assertEquals(ChurnGuard.BACKOFF_MAX_MS, ChurnGuard.backoffMs(9))
    }

    @Test fun aSwapThatHeldClearsTheLoopAndBecomesLastGood() {
        var t = 0L
        val g = ChurnGuard(clock = { t })
        g.beginSwap("a", "b")
        assertEquals("a" to "b", g.pendingSwap())
        t += 30_000; g.recordGood("b")
        assertNull(g.pendingSwap())
        assertEquals("b", g.lastGood())
        assertEquals(0, g.failedSwaps())
    }

    @Test fun aJustFailedPathIsNotTheNextTargetAndLastGoodGoesFirst() {
        // Build 222: the switch jumped to VIP Tunnel Reality, which had just failed, instead of the good path.
        var t = 0L
        val g = ChurnGuard(clock = { t })
        val good = Path("good", "edge.example.org")
        val dead = Path("vip-reality", "vip.example.net")
        val other = Path("other", "cdn.example.com")
        g.recordGood("good")
        g.recordFailure("vip-reality")
        val order = g.order(listOf(dead, other, good), { it.id }, { it.host }, runningHost = "x.example.io", runningSlow = false)
        assertEquals(listOf(good, other), order)
        // Every target just failed: none is dropped (the list never empties).
        g.recordFailure("good"); g.recordFailure("other")
        assertEquals(3, g.order(listOf(dead, other, good), { it.id }, { it.host }, null, false).size)
        t += ChurnGuard.JUST_FAILED_MS
        assertFalse(g.justFailed("vip-reality"))
    }

    @Test fun onASlowBackendOtherBackendsGoFirst() {
        // Build 222 Wi-Fi: eight profiles in 15 min, all on *.drfxai.top at 4-9 KB/s.
        val g = ChurnGuard(clock = { 0L })
        val same1 = Path("s1", "vip1.drfxai.top")
        val same2 = Path("s2", "edge.drfxai.top")
        val other = Path("o1", "node.other-host.net")
        val order = g.order(listOf(same1, same2, other), { it.id }, { it.host }, runningHost = "cdn.drfxai.top", runningSlow = true)
        assertEquals(other, order.first())
        assertEquals("drfxai.top", ChurnGuard.backendOf("VIP1.drfxai.top."))
        assertEquals("example.co.uk", ChurnGuard.backendOf("a.b.example.co.uk"))
        assertEquals("203.0.113.7", ChurnGuard.backendOf("203.0.113.7"))
        assertEquals(2, ChurnGuard.distinctBackends(listOf("a.drfxai.top", "b.drfxai.top", "c.other.net")))
    }

    @Test fun aNewUserConnectClearsTheLoopState() {
        var t = 0L
        val g = ChurnGuard(clock = { t })
        repeat(3) { i -> g.beginSwap("p$i", "p${i + 1}"); t += 1_000; g.pathDied("p${i + 1}") }
        assertFalse(g.mayLeave())
        g.onUserConnect()
        assertTrue(g.mayLeave())
        assertNull(g.pendingSwap())
    }

    // ---- CoreSwap / RescueLadder ---------------------------------------------------------------------------------------

    @Test fun aHotSwapMustCarryABulkDownload() {
        assertTrue(CoreSwap.bulkAccepts(com.example.vpn.smart.BulkGate.Verdict.PASS))
        assertTrue("no reference measurable: the small request through the TUN stands",
            CoreSwap.bulkAccepts(com.example.vpn.smart.BulkGate.Verdict.INCONCLUSIVE))
        assertFalse(CoreSwap.bulkAccepts(com.example.vpn.smart.BulkGate.Verdict.FAILED))
        assertFalse(CoreSwap.bulkAccepts(com.example.vpn.smart.BulkGate.Verdict.FROZEN))
        assertFalse(CoreSwap.bulkAccepts(null))
        assertEquals(3, CoreSwap.HOT_SWAP_TRIES)
        assertTrue(CoreSwap.HOT_SWAP_WINDOW_MS <= 15_000L)
    }

    @Test fun aFailedDnsTunnelContinuesTheRescueLadderOnce() {
        assertTrue(RescueLadder.continuesAfterFailure(listOf("dnstt"), exact = false, autoFailover = true, alreadyContinued = false))
        assertFalse("the user's own exact pick is unchanged",
            RescueLadder.continuesAfterFailure(listOf("dnstt"), exact = true, autoFailover = true, alreadyContinued = false))
        assertFalse(RescueLadder.continuesAfterFailure(listOf("dnstt"), exact = false, autoFailover = false, alreadyContinued = false))
        assertFalse("once per Connect",
            RescueLadder.continuesAfterFailure(listOf("dnstt"), exact = false, autoFailover = true, alreadyContinued = true))
        assertFalse(RescueLadder.continuesAfterFailure(listOf("psiphon"), exact = false, autoFailover = true, alreadyContinued = false))
        assertFalse(RescueLadder.continuesAfterFailure(emptyList(), exact = false, autoFailover = true, alreadyContinued = false))
    }
}
