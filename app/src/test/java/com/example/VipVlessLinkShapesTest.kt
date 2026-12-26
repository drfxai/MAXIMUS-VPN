package com.example

import com.example.core.AppResult
import com.example.vless.VlessParser
import com.example.vpn.engine.UniversalImportEngine
import com.example.vpn.subscription.VipListNote
import com.example.vpn.subscription.VipSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Build 216 field report: the VIP list carried 4 VLESS configs the app called "Invalid VLESS configuration" and the
 * whole update was thrown away. Every valid VLESS share-link form a VIP panel exports must parse; a {{uuid}}
 * template the server never filled must say so; the importer keeps the readable configs and the reasons only.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VipVlessLinkShapesTest {
    private val uuid = "3f1c2a4e-9b7d-4c21-8e5f-0a1b2c3d4e5f"

    private fun ok(link: String) = when (val r = VlessParser.parse(link)) {
        is AppResult.Success -> r.data
        is AppResult.Error -> throw AssertionError("rejected: ${r.userFriendlyMessage}\n$link")
    }

    @Test fun realityTcpVision() {
        val p = ok("vless://$uuid@fast.example.com:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.example.com&fp=chrome&pbk=SbVKOEMjK0sIlbwg4akyBg5mL5KZwwB-ed4eEE7YnRc&sid=6ba85179e30d4fc2&spx=%2F&type=tcp&headerType=none#VIP%20Reality%20Fast")
        assertEquals("reality", p.security)
        assertEquals("tcp", p.transport)
        assertEquals("xtls-rprx-vision", p.flow)
        assertEquals("6ba85179e30d4fc2", p.shortId)
        assertEquals("/", p.spiderX)
    }

    @Test fun xhttpOverTlsAndReality() {
        val tls = ok("vless://$uuid@stream.example.com:443?encryption=none&security=tls&sni=stream.example.com&alpn=h2&fp=chrome&type=xhttp&host=stream.example.com&path=/xh/abc&mode=auto#VIP%20XHTTP")
        assertEquals("xhttp", tls.transport)
        assertEquals("/xh/abc", tls.path)
        val reality = ok("vless://$uuid@stream.example.com:443?hiddify=1&fp=edge&sni=www.example.com&security=reality&pbk=abcDEF123&sid=abcd&type=xhttp&mode=packet-up&path=%2Fabc%3Fed%3D2560&host=www.example.com&encryption=none#US%20%C2%B7%20VIP%20XHTTP%20Fast")
        assertEquals("/abc?ed=2560", reality.path)
        // Post-quantum VLESS encryption and an xhttp "extra" JSON block.
        ok("vless://$uuid@pq.example.com:443?type=xhttp&encryption=mlkem768x25519plus.native.0rtt.0Vh97j6xS7KWSt0KJUlPGDqvOnB6YEWo0xWQ3HQgYm4&path=%2Fp&host=pq.example.com&mode=auto&extra=%7B%22xPaddingBytes%22%3A%22100-1000%22%7D&security=tls&fp=chrome&alpn=h2&sni=pq.example.com#PQ")
    }

    @Test fun grpcReality() {
        val p = ok("vless://$uuid@link.example.com:443?hiddify=1&fp=ios&sni=www.example.com&security=reality&pbk=abcDEF123&sid=abcd&type=grpc&serviceName=svc123&mode=multigun&authority=www.example.com&encryption=none#VIP%20gRPC%20Fast")
        assertEquals("grpc", p.transport)
        assertEquals("svc123", p.serviceName)
    }

    @Test fun wsTlsTunnel() {
        val p = ok("vless://$uuid@relay.example.com:443?encryption=none&security=tls&sni=relay.example.com&fp=chrome&type=ws&host=relay.example.com&path=%2Fws%3Fed%3D2048#VIP%20Tunnel")
        assertEquals("ws", p.transport)
        assertEquals("/ws?ed=2048", p.path)
    }

    @Test fun pathAfterThePortAndEncodedOrHexIds() {
        // sing-box / Hiddify / v2rayN exports: "host:443/?..." (was "Port '443/' is not a valid number").
        val slash = ok("vless://$uuid@relay.example.com:443/?type=ws&security=tls&sni=relay.example.com&path=%2Fws#Tunnel")
        assertEquals("relay.example.com", slash.address)
        assertEquals(443, slash.port)
        assertEquals("ws", slash.transport)
        ok("vless://$uuid@relay.example.com:8443/#NoQuery")
        ok("vless://$uuid@[2001:db8::1]:443/?security=tls&sni=v6.example.com#v6")
        assertEquals(uuid, ok("vless://${uuid.replace("-", "%2D")}@relay.example.com:443?security=tls&sni=relay.example.com#enc").uuid)
        ok("vless://${uuid.replace("-", "")}@relay.example.com:443?security=tls&sni=relay.example.com#hex")
    }

    @Test fun anUnfilledTemplateSaysTheServerDidNotFillIt() {
        for (link in listOf(
            "vless://{{uuid}}@relay.example.com:443?security=tls&sni=relay.example.com&type=ws#VIP%20Tunnel",
            "vless://%7B%7Buuid%7D%7D@relay.example.com:443?security=tls&sni=relay.example.com#VIP",
            "vless://{{ uuid }}@relay.example.com:443/?security=tls#VIP",
        )) {
            val r = VlessParser.parse(link)
            assertTrue(link, r is AppResult.Error)
            assertEquals(VlessParser.UNFILLED_TEMPLATE, (r as AppResult.Error).userFriendlyMessage)
        }
        assertFalse(VlessParser.isUnfilledTemplate("vless://$uuid@relay.example.com:443#ok"))
    }

    @Test fun theImporterKeepsReadableConfigsAndReportsReasonsWithoutLinks() {
        val payload = listOf(
            "vless://$uuid@fast.example.com:443?security=reality&sni=www.example.com&pbk=abc&sid=ab&type=tcp#Reality",
            "vless://$uuid@relay.example.com:443/?security=tls&sni=relay.example.com&type=ws&path=%2Fws#Tunnel",
            "vless://{{uuid}}@stream.example.com:443?security=tls&sni=stream.example.com&type=xhttp#Template",
            "trojan://{{pass}}@cloud.example.com:443?security=tls&sni=cloud.example.com#TrojanTemplate",
            "vless://not-a-uuid-0123456789abcdef0123@grpc.example.com:443?security=tls&type=grpc&serviceName=s#Bad",
            "hy2://secret@cloud.example.com:36099?sni=cloud.example.com#HY2",
        ).joinToString("\n")
        val encoded = java.util.Base64.getEncoder().encodeToString(payload.toByteArray())
        val r = UniversalImportEngine.importText(encoded, "MAXIMUS VIP", VipSubscription.URL)
        assertEquals(r.invalidReasons.toString(), 3, r.validProfiles.size)
        assertEquals(3, r.invalidReasons.size)
        assertEquals(2, r.invalidReasons.count { it == VlessParser.UNFILLED_TEMPLATE })
        val note = VipListNote.skipped(r.invalidReasons.size, r.invalidReasons)
        assertTrue(note, note.startsWith("VIP list updated; 3 config(s) skipped"))
        assertTrue(note, note.contains("{{uuid}}"))
        assertFalse("no host or credential in the note: $note", note.contains("example.com") || note.contains("not-a-uuid-0123456789abcdef0123"))
    }

    @Test fun noteMasksCredentials() {
        assertEquals("Invalid UUID format: '…'. Must be a 36-character canonical UUID",
            VipListNote.reasons(listOf("Invalid UUID format: '3f1c2a4e-9b7d-4c21-8e5f-0a1b2c3d4e5'. Must be a 36-character canonical UUID.")).single())
        assertEquals(1, VipListNote.reasons(listOf("same", "same", " same ")).size)
    }

    @Test fun eachRejectionNamesTheFieldThatFailed() {
        fun why(link: String) = (VlessParser.parse(link) as AppResult.Error).userFriendlyMessage
        assertEquals("Invalid VLESS configuration: user id 'not-…' (17 chars) is not a UUID",
            why("vless://not-a-uuid-123456@relay.example.com:443?security=tls#x").let { it })
        assertTrue(why("vless://$uuid@relay.example.com:443?security=tls&type=carrier-pigeon#x"),
            why("vless://$uuid@relay.example.com:443?security=tls&type=carrier-pigeon#x").contains("Unsupported transport type: carrier-pigeon"))
        assertTrue(why("vless://$uuid@relay.example.com:443?security=reality&sni=a.example.com#x").contains("Public Key (pbk)"))
        assertTrue(why("vless://$uuid@relay.example.com:44x?security=tls#x").contains("Port '44x' is not a valid number"))
    }
}
