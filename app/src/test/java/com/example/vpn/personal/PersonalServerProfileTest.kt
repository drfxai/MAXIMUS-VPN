package com.example.vpn.personal

import com.example.vpn.personal.PersonalServerProfile.Cdn
import com.example.vpn.personal.PersonalServerProfile.Kind
import com.example.vpn.personal.PersonalServerProfile.Rejection
import com.example.vpn.personal.PersonalServerProfile.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 3: only TCP personal-server profiles are accepted; UDP ones are refused with a reason. Shared with core. */
class PersonalServerProfileTest {
    private val uuid = "3f1a2b4c-5d6e-4f70-8a9b-0c1d2e3f4a5b"

    private fun ok(link: String): PersonalServerProfile.Profile {
        val v = PersonalServerProfile.classify(link)
        assertTrue("expected Ok for $link, got $v", v is Verdict.Ok)
        return (v as Verdict.Ok).profile
    }

    private fun rejected(link: String): Rejection {
        val v = PersonalServerProfile.classify(link)
        assertTrue("expected Rejected for $link, got $v", v is Verdict.Rejected)
        return (v as Verdict.Rejected).rejection
    }

    @Test fun vlessRealityTcp() {
        val p = ok("vless://$uuid@203.0.113.10:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.example.com&fp=chrome&pbk=AbCdEf123&sid=6ba85179&type=tcp#My%20server")
        assertEquals(Kind.VLESS_REALITY, p.kind)
        assertEquals(Cdn.NONE, p.cdn)
        assertEquals("My server", p.name)
        assertEquals(443, p.port)
        assertFalse(p.needsCloudflare)
        assertEquals("Personal server · VLESS REALITY", p.summary)
    }

    @Test fun vlessRealityGrpc() {
        assertEquals(Kind.VLESS_REALITY_GRPC, ok("vless://$uuid@203.0.113.10:8443?security=reality&sni=a.example&pbk=k&type=grpc&serviceName=s").kind)
    }

    @Test fun realityNeedsKeyAndName() {
        assertEquals(Rejection.REALITY_INCOMPLETE, rejected("vless://$uuid@203.0.113.10:443?security=reality&sni=a.example&type=tcp"))
        assertEquals(Rejection.REALITY_INCOMPLETE, rejected("vless://$uuid@203.0.113.10:443?security=reality&pbk=k&type=tcp"))
    }

    @Test fun cdnProfiles() {
        val ws = ok("vless://$uuid@cdn.example.net:443?security=tls&sni=edge.example.net&type=ws&host=origin.example.net&path=%2Fws")
        assertEquals(Kind.VLESS_WS, ws.kind)
        assertEquals(Cdn.OTHER, ws.cdn)
        assertEquals("origin.example.net", ws.host)
        assertEquals(Kind.VLESS_GRPC, ok("vless://$uuid@cdn.example.net:443?security=tls&sni=a.example&type=grpc&serviceName=g").kind)
        assertEquals(Kind.TROJAN_WS, ok("trojan://secret@cdn.example.net:443?type=ws&sni=a.example&path=%2Ft").kind)
        assertEquals(Kind.TROJAN_GRPC, ok("trojan://secret@cdn.example.net:443?security=tls&type=grpc&sni=a.example").kind)
    }

    @Test fun cloudflareIpIsMarkedNotRefused() {
        val p = ok("vless://$uuid@104.16.1.1:443?security=tls&sni=a.example&type=ws")
        assertEquals(Cdn.CLOUDFLARE, p.cdn)
        assertTrue(p.needsCloudflare)
    }

    @Test fun udpProfilesAreRefused() {
        assertEquals(Rejection.NEEDS_UDP, rejected("hysteria2://pw@203.0.113.1:443?sni=a.example"))
        assertEquals(Rejection.NEEDS_UDP, rejected("hy2://pw@203.0.113.1:443"))
        assertEquals(Rejection.NEEDS_UDP, rejected("tuic://$uuid:pw@203.0.113.1:443"))
        assertEquals(Rejection.NEEDS_UDP, rejected("wireguard://key@203.0.113.1:51820"))
        assertEquals(Rejection.NEEDS_UDP, rejected("vless://$uuid@203.0.113.1:443?security=tls&type=quic"))
        assertEquals(Rejection.NEEDS_UDP, rejected("vless://$uuid@203.0.113.1:443?security=tls&type=kcp"))
        assertEquals(Rejection.NEEDS_UDP, rejected("vless://$uuid@203.0.113.1:443?security=tls&type=ws&alpn=h3"))
    }

    @Test fun h3WithFallbackIsTcpUsable() {
        assertEquals(Kind.VLESS_WS, ok("vless://$uuid@203.0.113.1:443?security=tls&type=ws&alpn=h3,h2,http%2F1.1&sni=a.example").kind)
    }

    @Test fun otherRefusals() {
        assertEquals(Rejection.NEEDS_TLS, rejected("vless://$uuid@203.0.113.1:80?security=none&type=ws"))
        assertEquals(Rejection.UNSUPPORTED_TRANSPORT, rejected("vless://$uuid@203.0.113.1:443?security=tls&type=tcp"))
        assertEquals(Rejection.UNSUPPORTED_TRANSPORT, rejected("trojan://pw@203.0.113.1:443"))
        assertEquals(Rejection.UNSUPPORTED_SCHEME, rejected("vmess://eyJhZGQiOiJ4In0="))
        assertEquals(Rejection.UNSUPPORTED_SCHEME, rejected("ss://YWVzOnB3@203.0.113.1:8388"))
        assertEquals(Rejection.INSECURE, rejected("vless://$uuid@203.0.113.1:443?security=tls&type=ws&allowInsecure=1"))
        assertEquals(Rejection.MISSING_CREDENTIAL, rejected("vless://203.0.113.1:443?security=tls&type=ws"))
        assertEquals(Rejection.PLACEHOLDER, rejected("vless://00000000-0000-0000-0000-000000000000@127.0.0.1:443?security=tls&sni=personal-ech.invalid&type=ws"))
        assertEquals(Rejection.PLACEHOLDER, rejected("vless://$uuid@x.invalid:443?security=tls&type=ws"))
        assertEquals(Rejection.NOT_A_LINK, rejected("just some text"))
    }

    @Test fun reasonsNeverEchoCredentials() {
        val v = PersonalServerProfile.classify("vless://$uuid@203.0.113.1:443?security=tls&type=kcp") as Verdict.Rejected
        assertFalse(uuid in v.reason)
    }

    @Test fun pasteWithSeveralLinks() {
        val text = """
            # my servers
            vless://$uuid@203.0.113.10:443?security=reality&sni=a.example&pbk=k&type=tcp#one
            hysteria2://pw@203.0.113.1:443
            trojan://pw@cdn.example.net:443?type=grpc&sni=a.example#two
        """.trimIndent()
        val all = PersonalServerProfile.classifyAll(text)
        assertEquals(3, all.size)
        assertEquals(listOf("one", "two"), PersonalServerProfile.accepted(text).map { it.profile.name })
    }

    @Test fun ipv6Literal() {
        val p = ok("vless://$uuid@[2001:db8::1]:443?security=reality&sni=a.example&pbk=k")
        assertEquals("2001:db8::1", p.server)
    }
}
