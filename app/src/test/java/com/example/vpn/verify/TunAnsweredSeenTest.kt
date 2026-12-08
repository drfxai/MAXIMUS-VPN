package com.example.vpn.verify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 197 Iran test: an answered plain flow through Lantern counts as other apps' traffic seen in the first window. */
class TunAnsweredSeenTest {
    private fun window(dataFlows: Int, unreachable: Int = 0, ended: List<TunForwardMeter.FlowEnd> = emptyList()) =
        TunForwardMeter.Snapshot(at = 10_000, startedAt = 0, downBytes = 2 * 1024, upBytes = 6 * 300L, flows = 6,
            activeFlows = 0, dataFlows = dataFlows, engineUnreachable = unreachable, resets = 0, ended = ended)

    private fun end(seq: Long, kind: TunForwardMeter.FlowKind, ok: Boolean) = TunForwardMeter.FlowEnd(seq, kind, ok, seq.toInt())

    @Test fun smallAnsweredHttpRequestsCount() {
        // "down 2 KB / up 0 KB in 6 flow(s) (3 with data)": below the 32 KB verdict and below httpsSeen.
        val w = window(dataFlows = 3, ended = listOf(end(1, TunForwardMeter.FlowKind.OTHER, true)))
        assertFalse(TunForwarded.httpsSeen(w))
        assertTrue(TunForwarded.answeredSeen(w))
    }

    @Test fun nothingAnsweredOrRefusedOrFailingHttpsDoesNotCount() {
        assertFalse(TunForwarded.answeredSeen(window(dataFlows = 0)))
        assertFalse(TunForwarded.answeredSeen(window(dataFlows = 2, unreachable = 1)))
        assertFalse(TunForwarded.answeredSeen(window(dataFlows = 2, ended = listOf(end(1, TunForwardMeter.FlowKind.TLS, false)))))
        assertTrue(TunForwarded.answeredSeen(window(dataFlows = 2, ended = listOf(end(1, TunForwardMeter.FlowKind.TLS, true)))))
    }
}
