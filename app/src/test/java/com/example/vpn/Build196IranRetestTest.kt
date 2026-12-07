package com.example.vpn

import com.example.data.model.ConnectionStatus
import com.example.vpn.connections.AetherSniProbe
import com.example.vpn.connections.ConnectionEngineRunner
import com.example.vpn.connectivity.NetworkHandoffPolicy
import com.example.vpn.connectivity.NetworkHandoffPolicy.Candidate
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.sidecar.TlsKeyExchange
import com.example.vpn.verify.RouteVerification
import com.example.vpn.verify.TunForwardMeter
import com.example.vpn.verify.TunForwarded
import com.example.ui.panels.RelayPromptGate
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-07 Iran-network retest of V1.0.7 build 196: spurious network handoff, deadline overrun, Aether gateways, logs, UI. */
class Build196IranRetestTest {

    // ---- 1. network handoff -------------------------------------------------------------------------------------------

    private val wifi = Candidate("100", validated = true, wifi = true, addresses = listOf("10.0.2.16/24", "fec0::5054:ff:fe12:3456/64", "fe80::1/64"))
    private val cell = Candidate("101", validated = true, wifi = false, addresses = listOf("10.0.2.15/24"))

    @Test fun theSelectedNetworkStaysWhileTheDefaultIsTheVpnItself() {
        // Before the tunnel: the system default (cellular here) is picked.
        assertEquals("101", NetworkHandoffPolicy.select(listOf(wifi, cell), defaultId = "101", previousId = null)?.id)
        // Inside its own VPN the app's default is the VPN network (not a candidate): the old pick stays, the Wi-Fi
        // tie-break no longer moves it (build 196: "Physical network changed" 2-4 s after Connect).
        assertEquals("101", NetworkHandoffPolicy.select(listOf(wifi, cell), defaultId = null, previousId = "101")?.id)
        // A VALIDATED flap on the selected network does not reorder it away either.
        assertEquals("101", NetworkHandoffPolicy.select(listOf(wifi, cell.copy(validated = false)), defaultId = null, previousId = "101")?.id)
        // A physical default that differs is a real change.
        assertEquals("100", NetworkHandoffPolicy.select(listOf(wifi, cell), defaultId = "100", previousId = "101")?.id)
        // The selected network is gone: validated first, then Wi-Fi.
        assertEquals("100", NetworkHandoffPolicy.select(listOf(wifi), defaultId = null, previousId = "101")?.id)
        assertNull(NetworkHandoffPolicy.select(emptyList(), defaultId = null, previousId = "101"))
    }

    @Test fun ipv6PrivacyAddressRotationAndLinkLocalAreNoChangeButAnIpv4ChangeIs() {
        val base = NetworkHandoffPolicy.identity(wifi)
        val rotated = NetworkHandoffPolicy.identity(wifi.copy(addresses = listOf("10.0.2.16/24", "fec0::abcd:1234:9:8/64", "fe80::99/64")))
        assertEquals(base, rotated)
        assertEquals(NetworkHandoffPolicy.identity(wifi), NetworkHandoffPolicy.identity(wifi.copy(addresses = wifi.addresses.reversed())))
        val renumbered = NetworkHandoffPolicy.identity(wifi.copy(addresses = listOf("10.0.2.17/24", "fec0::5054:ff:fe12:3456/64")))
        assertTrue(base != renumbered)
        assertTrue(base != NetworkHandoffPolicy.identity(cell))
        assertNull(NetworkHandoffPolicy.identity(null))
        assertEquals("2001:db8:0:1", NetworkHandoffPolicy.v6Prefix64("2001:db8:0:1::5"))
        assertEquals("2001:db8:0:0", NetworkHandoffPolicy.v6Prefix64("2001:db8::5"))
    }

