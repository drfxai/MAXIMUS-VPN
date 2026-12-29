package com.example.vpn.sidecar

import com.example.core.AppResult
import com.example.data.model.AppSettings
import com.example.data.model.ProfileType
import com.example.data.model.VlessProfile
import com.example.vless.VlessParser
import com.example.vpn.connections.ConnectionEngineRunner
import com.example.vpn.connectivity.NetworkFirewalls
import com.example.vpn.engine.PatternihaFields
import com.example.vpn.health.LatencyExempt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLEncoder

/** patterniha/Xray-core v26.12.1 (still in v26.12.20): flat outbounds, ttl dialMode, TLS-complete racing, latency-exempt nodes. */
class ForkCoreBumpTest {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    private fun parse(uri: String): VlessProfile = (VlessParser.parse(uri) as AppResult.Success).data
    private val cdn = "vless://11111111-2222-3333-4444-555555555555@w.example.com:443?type=ws&security=tls" +
        "&sni=w.example.com&host=w.example.com&path=%2Fws&fp=chrome&dialMode=oob.0"
    private val originalResolveAll = ForkXraySidecar.resolveAll

    @After fun restore() { ForkXraySidecar.resolveAll = originalResolveAll }

    private fun outbounds(root: JSONObject): List<JSONObject> =
        root.getJSONArray("outbounds").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    @Test fun vlessAndVmessVnextBecomeTheFlatForm() {
        val vless = JSONObject("""{"protocol":"vless","settings":{"vnext":[{"address":"1.2.3.4","port":443,
            "users":[{"id":"u-1","encryption":"none","flow":"xtls-rprx-vision","level":0}]}]},"streamSettings":{"network":"tcp"}}""")
        val s = ForkConfigFormat.outbound(vless).getJSONObject("settings")
        assertFalse(s.has("vnext"))
        assertEquals("1.2.3.4", s.getString("address"))
        assertEquals(443, s.getInt("port"))
        assertEquals("u-1", s.getString("id"))
        assertEquals("none", s.getString("encryption"))
        assertEquals("xtls-rprx-vision", s.getString("flow"))
        assertEquals("tcp", vless.getJSONObject("streamSettings").getString("network"))

        val vmess = JSONObject("""{"protocol":"vmess","settings":{"vnext":[{"address":"cdn.example.com","port":8443,
            "users":[{"id":"u-2","alterId":0,"security":"auto"}]}]}}""")
        val m = ForkConfigFormat.outbound(vmess).getJSONObject("settings")
        assertEquals("cdn.example.com", m.getString("address"))
        assertEquals("auto", m.getString("security"))
        assertFalse(m.has("alterId"))
        assertFalse(ForkConfigFormat.nested(vmess))
    }

    @Test fun serversListsBecomeTheFlatFormWithCredentials() {
        val socks = JSONObject("""{"protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":19080,
            "users":[{"user":"a","pass":"b"}]}]}}""")
        val s = ForkConfigFormat.outbound(socks).getJSONObject("settings")
        assertEquals(19080, s.getInt("port"))
        assertEquals("a", s.getString("user"))
        assertEquals("b", s.getString("pass"))
        assertFalse(s.has("servers"))
        val trojan = JSONObject("""{"protocol":"trojan","settings":{"servers":[{"address":"1.2.3.4","port":443,"password":"pw"}]}}""")
        assertEquals("pw", ForkConfigFormat.outbound(trojan).getJSONObject("settings").getString("password"))
        val ss = JSONObject("""{"protocol":"shadowsocks","settings":{"servers":[{"address":"1.2.3.4","port":8388,"method":"aes-256-gcm","password":"pw"}]}}""")
        assertEquals("aes-256-gcm", ForkConfigFormat.outbound(ss).getJSONObject("settings").getString("method"))
    }

    @Test fun flatAndServerlessOutboundsAreLeftAlone() {
        val flat = """{"protocol":"socks","settings":{"address":"127.0.0.1","port":1,"user":"a","pass":"b"}}"""
        assertEquals(JSONObject(flat).toString(), ForkConfigFormat.outbound(JSONObject(flat)).toString())
        val freedom = """{"protocol":"freedom","settings":{"domainStrategy":"UseIP"}}"""
        assertEquals(JSONObject(freedom).toString(), ForkConfigFormat.outbound(JSONObject(freedom)).toString())
    }

