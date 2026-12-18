package com.example.vpn

import com.example.data.model.ConnectionRoute
import com.example.vpn.antisanction.AiTrace
import com.example.vpn.antisanction.AntiSanctionChain
import com.example.vpn.antisanction.AntiSanctionSession
import com.example.vpn.antisanction.FirstAnswer
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.connections.ConnectionEngineRunner
import com.example.vpn.diagnostics.ExitTrace
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.sidecar.PsiphonSidecar
import com.example.vpn.sidecar.ShirokhorshidSidecar
import com.example.vpn.sidecar.TorProgress
import com.example.vpn.sidecar.TunnelCheck
import com.example.vpn.smart.IranFastPath
import com.example.vpn.smart.SmartTiers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixes from the V1.0.7 build 200 Iran-rig test (2026-12-18), shipped in build 201. */
class Build200IranRigFixesTest {

    // 1. Smart Connect on a fresh install: the block signature counts as Iran, Lantern is fetched early.
    @Test fun freshInstallWaitsForTheFirewallProbeAndCountsTheBlockSignature() {
        assertTrue(IranFastPath.waitForProbe(smartSearch = true, lockExit = false, force = false, lanternInstalled = false, lanternDownloadable = true))
        assertFalse("Lantern already here", IranFastPath.waitForProbe(true, false, false, lanternInstalled = true, lanternDownloadable = true))
        assertFalse("not a Smart search", IranFastPath.waitForProbe(false, false, false, false, true))
        assertFalse("cannot download", IranFastPath.waitForProbe(true, false, false, false, lanternDownloadable = false))
        assertTrue(IranFastPath.PROBE_WAIT_MS in 3_000L..10_000L)
        assertTrue(IranFastPath.iranLike(filtered = false, blockIranian = true))
        assertTrue(IranFastPath.iranLike(filtered = true, blockIranian = false))
        assertFalse(IranFastPath.iranLike(filtered = false, blockIranian = false))
        // The existing fetch rule then downloads Lantern before the saved servers.
        assertTrue(IranFastPath.fetchLantern(true, false, false, lanternInstalled = false, lanternDownloadable = true,
            iranLike = IranFastPath.iranLike(false, true)))
    }

    @Test fun recoveryFetchesLanternWhenTheSignatureSaysIran() {
        assertTrue(IranFastPath.fetchLanternInRecovery(rememberedOnly = false, lanternInstalled = false, lanternDownloadable = true, blockIranian = true))
        assertFalse(IranFastPath.fetchLanternInRecovery(rememberedOnly = true, lanternInstalled = false, lanternDownloadable = true, blockIranian = true))
        assertFalse(IranFastPath.fetchLanternInRecovery(false, lanternInstalled = true, lanternDownloadable = true, blockIranian = true))
        assertFalse(IranFastPath.fetchLanternInRecovery(false, false, true, blockIranian = false))
        assertEquals(IranFastPath.LANTERN_FETCH_MS, IranFastPath.recoveryFetchWindow(300_000L))
        assertEquals(20_000L, IranFastPath.recoveryFetchWindow(50_000L))
        assertEquals(0L, IranFastPath.recoveryFetchWindow(10_000L))
    }

    @Test fun aRecoveryPathThatFailsTheAppCheckIsDroppedAtOnce() {
        assertTrue(IranFastPath.dropRecoveryPathNow(exact = false, foundByRecovery = true, retriesSoFar = 0))
        assertFalse("the user's own pick", IranFastPath.dropRecoveryPathNow(exact = true, foundByRecovery = true, retriesSoFar = 0))
        assertFalse("a saved server", IranFastPath.dropRecoveryPathNow(exact = false, foundByRecovery = false, retriesSoFar = 0))
        assertFalse("bounded", IranFastPath.dropRecoveryPathNow(false, true, retriesSoFar = IranFastPath.MAX_RECOVERY_DROPS))
    }

