package com.drfxai.maximus.core

import com.drfxai.maximus.core.browser.GodBrowser
import com.drfxai.maximus.core.chat.EphemeralTimer
import com.drfxai.maximus.core.chat.SecretChatStore
import com.drfxai.maximus.core.hub.FreeConfigList
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.lab.AutoLab
import com.drfxai.maximus.core.lab.AutoOutcome
import com.drfxai.maximus.core.lab.AutoSkip
import com.drfxai.maximus.core.lab.AutoTask
import com.drfxai.maximus.core.lab.AutoTrigger
import com.drfxai.maximus.core.lab.ConfigRevival
import com.drfxai.maximus.core.lab.LabBook
import com.drfxai.maximus.core.lab.LabBooks
import com.drfxai.maximus.core.lab.PromotionState
import com.drfxai.maximus.core.link.ConfigDraft
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.modes.ConnectionAnalytics
import com.drfxai.maximus.core.modes.ModePolicy
import com.drfxai.maximus.core.modes.OperatingMode
import com.drfxai.maximus.core.unlock.ServerCheck
import com.drfxai.maximus.core.unlock.ServerHealth
import com.drfxai.maximus.core.unlock.UnlockDnsHealth
import com.drfxai.maximus.core.unlock.UnlockDnsList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android parity stage 3: Unlock DNS, modes, analytics, secret chat, GOD browser, config editor, LAB revival and automation. */
class ParityStage3Test {
    // Documentation addresses only (RFC 5737) where an address is needed and must not be public; public test values are well-known resolvers.

    @Test fun customUnlockServersMustBePublicIpv4AndUnique() {
        assertEquals(UnlockDnsList.CustomResult.Invalid, UnlockDnsList.validateCustom("192.168.1.1", emptyList(), emptyList()))
        assertEquals(UnlockDnsList.CustomResult.Invalid, UnlockDnsList.validateCustom("203.0.113.9", emptyList(), emptyList()))
        assertEquals(UnlockDnsList.CustomResult.Invalid, UnlockDnsList.validateCustom("not an ip", emptyList(), emptyList()))
        assertEquals(UnlockDnsList.CustomResult.Duplicate, UnlockDnsList.validateCustom("1.1.1.1", listOf("1.1.1.1"), emptyList()))
        assertEquals(UnlockDnsList.CustomResult.Added("8.8.4.4"), UnlockDnsList.validateCustom("8.8.4.4:53", emptyList(), emptyList()))
    }

    @Test fun unlockRankingPutsHealthyFastFirstAndPickSkipsBlocked() {
        val checks = listOf(ServerCheck("9.9.9.9", ServerHealth.SLOW, 400), ServerCheck("1.1.1.1", ServerHealth.HEALTHY, 80),
            ServerCheck("8.8.8.8", ServerHealth.BLOCKED), ServerCheck("1.0.0.1", ServerHealth.HEALTHY, 40))
        assertEquals(listOf("1.0.0.1", "1.1.1.1", "9.9.9.9", "8.8.8.8"), UnlockDnsHealth.rank(checks).map { it.ip })
        assertEquals("1.0.0.1", UnlockDnsHealth.pick(checks, autoPick = true, manual = null))
        assertEquals("9.9.9.9", UnlockDnsHealth.pick(checks, autoPick = false, manual = "9.9.9.9"))
        assertEquals("1.1.1.1", UnlockDnsHealth.next(checks, "1.0.0.1"))
    }

    @Test fun tradeModeNeedsAPinnedExit() {
        assertNotNull(ModePolicy.blocker(OperatingMode.TRADE, hasTradePin = false))
        assertNull(ModePolicy.blocker(OperatingMode.TRADE, hasTradePin = true))
        assertNull(ModePolicy.blocker(OperatingMode.DAILY, hasTradePin = false))
    }

