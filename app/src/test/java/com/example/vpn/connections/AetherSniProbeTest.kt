package com.example.vpn.connections

import com.example.vpn.sidecar.AetherSidecar
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Build 181 3.2: MASQUE SNI pre-check (≤10 s), pins kept, failed names skipped per network. */
class AetherSniProbeTest {
    private val store = mutableMapOf<String, String>()

    @Before fun setUp() {
        store.clear()
        BuiltinMethodMemory.read = { store[it] }
        BuiltinMethodMemory.write = { k, v -> if (v == null) store.remove(k) else store[k] = v }
    }

    @After fun tearDown() {
        BuiltinMethodMemory.read = { null }
        BuiltinMethodMemory.write = { _, _ -> }
        AetherSniProbe.handshake = AetherSniProbe::probe
    }

    private fun result(c: AetherSniProbe.Candidate, o: AetherSniProbe.Outcome) = AetherSniProbe.Result(c, o, 10)

    @Test fun candidatesCoverIrancellNamesAndZeroTrust() {
        val c = AetherSniProbe.candidates("abcdefghijkl.com")
        assertTrue(c.any { it.sni == "www.speedtest.net" && it.host == "162.159.198.1" })
        assertTrue(c.any { it.sni == "x.cloudflare.com" && it.host == "162.159.192.1" })
        assertTrue(c.any { it.zeroTrust && it.host.startsWith("162.159.197.") })
        assertTrue(c.none { it.sni.endsWith("cloudflareclient.com") })
        assertTrue(AetherSniProbe.validName(AetherSniProbe.randomName()))
    }

    @Test fun pinnedBeatsAnsweredAndZeroTrustIsNeverPicked() {
        val c = AetherSniProbe.candidates("abcdefghijkl.com")
        val speed = c.first { it.sni == "www.speedtest.net" }
        val xcf = c.first { it.sni == "x.cloudflare.com" }
        val zt = c.first { it.zeroTrust }
        val results = c.map { result(it, AetherSniProbe.Outcome.DROPPED) }.toMutableList()
        results.replaceAll { if (it.candidate == speed) result(speed, AetherSniProbe.Outcome.OTHER_CERT) else it }
        assertEquals(speed, AetherSniProbe.choose(results, c))
        results.replaceAll { if (it.candidate == xcf) result(xcf, AetherSniProbe.Outcome.PINNED) else it }
        assertEquals(xcf, AetherSniProbe.choose(results, c))
        val onlyZt = c.map { result(it, if (it == zt) AetherSniProbe.Outcome.PINNED else AetherSniProbe.Outcome.DROPPED) }
        assertNull(AetherSniProbe.choose(onlyZt, c))
    }

    @Test fun failedNamesAreSkippedAndRandomCountsAsOne() {
        val c = AetherSniProbe.candidates("abcdefghijkl.com").filter { it.sni !in AetherSniProbe.IRAN_WHITE }
        val all = c.map { result(it, AetherSniProbe.Outcome.OTHER_CERT) }
        assertEquals("abcdefghijkl.com", AetherSniProbe.choose(all, c)!!.sni)
        AetherSniProbe.recordFailure("cell", "abcdefghijkl.com")
        assertEquals(setOf(AetherSniProbe.RANDOM), AetherSniProbe.failed("cell"))
        assertEquals("www.speedtest.net", AetherSniProbe.choose(all, c, AetherSniProbe.failed("cell"))!!.sni)
        AetherSniProbe.recordSuccess("cell", "www.speedtest.net")
        assertEquals("www.speedtest.net", AetherSniProbe.remembered("cell"))
        assertTrue(AetherSniProbe.failed("cell").isEmpty())
    }

    @Test fun precheckLogsEveryProbeAndStaysWithinItsWindow() {
        AetherSniProbe.handshake = { c, _ ->
            when (c.sni) {
                "x.cloudflare.com" -> result(c, AetherSniProbe.Outcome.ALERT)
                // The allowlisted names go first; here the filter drops them at once.
                in AetherSniProbe.IRAN_WHITE -> result(c, AetherSniProbe.Outcome.DROPPED)
                else -> { Thread.sleep(5_000); result(c, AetherSniProbe.Outcome.DROPPED) }
            }
        }
        val lines = mutableListOf<String>()
        val started = System.currentTimeMillis()
        val pick = AetherSniProbe.precheck("cell", timeoutMs = 1_000) { lines += it }
        assertTrue(System.currentTimeMillis() - started < 4_000)
        assertEquals("x.cloudflare.com", pick)
        assertTrue(lines.any { it.contains("SNI x.cloudflare.com @ 162.159.192.x:443") })
        assertTrue(lines.any { it.contains("Zero Trust range") })
        // not remembered until Aether carried traffic with it
        assertNull(AetherSniProbe.remembered("cell"))
    }