    @Test fun everyConfigWrittenForTheForkIsFlat() {
        val source = File("src/main/assets/serverless/Serverless-oob.jsonc").readText()
        val exit = JSONObject().put("protocol", "socks").put("settings", JSONObject().put("servers",
            JSONArray().put(JSONObject().put("address", "127.0.0.1").put("port", 19080))))
        val root = ServerlessSidecar.config(source, 12345, "u", "p", "auto", exitOutbound = exit)
        assertTrue(outbounds(root).none { ForkConfigFormat.nested(it) })
        assertEquals(19080, outbounds(root).last().getJSONObject("settings").getInt("port"))

        val p = parse("vless://11111111-2222-3333-4444-555555555555@188.114.98.0:443?type=ws&security=tls" +
            "&sni=a.example.com&host=a.example.com&path=%2Fws&dialMode=oob.0#f")
        val fork = ForkXraySidecar.config(ForkXraySidecar.outbound(p, AppSettings()), 1080, "u", "p", "1.1.1.1")
        val proxy = outbounds(fork).first { it.optString("tag") == ForkXraySidecar.TAG }
        assertFalse(ForkConfigFormat.nested(proxy))
        assertEquals("188.114.98.0", proxy.getJSONObject("settings").getString("address"))
        assertEquals("11111111-2222-3333-4444-555555555555", proxy.getJSONObject("settings").getString("id"))
    }

    @Test fun dialModeGrammarKnowsTheTtlFamily() {
        for (ok in listOf("ttl.1", "ttl.1,10", "ttl4.1;ttl6.2", "ttl._,5", "oob.9,8;ttl.1,10", "oob4.0;ttl6.3", "ttl.255")) {
            assertTrue(ok, PatternihaFields.validDialMode(ok))
        }
        for (bad in listOf("ttl.0", "ttl.256", "ttl.", "ttl", "ttl.1;ttl4.2", "ttl.1;ttl.2", "ttl6.1;ttl6.2", "tll.1", "ttl.-1")) {
            assertFalse(bad, PatternihaFields.validDialMode(bad))
        }
        assertTrue(PatternihaFields.validDialMode(PatternihaFields.TTL_DIAL_MODE))
    }

    /** patterniha/Xray-core v26.12.20: the Decoy222 option, as transport/internet/decoy.Parse reads it. */
    @Test fun dialModeGrammarKnowsDecoy222() {
        for (ok in listOf("Decoy222.auto.chatgpt.com", "Decoy222.fullhello.17.chatgpt.com", "Decoy222.strict.auto.www.google.com",
                "Decoy222.md5.chatgpt.com", "Decoy222.ipopt.x.y", "Decoy222.hex.auto.160301000100", "Decoy222.255.chatgpt.com",
                // v26.12.20: the drop word is optional, new method names, transmitfile, embed and hex without a drop.
                "Decoy222.chatgpt.com", "Decoy222.swap.17.chatgpt.com", "Decoy222.hello.chatgpt.com", "Decoy222.get.auth.vercel.com",
                "Decoy222.post.md5.a.b", "Decoy222.strict.transmitfile.swap.ipopt.chatgpt.com", "Decoy222.embed.chatgpt.com",
                "Decoy222.embed.9.chatgpt.com", "Decoy222.hex.160301000100", "Decoy222.hex.0x160301000100",
                // The old method names still mean hello and swap; without a drop word what follows is the name.
                "Decoy222.clienthello.chatgpt.com", "Decoy222.swap.com")) {
            assertTrue(ok, PatternihaFields.validDialMode(ok))
        }
        for (bad in listOf("Decoy222.auto", "Decoy222.auto.", "Decoy222.0.chatgpt.com", "Decoy222.256.chatgpt.com",
                "Decoy222.07.chatgpt.com", "Decoy222.+7.chatgpt.com", "Decoy222.auto.1.2.3.4", "Decoy222.auto.chat_gpt.com",
                "Decoy222.auto.a..b", "Decoy222.auto.chatgpt.com;oob.0", "oob.0;Decoy222.auto.chatgpt.com", "decoy222.auto.chatgpt.com",
                "Decoy222.hex.auto.16030100", "Decoy222.chatgpt", "Decoy222.hex.1603010001",
                // Gone in v26.12.20: hellostart, hostname and auto-ipopt; embed with ipopt or md5.
                "Decoy222.strict.hellostart.auto-ipopt.a-b.example", "Decoy222.hellostart.auto.chatgpt.com",
                "Decoy222.hostname.17.chatgpt.com", "Decoy222.auto-ipopt.chatgpt.com", "Decoy222.embed.md5.chatgpt.com",
                "Decoy222.embed.ipopt.chatgpt.com")) {
            assertFalse(bad, PatternihaFields.validDialMode(bad))
        }
        for (sni in PatternihaFields.DECOY_SNIS) assertTrue(sni, PatternihaFields.validDialMode(PatternihaFields.decoyDialMode(sni)))
        assertEquals(PatternihaFields.DEFAULT_DECOY_SNI, PatternihaFields.DECOY_SNIS.first())
    }

