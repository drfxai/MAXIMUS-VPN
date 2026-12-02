package com.drfxai.maximus.core

import com.drfxai.maximus.core.failure.FailureClassifier
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.failure.PsiphonDialSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real-PC test, 2026-12-02: a Shir o Khorshid timeout read as a bare ENGINE_TIMEOUT with no detail. */
class ShirokhorshidTimeoutTest {
    private fun dial(protocol: String) =
        """{"data":{"candidateNumber":1,"diagnosticID":"x","establishedTunnelsCount":0,"networkType":"WIRED","protocol":"$protocol","region":"DE"},"noticeType":"ConnectingServer","timestamp":"t"}"""

    @Test fun shirokhorshidTimeoutIsNoTunnelWithDials() {
        val lines = listOf(dial("FRONTED-MEEK-OSSH"), dial("OSSH"), dial("FRONTED-MEEK-OSSH"),
            """{"data":{"message":"x"},"noticeType":"Info","timestamp":"t"}""")
        val f = FailureClassifier.classify("shirokhorshid", null, lines, timedOut = true)
        assertEquals(FailureCode.PSIPHON_NO_TUNNEL, f.code)
        assertEquals("dialed 3 server(s) (FRONTED-MEEK-OSSH×2, OSSH×1), none answered in time; last notice: Info", f.detail)
    }

    @Test fun psiphonStillNoTunnelAndOtherTimeoutsUnchanged() {
        assertEquals(FailureCode.PSIPHON_NO_TUNNEL, FailureClassifier.classify("psiphon", null, emptyList(), true).code)
        assertEquals("", FailureClassifier.classify("psiphon", null, emptyList(), true).detail)
        assertEquals(FailureCode.ENGINE_TIMEOUT, FailureClassifier.classify("chain-node", null, emptyList(), true).code)
    }

    @Test fun summaryWithoutDialsNamesLastNotice() {
        val s = PsiphonDialSummary.of(listOf("""{"data":{},"noticeType":"RequestingTactics","timestamp":"t"}""", "plain line"))
        assertEquals("last notice: RequestingTactics", s)
        assertTrue(PsiphonDialSummary.of(listOf("no json here")).isEmpty())
    }
}
