package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.net.NetworkProfile
import com.drfxai.maximus.desktop.ui.failureText
import com.drfxai.maximus.desktop.ui.udpNote
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Failure text follows the one-tap offer, UDP / filtered-network labels, and the self-test's classify lines. */
class RoadmapUiDesktopTest {
    private val all = setOf(EngineId.LANTERN, EngineId.PSIPHON, EngineId.PSIPHON_OVER_LANTERN, EngineId.SHIROKHORSHID, EngineId.SHIROKHORSHID_OVER_LANTERN)

    private fun text(selection: String, lang: String = "en") =
        failureText(FailureCode.PSIPHON_NO_TUNNEL, lang, SmartConnectPlanner.lanternChainOffer(selection, TunnelState.FAILED, all))

    @Test fun psiphonNoTunnelSuggestsOnlyTheOffer() {
        assertEquals("Psiphon built no tunnel in time. Try Psiphon over Lantern.", text(EngineId.PSIPHON.key))
        assertEquals("Psiphon built no tunnel in time. Try Shir o Khorshid over Lantern.", text(EngineId.SHIROKHORSHID.key))
        // The chain that just failed is never suggested again, and nothing else is either.
        assertEquals("Psiphon built no tunnel in time.", text(EngineId.PSIPHON_OVER_LANTERN.key))
        assertEquals("Psiphon built no tunnel in time.", text(EngineId.SHIROKHORSHID_OVER_LANTERN.key))
        assertEquals("Psiphon built no tunnel in time.", text("smart"))
        assertTrue(text(EngineId.PSIPHON.key, "fa").contains("سایفون روی لنترن"))
        assertFalse(text(EngineId.PSIPHON_OVER_LANTERN.key, "fa").contains("لنترن"))
    }

    @Test fun udpConfigsAreLabelled() {
        val wg = Node("w", "w", NodeProtocol.WIREGUARD, "h.example.com", 51820, "{}")
        val tr = Node("t", "t", NodeProtocol.TROJAN, "h.example.com", 443, """{"type":"trojan"}""")
        assertEquals(" · needs UDP", udpNote(wg, "en"))
        assertEquals(" · نیازمند UDP", udpNote(wg, "fa"))
        assertEquals("", udpNote(tr, "en"))
    }

    @Test fun classifyWritesNetLines() {
        val lines = SelfTest.netLines(NetworkProfile(udpWorks = false, quic = "blocked-suspected", cloudflareReached = 2, cloudflareProbed = 3))
        val map = lines.toMap()
        assertTrue(lines.all { it.first.startsWith("net_") })
        assertEquals("false", map["net_udp_works"])
        assertEquals("true", map["net_udp_blocked"])
        assertEquals("cf=2/3", map["net_cloudflare"])
        assertEquals("?", map["net_dns_tampered"])
    }
}