    @Test fun ttlPresetIsTheOobProfileWithTtlDialModeAndAManualPickOnly() {
        assertTrue("ttl" in ServerlessSidecar.variants)
        assertEquals("serverless/Serverless-oob.jsonc", ServerlessSidecar.assetFor("ttl"))
        assertEquals("serverless/Serverless-fragA.jsonc", ServerlessSidecar.assetFor("fragA"))
        val source = File("src/main/assets/serverless/Serverless-oob.jsonc").readText()
        val root = ServerlessSidecar.config(source, 12345, "u", "p", "auto", ttl = true)
        val modes = outbounds(root).mapNotNull { it.optJSONObject("streamSettings")?.optJSONObject("sockopt")?.optString("dialMode")?.takeIf { m -> m.isNotEmpty() } }
        assertTrue("the oob profile has dialMode outbounds", modes.isNotEmpty())
        assertTrue(modes.toString(), modes.all { it == PatternihaFields.TTL_DIAL_MODE })
        assertTrue("fragmentation stays", root.toString().contains("finalmask"))
        assertNull(ServerlessSidecar.problem(ServerlessSidecar.profile("ttl")))
        for (firewall in NetworkFirewalls.Firewall.values()) {
            assertFalse(firewall.name, "ttl" in ConnectionEngineRunner.serverlessOrder(firewall))
        }
    }

    @Test fun cdnNamesRaceToTheFirstFinishedTlsHandshakeOnTheFork() {
        val p = parse("$cdn#cdn")
        assertTrue(ForkHappyEyeballs.eligible(p))
        ForkXraySidecar.resolveAll = { listOf("104.16.1.1", "104.16.2.2", "104.16.1.1") }
        val target = ForkXraySidecar.dialTarget(p)
        assertEquals("w.example.com", target.raceName)
        assertEquals("104.16.1.1", target.profile.address)
        val hosts = target.hosts!!
        assertEquals(2, hosts.getJSONArray("w.example.com").length())
        val root = ForkXraySidecar.config(ForkXraySidecar.outbound(target, AppSettings()), 1080, "u", "p", "1.1.1.1", hosts = hosts)
        assertEquals("w.example.com", outbounds(root).first { it.optString("tag") == ForkXraySidecar.TAG }
            .getJSONObject("settings").getString("address"))
        assertEquals(2, root.getJSONObject("dns").getJSONObject("hosts").getJSONArray("w.example.com").length())
        val stream = outbounds(root).first { it.optString("tag") == ForkXraySidecar.TAG }.getJSONObject("streamSettings")
        val sockopt = stream.getJSONObject("sockopt")
        assertEquals("UseIP", sockopt.getString("domainStrategy"))
        assertEquals(ForkHappyEyeballs.SUCCESS_DEFINITION, sockopt.getJSONObject("happyEyeballs").getString("successDefinition"))
        assertEquals("oob.0", sockopt.getString("dialMode"))
        assertEquals(ForkHappyEyeballs.TLS_HANDSHAKE_TIMEOUT_MS, stream.getJSONObject("tlsSettings").getInt("tlsHandshakeTimeout"))
        assertEquals("w.example.com", stream.getJSONObject("tlsSettings").getString("serverName"))
    }