    @Test fun aRebuildNeedsTheNewIdentityToHoldThroughTheConfirmWindow() {
        assertTrue(NetworkHandoffPolicy.confirmed(committed = "101:a", first = "100:b", second = "100:b"))
        // Transient: back to the committed network 1.5 s later.
        assertFalse(NetworkHandoffPolicy.confirmed(committed = "101:a", first = "100:b", second = "101:a"))
        // Still moving: not confirmed yet (the next callback starts its own window).
        assertFalse(NetworkHandoffPolicy.confirmed(committed = "101:a", first = "100:b", second = "102:c"))
        assertFalse(NetworkHandoffPolicy.confirmed(committed = "101:a", first = "101:a", second = "101:a"))
        assertTrue(NetworkHandoffPolicy.CONFIRM_MS >= 1_500L)
    }

    @Test fun aDefaultMoveBetweenTwoNetworksThatAreBothStillUpIsNoRebuild() {
        val w = NetworkHandoffPolicy.identity(wifi)!!
        val c = NetworkHandoffPolicy.identity(cell)!!
        // PR #381 re-verification: committed cellular, default back to Wi-Fi while cellular stays up: no rebuild.
        assertTrue(NetworkHandoffPolicy.committedStillUp(committed = c, next = w, present = listOf(w, c)))
        // The committed network is gone: a real handoff.
        assertFalse(NetworkHandoffPolicy.committedStillUp(committed = c, next = w, present = listOf(w)))
        // The committed network is still there but renumbered: a real change.
        val cellRenumbered = NetworkHandoffPolicy.identity(cell.copy(addresses = listOf("10.0.2.99/24")))!!
        assertFalse(NetworkHandoffPolicy.committedStillUp(committed = c, next = w, present = listOf(w, cellRenumbered)))
        // Same network with new addresses, a network appearing or vanishing: not this case.
        assertFalse(NetworkHandoffPolicy.committedStillUp(committed = c, next = cellRenumbered, present = listOf(cellRenumbered)))
        assertFalse(NetworkHandoffPolicy.committedStillUp(committed = null, next = w, present = listOf(w)))
        assertFalse(NetworkHandoffPolicy.committedStillUp(committed = c, next = null, present = listOf(c)))
    }

    @Test fun aConnectThatFailedWithItsOwnReasonKeepsIt() {
        assertTrue(UnfinishedConnect.keepFailure(ConnectionStatus.FAILED, "Aether gateway scan did not reach a serving tunnel"))
        assertFalse(UnfinishedConnect.keepFailure(ConnectionStatus.FAILED, null))
        assertFalse(UnfinishedConnect.keepFailure(ConnectionStatus.FAILED, " "))
        assertFalse(UnfinishedConnect.keepFailure(ConnectionStatus.CONNECTING, "anything"))
    }

    @Test fun differsDoesNotCommitAndTheFirstObservationIsTheBaseline() {
        val policy = NetworkHandoffPolicy()
        assertFalse(policy.differs("101:a"))
        assertFalse(policy.observe("101:a"))
        assertTrue(policy.differs("100:b"))
        assertEquals("101:a", policy.current())
        assertTrue(policy.observe("100:b"))
        assertEquals("100:b", policy.current())
    }

    @Test fun theLogSaysWhatChangedWithoutAddresses() {
        assertEquals("another physical network (net 101 → net 100)", NetworkHandoffPolicy.describe("101:v4:10.0.2.15", "100:v4:10.0.2.16"))
        assertEquals("same network (net 100), its addresses changed", NetworkHandoffPolicy.describe("100:v4:10.0.2.16", "100:v4:10.0.2.17"))
        assertEquals("the physical network was lost (net 100)", NetworkHandoffPolicy.describe("100:v4:10.0.2.16", null))
        assertFalse(NetworkHandoffPolicy.describe("100:v4:10.0.2.16", "100:v4:10.0.2.17").contains("10.0.2"))
    }

    // ---- 2. manual-pick deadline ------------------------------------------------------------------------------------