    // 2. Aether: HTTP/3 first, HTTP/2 after it, HTTP/2 still selectable.
    @Test fun automaticAetherTriesHttp3BeforeHttp2() {
        assertEquals(listOf("h3", "h2", "wireguard"), ConnectionEngineRunner.AUTO_CARRIERS)
        val auto = ConnectionEngineRunner.candidates(AetherSidecar.profile("auto", "auto"))
        assertEquals(listOf("h3", "h2", "wireguard"), auto.map { ProfileExtras.read(it).optString("carrier") })
        assertEquals(listOf("h3", "h2", "wireguard"), ConnectionEngineRunner.order(ConnectionEngineRunner.AUTO_CARRIERS, null, false, emptySet()))
        assertTrue("h2" in AetherSidecar.transports)
        assertEquals(listOf("h2"), ConnectionEngineRunner.candidates(AetherSidecar.profile("h2")).map { ProfileExtras.read(it).optString("carrier") })
        val heavy = SmartTiers.candidates(SmartTiers.Signals(cloudflareFiltered = true), listOf(ConfigFreeMethod.AETHER_WARP.id))
        assertTrue(heavy.indexOf(ConfigFreeMethod.AETHER_H3.id) in 0 until heavy.indexOf(ConfigFreeMethod.AETHER_H2.id))
        val noUdp = SmartTiers.candidates(SmartTiers.Signals(cloudflareFiltered = true, udpBlocked = true), listOf(ConfigFreeMethod.AETHER_WARP.id))
        assertFalse(ConfigFreeMethod.AETHER_H3.id in noUdp)
        assertTrue(ConfigFreeMethod.AETHER_H2.id in noUdp)
    }

    // 3. Psiphon family: ready needs a request through the tunnel; Shir o Khorshid gets Psiphon's window.
    @Test fun psiphonFamilyReadinessNeedsARealAnswer() {
        assertTrue(TunnelCheck.answered("HTTP/1.1 204 No Content"))
        assertTrue(TunnelCheck.answered("HTTP/1.0 403 Forbidden"))
        assertFalse(TunnelCheck.answered(null))
        assertFalse(TunnelCheck.answered(""))
        assertFalse(TunnelCheck.answered("SSH-2.0-OpenSSH"))
        assertTrue(TunnelCheck.request().startsWith("GET /generate_204 HTTP/1.1\r\nHost: www.gstatic.com\r\n"))
        val msg = TunnelCheck.cutAfterReady("Shir o Khorshid", 120_000L, 7)
        assertTrue(msg.contains("Shir o Khorshid") && msg.contains("7 check(s)") && msg.contains("120s"))
        assertEquals(ConnectDeadline.PSIPHON_MANUAL_MS, ConnectDeadline.SHIROKHORSHID_MANUAL_MS)
        assertEquals(ConnectDeadline.SHIROKHORSHID_MANUAL_MS,
            ConnectDeadline.budgetFor(listOf(ShirokhorshidSidecar.ID), manual = true, directPsiphon = false))
        assertTrue(ConnectDeadline.budgetFor(listOf(ShirokhorshidSidecar.ID), manual = true, directPsiphon = false) >= 95_000L)
        assertEquals(ConnectDeadline.budgetFor(listOf(PsiphonSidecar.ID), manual = true, directPsiphon = true),
            ConnectDeadline.budgetFor(listOf(ShirokhorshidSidecar.ID), manual = true, directPsiphon = false))
    }