    @Test fun pinsAreAethersMasquePins() {
        assertEquals(3, AetherSniProbe.MASQUE_PINS.size)
        assertTrue(AetherSniProbe.pinned("EB591B36AB26BA617E98371918C10BCDEAE3742DB6E76543F94BE524DCE1D555"))
        assertFalse(AetherSniProbe.pinned("d692dbb706e05d36c24d70efee67ffcf70098d6f8bcc42acf155c73d61a72fe3"))
    }

    @Test fun pickedNameReachesOnlyMasqueCarriers() {
        val h2 = JSONObject().put(AetherSidecar.MASQUE_SNI, "www.speedtest.net")
        assertEquals("www.speedtest.net", AetherSidecar.masqueSni(h2, "h2"))
        assertNull(AetherSidecar.masqueSni(h2, "wireguard"))
        assertNull(AetherSidecar.masqueSni(JSONObject().put(AetherSidecar.MASQUE_SNI, "1.1.1.1"), "h2"))
        assertTrue(ConnectionEngineRunner.masqueSniPrecheck(AetherSidecar.ID, false, true, false, "auto"))
        assertFalse(ConnectionEngineRunner.masqueSniPrecheck(AetherSidecar.ID, false, false, false, "auto"))
        assertFalse(ConnectionEngineRunner.masqueSniPrecheck(AetherSidecar.ID, true, true, true, "auto"))
        assertFalse(ConnectionEngineRunner.masqueSniPrecheck(AetherSidecar.ID, false, true, true, "wireguard"))
    }

    // ---- 2026-12 Iran: MASQUE HTTP/2 with www.cloudflare.com dropped on IPv4, allowlisted names (chatgpt.com) pass ----

    @Test fun allowlistedNamesComeFirstAndWinOverOtherAnswers() {
        val c = AetherSniProbe.candidates("abcdefghijkl.com")
        assertEquals(AetherSniProbe.IRAN_WHITE, c.take(AetherSniProbe.IRAN_WHITE.size).map { it.sni })
        assertEquals("chatgpt.com", AetherSniProbe.IRAN_WHITE.first())
        assertTrue(c.none { it.sni == "www.cloudflare.com" })
        // A random name that got the pinned certificate does not beat an allowlisted name the edge answered:
        // off-allowlist names reach the edge and are cut after a few packets.
        val results = c.map { r -> result(r, when {
            r.sni == "abcdefghijkl.com" -> AetherSniProbe.Outcome.PINNED
            r.sni == "hcaptcha.com" -> AetherSniProbe.Outcome.ALERT
            else -> AetherSniProbe.Outcome.DROPPED
        }) }
        assertEquals("hcaptcha.com", AetherSniProbe.choose(results, c)!!.sni)
        // No allowlisted name answered: the old order still decides.
        val none = c.map { r -> result(r, if (r.sni == "abcdefghijkl.com") AetherSniProbe.Outcome.PINNED else AetherSniProbe.Outcome.DROPPED) }
        assertEquals("abcdefghijkl.com", AetherSniProbe.choose(none, c)!!.sni)
    }

    @Test fun whiteDefaultRotatesThroughTheAllowlistAndKeepsAName() {
        assertEquals("chatgpt.com", AetherSniProbe.whiteDefault("wifi:x"))
        AetherSniProbe.recordFailure("wifi:x", "chatgpt.com")
        assertEquals("hcaptcha.com", AetherSniProbe.whiteDefault("wifi:x"))
        AetherSniProbe.recordFailure("wifi:x", "hcaptcha.com")
        assertEquals("webiran.ir", AetherSniProbe.whiteDefault("wifi:x"))
        AetherSniProbe.recordFailure("wifi:x", "webiran.ir")
        assertNull(AetherSniProbe.whiteDefault("wifi:x"))
        // Success clears failures and is used next time.
        AetherSniProbe.recordSuccess("wifi:x", "hcaptcha.com")
        assertEquals("hcaptcha.com", AetherSniProbe.whiteDefault("wifi:x"))
        // Allowlist names are labelled by name, never as the random draw, and never enter Smart SNI's pool.
        assertEquals("chatgpt.com", AetherSniProbe.labelOf("chatgpt.com"))
        assertTrue(AetherSniProbe.IRAN_WHITE.none { it in com.example.vpn.smartsni.SmartSni.POOL })
        assertTrue(AetherSniProbe.IRAN_WHITE.all { AetherSniProbe.validName(it) })
    }

