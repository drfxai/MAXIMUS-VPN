package com.example

import com.example.vpn.connections.AetherSniProbe
import com.example.vpn.connections.ConnectionEngineRunner
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherSettings
import com.example.vpn.sidecar.AetherSidecar
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Aether 2.5.2: openers, --handshake-via, NAT64 gool exit and the MASQUE name list. */
class AetherV25Test {
    @Test fun openerOnlyOnHttp3AndAutoByDefault() {
        val s = AetherSettings()
        val h3 = s.arguments("h3", false)
        assertEquals("auto", h3[h3.indexOf("--opener") + 1])
        for (carrier in listOf("h2", "wireguard", "gool", "wiw", "mim")) assertFalse(s.arguments(carrier, false).contains("--opener"))
        val stun = s.copy(opener = "stun").arguments("h3", false)
        assertEquals("stun", stun[stun.indexOf("--opener") + 1])
        assertNotNull(s.copy(opener = "bogus").problem())
    }

    @Test fun handshakeViaIsAFallbackUnlessARegionIsChosen() {
        val auto = AetherSettings()
        assertEquals("auto", auto.handshakeVia)
        assertFalse(auto.arguments("h3", false).contains("--handshake-via"))
        assertNull(auto.viaRegion("h3"))
        val de = auto.copy(handshakeVia = "DE")
        val args = de.arguments("h3", false)
        assertEquals("DE", args[args.indexOf("--handshake-via") + 1])
        // The connection move needs QUIC: never on HTTP/2, WireGuard or gool.
        for (carrier in listOf("h2", "wireguard", "gool")) assertFalse(de.arguments(carrier, false).contains("--handshake-via"))
        assertNotNull(auto.copy(handshakeVia = "XX").problem())
        assertNotNull(de.copy(psiphon = "chain").problem())
    }

    @Test fun nat64OnlyForGoolAndOffByDefault() {
        val s = AetherSettings()
        val gool = s.arguments("gool", false)
        assertEquals("off", gool[gool.indexOf("--nat64") + 1])
        val nl = s.copy(nat64 = "NL").arguments("gool", false)
        assertEquals("NL", nl[nl.indexOf("--nat64") + 1])
        assertFalse(s.arguments("h2", false).contains("--nat64"))
        assertNotNull(s.copy(nat64 = "IR").problem())
    }

    @Test fun newOptionsSurviveTheProfile() {
        val settings = AetherSettings(opener = "quic-v2", handshakeVia = "NL", nat64 = "auto")
        val back = AetherSettings.read(ProfileExtras.read(AetherSidecar.profile(advanced = settings)))
        assertEquals(settings, back)
        // Profiles saved before 2.5 read back with the defaults.
        val old = AetherSettings.read(JSONObject().put("scan", "turbo"))
        assertEquals("auto", old.opener); assertEquals("auto", old.handshakeVia); assertEquals("off", old.nat64)
    }

    @Test fun masqueNameListKeepsChatgptFirstAndNoCloudflareDefaultOnIpv4() {
        assertEquals(listOf("chatgpt.com", "www.chess.com"), AetherSniProbe.masqueSniList("chatgpt.com", "ipv4"))
        assertEquals("chatgpt.com", AetherSniProbe.masqueSniList("speedtest.net", "auto")[1])
        assertEquals("speedtest.net", AetherSniProbe.masqueSniList("speedtest.net", "auto")[0])
        for (family in listOf("ipv4", "auto")) assertFalse(AetherSniProbe.IPV6_DEFAULT in
            AetherSniProbe.masqueSniList("chatgpt.com", family).drop(1))
        assertEquals(AetherSniProbe.IPV6_DEFAULT, AetherSniProbe.masqueSniList(AetherSniProbe.IPV6_DEFAULT, "ipv6").first())
        assertEquals(listOf("my.example.org"), AetherSniProbe.masqueSniList("my.example.org", "ipv4", manual = true))
        assertTrue(AetherSniProbe.masqueSniList("chatgpt.com", "ipv4").size <= AetherSniProbe.LIST_SIZE)
    }

    @Test fun servedNameLineIsParsedAndNothingElse() {
        assertEquals("www.chess.com" to "none", AetherSniProbe.parseServed("MAXIMUS_AETHER_SNI:www.chess.com opener=none"))
        assertEquals("chatgpt.com" to "stun+quic-v2", AetherSniProbe.parseServed("MAXIMUS_AETHER_SNI:chatgpt.com opener=stun+quic-v2"))
        assertNull(AetherSniProbe.parseServed("MAXIMUS_AETHER_SNI:custom opener=none"))
        assertNull(AetherSniProbe.parseServed("MAXIMUS_AETHER_SNI:162.159.198.1 opener=none"))
        assertNull(AetherSniProbe.parseServed("best gateway 162.159.198.1:443"))
        AetherSniProbe.noteServed("MAXIMUS_AETHER_SNI:www.chess.com opener=none", now = 5_000)
        assertEquals("www.chess.com", AetherSniProbe.servedSince(4_000, "chatgpt.com"))
        assertEquals("chatgpt.com", AetherSniProbe.servedSince(6_000, "chatgpt.com"))
    }

    @Test fun handshakeViaFallbackIsAutomaticOnly() {
        val auto = AetherSettings()
        assertTrue(ConnectionEngineRunner.handshakeViaEligible(AetherSidecar.ID, true, auto, false, false, psiphonAvailable = true))
        assertFalse(ConnectionEngineRunner.handshakeViaEligible(AetherSidecar.ID, false, auto, false, false, true))
        assertFalse(ConnectionEngineRunner.handshakeViaEligible(AetherSidecar.ID, true, auto, false, false, psiphonAvailable = false))
        assertFalse(ConnectionEngineRunner.handshakeViaEligible(AetherSidecar.ID, true, auto.copy(handshakeVia = "off"), false, false, true))
        assertFalse(ConnectionEngineRunner.handshakeViaEligible(AetherSidecar.ID, true, auto, relayOnly = true, reverseRelay = false, psiphonAvailable = true))
        assertFalse(ConnectionEngineRunner.handshakeViaEligible("psiphon", true, auto, false, false, true))
        val h3 = AetherSidecar.profile(transport = "h3").let { p ->
            p.copy(extraSettings = JSONObject(p.extraSettings).put(AetherSidecar.CLEAN_PEER, "162.159.192.1:443").toString())
        }
        val via = ProfileExtras.read(ConnectionEngineRunner.viaFollowUp(h3))
        assertEquals("h3", via.getString("carrier"))
        assertEquals(AetherSettings.VIA_DEFAULT_REGION, via.getString("handshakeVia"))
        assertFalse(via.has(AetherSidecar.CLEAN_PEER))
        assertEquals(AetherSettings.VIA_DEFAULT_REGION, AetherSettings.read(via).viaRegion("h3"))
    }
}
