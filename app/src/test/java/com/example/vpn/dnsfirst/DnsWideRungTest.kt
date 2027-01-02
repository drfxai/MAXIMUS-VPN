package com.example.vpn.dnsfirst

import com.example.vpn.dnsfirst.DnsTunnelLadder.Via
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 228: the "wide-udp" rung (many resolvers at once) and per-resolver probe pacing. */
class DnsWideRungTest {
    private val net = "cell:43235"
    private fun memory(store: Array<String?> = arrayOf(null)) = DnsLadderMemory({ store[0] }, { store[0] = it }, { 1_000_000L })
    private fun caps(i: Int, burst: Int = 10) = TunnelCaps("5.5.5.$i", "t.a.com", "udp", reach = true, rttMs = 40L + i, longName = true,
        txt = true, tcp = true, ednsPayload = 1232, burstSent = 10, burstAnswered = burst)

    private fun spec(kind: EngineKind) = DnsTunnelLadder.Spec("p-$kind", kind, "t.a.com", listOf("1.1.1.1"), "h")

    @Test fun wideRungComesFirstOnlyWithEnoughResolvers() {
        val few = (1 until DnsTunnelLadder.WIDE_MIN).map { caps(it) }
        assertFalse(DnsTunnelLadder.rungsFor(spec(EngineKind.VAYDNS), few, memory(), net).any { it.variant == "wide-udp" })
        val many = (1..12).map { caps(it) }
        for (kind in listOf(EngineKind.VAYDNS, EngineKind.SOAR, EngineKind.COTTEN)) {
            val rungs = DnsTunnelLadder.rungsFor(spec(kind), many, memory(), net)
            assertEquals(kind.name, "wide-udp", rungs.first().variant)
            assertEquals(DnsTunnelLadder.WIDE, rungs.first().resolvers.size)
            assertEquals(Via.UDP, rungs.first().via)
            assertEquals(null, rungs.first().qpsPerResolver)
        }
    }

    @Test fun dnsttWideRungStaysInsideItsResolverLimitAtTheSlowestRate() {
        val many = (1..12).map { caps(it, burst = 7) }
        val wide = DnsTunnelLadder.rungsFor(spec(EngineKind.DNSTT), many, memory(), net).first()
        assertEquals("wide-udp", wide.variant)
        assertTrue(wide.resolvers.size <= com.example.vpn.sidecar.DnsttSidecar.MAX_RESOLVERS)
        assertEquals(wide.resolvers.size.toLong(), minOf(DnsTunnelLadder.WIDE, com.example.vpn.sidecar.DnsttSidecar.MAX_RESOLVERS).toLong())
        assertEquals(2, wide.qpsPerResolver)
    }

    @Test fun slipstreamNeverGetsAWideRung() {
        val many = (1..12).map { caps(it) }
        assertFalse(DnsTunnelLadder.rungsFor(spec(EngineKind.SLIPSTREAM), many, memory(), net).any { it.variant == "wide-udp" })
    }

    @Test fun newEnginesTakeTcpResolvers() {
        val many = (1..6).map { caps(it) }
        assertTrue(DnsTunnelLadder.rungsFor(spec(EngineKind.VAYDNS), many, memory(), net).any { it.via == Via.TCP })
        assertTrue(EngineKind.VAYDNS.parallel && EngineKind.SOAR.parallel && !EngineKind.DNSTT.parallel)
    }

    @Test fun parallelScanDeadlineShrinksWithParallelism() {
        val serial = TunnelResolverProbe.scanDeadlineMs(64)
        val parallel = TunnelResolverProbe.scanDeadlineMs(64, parallel = TunnelResolverProbe.PARALLEL_RESOLVERS)
        assertTrue(parallel < serial)
        assertTrue(parallel >= 45_000L)
        assertEquals(TunnelResolverProbe.scanDeadlineMs(8), TunnelResolverProbe.scanDeadlineMs(8, parallel = 1))
    }
}