    @Test fun precheckFallsBackToAnAllowlistedName() {
        AetherSniProbe.handshake = { c, _ -> result(c, AetherSniProbe.Outcome.DROPPED) }
        val lines = mutableListOf<String>()
        assertEquals("chatgpt.com", AetherSniProbe.precheck("cell:43235", timeoutMs = 1_000) { lines += it })
        assertTrue(lines.any { it.contains("allowlisted name chatgpt.com") })
    }

    @Test fun startsWithoutThePrecheckStillSendAnAllowlistedName() {
        assertTrue(ConnectionEngineRunner.whiteSniDefault(AetherSidecar.ID, relayOnly = false, carrier = "h2"))
        assertTrue(ConnectionEngineRunner.whiteSniDefault(AetherSidecar.ID, relayOnly = false, carrier = "auto"))
        assertFalse(ConnectionEngineRunner.whiteSniDefault(AetherSidecar.ID, relayOnly = false, carrier = "wireguard"))
        assertFalse(ConnectionEngineRunner.whiteSniDefault(AetherSidecar.ID, relayOnly = true, carrier = "h2"))
        assertFalse(ConnectionEngineRunner.whiteSniDefault("psiphon", relayOnly = false, carrier = "h2"))
        val h2 = AetherSidecar.profile(transport = "h2")
        assertEquals("chatgpt.com", JSONObject(ConnectionEngineRunner.withMasqueSni(h2, "chatgpt.com").extraSettings)
            .optString(AetherSidecar.MASQUE_SNI))
    }

    @Test fun ipv6GoesFirstWhenTheLinkHasIpv6() {
        val a = AetherSidecar.ID
        assertTrue(ConnectionEngineRunner.cfV6First(a, true, cloudflareBlocked = false, ipv4Only = false, irancell = false,
            mci = false, relayOnly = false, linkGlobalIpv6 = true))
        assertFalse(ConnectionEngineRunner.cfV6First(a, true, cloudflareBlocked = false, ipv4Only = false, irancell = false,
            mci = false, relayOnly = false, linkGlobalIpv6 = null))
        assertFalse(ConnectionEngineRunner.cfV6First(a, true, cloudflareBlocked = false, ipv4Only = true, irancell = false,
            mci = false, relayOnly = false, linkGlobalIpv6 = true))
        assertFalse(ConnectionEngineRunner.cfV6First(a, true, cloudflareBlocked = false, ipv4Only = false, irancell = false,
            mci = true, relayOnly = false, linkGlobalIpv6 = true))
    }

    @Test fun theMasqueSniSettingWinsOverEverything() {
        val saved = mutableMapOf<String, String?>()
        com.example.vpn.smartsni.SmartSniSettings.read = { saved[it] }
        com.example.vpn.smartsni.SmartSniSettings.write = { k, v -> saved[k] = v }
        try {
            assertEquals("not a valid domain name", com.example.vpn.smartsni.SmartSniSettings.setManual(
                com.example.vpn.smartsni.SmartSniSettings.MANUAL_MASQUE_SNI, "1.2.3.4"))
            assertNull(com.example.vpn.smartsni.SmartSniSettings.setManual(com.example.vpn.smartsni.SmartSniSettings.MANUAL_SNI, "www.speedtest.net"))
            assertEquals("www.speedtest.net", AetherSniProbe.whiteDefault("wifi:y"))
            assertNull(com.example.vpn.smartsni.SmartSniSettings.setManual(com.example.vpn.smartsni.SmartSniSettings.MANUAL_MASQUE_SNI, "WebIran.ir"))
            assertEquals("webiran.ir", AetherSniProbe.whiteDefault("wifi:y"))
            assertEquals("webiran.ir", AetherSniProbe.precheck("wifi:y", timeoutMs = 500))
        } finally {
            com.example.vpn.smartsni.SmartSniSettings.read = { null }
            com.example.vpn.smartsni.SmartSniSettings.write = { _, _ -> }
        }
    }

    @Test fun masqueHttp2SendsAWholeClientHelloByDefault() {
        assertFalse(AetherSidecar.DEFAULT_FRAGMENT)
        assertFalse(JSONObject(AetherSidecar.profile(transport = "h2").extraSettings).getBoolean("fragment"))
        assertTrue(JSONObject(AetherSidecar.profile(transport = "h2", fragment = true).extraSettings).getBoolean("fragment"))
    }
}
