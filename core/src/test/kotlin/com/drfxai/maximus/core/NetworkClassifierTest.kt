package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.NodeSummary
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.engine.SmartRace
import com.drfxai.maximus.core.engine.ThroughputGate
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.link.NodeTransport
import com.drfxai.maximus.core.net.NetworkClassifier
import com.drfxai.maximus.core.net.NetworkClassifier.TlsOutcome
import com.drfxai.maximus.core.net.NetworkProfile
import com.drfxai.maximus.core.smart.NetworkMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/** The Windows network classifier, UDP-aware Smart Connect planning, the parallel start, the speed floor and per-network winners. */
class NetworkClassifierTest {
    private val all = setOf(EngineId.LANTERN, EngineId.PSIPHON_OVER_LANTERN, EngineId.PSIPHON, EngineId.NODE)
    private val cfOk = CloudflareState(3, 3)

    private class FakeProbes(
        val udp: Boolean?, val quic: Boolean?, val tlsAbroad: TlsOutcome, val sensitive: TlsOutcome,
        val dns: List<InetAddress>?, val cfAnswers: List<InetAddress>? = emptyList(), val cfReach: (String) -> Boolean = { true },
    ) : NetworkClassifier.Probes {
        override fun udpDns(resolver: ByteArray) = udp
        override fun quic(target: ByteArray) = quic
        override fun tls(ip: InetAddress, sni: String): TlsOutcome = when {
            sni in NetworkClassifier.SNI_PAIRS.map { it.second } -> sensitive
            NetworkClassifier.INTERNATIONAL.any { it.second == sni && InetAddress.getByAddress(it.first) == ip } && sni != "one.one.one.one" -> tlsAbroad
            else -> if (cfReach(ip.hostAddress)) TlsOutcome.COMPLETED else TlsOutcome.INTERFERED
        }
        override fun resolve(host: String): List<InetAddress>? = if (host == NetworkClassifier.DNS_REFERENCE) dns else cfAnswers
    }

    @Test fun quicStatusFollowsAndroidQuorum() {
        assertEquals("not-measured", NetworkClassifier.quicStatus(listOf(null, null), null, true))
        assertEquals("available", NetworkClassifier.quicStatus(listOf(true, true), true, true))
        assertEquals("degraded", NetworkClassifier.quicStatus(listOf(true, false), true, true))
        assertEquals("blocked-suspected", NetworkClassifier.quicStatus(listOf(false, false), false, true))
        // No TLS abroad either: the whole link is down, not UDP in particular.
        assertEquals("unresponsive", NetworkClassifier.quicStatus(listOf(false, false), false, false))
        assertEquals("unresponsive", NetworkClassifier.quicStatus(listOf(false), false, true))
    }

    @Test fun sniNeedsTwoComparablePairs() {
        val c = TlsOutcome.COMPLETED; val x = TlsOutcome.INTERFERED
        assertEquals(true, NetworkClassifier.sniFiltered(listOf(c to x, c to x)))
        assertNull(NetworkClassifier.sniFiltered(listOf(c to x, x to x)))
        assertEquals(false, NetworkClassifier.sniFiltered(listOf(c to c, c to TlsOutcome.SERVER_ANSWERED)))
        assertNull(NetworkClassifier.sniFiltered(listOf(x to x, c to TlsOutcome.NOT_RUN)))
    }

    @Test fun cloudflareEdgesComeFromDnsThenFixed() {
        val a = InetAddress.getByName("104.16.1.1"); val b = InetAddress.getByName("172.64.1.1"); val blocked = InetAddress.getByName("10.10.34.35")
        val edges = NetworkClassifier.edges(mapOf("www.cloudflare.com" to listOf(a, blocked), "speed.cloudflare.com" to listOf(b, a), "one.one.one.one" to null))
        assertEquals(listOf("104.16.1.1", "172.64.1.1"), edges.take(2).map { it.first })
        assertTrue(edges.none { it.first == "10.10.34.35" })
        assertTrue(edges.size <= NetworkClassifier.MAX_EDGES)
        assertEquals(NetworkClassifier.FIXED_EDGES.map { it.first }, NetworkClassifier.edges(emptyMap()).map { it.first })
    }