    @Test fun analyticsCountsUptimeAndRatesPerSession() {
        val a = ConnectionAnalytics()
        val start = 1_000_000L
        assertTrue(a.record(HelperStatus(TunnelState.CONNECTED, connectedSinceMs = start, downloadBytes = 0, uploadBytes = 0), 120, start + 5_000))
        assertTrue(a.record(HelperStatus(TunnelState.CONNECTED, connectedSinceMs = start, downloadBytes = 50_000, uploadBytes = 5_000), 80, start + 10_000))
        assertTrue(a.record(HelperStatus(TunnelState.CONNECTING, connectedSinceMs = start, downloadBytes = 50_000, uploadBytes = 5_000), null, start + 15_000))
        val s = a.summary()
        assertEquals(100L, s.avgLatency)
        assertEquals(80L, s.bestLatency)
        assertEquals(10_000L, s.peakDown)
        assertEquals(50_000L, s.downloaded)
        assertEquals(66, s.uptimePercent)
        // A new session starts a new series.
        a.record(HelperStatus(TunnelState.CONNECTED, connectedSinceMs = start + 60_000, downloadBytes = 0, uploadBytes = 0), 50, start + 65_000)
        assertEquals(1, a.samples.size)
    }

    @Test fun secretChatKeepsValidContactsOnlyAndNukes() {
        var saved: String? = null
        val store = SecretChatStore(load = { saved }, save = { saved = it })
        assertTrue(store.valid(store.book.myAtomicId))
        assertNull(store.open("1234", "Too short"))
        val other = SecretChatStore(load = { null }, save = {}).book.myAtomicId
        val conv = assertNotNull(store.open(other, "Agent Nova"))
        assertEquals("Agent Nova", conv.peerAlias)
        store.setTimer(conv.id, EphemeralTimer.ONE_HOUR)
        assertEquals(EphemeralTimer.ONE_HOUR, store.book.conversations.single().ephemeralTimer)
        assertFalse(store.send(conv.id, "hello"), "no peer transport exists, so nothing is ever reported as sent")
        // The saved copy reloads.
        assertEquals(1, SecretChatStore(load = { saved }, save = {}).book.conversations.size)
        store.nuke()
        assertTrue(store.book.conversations.isEmpty())
    }

    @Test fun godBrowserTargetsPacAndSandboxFlags() {
        assertEquals("https://example.org", GodBrowser.target("example.org"))
        assertEquals("http://example.org/a", GodBrowser.target("http://example.org/a"))
        assertTrue(GodBrowser.target("two words").contains("q=two+words"))
        val pac = GodBrowser.pac("PROXY 127.0.0.1:20808")
        assertTrue(pac.contains("doubleclick.net") && pac.contains("PROXY 127.0.0.1:20808") && pac.contains("PROXY 127.0.0.1:9"))
        assertTrue(GodBrowser.pac(null).contains("DIRECT"))
        val args = GodBrowser.edgeArgs("C:\\sandbox\\profile", "file:///C:/sandbox/maximus.pac", "https://example.org", appWindow = true)
        assertTrue("--user-data-dir=C:\\sandbox\\profile" in args && "--inprivate" in args && "--disable-sync" in args)
        assertTrue(args.any { it.startsWith("--force-webrtc-ip-handling-policy=disable_non_proxied_udp") })
        assertEquals("--app=https://example.org", args.last())
    }

    @Test fun configDraftRoundTripsAndExplainsWhatIsMissing() {
        val link = "vless://11111111-2222-3333-4444-555555555555@edge.example.com:443?type=ws&security=tls&host=cdn.example.com&path=%2Fws&sni=cdn.example.com&fp=chrome#Sample"
        val d = assertNotNull(ConfigDraft.fromLink(link))
        assertEquals("ws", d.network); assertEquals("tls", d.security); assertEquals("/ws", d.path); assertEquals("Sample", d.name)
        val again = assertNotNull(ConfigDraft.fromLink(d.toLink()))
        assertEquals(d.copy(extras = emptyMap()), again.copy(extras = emptyMap()))
        assertNotNull(d.check().second)
        assertEquals("Address is required.", d.copy(address = "").check().first)
        assertEquals("Port must be between 1 and 65535.", d.copy(port = "70000").check().first)
        assertTrue(ConfigDraft.blank("vless").copy(address = "edge.example.com", secret = "11111111-2222-3333-4444-555555555555").check().first!!.startsWith("REALITY"))
    }

