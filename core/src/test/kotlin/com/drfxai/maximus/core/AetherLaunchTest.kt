package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.AetherLaunch
import com.drfxai.maximus.core.engine.AetherLaunch.Carrier
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineBudgets
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.engine.SmartRace
import com.drfxai.maximus.core.engine.Candidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Aether 2.5.2 on Windows: the launch mirrors Android's config-free Aether (AetherSidecar, AetherFirstGateway, #398). */
class AetherLaunchTest {
    private val id = AetherLaunch.Identity("C:\\ProgramData\\MAXIMUS VPN\\engines-data\\aether\\identity.toml", "C:\\x\\wireguard.toml")
    private fun cmd(c: Carrier, psiphon: String? = "C:\\Program Files\\MAXIMUS VPN\\psiphon.exe") =
        AetherLaunch.command("aether.exe", c, 41000, id, psiphon)
    private fun List<String>.after(flag: String) = getOrNull(indexOf(flag) + 1)

    @Test fun automaticLadderIsHttp3ThenHttp2ThenViaPsiphonThenWireGuard() {
        assertEquals(listOf(Carrier.H3, Carrier.H2, Carrier.H3_VIA, Carrier.WIREGUARD), AetherLaunch.ladder("auto"))
        assertEquals(listOf(Carrier.H2), AetherLaunch.ladder("h2"))
        assertEquals(listOf(Carrier.GOOL), AetherLaunch.ladder("gool"))
        assertEquals(AetherLaunch.AUTO_LADDER, AetherLaunch.ladder("nonsense"))
        assertEquals(listOf("auto", "h3", "h2", "h3-via", "wireguard", "gool"), AetherLaunch.MODES)
        // The whole ladder fits the connection's budget.
        assertTrue(AetherLaunch.AUTO_LADDER.sumOf { it.seconds } <= EngineBudgets.seconds(EngineId.AETHER))
    }

    @Test fun everyCarrierUsesTurboScanLoopbackAndTheSavedIdentity() {
        Carrier.entries.forEach { c ->
            val a = cmd(c)
            assertEquals("aether.exe", a.first())
            assertEquals("127.0.0.1:41000", a.after("--bind"))
            assertEquals("turbo", a.after("--scan"))
            assertEquals(id.masque, a.after("--config"))
            assertEquals(id.masque, a.after("--masque-config"))
            assertEquals(id.wireguard, a.after("--wg-config"))
            assertTrue(a.contains("--tls-verify") && a.contains("--dual"))
            // HTTP/2 sends its ClientHello whole: no fragment on any automatic carrier.
            assertFalse(c.key, a.contains("--fragment"))
        }
    }

    @Test fun masqueCarriers() {
        val h3 = cmd(Carrier.H3)
        assertTrue(h3.containsAll(listOf("--masque", "--h3")))
        assertEquals("auto", h3.after("--opener"))
        assertFalse(h3.contains("--handshake-via"))
        // Chrome profile: the hybrid post-quantum group offered first, X25519 fallback.
        assertEquals("X25519MLKEM768:X25519:P-256:P-384", h3.after("--tls-groups"))
        val h2 = cmd(Carrier.H2)
        assertTrue(h2.containsAll(listOf("--masque", "--h2")))
        assertFalse(h2.contains("--opener"))
        val via = cmd(Carrier.H3_VIA)
        assertEquals("DE", via.after("--handshake-via"))
        assertEquals("C:\\Program Files\\MAXIMUS VPN\\psiphon.exe", via.after("--psiphon-bin"))
        assertThrows(IllegalArgumentException::class.java) { cmd(Carrier.H3_VIA, psiphon = null) }
        val gool = cmd(Carrier.GOOL)
        assertTrue(gool.containsAll(listOf("--gool", "--h2")))
        assertEquals("auto", gool.after("--nat64"))
        val wg = cmd(Carrier.WIREGUARD)
        assertTrue(wg.contains("--wg"))
        assertFalse(wg.contains("--tls-groups") || wg.contains("--masque") || wg.contains("--nat64"))
    }

    @Test fun environmentCarriesCredentialsAndTheMasqueNameList() {
        val e = AetherLaunch.environment(Carrier.H2, "u", "p")
        assertEquals("u", e["MAXIMUS_SOCKS_USER"]); assertEquals("p", e["MAXIMUS_SOCKS_PASS"])
        assertEquals("1", e["AETHER_TLS_VERIFY"])
        assertEquals("chatgpt.com,www.chess.com", e["AETHER_MASQUE_SNI"])
        assertFalse("www.cloudflare.com" in e["AETHER_MASQUE_SNI"]!!)
        assertEquals("chatgpt.com,www.chess.com", AetherLaunch.environment(Carrier.H3, "u", "p")["AETHER_MASQUE_SNI"])
        assertNull(AetherLaunch.environment(Carrier.WIREGUARD, "u", "p")["AETHER_MASQUE_SNI"])
        assertEquals("C:\\run\\p.json", AetherLaunch.environment(Carrier.H3_VIA, "u", "p", "C:\\run\\p.json")["AETHER_PSIPHON_CONFIG"])
        assertNull(AetherLaunch.environment(Carrier.H3, "u", "p", "C:\\run\\p.json")["AETHER_PSIPHON_CONFIG"])
        assertThrows(IllegalArgumentException::class.java) { AetherLaunch.environment(Carrier.H2, "", "p") }
    }

    @Test fun readyAndScanLines() {
        assertTrue(AetherLaunch.readyLine(41000).containsMatchIn("MAXIMUS_AETHER_SOCKS_READY:41000"))
        assertFalse(AetherLaunch.readyLine(41000).containsMatchIn("MAXIMUS_AETHER_SOCKS_READY:410001"))
        assertTrue(AetherLaunch.scanExhausted("MAXIMUS_AETHER_SCAN_EXHAUSTED"))
        assertFalse(AetherLaunch.scanExhausted("MAXIMUS_AETHER_SCAN:result=found"))
    }

    @Test fun smartConnectTriesAetherAfterTheBuiltInsOnlyWhenDownloaded() {
        val builtIns = setOf(EngineId.NODE, EngineId.LANTERN, EngineId.PSIPHON_OVER_LANTERN, EngineId.PSIPHON)
        val without = SmartConnectPlanner.plan(true, null, builtIns, emptyList(), false, null, CloudflareState(0, 0))
        assertFalse(without.any { it.engine == EngineId.AETHER })
        val with = SmartConnectPlanner.plan(true, null, builtIns + EngineId.AETHER, emptyList(), false, null, CloudflareState(0, 0))
        assertEquals(listOf(EngineId.LANTERN, EngineId.PSIPHON_OVER_LANTERN, EngineId.PSIPHON, EngineId.AETHER), with.map { it.engine })
        // A manual pick is exact.
        assertEquals(listOf(Candidate(EngineId.AETHER)), SmartConnectPlanner.plan(false, Candidate(EngineId.AETHER), builtIns + EngineId.AETHER, emptyList(), false, null, CloudflareState(0, 0)))
        assertTrue(SmartConnectPlanner.plan(false, Candidate(EngineId.AETHER), builtIns, emptyList(), false, null, CloudflareState(0, 0)).isEmpty())
        // It never races (one Aether at a time owns its identity files).
        assertNull(SmartRace.resources(EngineId.AETHER))
        assertEquals(listOf(EngineId.AETHER_EXE), EngineId.AETHER.sidecars)
    }
}
