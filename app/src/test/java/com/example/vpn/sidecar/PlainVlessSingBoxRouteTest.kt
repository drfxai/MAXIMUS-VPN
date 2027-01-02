package com.example.vpn.sidecar

import com.example.data.model.EngineType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 228: plain VLESS (no TLS) to a public address goes to sing-box instead of failing on Xray 26.x. */
class PlainVlessSingBoxRouteTest {
    private fun plain(address: String = "203.0.113.7", transport: String = "ws") = VlessProfile(name = "plain", address = address,
        port = 8080, uuid = "00000000-0000-0000-0000-000000000001", security = "none", transport = transport)

    @Test fun plainVlessToAPublicAddressIsRoutedToSingBox() {
        for (t in listOf("ws", "grpc", "httpupgrade", "tcp")) {
            val p = plain(transport = t)
            assertTrue(t, SingBoxSidecar.xrayRefusesPlainVless(p))
            val routed = SingBoxSidecar.autoRoute(p, preferSingBox = false, singBoxBundled = true)
            assertEquals(t, EngineType.SING_BOX, routed.engineType)
            assertTrue(t, SingBoxSidecar.handles(routed))
        }
        assertTrue(SingBoxSidecar.xrayRefusesPlainVless(plain(address = "vpn.example.com")))
    }

    @Test fun privateAddressesTlsAndEncryptionStayOnXray() {
        for (a in listOf("10.0.0.2", "192.168.1.5", "172.20.0.1", "127.0.0.1", "100.64.1.1", "::1", "fd00::1", "localhost"))
            assertFalse(a, SingBoxSidecar.xrayRefusesPlainVless(plain(address = a)))
        assertFalse(SingBoxSidecar.xrayRefusesPlainVless(plain().copy(security = "tls", sni = "example.com")))
        assertFalse(SingBoxSidecar.xrayRefusesPlainVless(plain().copy(security = "reality")))
        assertFalse(SingBoxSidecar.xrayRefusesPlainVless(plain().copy(encryption = "mlkem768x25519plus.native.0rtt.abc")))
        assertFalse(SingBoxSidecar.xrayRefusesPlainVless(plain().copy(protocolType = ProtocolType.VMESS)))
        val tls = plain().copy(security = "tls", sni = "example.com")
        assertSame(tls, SingBoxSidecar.autoRoute(tls, preferSingBox = false, singBoxBundled = true))
    }

    @Test fun nothingMovesWhenSingBoxIsMissingOrTheConversionWouldLoseSettings() {
        val p = plain()
        assertSame(p, SingBoxSidecar.autoRoute(p, preferSingBox = false, singBoxBundled = false))
        // http-obfs (TCP header "http") cannot be carried losslessly by the sing-box adapter: stays as it is.
        val obfs = plain(transport = "tcp").copy(headerType = "http")
        assertTrue(SingBoxSidecar.xrayRefusesPlainVless(obfs))
        assertSame(obfs, SingBoxSidecar.autoRoute(obfs, preferSingBox = false, singBoxBundled = true))
    }

    @Test fun preferredSingBoxStillFollowsItsOwnRules() {
        val tls = plain().copy(security = "tls", sni = "example.com")
        assertEquals(EngineType.SING_BOX, SingBoxSidecar.autoRoute(tls, preferSingBox = true, singBoxBundled = true).engineType)
        val reality = plain().copy(security = "reality", publicKey = "k", sni = "example.com")
        assertSame(reality, SingBoxSidecar.autoRoute(reality, preferSingBox = true, singBoxBundled = true))
        val already = SingBoxSidecar.select(plain())
        assertSame(already, SingBoxSidecar.autoRoute(already, preferSingBox = false, singBoxBundled = true))
    }
}