    @Test fun anUnverifiedConnectThatIsRebuildingStillRunsOutOfTime() {
        val t0 = 1_000_000L
        // Build 196: Psiphon over Lantern sat in RECONNECTING after a handoff; its 90 s deadline fired only at 128 s.
        assertTrue(ConnectDeadline.expired(ConnectionStatus.RECONNECTING, true, t0, t0 + 90_000, 90_000))
        assertFalse(ConnectDeadline.expired(ConnectionStatus.RECONNECTING, true, t0, t0 + 89_999, 90_000))
        assertTrue(ConnectDeadline.expired(ConnectionStatus.NETWORK_CHANGED, true, t0, t0 + 90_000, 90_000))
        // Verified or ended: never.
        assertFalse(ConnectDeadline.expired(ConnectionStatus.CONNECTED, true, t0, t0 + 600_000, 90_000))
        assertFalse(ConnectDeadline.expired(ConnectionStatus.DISCONNECTED, true, t0, t0 + 600_000, 90_000))
    }

    private fun source(path: String): String =
        listOf("src/main/java/com/example/$path", "app/src/main/java/com/example/$path").map { java.io.File(it) }
            .first { it.isFile }.readText()

    @Test fun aChainHopNoLongerStretchesTheManualDeadlineAndTheHandoffStopsTheOldEngines() {
        val service = source("vpn/RayVpnService.kt")
        // Psiphon over Lantern ran 137 s on the Iran link: the Psiphon hop announced its own 120 s window.
        assertFalse(service.contains("EngineBudgetHint.announce(launch.readyTimeoutMs)"))
        assertTrue(ConnectDeadline.budgetFor(listOf("psiphon", "radiance"), manual = true, directPsiphon = false) <= 90_000L)
        // The handoff rebuild stops the replaced attempt's engines before it relaunches.
        val handoff = service.substringAfter("private fun scheduleNetworkHandoff()").substringBefore("private fun createNotificationChannel()")
        assertTrue(handoff.indexOf("EngineReaper.stopAll()") in 0 until handoff.indexOf("connect(profile, ticket = ticket)"))
        assertTrue(handoff.contains("EngineHandoff.clear()"))
        assertTrue(handoff.contains("NetworkHandoffPolicy.CONFIRM_MS"))
    }

    // ---- 3. Aether gateways and the MASQUE name ---------------------------------------------------------------------

    @Test fun aNonDefaultMasqueNameOnlyGoesToGatewaysThatAcceptIt() {
        assertTrue(AetherSniProbe.gatewayAcceptsName("162.159.198.7:443", "chatgpt.com"))
        assertFalse(AetherSniProbe.gatewayAcceptsName("162.159.192.7:443", "chatgpt.com"))
        assertFalse(AetherSniProbe.gatewayAcceptsName("162.159.195.3:443", "chatgpt.com"))
        // Aether's default name (or none) works everywhere; IPv6 gateways are kept.
        assertTrue(AetherSniProbe.gatewayAcceptsName("162.159.192.7:443", AetherSniProbe.IPV6_DEFAULT))
        assertTrue(AetherSniProbe.gatewayAcceptsName("162.159.192.7:443", null))
        assertTrue(AetherSniProbe.gatewayAcceptsName("[2606:4700:103::2]:443", "chatgpt.com"))
    }

    private fun clean(peer: String, sni: String?, carrier: String = "h2") = AetherSidecar.profile("h2", "auto").let { p ->
        p.copy(extraSettings = JSONObject(p.extraSettings).put("carrier", carrier).put(AetherSidecar.CLEAN_H2_PEER, peer)
            .apply { if (sni != null) put(AetherSidecar.MASQUE_SNI, sni) }.toString())
    }

