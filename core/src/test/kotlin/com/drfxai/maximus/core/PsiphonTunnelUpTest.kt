package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.PsiphonConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PsiphonTunnelUpTest {
    private fun up(line: String) = PsiphonConfig.TUNNEL_UP.containsMatchIn(line)

    @Test fun matchesTheRealNotice() {
        assertTrue(up("""{"data":{"count":1},"noticeType":"Tunnels","timestamp":"2026-12-01T12:28:10Z"}"""))
        assertTrue(up("""12:28:10 [psiphon] {"data":{"count":2},"noticeType":"Tunnels"}"""))
        assertTrue(up("""{"noticeType":"Tunnels","data":{"count":1}}"""))
    }

    @Test fun ignoresZeroAndOtherNotices() {
        assertFalse(up("""{"data":{"count":0},"noticeType":"Tunnels"}"""))
        assertFalse(up("""{"data":{"count":874,"duration":"321ms"},"noticeType":"CandidateServers"}"""))
        assertFalse(up("""{"data":{"establishedTunnelsCount":0},"noticeType":"ConnectingServer"}"""))
    }
}