    @Test fun revivalVariantsChangeOneThingAndFrontingKeepsTheName() {
        val d = assertNotNull(ConfigDraft.fromLink("vless://11111111-2222-3333-4444-555555555555@edge.example.com:443?type=ws&security=tls&host=cdn.example.com&sni=cdn.example.com&fp=chrome#S"))
        val v = ConfigRevival.variants(d, listOf("198.51.100.7"))
        assertTrue(v.isNotEmpty() && v.size <= 10)
        assertTrue(v.none { it.draft == d })
        assertTrue(v.any { it.draft.address == "198.51.100.7" && it.draft.sni == "cdn.example.com" })
        val f = assertNotNull(ConfigRevival.fronted(d, "198.51.100.8", null, null))
        assertEquals("198.51.100.8", f.address); assertEquals("cdn.example.com", f.sni); assertTrue(f.name.endsWith("fronted"))
        assertNull(ConfigRevival.fronted(d.copy(security = "reality"), "198.51.100.8", null, null))
    }

    @Test fun verifiedProfilesPromoteAfterRepeatedPasses() {
        val node = Node("n1", "Sample", NodeProtocol.VLESS, "edge.example.com", 443, "{}")
        var b = LabBook()
        b = LabBooks.verify(b, node, "net", true, 90, 1)
        assertEquals(PromotionState.CANDIDATE, b.verified.single().state)
        b = LabBooks.verify(b, node, "net", true, 80, 2)
        assertEquals(PromotionState.VERIFIED, b.verified.single().state)
        b = LabBooks.retire(b, "n1", "net")
        b = LabBooks.verify(b, node, "net", true, 70, 3)
        assertEquals(PromotionState.RETIRED, b.verified.single().state)
    }

    @Test fun automationSkipsWhileVpnIsOnAndWhenFreshOnTheSameNetwork() {
        val now = 10_000_000_000L
        assertEquals(AutoSkip.VPN_ACTIVE, AutoLab.skip(AutoTask.NETWORK_CHECK, null, AutoTrigger.MANUAL, "a", vpnOn = true, busy = false, failingConfigs = 0, now = now))
        assertEquals(AutoSkip.NOTHING_TO_DO, AutoLab.skip(AutoTask.CONFIG_REVIVAL, null, AutoTrigger.NETWORK_CHANGED, "a", false, false, 0, now))
        val ok = AutoLab.record(AutoTask.CLEAN_IP_SCAN, "a", now - 1000, null, ok = true, found = 5, previous = null)
        assertEquals(AutoOutcome.OK, ok.outcome)
        assertEquals(AutoSkip.FRESH, AutoLab.skip(AutoTask.CLEAN_IP_SCAN, ok, AutoTrigger.NETWORK_CHANGED, "a", false, false, 0, now))
        assertNull(AutoLab.skip(AutoTask.CLEAN_IP_SCAN, ok, AutoTrigger.NETWORK_CHANGED, "b", false, false, 0, now))
        assertNull(AutoLab.skip(AutoTask.CLEAN_IP_SCAN, ok, AutoTrigger.MANUAL, "a", false, false, 0, now))
        assertEquals(5, AutoLab.record(AutoTask.CLEAN_IP_SCAN, "a", now, AutoSkip.FRESH, false, 0, ok).found)
        assertTrue(AutoLab.networkChanged(null, "a")); assertFalse(AutoLab.networkChanged("a", "a"))
    }

    @Test fun freeListIsOffWithoutAKeyAndRecognisesItsOwnUrl() {
        assertFalse(FreeConfigList.available(""))
        assertTrue(FreeConfigList.isList(FreeConfigList.addresses().first()))
        assertFalse(FreeConfigList.isList("https://example.org/sub.txt"))
    }
}