    @Test fun versionNegotiationEchoesOurConnectionId() {
        val scid = ByteArray(8) { it.toByte() }
        val reply = byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 8) + scid + byteArrayOf(8) + ByteArray(8) + byteArrayOf(0, 0, 0, 1)
        assertTrue(NetworkClassifier.isVersionNegotiation(reply, reply.size, scid))
        assertFalse(NetworkClassifier.isVersionNegotiation(reply, reply.size, ByteArray(8) { 9 }))
        assertEquals(1200, NetworkClassifier.quicVersionProbe(ByteArray(8), scid).size)
    }

    @Test fun blockedAnswersAreNeverPublic() {
        assertTrue(NetworkClassifier.isBlockedAnswer(InetAddress.getByName("10.10.34.36")))
        assertTrue(NetworkClassifier.isBlockedAnswer(InetAddress.getByName("100.64.0.1")))
        assertFalse(NetworkClassifier.isBlockedAnswer(InetAddress.getByName("142.250.1.1")))
    }

    @Test fun classifyReadsUdpBlockedWhenTlsWorks() {
        val p = NetworkClassifier(FakeProbes(udp = false, quic = false, tlsAbroad = TlsOutcome.COMPLETED, sensitive = TlsOutcome.INTERFERED,
            dns = listOf(InetAddress.getByName("10.10.34.35")))).classify()
        assertEquals(false, p.udpWorks)
        assertEquals("blocked-suspected", p.quic)
        assertTrue(p.udpBlocked)
        assertEquals(true, p.sniFiltered)
        assertEquals(true, p.dnsTampered)
        assertEquals(p.cloudflareProbed, p.cloudflareReached)
        assertTrue(p.lines().none { it.contains("10.10.") })
    }

    @Test fun classifyOpenNetwork() {
        val p = NetworkClassifier(FakeProbes(udp = true, quic = true, tlsAbroad = TlsOutcome.COMPLETED, sensitive = TlsOutcome.COMPLETED,
            dns = listOf(InetAddress.getByName("142.250.1.1")), cfReach = { false })).classify()
        assertEquals(true, p.udpWorks); assertEquals("available", p.quic); assertFalse(p.udpBlocked)
        assertEquals(false, p.sniFiltered); assertEquals(false, p.dnsTampered)
        assertTrue(p.cloudflare.cfZero)
    }

    @Test fun notMeasuredStaysUnknown() {
        val p = NetworkProfile()
        assertFalse(p.udpBlocked)
        assertTrue("udp_works=?" in p.lines())
        assertEquals("cf=?", p.cloudflare.label)
    }

    @Test fun udpConfigsAreKnown() {
        assertTrue(NodeTransport.needsUdp(NodeProtocol.WIREGUARD, "{}"))
        assertTrue(NodeTransport.needsUdp(NodeProtocol.HYSTERIA2, "{}"))
        assertTrue(NodeTransport.needsUdp(NodeProtocol.SINGBOX, """{"type":"tuic","server":"x"}"""))
        assertTrue(NodeTransport.needsUdp(NodeProtocol.VLESS, """{"type":"vless","transport":{"type":"quic"}}"""))
        assertFalse(NodeTransport.needsUdp(NodeProtocol.VLESS, """{"type":"vless","transport":{"type":"ws"}}"""))
        assertFalse(NodeTransport.needsUdp(NodeProtocol.TROJAN, """{"type":"trojan"}"""))
    }

    @Test fun smartSkipsUdpConfigsOnlyWhereUdpIsBlocked() {
        val nodes = listOf(NodeSummary("wg", true, 50, false, needsUdp = true), NodeSummary("tcp", true, 90, false))
        val blocked = SmartConnectPlanner.plan(true, null, all, nodes, true, null, cfOk, udpBlocked = true).map { it.key }
        assertFalse("node:wg" in blocked); assertTrue("node:tcp" in blocked)
        val open = SmartConnectPlanner.plan(true, null, all, nodes, true, null, cfOk, udpBlocked = false).map { it.key }
        assertEquals("node:wg", open.first())
        // A manual pick of a UDP config still runs where UDP is blocked.
        val pick = Candidate(EngineId.NODE, "wg")
        assertEquals(listOf(pick), SmartConnectPlanner.plan(false, pick, all, nodes, true, null, cfOk, udpBlocked = true))
    }

    @Test fun raceGroupsShareNoEngineAndManualNeverRaces() {
        val plan = listOf(Candidate(EngineId.LANTERN), Candidate(EngineId.PSIPHON_OVER_LANTERN), Candidate(EngineId.PSIPHON), Candidate(EngineId.NODE, "n"))
        assertEquals(listOf("lantern", "psiphon"), SmartRace.group(plan, smart = true).map { it.key })
        assertEquals(listOf("lantern"), SmartRace.group(plan, smart = false).map { it.key })
        assertEquals(listOf("node:n"), SmartRace.group(listOf(Candidate(EngineId.NODE, "n"), Candidate(EngineId.LANTERN)), smart = true).map { it.key })
        assertTrue(SmartRace.group(emptyList(), smart = true).isEmpty())
    }

    @Test fun speedFloorRotatesOnlyInSmart() {
        assertTrue(ThroughputGate.rotate(true, 10_000, 0, othersLeft = true))
        assertFalse(ThroughputGate.rotate(false, 10_000, 0, othersLeft = true))
        assertFalse(ThroughputGate.rotate(true, 10_000, ThroughputGate.MAX_SKIPS, othersLeft = true))
        assertFalse(ThroughputGate.rotate(true, 10_000, 0, othersLeft = false))
        assertFalse(ThroughputGate.rotate(true, null, 0, othersLeft = true))
        assertFalse(ThroughputGate.rotate(true, ThroughputGate.MIN_BYTES_PER_SECOND, 0, othersLeft = true))
        assertEquals(100_000L, ThroughputGate.rate(200_000, 2_000))
        assertNull(ThroughputGate.rate(0, 2_000))
    }

    @Test fun winnerIsRememberedPerNetworkAndForgottenOnFailure() {
        val now = 1_000_000L
        var m = NetworkMemory().salted().withWinner("netA", "psiphon-lantern", now)
        assertEquals("psiphon-lantern", m.winner("netA", now + 1))
        assertNull(m.winner("netB", now + 1)); assertNull(m.winner(null, now))
        assertNull(m.winner("netA", now + NetworkMemory.WINNER_TTL_MS + 1))
        m = NetworkMemory.parse(NetworkMemory.render(m))
        assertEquals("psiphon-lantern", m.winner("netA", now + 1))
        assertEquals(m, m.withoutWinner("netA", "lantern"))
        assertNull(m.withoutWinner("netA", "psiphon-lantern").winner("netA", now + 1))
    }
}