    @Test fun rememberedGatewaysThatRejectTheNameAreLeftOutAndAFailedGatewayDoesNotBlameTheName() {
        val skipped = mutableListOf<String>()
        val kept = ConnectionEngineRunner.namedGatewaysOnly(listOf(clean("162.159.192.9:443", "chatgpt.com"),
            clean("162.159.195.9:443", "chatgpt.com"), clean("162.159.198.9:443", "chatgpt.com"),
            clean("162.159.192.9:443", null))) { _, why -> skipped += why }
        assertEquals(listOf("162.159.198.9:443", "162.159.192.9:443"),
            kept.map { ProfileExtras.read(it).optString(AetherSidecar.CLEAN_H2_PEER) })
        assertEquals(2, skipped.size)
        assertTrue(skipped.all { "chatgpt.com" in it && "162.159.198.x" in it })
        // The name is blamed only for a scanned carrier, never for a remembered gateway that failed.
        assertFalse(ConnectionEngineRunner.blameSniOnFailure(ConnectionEngineRunner.CLEAN_H2))
        assertFalse(ConnectionEngineRunner.blameSniOnFailure(ConnectionEngineRunner.CLEAN_H3))
        assertTrue(ConnectionEngineRunner.blameSniOnFailure("h2"))
        assertFalse(ConnectionEngineRunner.blameSniOnFailure(ConnectionEngineRunner.H2_LANTERN))
    }

    // ---- 4. key exchange log ----------------------------------------------------------------------------------------

    @Test fun theKeyExchangeIsLoggedOncePerEngineProgramAndOnChange() {
        assertTrue(TlsKeyExchange.logOnce(null, "h2:23"))
        assertFalse(TlsKeyExchange.logOnce("h2:23", "h2:23"))
        assertTrue(TlsKeyExchange.logOnce("h2:23", "h2:4588"))
        assertTrue(TlsKeyExchange.logOnce("h2:23", "h3:23"))
    }

    // ---- 5. UI ------------------------------------------------------------------------------------------------------

    private fun window(down: Long, up: Long, flows: Int, dataFlows: Int, tlsOk: Int = 0, unreachable: Int = 0) =
        TunForwardMeter.Snapshot(at = 130_000, startedAt = 0, downBytes = down, upBytes = up, flows = flows, activeFlows = 0,
            dataFlows = dataFlows, engineUnreachable = unreachable, resets = 0,
            ended = List(tlsOk) { TunForwardMeter.FlowEnd(it.toLong(), TunForwardMeter.FlowKind.TLS, true, it) })

    @Test fun smallRealTrafficCountsAsSeenAfterTheFirstWindow() {
        // SoK over Lantern, build 196: a few trace requests (well under 32 KB) went through and answered.
        val small = window(down = 3_000, up = 3 * 300L + 400, flows = 3, dataFlows = 2)
        assertEquals(TunForwarded.State.WAITING, TunForwarded.verdict(small))
        assertTrue(TunForwarded.lateSeen(small))
        // Lantern, PR build on the Iran link: "down 2 KB / up 0 KB in 6 flow(s) (3 with data)" (GETs under the SOCKS allowance).
        assertTrue(TunForwarded.lateSeen(window(down = 2_000, up = 6 * 200L, flows = 6, dataFlows = 3)))
        // SOCKS replies only, nothing answered: not seen.
        assertFalse(TunForwarded.lateSeen(window(down = 200, up = 3 * 300L, flows = 3, dataFlows = 0)))
        // Inside the first window only an answered HTTPS flow counts.
        assertTrue(TunForwarded.httpsSeen(window(down = 5_000, up = 2 * 300L + 600, flows = 2, dataFlows = 1, tlsOk = 1)))
        assertFalse(TunForwarded.httpsSeen(small))
        assertFalse(TunForwarded.httpsSeen(window(down = 5_000, up = 2 * 300L + 600, flows = 2, dataFlows = 1, tlsOk = 1, unreachable = 1)))
    }

    @Test fun theRelaySheetWaitsForVerifiedTraffic() {
        assertFalse(RelayPromptGate.verified(ConnectionStatus.VERIFYING, RouteVerification.LOCAL_PROXY_READY))
        assertFalse(RelayPromptGate.verified(ConnectionStatus.CONNECTED, RouteVerification.LOCAL_PROXY_READY))
        assertTrue(RelayPromptGate.verified(ConnectionStatus.CONNECTED, RouteVerification.TUNNEL_TRAFFIC_VERIFIED))
        assertTrue(RelayPromptGate.verified(ConnectionStatus.CONNECTED, RouteVerification.DEVICE_TRAFFIC_VERIFIED))
        assertTrue(RelayPromptGate.SETTLE_MS >= 2_000L)
    }
}
