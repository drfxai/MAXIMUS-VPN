package com.drfxai.maximus.core

import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.link.ParseResult
import com.drfxai.maximus.core.link.ParsedNode
import com.drfxai.maximus.core.link.ShareLinkParser
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ShareLinkParserTest {
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val wgPriv = Base64.getEncoder().encodeToString(ByteArray(32) { 1 })
    private val wgPub = Base64.getEncoder().encodeToString(ByteArray(32) { 2 })

    private fun ok(link: String): ParsedNode {
        val r = ShareLinkParser.parse(link)
        assertTrue("expected success for scheme ${link.substringBefore("://")}: $r", r is ParseResult.Ok)
        return (r as ParseResult.Ok).node
    }
    private fun err(link: String): String {
        val r = ShareLinkParser.parse(link)
        assertTrue("expected an error: $r", r is ParseResult.Error)
        return (r as ParseResult.Error).reason
    }
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content
    private fun JsonObject.o(k: String) = this[k]!!.jsonObject

    // ---- VLESS ----

    @Test fun vlessRealityVision() {
        val pbk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        val n = ok("vless://$uuid@example.com:443?encryption=none&security=reality&sni=www.microsoft.com&fp=firefox&pbk=$pbk&sid=6ba85179e30d4fc2&type=tcp&flow=xtls-rprx-vision#My%20Reality%20%F0%9F%87%A9%F0%9F%87%AA")
        assertEquals(NodeProtocol.VLESS, n.protocol)
        assertEquals("My Reality \uD83C\uDDE9\uD83C\uDDEA", n.name)
        assertEquals("example.com", n.server); assertEquals(443, n.port)
        val o = n.outbound
        assertEquals("vless", o.s("type")); assertEquals(uuid, o.s("uuid")); assertEquals("xtls-rprx-vision", o.s("flow"))
        val tls = o.o("tls")
        assertEquals("www.microsoft.com", tls.s("server_name"))
        assertEquals("firefox", tls.o("utls").s("fingerprint"))
        assertEquals(pbk, tls.o("reality").s("public_key"))
        assertEquals("6ba85179e30d4fc2", tls.o("reality").s("short_id"))
        assertNull(o["transport"])
        assertFalse(n.cdnTransport)
    }

    @Test fun vlessWsTlsWithEarlyDataInPathIsCdn() {
        val n = ok("vless://$uuid@104.16.1.2:443?security=tls&sni=a.example.org&type=ws&host=a.example.org&path=%2Fws%3Fed%3D2048&alpn=h2,http/1.1#cdn")
        val t = n.outbound.o("transport")
        assertEquals("ws", t.s("type")); assertEquals("/ws", t.s("path"))
        assertEquals("a.example.org", t.o("headers").s("Host"))
        assertEquals(2048, t["max_early_data"]!!.jsonPrimitive.int)
        assertEquals(listOf("h2", "http/1.1"), (n.outbound.o("tls")["alpn"] as JsonArray).map { it.jsonPrimitive.content })
        assertTrue(n.cdnTransport)
    }

    @Test fun vlessGrpcAndHttpUpgradeAndH2() {
        assertEquals("svc", ok("vless://$uuid@h.example:443?security=tls&type=grpc&serviceName=svc").outbound.o("transport").s("service_name"))
        val hu = ok("vless://$uuid@h.example:80?type=httpupgrade&host=x.example&path=/up").outbound.o("transport")
        assertEquals("httpupgrade", hu.s("type")); assertEquals("x.example", hu.s("host"))
        val h2 = ok("vless://$uuid@h.example:443?security=tls&type=h2&host=a.example,b.example&path=/p").outbound.o("transport")
        assertEquals("http", h2.s("type")); assertEquals(2, (h2["host"] as JsonArray).size)
    }

    @Test fun vlessIpv6AndDefaultName() {
        val n = ok("vless://$uuid@[2001:db8::1]:8443?security=tls&sni=s.example")
        assertEquals("2001:db8::1", n.server); assertEquals(8443, n.port)
        assertEquals("VLESS 2001:db8::1:8443", n.name)
    }

    @Test fun vlessNonUuidIdMapsLikeXray() {
        // Xray maps a short string id to a v5 UUID with the nil namespace.
        val id = ShareLinkParser.toUuid("hello")
        assertEquals(36, id.length); assertEquals('5', id[14])
        assertEquals(id, ShareLinkParser.toUuid("hello"))
        assertTrue(err("vless://${"x".repeat(31)}@h.example:443").contains("UUID"))
    }

    @Test fun vlessRejectsWhatSingBoxCannotCarry() {
        assertTrue(err("vless://$uuid@h.example:443?type=xhttp").contains("xhttp"))
        assertTrue(err("vless://$uuid@h.example:443?type=kcp").contains("kcp"))
        assertTrue(err("vless://$uuid@h.example:443?type=tcp&headerType=http").contains("header"))
        assertTrue(err("vless://$uuid@h.example:443?security=reality&sni=a.b").contains("public key"))
        assertTrue(err("vless://$uuid@h.example").contains("port"))
        assertTrue(err("vless://$uuid@h.example:70000").contains("range"))
        assertTrue(err("vless://@h.example:443").contains("id"))
    }

    @Test fun errorsNeverEchoCredentials() {
        val reason = err("vless://$uuid@h.example:443?type=xhttp&security=reality")
        assertFalse(reason.contains(uuid))
    }

    // ---- VMess ----

    @Test fun vmessBase64Json() {
        val json = """{"v":"2","ps":"VM ws","add":"vm.example","port":"8080","id":"$uuid","aid":"0","scy":"auto","net":"ws","type":"none","host":"cdn.example","path":"/vm","tls":"tls","sni":"cdn.example","fp":"chrome"}"""
        val n = ok("vmess://" + Base64.getEncoder().encodeToString(json.toByteArray()))
        assertEquals("VM ws", n.name); assertEquals(8080, n.port)
        assertEquals("auto", n.outbound.s("security"))
        assertEquals("/vm", n.outbound.o("transport").s("path"))
        assertEquals("cdn.example", n.outbound.o("tls").s("server_name"))
        assertTrue(n.cdnTransport)
    }

    @Test fun vmessUrlSafeBase64WithoutPaddingAndNumericPort() {
        val json = """{"ps":"x","add":"1.2.3.4","port":443,"id":"$uuid","net":"tcp","tls":""}"""
        val enc = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val n = ok("vmess://$enc")
        assertEquals(443, n.port); assertNull(n.outbound["tls"])
    }

    @Test fun vmessGrpcUsesPathAsServiceName() {
        val json = """{"add":"g.example","port":"443","id":"$uuid","net":"grpc","path":"mygrpc","tls":"tls"}"""
        val n = ok("vmess://" + Base64.getEncoder().encodeToString(json.toByteArray()))
        assertEquals("mygrpc", n.outbound.o("transport").s("service_name"))
    }

    @Test fun vmessUrlForm() {
        val n = ok("vmess://$uuid@v.example:443?type=ws&security=tls&path=/w&encryption=aes-128-gcm#url%20form")
        assertEquals("aes-128-gcm", n.outbound.s("security")); assertEquals("url form", n.name)
    }

    @Test fun vmessBadJson() {
        assertTrue(err("vmess://" + Base64.getEncoder().encodeToString("""{"add":"a"}""".toByteArray())).isNotEmpty())
        assertTrue(err("vmess://" + Base64.getEncoder().encodeToString("""{"add":"a","port":"1","id":"$uuid","scy":"rc4"}""".toByteArray())).contains("security"))
    }

    // ---- Trojan ----

    @Test fun trojanDefaultsToTls() {
        val n = ok("trojan://p%40ss%2Bword@t.example:443?sni=s.example&allowInsecure=1#tj")
        assertEquals("p@ss+word", n.outbound.s("password"))
        val tls = n.outbound.o("tls")
        assertEquals("s.example", tls.s("server_name")); assertEquals(true, tls["insecure"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test fun trojanPlusIsKeptAndSecurityNoneHonoured() {
        assertEquals("a+b", ok("trojan://a+b@t.example:443").outbound.s("password"))
        assertNull(ok("trojan://pw@t.example:80?security=none").outbound["tls"])
        assertEquals("ws", ok("trojan://pw@t.example:443?type=ws&path=/t").outbound.o("transport").s("type"))
    }

    // ---- Shadowsocks ----

    @Test fun ssSip002Base64UserInfo() {
        val ui = Base64.getUrlEncoder().withoutPadding().encodeToString("chacha20-ietf-poly1305:secret".toByteArray())
        val n = ok("ss://$ui@s.example:8388#ss1")
        assertEquals("chacha20-ietf-poly1305", n.outbound.s("method")); assertEquals("secret", n.outbound.s("password"))
        assertEquals(8388, n.port)
    }

    @Test fun ss2022PercentEncodedKey() {
        val key = Base64.getEncoder().encodeToString(ByteArray(16) { 9 })
        val n = ok("ss://2022-blake3-aes-128-gcm:${key.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")}@s.example:443")
        assertEquals(key, n.outbound.s("password"))
    }

    @Test fun ssLegacyWholeBase64() {
        val body = Base64.getEncoder().encodeToString("aes-256-gcm:pa:ss@1.2.3.4:8443".toByteArray())
        val n = ok("ss://$body#legacy")
        assertEquals("aes-256-gcm", n.outbound.s("method")); assertEquals("pa:ss", n.outbound.s("password"))
        assertEquals("1.2.3.4", n.server); assertEquals("legacy", n.name)
    }

    @Test fun ssPluginAndUnknownMethod() {
        val ui = Base64.getUrlEncoder().encodeToString("aes-128-gcm:pw".toByteArray())
        val n = ok("ss://$ui@s.example:80/?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dexample.com#p")
        assertEquals("obfs-local", n.outbound.s("plugin")); assertEquals("obfs=http;obfs-host=example.com", n.outbound.s("plugin_opts"))
        val bad = Base64.getUrlEncoder().encodeToString("bf-cfb:pw".toByteArray())
        assertTrue(err("ss://$bad@s.example:80").contains("credentials") || err("ss://$bad@s.example:80").contains("method"))
    }

    // ---- Hysteria2 ----

    @Test fun hysteria2WithObfsAndPortHopping() {
        val n = ok("hysteria2://letmein@h2.example:443,20000-30000/?sni=real.example&obfs=salamander&obfs-password=ob&insecure=0#hy")
        assertEquals(NodeProtocol.HYSTERIA2, n.protocol)
        val o = n.outbound
        assertEquals("letmein", o.s("password"))
        assertEquals(listOf("20000:30000"), (o["server_ports"] as JsonArray).map { it.jsonPrimitive.content })
        assertEquals("ob", o.o("obfs").s("password"))
        assertEquals("real.example", o.o("tls").s("server_name"))
        assertNull(o.o("tls")["utls"])
    }

    @Test fun hy2AliasMportAndPinRules() {
        val n = ok("hy2://pw@1.2.3.4:443?mport=1000-2000,3000&sni=s.example&pinSHA256=AA:BB")
        assertEquals(listOf("1000:2000", "3000:3000"), (n.outbound["server_ports"] as JsonArray).map { it.jsonPrimitive.content })
        assertTrue(err("hy2://pw@1.2.3.4:443?insecure=1&pinSHA256=AA").contains("pin"))
        assertTrue(err("hy2://pw@h.example:443?obfs=other").contains("obfs"))
        assertTrue(err("hy2://pw@h.example:443?mport=9-5").contains("range"))
    }

    // ---- TUIC ----

    @Test fun tuic() {
        val n = ok("tuic://$uuid:pass%3Aword@tu.example:443?congestion_control=cubic&udp_relay_mode=quic&alpn=h3&sni=tu.example#tu")
        val o = n.outbound
        assertEquals(uuid, o.s("uuid")); assertEquals("pass:word", o.s("password"))
        assertEquals("cubic", o.s("congestion_control")); assertEquals("quic", o.s("udp_relay_mode"))
        assertTrue(err("tuic://notauuid:pw@tu.example:443").contains("UUID"))
        assertTrue(err("tuic://$uuid:pw@tu.example:443?congestion_control=vegas").contains("congestion"))
    }

    // ---- WireGuard ----

    @Test fun wireguardIsAnEndpoint() {
        val n = ok("wireguard://${enc(wgPriv)}@162.159.192.1:2408?publickey=${enc(wgPub)}&address=172.16.0.2/32,2606:4700:110::2&reserved=1,2,3&mtu=1280#warp")
        assertTrue(n.endpoint)
        val o = n.outbound
        assertEquals("wireguard", o.s("type")); assertEquals(wgPriv, o.s("private_key"))
        assertEquals(listOf("172.16.0.2/32", "2606:4700:110::2/128"), (o["address"] as JsonArray).map { it.jsonPrimitive.content })
        val peer = (o["peers"] as JsonArray)[0].jsonObject
        assertEquals("162.159.192.1", peer.s("address")); assertEquals(2408, peer["port"]!!.jsonPrimitive.int)
        assertEquals(wgPub, peer.s("public_key"))
        assertEquals(listOf(1, 2, 3), (peer["reserved"] as JsonArray).map { it.jsonPrimitive.int })
        assertEquals(1280, o["mtu"]!!.jsonPrimitive.int)
    }

    @Test fun wgAliasQueryKeysAndErrors() {
        val n = ok("wg://w.example:51820?pk=${enc(wgPriv)}&peer_public_key=${enc(wgPub)}&local_address=10.0.0.2")
        assertEquals(listOf("10.0.0.2/32"), (n.outbound["address"] as JsonArray).map { it.jsonPrimitive.content })
        assertTrue(err("wireguard://${enc(wgPriv)}@w.example:51820?address=10.0.0.2").contains("public key"))
        assertTrue(err("wireguard://short@w.example:51820?publickey=${enc(wgPub)}&address=10.0.0.2").contains("key"))
        assertTrue(err("wireguard://${enc(wgPriv)}@w.example:51820?publickey=${enc(wgPub)}&address=10.0.0.2&reserved=1,2").contains("reserved"))
    }

    // ---- general ----

    @Test fun unknownAndGarbage() {
        assertTrue(err("socks://x@y:1").contains("unsupported"))
        assertTrue(err("hello").isNotEmpty())
        assertTrue(err("vless://$uuid@:443").contains("address"))
        assertTrue(ShareLinkParser.isShareLink("  VLESS://x"))
    }

    @Test fun outboundNeverCarriesATag() {
        assertNull(ok("vless://$uuid@h.example:443").outbound["tag"])
        assertEquals(JsonPrimitive("xudp"), ok("vless://$uuid@h.example:443").outbound["packet_encoding"])
    }

    private fun enc(s: String) = s.replace("+", "%2B").replace("/", "%2F").replace("=", "%3D")
}