    @Test fun oneAddressRealityOrLiteralKeepsTheSinglePinnedAddress() {
        ForkXraySidecar.resolveAll = { listOf("104.16.1.1") }
        BuiltinExitNode.resolveAddress.let { old ->
            BuiltinExitNode.resolveAddress = { "104.16.1.1" }
            try {
                val target = ForkXraySidecar.dialTarget(parse("$cdn#one"))
                assertEquals("104.16.1.1", target.profile.address)
                assertNull(target.hosts)
                assertNull(target.raceName)
            } finally { BuiltinExitNode.resolveAddress = old }
        }
        assertFalse(ForkHappyEyeballs.eligible(parse(cdn.replace("w.example.com:443", "104.16.1.1:443") + "#lit")))
        assertFalse(ForkHappyEyeballs.eligible(parse(cdn.replace("type=ws", "type=tcp") + "#tcp")))
        // Without hosts nothing is written: the app's own libXray never gets the fork-only names.
        val plain = JSONObject().put("outbounds", JSONArray().put(JSONObject().put("protocol", "vless")
            .put("settings", JSONObject().put("address", "w.example.com"))
            .put("streamSettings", JSONObject().put("network", "ws").put("security", "tls"))))
        assertFalse(ForkHappyEyeballs.apply(plain).toString().contains("happyEyeballs"))
    }

    @Test fun serverlessAndMitmFrontingNodesAreNotLatencyTested() {
        assertTrue(LatencyExempt.exempt(ServerlessSidecar.profile()))
        assertTrue(LatencyExempt.exempt(ServerlessSidecar.profile("ttl")))
        val serverlessJson = """{"outbounds":[{"protocol":"freedom","tag":"direct","streamSettings":{"sockopt":{"dialMode":"oob.0"}}},
            {"protocol":"blackhole","tag":"block"}]}"""
        val mitmJson = """{"outbounds":[{"protocol":"freedom","tag":"direct"},{"protocol":"vless","settings":{"address":"104.16.1.1"},
            "streamSettings":{"security":"tls","tlsSettings":{"verifyPeerCertByName":"fromMitm"}}}]}"""
        val proxyJson = """{"outbounds":[{"protocol":"vless","settings":{"address":"1.2.3.4"}},{"protocol":"freedom","streamSettings":{"finalmask":{}}}]}"""
        fun json(raw: String) = VlessProfile(name = "j", address = "x", port = 0, uuid = "", profileType = ProfileType.XRAY_JSON, rawConfig = raw)
        assertTrue(LatencyExempt.exempt(json(serverlessJson)))
        assertTrue(LatencyExempt.exempt(json(mitmJson)))
        assertFalse(LatencyExempt.exempt(json(proxyJson)))
        assertFalse(LatencyExempt.exempt(json("""{"outbounds":[{"protocol":"freedom"}]}""")))
        assertFalse(LatencyExempt.exempt(parse("$cdn#plain")))
    }

    @Test fun cipherSuitesAndUnsafeFingerprintSurviveTheShareLink() {
        val suites = "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256:TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"
        val p = parse("vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?type=ws&security=tls&sni=a.example.com" +
            "&host=a.example.com&path=%2Fws&fp=unsafe&cipherSuites=${enc(suites)}#cs")
        assertEquals("unsafe", p.fingerprint)
        assertEquals(suites, p.cipherSuites)
        val again = parse(VlessParser.toUri(p))
        assertEquals("unsafe", again.fingerprint)
        assertEquals(suites, again.cipherSuites)
        val pattn = parse("vless://11111111-2222-3333-4444-555555555555@1.2.3.4:443?type=ws&security=tls&sni=a.example.com" +
            "&host=a.example.com&path=%2Fws&fp=unsafe&cs=${enc(suites)}&dialMode=oob.0#p")
        assertEquals(suites, parse(VlessParser.toUri(pattn)).cipherSuites)
        val tls = ForkXraySidecar.outbound(pattn, AppSettings()).getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals("unsafe", tls.getString("fingerprint"))
        assertEquals(suites, tls.getString("cipherSuites"))
    }
}