    // 4. Fast anti-sanction: no ticks when the data check found no data; Gemini shown honestly; labelled probe reports.
    @Test fun antiSanctionMarksFollowTheDataCheckAndShowGemini() {
        val ok = AntiSanctionChain.Status(AntiSanctionChain.Phase.CONNECTED, chatgpt = AiTrace.Verdict.OK, claude = AiTrace.Verdict.OK)
        assertEquals("ChatGPT ✓ · Claude ✓ · Gemini ?", AntiSanctionChain.marks(ok))
        assertEquals("ChatGPT ✓ · Claude ✓ · Gemini ✗", AntiSanctionChain.marks(ok.copy(gemini = AiTrace.Verdict.NO_ANSWER)))
        assertEquals("ChatGPT ✓ · Claude ✓ · Gemini ✓", AntiSanctionChain.marks(ok.copy(gemini = AiTrace.Verdict.OK)))
        val noData = AntiSanctionChain.afterDataCheck(ok, passed = false)
        assertEquals(false, noData.dataOk)
        assertEquals("ChatGPT ⚠ · Claude ⚠ · Gemini ⚠", AntiSanctionChain.marks(noData))
        assertEquals(true, AntiSanctionChain.afterDataCheck(ok, passed = true).dataOk)
        val failed = AntiSanctionChain.Status(AntiSanctionChain.Phase.FAILED)
        assertNull("only a connected session takes the data check", AntiSanctionChain.afterDataCheck(failed, false).dataOk)
        assertEquals(AiTrace.Verdict.OK, AntiSanctionSession.geminiVerdict(200))
        assertEquals(AiTrace.Verdict.OK, AntiSanctionSession.geminiVerdict(302))
        assertEquals(AiTrace.Verdict.NO_ANSWER, AntiSanctionSession.geminiVerdict(null))
        assertEquals(AiTrace.Verdict.NO_ANSWER, AntiSanctionSession.geminiVerdict(503))
        val out = FirstAnswer.run(listOf("Node A", "Kansas City"), label = { it }) { n -> (n == "Kansas City") to if (n == "Kansas City") "7263 ms" else "failed" }
        assertEquals("Kansas City", out.winner)
        assertTrue(out.reports.contains("Kansas City: 7263 ms"))
        assertTrue(AntiSanctionSession.ProbeQueue.SKIPPED.startsWith("skipped") && AntiSanctionSession.ProbeQueue.SKIPPED.contains("another node"))
    }

    // 5. Tor bootstrap progress for Home.
    @Test fun torBootstrapPercentIsReadFromTheSummaryLines() {
        assertEquals(30, TorProgress.percentOf("Tor 30%: Loading relay descriptors"))
        assertEquals(0, TorProgress.percentOf("Tor 0%: Starting"))
        assertNull(TorProgress.percentOf("Tor warning: something"))
        assertEquals(30, TorProgress.next(10, "Tor 30%: Loading relay descriptors"))
        assertEquals(30, TorProgress.next(30, "Tor 25%: Asking for networkstatus consensus"))
        assertEquals(12, TorProgress.next(12, "Tor warning: x"))
        assertEquals(TorProgress.percentOf(TorProgress.summary("Dec 18 [notice] Bootstrapped 45% (requesting_descriptors): Asking for relay descriptors")!!), 45)
    }

    // 6. Exit labels come from the traces.
    @Test fun exitLabelsFollowTheTraces() {
        assertEquals("Lantern / Radiance · Germany", ConnectionRoute.withExitCountry("Lantern / Radiance", "DE"))
        assertEquals("radiance · Germany / United States (exit varies)", ConnectionRoute.withExitCountry("radiance", "US", listOf("DE", "US")))
        assertEquals("Aether WARP · MASQUE HTTP/3 · ${ConnectionRoute.WARP_IRAN_EXIT}", ConnectionRoute.withExitCountry("Aether WARP · MASQUE HTTP/3", "IR"))
        assertEquals("Serverless · Iran", ConnectionRoute.withExitCountry("Serverless", "IR"))
        assertEquals("Psiphon over Lantern / Radiance · ${ConnectionRoute.CHECKING_EXIT}",
            ConnectionRoute.withExitCountry("Psiphon over Lantern / Radiance", null, pending = true))
        assertEquals("Psiphon · Unknown country", ConnectionRoute.withExitCountry("Psiphon", null))
        assertEquals("Tor · Tor network", ConnectionRoute.withExitCountry("Tor", null, pending = true))
        assertEquals(listOf("DE"), ExitTrace.seen(emptyList(), "de"))
        assertEquals(listOf("US", "DE"), ExitTrace.seen(listOf("DE", "US"), "DE"))
        assertEquals(listOf("DE"), ExitTrace.seen(listOf("DE"), null))
        assertEquals(ExitTrace.MAX_SEEN, ExitTrace.seen(listOf("DE", "US", "NL"), "FR").size)
        assertFalse(ExitTrace.target(0).host == ExitTrace.target(1).host)
        assertEquals(ExitTrace.target(0), ExitTrace.target(2))
        assertTrue(ExitTrace.pending(1_000L, 10_000L))
        assertFalse(ExitTrace.pending(1_000L, 1_000L + ExitTrace.PENDING_MS))
        assertFalse(ExitTrace.pending(null, 10_000L))
    }
}
