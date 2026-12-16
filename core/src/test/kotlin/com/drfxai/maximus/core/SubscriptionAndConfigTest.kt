package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.PsiphonConfig
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.link.NodeSource
import com.drfxai.maximus.core.link.ParseResult
import com.drfxai.maximus.core.link.ShareLinkParser
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.link.SubscriptionDecoder
import com.drfxai.maximus.core.link.SubscriptionUrl
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import com.drfxai.maximus.core.store.DataProtector
import com.drfxai.maximus.core.store.NodeStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class SubscriptionAndConfigTest {
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val links = listOf(
        "vless://$uuid@a.example:443?security=tls&type=ws&path=/a#A node",
        "trojan://pw@b.example:443#B",
        "ss://" + Base64.getUrlEncoder().withoutPadding().encodeToString("aes-128-gcm:pw".toByteArray()) + "@c.example:8388#C",
    )

    @Test fun plainListWithCommentsBlankLinesAndNamesWithSpaces() {
        val text = "# my list\n\n" + links.joinToString("\r\n") + "\n// trailing comment\n"
        val r = SubscriptionDecoder.decode(text)
        assertEquals(3, r.nodes.size); assertTrue(r.errors.isEmpty())
        assertEquals("A node", r.nodes[0].name)
    }

    @Test fun base64ListStandardAndUrlSafeUnpadded() {
        val joined = links.joinToString("\n")
        assertEquals(3, SubscriptionDecoder.decode(Base64.getEncoder().encodeToString(joined.toByteArray())).nodes.size)
        val wrapped = Base64.getMimeEncoder().encodeToString(joined.toByteArray())
        assertEquals(3, SubscriptionDecoder.decode(wrapped).nodes.size)
        assertEquals(3, SubscriptionDecoder.decode(Base64.getUrlEncoder().withoutPadding().encodeToString(joined.toByteArray())).nodes.size)
    }

    @Test fun badEntriesAreReportedNotFatal() {
        val r = SubscriptionDecoder.decode(links[0] + "\nvless://broken\nfoo bar\nvmess://%%%")
        assertEquals(1, r.nodes.size)
        assertEquals(3, r.errors.size)
        assertTrue(r.errors.none { it.contains(uuid) })
    }

    @Test fun twoLinksOnOneLine() {
        assertEquals(2, SubscriptionDecoder.decode(links[1] + " " + links[2]).nodes.size)
    }

    @Test fun clashYamlWithoutUsableProxiesSaysWhy() {
        val r = SubscriptionDecoder.decode("proxies:\n  - name: a\n    type: ss\n")
        assertTrue(r.isEmpty); assertTrue(r.errors.single().contains("Clash"))
    }

    @Test fun emptyAndHuge() {
        assertTrue(SubscriptionDecoder.decode("   ").isEmpty)
        assertTrue(SubscriptionDecoder.decode("a".repeat(SubscriptionDecoder.MAX_BYTES + 1)).errors.single().contains("4 MiB"))
    }

    @Test fun singBoxConfigImport() {
        val cfg = """{"outbounds":[
            {"type":"direct","tag":"direct"},
            {"type":"selector","tag":"sel","outbounds":["a"]},
            {"type":"vless","tag":"Box VLESS","server":"v.example","server_port":443,"uuid":"$uuid","tls":{"enabled":true},"transport":{"type":"grpc","service_name":"g"}},
            {"type":"shadowsocks","tag":"chained","server":"s","server_port":1,"method":"none","detour":"x"},
            {"type":"wireguard","tag":"old","server":"w","server_port":1}
          ],
          "endpoints":[{"type":"wireguard","tag":"wg","address":["10.0.0.2/32"],"private_key":"k","peers":[{"address":"w.example","port":51820,"public_key":"p","allowed_ips":["0.0.0.0/0"]}]}]}"""
        val r = SubscriptionDecoder.decode(cfg)
        assertEquals(listOf("Box VLESS", "wg"), r.nodes.map { it.name })
        assertTrue(r.nodes[0].cdnTransport)
        assertNull(r.nodes[0].outbound["tag"])
        assertTrue(r.nodes[1].endpoint); assertEquals(NodeProtocol.WIREGUARD, r.nodes[1].protocol)
        assertEquals(2, r.errors.size)
    }

    @Test fun singleOutboundObjectAndArray() {
        val one = """{"type":"trojan","server":"t.example","server_port":443,"password":"x"}"""
        assertEquals(1, SubscriptionDecoder.decode(one).nodes.size)
        assertEquals(2, SubscriptionDecoder.decode("[$one,$one]").nodes.size)
        assertTrue(SubscriptionDecoder.decode("{not json").errors.single().contains("JSON"))
        // A base64-wrapped sing-box config (some panels serve that).
        assertEquals(1, SubscriptionDecoder.decode(Base64.getEncoder().encodeToString(one.toByteArray())).nodes.size)
    }

    @Test fun subscriptionUrlRules() {
        assertNull(SubscriptionUrl.validate("https://sub.example/s/abc?token=1"))
        assertNotNull(SubscriptionUrl.validate("file:///etc/passwd"))
        assertNotNull(SubscriptionUrl.validate("javascript:alert(1)"))
        assertTrue(SubscriptionUrl.looksLikeSubscription("https://sub.example/x"))
        assertFalse(SubscriptionUrl.looksLikeSubscription(links[0]))
    }

    // ---- sing-box config generation ----

    private fun node(link: String) = (ShareLinkParser.parse(link) as ParseResult.Ok).node

    @Test fun tunConfigThroughEngineSocks() {
        val c = SingBoxConfig.tun(Upstream.Socks(41000, "u", "p"), bypassProcesses = listOf("radiance.exe", "psiphon.exe"))
        val tun = (c["inbounds"] as JsonArray)[0].jsonObject
        assertEquals("tun", tun["type"]!!.jsonPrimitive.content)
        assertEquals("true", tun["auto_route"]!!.jsonPrimitive.content)
        assertEquals("true", tun["strict_route"]!!.jsonPrimitive.content)
        val proxy = (c["outbounds"] as JsonArray)[0].jsonObject
        assertEquals("socks", proxy["type"]!!.jsonPrimitive.content); assertEquals("proxy", proxy["tag"]!!.jsonPrimitive.content)
        assertEquals("tcp", proxy["network"]!!.jsonPrimitive.content)
        val rules = c["route"]!!.jsonObject["rules"] as JsonArray
        assertEquals("hijack-dns", rules[1].jsonObject["action"]!!.jsonPrimitive.content)
        assertEquals(listOf("radiance.exe", "psiphon.exe"), (rules[2].jsonObject["process_name"] as JsonArray).map { it.jsonPrimitive.content })
        assertTrue(rules.any { it.jsonObject["port"]?.jsonPrimitive?.content == "443" && it.jsonObject["action"]?.jsonPrimitive?.content == "reject" })
        val dns = c["dns"]!!.jsonObject
        assertEquals("remote", dns["final"]!!.jsonPrimitive.content)
        assertEquals("proxy", (dns["servers"] as JsonArray)[0].jsonObject["detour"]!!.jsonPrimitive.content)
        assertEquals("proxy", c["route"]!!.jsonObject["final"]!!.jsonPrimitive.content)
        fixture("tun-socks", c)
    }

    @Test fun tlsSpoofGoesOnlyOnDirectTcpTlsNodesInTun() {
        val spoof = com.drfxai.maximus.core.singbox.TlsSpoof()
        val vless = node("vless://$uuid@a.example:443?security=tls&sni=a.example&type=ws&path=/a").outbound
        val c = SingBoxConfig.tun(Upstream.Node(vless), tlsSpoof = spoof)
        val tls = (c["outbounds"] as JsonArray)[0].jsonObject["tls"]!!.jsonObject
        assertEquals("chatgpt.com", tls["spoof"]!!.jsonPrimitive.content)
        assertEquals("wrong-sequence", tls["spoof_method"]!!.jsonPrimitive.content)
        assertEquals("a.example", tls["server_name"]!!.jsonPrimitive.content)
        fixture("tun-vless-tls-spoof", c)
        // Off by default, and never on REALITY, a server name equal to the spoof name, an IP-only TLS or a chain.
        assertNull(((SingBoxConfig.tun(Upstream.Node(vless))["outbounds"] as JsonArray)[0].jsonObject["tls"] as JsonObject)["spoof"])
        val reality = node("vless://$uuid@a.example:443?security=reality&sni=www.example.com&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=ab&fp=chrome&type=tcp").outbound
        assertEquals(reality, SingBoxConfig.withTlsSpoof(reality, spoof))
        val same = node("trojan://pw@a.example:443?security=tls&sni=chatgpt.com&type=tcp").outbound
        assertEquals(same, SingBoxConfig.withTlsSpoof(same, spoof))
        val noSni = node("trojan://pw@1.2.3.4:443?security=tls&type=tcp").outbound
        assertEquals(noSni, SingBoxConfig.withTlsSpoof(noSni, spoof))
        val chain = SingBoxConfig.tun(Upstream.Chain(vless, Upstream.Socks(41000, "u", "p")), tlsSpoof = spoof)
        assertFalse(chain.toString().contains("spoof"))
        assertTrue(runCatching { com.drfxai.maximus.core.singbox.TlsSpoof("evil.example") }.isFailure)
    }

    @Test fun tunConfigThroughNodeAndWireGuardEndpoint() {
        val c = SingBoxConfig.tun(Upstream.Node(node("vless://$uuid@a.example:443?security=tls&sni=a.example&type=ws&path=/a").outbound))
        assertEquals("vless", (c["outbounds"] as JsonArray)[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertNull(c["endpoints"])
        fixture("tun-vless", c)
        val wgPriv = Base64.getEncoder().encodeToString(ByteArray(32) { 1 }).replace("=", "%3D").replace("+", "%2B").replace("/", "%2F")
        val wgPub = Base64.getEncoder().encodeToString(ByteArray(32) { 2 }).replace("=", "%3D").replace("+", "%2B").replace("/", "%2F")
        val wg = node("wireguard://$wgPriv@w.example:51820?publickey=$wgPub&address=10.0.0.2/32")
        val cw = SingBoxConfig.tun(Upstream.Node(wg.outbound, endpoint = true))
        val ep = (cw["endpoints"] as JsonArray)[0].jsonObject
        assertEquals("proxy", ep["tag"]!!.jsonPrimitive.content)
        assertEquals("direct", (cw["outbounds"] as JsonArray).single().jsonObject["tag"]!!.jsonPrimitive.content)
        fixture("tun-wireguard", cw)
    }

    @Test fun killSwitchConfigRejectsEverythingButLan() {
        val c = SingBoxConfig.tun(Upstream.Block)
        val rules = c["route"]!!.jsonObject["rules"] as JsonArray
        assertEquals("reject", rules.last().jsonObject["action"]!!.jsonPrimitive.content)
        assertNull(c["route"]!!.jsonObject["final"])
        assertEquals("local", c["dns"]!!.jsonObject["final"]!!.jsonPrimitive.content)
        fixture("tun-killswitch", c)
    }

    @Test fun proxyConfigForNodeTests() {
        for ((i, link) in (links + "hy2://pw@h.example:443?sni=h.example" + "tuic://$uuid:pw@t.example:443?sni=t.example").withIndex()) {
            val c = SingBoxConfig.proxy(Upstream.Node(node(link).outbound), 42000 + i, "u", "p")
            val inbound = (c["inbounds"] as JsonArray)[0].jsonObject
            assertEquals("127.0.0.1", inbound["listen"]!!.jsonPrimitive.content)
            assertEquals(1, (inbound["users"] as JsonArray).size)
            fixture("proxy-$i", c)
        }
    }

    @Test fun renderingIsDeterministic() {
        val u = Upstream.Node(node(links[0]).outbound)
        assertEquals(SingBoxConfig.render(SingBoxConfig.tun(u)), SingBoxConfig.render(SingBoxConfig.tun(u)))
    }

    private fun fixture(name: String, c: JsonObject) {
        val dir = System.getProperty("maximus.singboxFixtures") ?: return
        File(dir).mkdirs()
        File(dir, "$name.json").writeText(SingBoxConfig.render(c))
    }

    // ---- Psiphon config ----

    @Test fun psiphonConfigReplacesLocalFieldsAndChainsOverLantern() {
        val settings = Json.parseToJsonElement("""{"PropagationChannelId":"A","SponsorId":"B","RemoteServerListURLs":[{"URL":"x"}],
            "RemoteServerListSignaturePublicKey":"k","LocalSocksProxyPort":1,"upstreamproxyurl":"socks5://evil:1","EmitDiagnosticNotices":false,"ClientPlatform":"Windows_LML"}""").jsonObject
        assertNull(PsiphonConfig.incompleteReason(settings))
        val c = PsiphonConfig.build(settings, 43000, "C:\\data", region = "de", upstream = PsiphonConfig.Upstream(41000, "u s", "p@"))
        assertEquals("43000", c["LocalSocksProxyPort"]!!.jsonPrimitive.content)
        assertEquals("true", c["EmitDiagnosticNotices"]!!.jsonPrimitive.content)
        assertEquals("false", c["EnableUpgradeDownload"]!!.jsonPrimitive.content)
        assertEquals("socks5://u%20s:p%40@127.0.0.1:41000", c["UpstreamProxyURL"]!!.jsonPrimitive.content)
        assertNull(c["upstreamproxyurl"])
        assertEquals("DE", c["EgressRegion"]!!.jsonPrimitive.content)
        assertEquals("Windows_LML", c["ClientPlatform"]!!.jsonPrimitive.content)
        assertNull(PsiphonConfig.build(settings, 43000, "d")["UpstreamProxyURL"])
        assertTrue(PsiphonConfig.TUNNEL_UP.containsMatchIn("""{"noticeType":"Tunnels","data":{"count":1}}"""))
        assertFalse(PsiphonConfig.TUNNEL_UP.containsMatchIn("""{"noticeType":"Tunnels","data":{"count":0}}"""))
        assertNotNull(PsiphonConfig.incompleteReason(Json.parseToJsonElement("""{"SponsorId":"B"}""").jsonObject))
    }

    @Test fun bundledPublicPsiphonSettingsAreComplete() {
        val f = File("../app/src/main/assets/psiphon/public-config.json")
        if (!f.exists()) return
        assertNull(PsiphonConfig.incompleteReason(Json.parseToJsonElement(f.readText()).jsonObject))
    }

    // ---- store ----

    private object XorProtector : DataProtector {
        override val id = "xor"
        override fun protect(plain: ByteArray) = ByteArray(plain.size) { (plain[it].toInt() xor 0x5a).toByte() }
        override fun unprotect(sealed: ByteArray) = protect(sealed)
    }

    @Test fun storeRoundTripDedupAndSubscriptionRefresh() {
        val dir = Files.createTempDirectory("mx").toFile()
        val store = NodeStore(File(dir, "nodes.dat"), XorProtector)
        assertEquals(3, store.addImported(SubscriptionDecoder.decode(links.joinToString("\n")), NodeSource.LINK))
        assertEquals(0, store.addImported(SubscriptionDecoder.decode(links[0]), NodeSource.LINK))
        assertFalse(String(File(dir, "nodes.dat").readBytes()).contains("a.example"))
        val sub = Subscription("s1", "Sub", "https://sub.example/x")
        store.applySubscription(sub, Base64.getEncoder().encodeToString(links.take(2).joinToString("\n").toByteArray()), 1000)
        var book = store.load()
        assertEquals(5, book.nodes.size); assertEquals(1000L, book.subscriptions.single().lastUpdatedAt)
        val kept = book.nodes.first { it.subscriptionId == "s1" }
        store.replace(kept.copy(lastTestOk = true, lastLatencyMs = 120))
        store.applySubscription(sub, links[0] + "\n" + links[2], 2000)
        book = store.load()
        val subNodes = book.nodes.filter { it.subscriptionId == "s1" }
        assertEquals(2, subNodes.size)
        assertEquals(true, subNodes.first { it.id == kept.id }.lastTestOk)
        store.applySubscription(sub, "garbage only", 3000)
        assertNotNull(store.load().subscriptions.single().lastError)
        assertEquals(2, store.load().nodes.count { it.subscriptionId == "s1" })
        store.deleteSubscription("s1")
        assertEquals(3, store.load().nodes.size)
        dir.deleteRecursively()
    }

    @Test(expected = IllegalArgumentException::class)
    fun storeRefusesAFileWrittenByAnotherProtector() {
        val dir = Files.createTempDirectory("mx").toFile()
        File(dir, "nodes.dat").writeText("MXN1:dpapi\nxxxx")
        NodeStore(File(dir, "nodes.dat"), XorProtector).load()
    }
}
