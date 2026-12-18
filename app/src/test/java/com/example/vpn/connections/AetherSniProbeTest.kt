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
        val speed = c.first { it.sni == "abcdefghijkl.com" }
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
        assertEquals("x.cloudflare.com", AetherSniProbe.choose(all, c, AetherSniProbe.failed("cell"))!!.sni)
        AetherSniProbe.recordSuccess("cell", "x.cloudflare.com")
        assertEquals("x.cloudflare.com", AetherSniProbe.remembered("cell"))
        assertTrue(AetherSniProbe.failed("cell").isEmpty())
    }

    @Test fun precheckLogsEveryProbeAndStaysWithinItsWindow() {
        AetherSniProbe.handshake = { c, _ ->
            when (c.sni) {
                "x.cloudflare.com" -> result(c, AetherSniProbe.Outcome.ALERT)
                // The allowlisted names go first; here the filter drops them at once, as it does the random names.
                // Only the Zero Trust probes hang, so the window still bounds a batch whatever the allowlist's length.
                in AetherSniProbe.IRAN_WHITE -> result(c, AetherSniProbe.Outcome.DROPPED)
                else -> { if (c.zeroTrust) Thread.sleep(5_000); result(c, AetherSniProbe.Outcome.DROPPED) }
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
        assertEquals("speed.cloudflare.com", AetherSniProbe.whiteDefault("wifi:x"))
        // Every other allowlisted name in the user's order, each skipped once it failed here; chatgpt.com (the only
        // name that carried data from Iran) comes back after each one.
        for (name in AetherSniProbe.IRAN_WHITE.drop(1)) {
            assertEquals(name, AetherSniProbe.whiteDefault("wifi:x"))
            AetherSniProbe.recordFailure("wifi:x", name)
            assertEquals(AetherSniProbe.KEEP_IN_ROTATION, AetherSniProbe.whiteDefault("wifi:x"))
            AetherSniProbe.recordFailure("wifi:x", AetherSniProbe.KEEP_IN_ROTATION)
        }
        assertNull(AetherSniProbe.whiteDefault("wifi:x"))
        // Failures are per network.
        assertEquals("chatgpt.com", AetherSniProbe.whiteDefault("wifi:other"))
        // Success clears failures and is used next time.
        AetherSniProbe.recordSuccess("wifi:x", "hcaptcha.com")
        assertEquals("hcaptcha.com", AetherSniProbe.whiteDefault("wifi:x"))
        // Allowlist names are labelled by name, never as the random draw, and never enter Smart SNI's pool.
        assertEquals("chatgpt.com", AetherSniProbe.labelOf("chatgpt.com"))
        // Only these two are also Smart SNI front names (Cloudflare-hosted); the other allowlisted names stay out of its pool.
        assertEquals(listOf("speed.cloudflare.com", "www.speedtest.net"), AetherSniProbe.IRAN_WHITE.filter { it in com.example.vpn.smartsni.SmartSni.POOL })
        assertTrue(AetherSniProbe.IRAN_WHITE.all { AetherSniProbe.validName(it) })
        assertEquals(AetherSniProbe.IRAN_WHITE.size, AetherSniProbe.IRAN_WHITE.toSet().size)
        assertEquals(15, AetherSniProbe.IRAN_WHITE.size)
    }

    @Test fun chatgptIsSkippedOnlyWhileItIsTheLatestFailure() {
        assertEquals(AetherSniProbe.KEEP_IN_ROTATION, AetherSniProbe.IRAN_WHITE.first())
        assertEquals(setOf("chatgpt.com"), AetherSniProbe.skippedNames(listOf("chatgpt.com")))
        assertEquals(setOf("hcaptcha.com"), AetherSniProbe.skippedNames(listOf("chatgpt.com", "hcaptcha.com")))
        assertEquals(setOf("hcaptcha.com", "chatgpt.com"), AetherSniProbe.skippedNames(listOf("hcaptcha.com", "chatgpt.com")))
        assertEquals(listOf("a.com", "chatgpt.com"), AetherSniProbe.withLatestFailure(listOf("chatgpt.com", "a.com"), "chatgpt.com"))
        // One failure: the next start tries one other name, not a 6 h skip.
        AetherSniProbe.recordFailure("cell:k", "chatgpt.com")
        assertTrue("chatgpt.com" in AetherSniProbe.failed("cell:k"))
        assertEquals("speed.cloudflare.com", AetherSniProbe.whiteDefault("cell:k"))
        AetherSniProbe.recordFailure("cell:k", "speed.cloudflare.com")
        assertFalse("chatgpt.com" in AetherSniProbe.failed("cell:k"))
        assertTrue("speed.cloudflare.com" in AetherSniProbe.failed("cell:k"))
        assertEquals("chatgpt.com", AetherSniProbe.whiteDefault("cell:k"))
        // The order survives the store: failing chatgpt.com again moves it last, speed.cloudflare.com stays skipped.
        AetherSniProbe.recordFailure("cell:k", "chatgpt.com")
        assertEquals(setOf("speed.cloudflare.com", "chatgpt.com"), AetherSniProbe.failed("cell:k"))
        assertEquals("www.speedtest.net", AetherSniProbe.whiteDefault("cell:k"))
        // Other names keep the full 6 h skip.
        AetherSniProbe.recordFailure("cell:j", "hcaptcha.com")
        AetherSniProbe.recordFailure("cell:j", "webiran.ir")
        assertEquals(setOf("hcaptcha.com", "webiran.ir"), AetherSniProbe.failed("cell:j"))
    }

    @Test fun theAllowlistIsTheUsersListInOrder() {
        assertEquals(listOf("chatgpt.com", "speed.cloudflare.com", "www.speedtest.net", "speedtest.net", "tgju.org",
            "scopus.com", "sourceforge.net", "npmjs.com", "tandfonline.com", "speedtest.org", "qaraati.ir", "iranva.ir", "yahoo.com",
            "hcaptcha.com", "webiran.ir"), AetherSniProbe.IRAN_WHITE)
        val c = AetherSniProbe.candidates("abcdefghijkl.com")
        assertEquals(1, c.count { it.sni == "www.speedtest.net" })
        assertTrue(c.none { it.sni == AetherSniProbe.IPV6_DEFAULT })
    }

    @Test fun precheckStopsAtTheFirstBatchWithAnAllowlistedAnswerAndSkipsFailedNames() {
        val probed = java.util.Collections.synchronizedList(mutableListOf<String>())
        AetherSniProbe.recordFailure("cell:1", "chatgpt.com")
        AetherSniProbe.handshake = { c, _ ->
            probed += c.sni
            result(c, if (c.sni == "speedtest.net") AetherSniProbe.Outcome.PINNED else AetherSniProbe.Outcome.DROPPED)
        }
        val lines = mutableListOf<String>()
        assertEquals("speedtest.net", AetherSniProbe.precheck("cell:1", timeoutMs = 2_000) { lines += it })
        assertFalse("a name that failed here is not probed again", "chatgpt.com" in probed)
        // speed.cloudflare.com, www.speedtest.net, speedtest.net, tgju.org: one batch, then stop.
        assertEquals(AetherSniProbe.PROBE_BATCH, probed.size)
        assertTrue(lines.any { it.contains("later candidates not probed") })
    }

    @Test fun precheckProbesInParallelBatchesWithinItsWindow() {
        // Every probe hangs: the window still holds, every batch is bounded by PROBE_MS.
        AetherSniProbe.handshake = { c, _ -> Thread.sleep(10_000); result(c, AetherSniProbe.Outcome.DROPPED) }
        val started = System.currentTimeMillis()
        assertEquals("chatgpt.com", AetherSniProbe.precheck("cell:2", timeoutMs = 3_000))
        assertTrue(System.currentTimeMillis() - started < 6_000)
    }

    @Test fun ipv6PathsSendTheDefaultNameFirst() {
        assertEquals(AetherSniProbe.IPV6_DEFAULT, AetherSniProbe.forFamily("chatgpt.com", "ipv6", manual = false))
        assertEquals("chatgpt.com", AetherSniProbe.forFamily("chatgpt.com", "ipv4", manual = false))
        assertEquals("chatgpt.com", AetherSniProbe.forFamily("chatgpt.com", "auto", manual = false))
        // The user's MASQUE SNI wins on IPv6 too; a failed default falls back to the allowlisted pick.
        assertEquals("my.example.com", AetherSniProbe.forFamily("my.example.com", "ipv6", manual = true))
        assertEquals("chatgpt.com", AetherSniProbe.forFamily("chatgpt.com", "ipv6", manual = false, failed = setOf(AetherSniProbe.IPV6_DEFAULT)))
        assertNull(AetherSniProbe.forFamily(null, "ipv6", manual = false))
        val v6 = AetherSidecar.profile(transport = "h2").let { it.copy(extraSettings = JSONObject(it.extraSettings).put("family", "ipv6").toString()) }
        val v4 = AetherSidecar.profile(transport = "h2")
        assertEquals(AetherSniProbe.IPV6_DEFAULT, JSONObject(ConnectionEngineRunner.withFamilyMasqueSni(v6, "chatgpt.com", false).extraSettings)
            .optString(AetherSidecar.MASQUE_SNI))
        assertEquals("chatgpt.com", JSONObject(ConnectionEngineRunner.withFamilyMasqueSni(v4, "chatgpt.com", false).extraSettings)
            .optString(AetherSidecar.MASQUE_SNI))
        assertEquals(v4, ConnectionEngineRunner.withFamilyMasqueSni(v4, null, false))
    }

    @Test fun theIpv6DefaultNeverReplacesTheIpv4Memory() {
        AetherSniProbe.recordSuccess("cell:3", "npmjs.com")
        AetherSniProbe.recordSuccess("cell:3", AetherSniProbe.IPV6_DEFAULT)
        assertEquals("npmjs.com", AetherSniProbe.remembered("cell:3"))
        AetherSniProbe.recordFailure("cell:3", AetherSniProbe.IPV6_DEFAULT)
        assertEquals("npmjs.com", AetherSniProbe.remembered("cell:3"))
        assertTrue(AetherSniProbe.IPV6_DEFAULT in AetherSniProbe.failed("cell:3"))
        AetherSniProbe.recordSuccess("cell:3", AetherSniProbe.IPV6_DEFAULT)
        assertFalse(AetherSniProbe.IPV6_DEFAULT in AetherSniProbe.failed("cell:3"))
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
