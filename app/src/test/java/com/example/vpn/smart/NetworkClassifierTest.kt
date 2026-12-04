package com.example.vpn.smart

import com.example.vpn.connections.AetherOfferText
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.connections.ConnectionEngineRunner
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.smart.NetworkCapabilityDetector.TlsOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress

/**
 * 2026-12-03 roadmap phases 1+2 (Android): the network classifier, several Cloudflare edges, the dynamic Aether budget,
 * the manual WireGuard retries that the cf=0 budget used to cut, Smart Connect skipping UDP carriers, and the Aether
 * failure text that names the offered connection.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NetworkClassifierTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun oneAnsweringEdgeOutOfSeveralMeansCloudflareIsReachable() {
        // Filtered mobile Wi-Fi: 1.1.1.1 silent, one www.cloudflare.com edge answered.
        val r = CloudflareEdgeProbe.verdict(listOf(TlsOutcome.INTERFERED, TlsOutcome.COMPLETED, TlsOutcome.INTERFERED))
        assertEquals(true, r.reachable)
        assertEquals(1, r.ok)
        assertEquals(3, r.tried)
        val none = CloudflareEdgeProbe.verdict(listOf(TlsOutcome.INTERFERED, TlsOutcome.SERVER_ANSWERED))
        assertEquals(false, none.reachable)
        assertNull(CloudflareEdgeProbe.verdict(listOf(TlsOutcome.NOT_RUN)).reachable)
        assertNull(CloudflareEdgeProbe.verdict(emptyList()).reachable)
    }

    @Test fun resolvedEdgesDropBlockPagesDuplicatesAndFixedEdges() {
        val edges = CloudflareEdgeProbe.resolvedEdges(listOf(ip("10.10.34.35"), ip("1.1.1.1"), ip("104.16.124.96"),
            ip("104.16.124.96"), ip("172.64.155.209"), ip("104.18.1.1"), ip("104.18.2.2")))
        assertEquals(listOf("104.16.124.96", "172.64.155.209", "104.18.1.1"), edges.map { it.hostAddress })
    }

    @Test fun probeUsesDnsResolvedEdgesWhenEveryFixedEdgeIsSilent() {
        val tried = java.util.Collections.synchronizedList(mutableListOf<String>())
        val r = CloudflareEdgeProbe.probeWith(500, tls = { a, sni, _ ->
            tried += "${a.hostAddress}/$sni"
            if (a.hostAddress == "104.16.124.96") TlsOutcome.COMPLETED else TlsOutcome.INTERFERED
        }, resolve = { host -> if (host == "www.cloudflare.com") listOf(ip("104.16.124.96")) else emptyList() })
        assertEquals(true, r.reachable)
        assertTrue(tried.any { it == "104.16.124.96/www.cloudflare.com" })
    }

    @Test fun probeIsFilteredOnlyWhenEveryEdgeTriedFailed() {
        val r = CloudflareEdgeProbe.probeWith(300, tls = { _, _, _ -> TlsOutcome.INTERFERED }, resolve = { emptyList() })
        assertEquals(false, r.reachable)
        assertEquals(CloudflareEdgeProbe.FIXED.size, r.tried)
    }

    @Test fun udpIsBlockedOnlyWhenEveryResolverIsSilentAndNoQuicAnswers() {
        assertEquals(true, NetworkCapabilityDetector.combineUdp(listOf(false, true, false)))
        assertEquals(false, NetworkCapabilityDetector.combineUdp(listOf(false, false, null)))
        assertNull(NetworkCapabilityDetector.combineUdp(listOf(null, null)))
        // A QUIC answer proves UDP even if port 53 is filtered.
        assertEquals(true, NetworkCapabilityDetector.udpAvailable(false, listOf(false, true)))
        assertEquals(false, NetworkCapabilityDetector.udpAvailable(false, listOf(false, false)))
    }

    private val blockedUdp = NetworkCapabilityProfile(transport = "wifi", udpAvailable = false,
        quicStatus = "QUIC_UNRESPONSIVE", cloudflareReachable = false, cloudflareEdgesOk = 0, cloudflareEdgesTried = 5,
        sniFiltered = true, dnsManipulated = true)

    @Test fun summaryReadsUdpCloudflareSniAndDnsHints() {
        val s = NetworkClassifier.summarize(blockedUdp)
        assertEquals(NetworkClassifier.Udp.BLOCKED, s.udp)
        assertTrue(s.udpBlocked)
        assertEquals(NetworkClassifier.Cloudflare.FILTERED, s.cloudflare)
        assertEquals(true, s.sniFilterHint)
        assertEquals(true, s.dnsPoisoningHint)
        assertEquals("UDP blocked · Cloudflare filtered (0/5 edges) · SNI filter suspected · DNS answers tampered", s.line())
        val partial = NetworkClassifier.summarize(NetworkCapabilityProfile(udpAvailable = true, cloudflareReachable = true,
            cloudflareEdgesOk = 1, cloudflareEdgesTried = 6))
        assertEquals(NetworkClassifier.Cloudflare.PARTIAL, partial.cloudflare)
        assertEquals(NetworkClassifier.Udp.OPEN, partial.udp)
        assertEquals(NetworkClassifier.Udp.UNKNOWN, NetworkClassifier.summarize(null).udp)
        // UDP DNS failed but QUIC answered: not blocked.
        assertFalse(NetworkClassifier.summarize(blockedUdp.copy(quicStatus = "QUIC_DEGRADED")).udpBlocked)
    }

    @Test fun edgeCountsSurviveTheJsonRoundTrip() {
        val back = NetworkCapabilityProfile.fromJson(blockedUdp.toJson())
        assertEquals(0, back.cloudflareEdgesOk)
        assertEquals(5, back.cloudflareEdgesTried)
    }

    @Test fun aetherBudgetFollowsTheNetworkProfile() {
        fun budget(carrier: String, p: NetworkCapabilityProfile?) = ConnectionEngineRunner.cfFilteredManualBudgetMs(
            AetherSidecar.ID, manual = true, cloudflareBlocked = true, relayOnly = false, carrier = carrier,
            network = NetworkClassifier.summarize(p))
        assertEquals(ConnectionEngineRunner.CF_FILTERED_MANUAL_BUDGET_MS, budget("h2", null))
        assertEquals(ConnectionEngineRunner.CF_UDP_BLOCKED_MANUAL_BUDGET_MS, budget("wireguard", blockedUdp))
        assertEquals(ConnectionEngineRunner.CF_UDP_MANUAL_BUDGET_MS,
            budget("wireguard", blockedUdp.copy(udpAvailable = true)))
        assertEquals(ConnectionEngineRunner.CF_PARTIAL_MANUAL_BUDGET_MS, budget("h2",
            NetworkCapabilityProfile(cloudflareReachable = true, cloudflareEdgesOk = 1, cloudflareEdgesTried = 6)))
        // Not the user's pick, or Cloudflare not filtered: no cf=0 budget at all.
        assertNull(ConnectionEngineRunner.cfFilteredManualBudgetMs(AetherSidecar.ID, manual = false, cloudflareBlocked = true,
            relayOnly = false, carrier = "wireguard", network = NetworkClassifier.summarize(blockedUdp)))
    }

    @Test fun manualWireGuardRetriesAreNotCutByTheCfBudget() {
        val mtu = org.json.JSONObject().put("mtuFollowUp", true)
        val noize = org.json.JSONObject().put("noizeFollowUp", true)
        assertTrue(ConnectionEngineRunner.manualFollowUp(mtu, manual = true, automatic = false))
        assertTrue(ConnectionEngineRunner.manualFollowUp(noize, manual = true, automatic = false))
        // Smart Connect's own ladder keeps its budget.
        assertFalse(ConnectionEngineRunner.manualFollowUp(mtu, manual = false, automatic = true))
        assertFalse(ConnectionEngineRunner.manualFollowUp(org.json.JSONObject(), manual = true, automatic = false))
        assertEquals(ConnectionEngineRunner.MANUAL_MTU_RETRY_MS, ConnectionEngineRunner.manualFollowUpWindowMs(mtu, 180_000L))
        assertEquals(ConnectionEngineRunner.MANUAL_NOIZE_RETRY_MS, ConnectionEngineRunner.manualFollowUpWindowMs(noize, 180_000L))
        assertEquals(30_000L, ConnectionEngineRunner.manualFollowUpWindowMs(noize, 30_000L))
    }

    @Test fun smartSkipsUdpCarriersWhenUdpIsBlockedButNeverTheUsersPick() {
        val ladder = listOf("h2", "wireguard", "h3", "gool", "wiw", "mim")
        assertEquals(listOf("h2", "gool", "mim"), ConnectionEngineRunner.smartUdpFilter(ladder, AetherSidecar.ID,
            manual = false, automatic = true, udpBlocked = true) { it })
        assertEquals(ladder, ConnectionEngineRunner.smartUdpFilter(ladder, AetherSidecar.ID,
            manual = true, automatic = true, udpBlocked = true) { it })
        assertEquals(ladder, ConnectionEngineRunner.smartUdpFilter(ladder, AetherSidecar.ID,
            manual = false, automatic = true, udpBlocked = false) { it })
        // Never an empty ladder.
        assertEquals(listOf("wireguard"), ConnectionEngineRunner.smartUdpFilter(listOf("wireguard"), AetherSidecar.ID,
            manual = false, automatic = true, udpBlocked = true) { it })
    }

    @Test fun smartTiersLeaveUdpOnlyBuiltinsOutWhenUdpIsBlocked() {
        val normal = listOf(ConfigFreeMethod.RADIANCE.id, ConfigFreeMethod.AETHER_WG.id, ConfigFreeMethod.AETHER_H3.id,
            ConfigFreeMethod.PSIPHON.id)
        val blocked = SmartTiers.candidates(SmartTiers.Signals(udpBlocked = true), normal)
        assertEquals(listOf(ConfigFreeMethod.RADIANCE.id, ConfigFreeMethod.PSIPHON.id), blocked)
        assertTrue(SmartTiers.signals(blockedUdp, "wifi:abc", cloudflareFiltered = false).udpBlocked)
        assertEquals(normal, SmartTiers.candidates(SmartTiers.Signals(), normal))
    }

    @Test fun aetherFailureTextNamesTheOfferedConnection() {
        val message = "Aether found no path. ${ConnectionEngineRunner.CLOUDFLARE_FILTERED_HINT}"
        val matched = AetherOfferText.matchOffer(message, "Psiphon over Lantern (46 KB/s)")!!
        assertTrue(matched.contains("Connect with Psiphon over Lantern (46 KB/s)"))
        assertFalse(matched.contains("for WARP pick Aether over Lantern, or connect"))
        assertEquals(message, AetherOfferText.matchOffer(message, null))
        val lantern = AetherOfferText.matchOffer(message, "Aether over Lantern")!!
        assertFalse(lantern.contains("also pick Aether over Lantern"))
        assertEquals("other", AetherOfferText.matchOffer("other", "Lantern"))
    }
}
