package com.example.vpn.netaware

import com.example.data.model.ProtocolType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463: what counts as a UDP path (never auto-picked where UDP is filtered). */
class PathFamilyTest {
    @Test fun hysteria2TuicWireGuardAndQuicAreUdp() {
        assertTrue(PathFamily.isUdp(NetAwareFixtures.hy2()))
        assertTrue(PathFamily.isUdp(NetAwareFixtures.reality().copy(protocolType = ProtocolType.TUIC)))
        assertTrue(PathFamily.isUdp(NetAwareFixtures.reality().copy(protocolType = ProtocolType.WIREGUARD)))
        assertTrue(PathFamily.isUdp(NetAwareFixtures.ws().copy(transport = "quic")))
        assertTrue("XHTTP over HTTP/3 only", PathFamily.isUdp(NetAwareFixtures.xhttp().copy(alpn = "h3")))
    }

    @Test fun tcpTunnelsAreNotUdp() {
        listOf(NetAwareFixtures.reality(), NetAwareFixtures.xhttp(), NetAwareFixtures.ws(), NetAwareFixtures.grpc()).forEach {
            assertFalse(it.name, PathFamily.isUdp(it))
            assertEquals(it.name, PathFamily.Family.TCP, PathFamily.of(it))
        }
        assertEquals(PathFamily.Family.UDP, PathFamily.of(NetAwareFixtures.hy2()))
    }

    @Test fun udpLabelsForTheReason() {
        assertEquals("Hysteria2", PathFamily.udpLabel(NetAwareFixtures.hy2()))
        assertEquals("QUIC", PathFamily.udpLabel(NetAwareFixtures.ws().copy(transport = "quic")))
    }
}
