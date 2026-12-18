package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.PsiphonConfig
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.finder.ConfigFinder
import com.drfxai.maximus.core.finder.Flags
import com.drfxai.maximus.core.link.ParseResult
import com.drfxai.maximus.core.link.ShareLinkParser
import com.drfxai.maximus.core.net.CleanIpFinder
import com.drfxai.maximus.core.net.EchCache
import com.drfxai.maximus.core.net.LanAddress
import com.drfxai.maximus.core.net.NetworkWizard
import com.drfxai.maximus.core.net.ProxyState
import com.drfxai.maximus.core.net.PublicIpLookup
import com.drfxai.maximus.core.net.SystemProxyPlan
import com.drfxai.maximus.core.net.TrafficFormat
import com.drfxai.maximus.core.quality.QualitySample
import com.drfxai.maximus.core.quality.QualityScore
import com.drfxai.maximus.core.routing.Matcher
import com.drfxai.maximus.core.routing.RouteAction
import com.drfxai.maximus.core.routing.RouteRule
import com.drfxai.maximus.core.routing.RoutingRules
import com.drfxai.maximus.core.routing.RoutingSettings
import com.drfxai.maximus.core.singbox.Gateway
import com.drfxai.maximus.core.singbox.RoutingInput
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.StatsApi
import com.drfxai.maximus.core.singbox.Upstream
import com.drfxai.maximus.core.update.UpdateCheck
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import kotlin.random.Random

class FeaturesTest {
    private fun fixture(name: String, c: JsonObject) {
        val dir = System.getProperty("maximus.singboxFixtures") ?: return
        File(dir).mkdirs()
        File(dir, "$name.json").writeText(SingBoxConfig.render(c))
    }

    private fun rulesDir(): String? = System.getProperty("maximus.singboxFixtures")?.let { File(it, "rules") }
        ?.takeIf { File(it, "geoip-ir.srs").isFile && File(it, "geosite-category-ir.srs").isFile }?.absolutePath

    private val node = Json.parseToJsonElement("""{"type":"vless","server":"example.com","server_port":443,"uuid":"6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41","tls":{"enabled":true,"server_name":"example.com"}}""").jsonObject

    // ---- routing ----

    @Test fun classifiesRuleTargets() {
        assertEquals(Matcher.Suffix("example.com"), RoutingRules.classify("example.com"))
        assertEquals(Matcher.Suffix("example.com"), RoutingRules.classify("*.Example.com"))
        assertEquals(Matcher.Domain("a.example.com"), RoutingRules.classify("full:a.example.com"))
        assertEquals(Matcher.Keyword("bank"), RoutingRules.classify("keyword:bank"))
        assertEquals(Matcher.Cidr("1.2.3.4/32"), RoutingRules.classify("1.2.3.4"))
        assertEquals(Matcher.Cidr("10.0.0.0/8"), RoutingRules.classify("10.0.0.0/8"))
        assertEquals(Matcher.Cidr("2001:db8::/32"), RoutingRules.classify("2001:db8::/32"))
        assertNull(RoutingRules.classify("1.2.3.4/33"))
        assertNull(RoutingRules.classify("bad host!"))
        assertEquals(Matcher.Suffix("xn--mgbaam7a8h"), RoutingRules.classify("امارات"))
        val (ok, bad) = RoutingRules.parseLines("a.com\n# note\n5.5.5.0/24, nope!\n", RouteAction.BLOCK)
        assertEquals(listOf(RouteRule("a.com", RouteAction.BLOCK), RouteRule("5.5.5.0/24", RouteAction.BLOCK)), ok)
        assertEquals(listOf("nope!"), bad)
        assertEquals("chrome.exe", RoutingRules.appName("C:\\Program Files\\Google\\chrome.exe"))
        assertNull(RoutingRules.appName("notepad"))
    }

    @Test fun routingRulesKeepOrderAndDefaults() {
        val s = RoutingSettings(rules = listOf(RouteRule("ads.example", RouteAction.BLOCK), RouteRule("8.8.8.8", RouteAction.DIRECT), RouteRule("x.ir", RouteAction.PROXY)),
            iranDirect = true, appBypass = listOf("game.exe", "GAME.EXE", "bad"))
        val r = RoutingRules.singBoxRules(s, "proxy", "direct", ruleSetsAvailable = true, tunMode = true)
        val first = r[0].jsonObject
        assertEquals("reject", first["action"]!!.jsonPrimitive.content)
        assertEquals("ads.example", first["domain_suffix"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("direct", r[1].jsonObject["outbound"]!!.jsonPrimitive.content)
        assertEquals("proxy", r[2].jsonObject["outbound"]!!.jsonPrimitive.content) // user rule before the Iran default
        assertEquals(listOf("game.exe"), r[3].jsonObject["process_name"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("icmp", r[4].jsonObject["network"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("ir", r[5].jsonObject["domain_suffix"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals(listOf("geosite-category-ir", "geoip-ir"), r[6].jsonObject["rule_set"]!!.jsonArray.map { it.jsonPrimitive.content })
        // System proxy mode: no process or ICMP rules (not seen by a proxy); without rule-set files only .ir.
        val p = RoutingRules.singBoxRules(RoutingSettings(iranDirect = true, appBypass = listOf("a.exe")), "proxy", "direct", ruleSetsAvailable = false, tunMode = false)
        assertEquals(1, p.size)
        assertTrue(RoutingRules.singBoxRules(RoutingSettings(iranDirect = false, pingDirect = false), "proxy", "direct", true, true).isEmpty())
        // Global (the default) keeps only the ping rule: no Iranian-direct rules.
        val g = RoutingRules.singBoxRules(RoutingSettings(), "proxy", "direct", ruleSetsAvailable = true, tunMode = true)
        assertEquals(1, g.size)
        assertEquals("icmp", g[0].jsonObject["network"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test fun tunWithRoutingGatewayStatsAndSystemProxyConfigs() {
        val routing = RoutingInput(RoutingSettings(rules = listOf(RouteRule("blocked.example", RouteAction.BLOCK)), iranDirect = true, appBypass = listOf("steam.exe")), rulesDir())
        val tun = SingBoxConfig.tun(Upstream.Socks(41000, "u", "p"), bypassProcesses = listOf("psiphon.exe"), routing = routing,
            gateway = Gateway(10808, username = "lan", password = "secret-pass"), stats = StatsApi(19090, "0123456789abcdef0123"))
        val inbounds = tun["inbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(listOf("lan-gateway-in", "tun-in"), inbounds)
        assertEquals("127.0.0.1:19090", tun["experimental"]!!.jsonObject["clash_api"]!!.jsonObject["external_controller"]!!.jsonPrimitive.content)
        assertEquals(routing.ruleSetDir != null, tun["route"]!!.jsonObject.containsKey("rule_set"))
        fixture("tun-routing-gateway", tun)
        val sp = SingBoxConfig.systemProxy(Upstream.Node(node), 10809, routing, stats = StatsApi(19091, "0123456789abcdef0123"))
        assertEquals("127.0.0.1", sp["inbounds"]!!.jsonArray[0].jsonObject["listen"]!!.jsonPrimitive.content)
        assertFalse(SingBoxConfig.render(sp).contains("process_name"))
        fixture("system-proxy-node", sp)
        fixture("system-proxy-gateway", SingBoxConfig.systemProxy(Upstream.Socks(41001), 10810, RoutingInput(RoutingSettings()), Gateway(10811)))
    }

    @Test fun chainsDetourThroughTheEngine() {
        val c = SingBoxConfig.tun(Upstream.Chain(node, Upstream.Socks(41000, "u", "p")))
        val outs = c["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("chain-hop", "proxy", "direct"), outs.map { it["tag"]!!.jsonPrimitive.content })
        assertEquals("chain-hop", outs[1]["detour"]!!.jsonPrimitive.content)
        assertEquals("u", outs[0]["username"]!!.jsonPrimitive.content)
        fixture("tun-chain-psiphon-node", c)
        fixture("proxy-chain-lantern-node", SingBoxConfig.proxy(Upstream.Chain(node, Upstream.Socks(41002)), 18080, "a", "b"))
    }

    @Test fun chainAndShirokhorshidCandidates() {
        assertEquals("chain-psiphon-node:n1", Candidate(EngineId.CHAIN_PSIPHON_NODE, "n1").key)
        assertTrue(runCatching { Candidate(EngineId.CHAIN_NODE_PSIPHON) }.isFailure)
        val nodes = listOf(com.drfxai.maximus.core.engine.NodeSummary("n1", true, 100, false))
        val all = EngineId.entries.toSet() - EngineId.AETHER // downloaded Aether: AetherLaunchTest
        assertEquals(listOf(Candidate(EngineId.CHAIN_LANTERN_NODE, "n1")),
            SmartConnectPlanner.plan(false, Candidate(EngineId.CHAIN_LANTERN_NODE, "n1"), all, nodes, false, null, CloudflareState(0, 0)))
        assertTrue(SmartConnectPlanner.plan(false, Candidate(EngineId.CHAIN_LANTERN_NODE, "gone"), all, nodes, false, null, CloudflareState(0, 0)).isEmpty())
        assertEquals(listOf(Candidate(EngineId.SHIROKHORSHID)), SmartConnectPlanner.plan(false, Candidate(EngineId.SHIROKHORSHID), all, emptyList(), false, null, CloudflareState(0, 0)))
        // Smart Connect's own order is unchanged by the new engines.
        val smart = SmartConnectPlanner.plan(true, null, all, emptyList(), false, null, CloudflareState(1, 1))
        assertEquals(listOf(EngineId.LANTERN, EngineId.PSIPHON_OVER_LANTERN, EngineId.PSIPHON), smart.map { it.engine })
    }

    @Test fun shirokhorshidCdnEdgeAndCountry() {
        val settings = Json.parseToJsonElement("""{"PropagationChannelId":"A","SponsorId":"B","FrontedMeekCDNScanSpec":{"IPCandidates":["9.9.9.9"]}}""").jsonObject
        val edge = PsiphonConfig.parseCdnEdge("104.16.0.0/13, 172.64.1.1", "a.example.com").getOrThrow()!!
        val c = PsiphonConfig.build(settings, 43000, "C:\\d", region = "nl", cdnEdge = edge, shirokhorshid = true)
        assertEquals("NL", c["EgressRegion"]!!.jsonPrimitive.content)
        assertEquals("true", c["FrontedMeekCDNScanUseBuiltInSpec"]!!.jsonPrimitive.content)
        val spec = c["FrontedMeekCDNScanSpec"]!!.jsonObject
        assertEquals(listOf("104.16.0.0/13", "172.64.1.1"), spec["IPCandidates"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("a.example.com", spec["SNIServerNames"]!!.jsonArray[0].jsonPrimitive.content)
        assertNull(PsiphonConfig.parseCdnEdge("", "").getOrThrow())
        assertTrue(PsiphonConfig.parseCdnEdge("1.2.3.4/40").isFailure)
        assertTrue(PsiphonConfig.parseCdnEdge("", "a.example.com").isFailure)
        // Plain Psiphon: the fork's fields are not added.
        assertFalse(PsiphonConfig.build(Json.parseToJsonElement("""{"PropagationChannelId":"A","SponsorId":"B"}""").jsonObject, 43000, "d").containsKey("FrontedMeekCDNScanSpec"))
    }

    // ---- share links (PattN options) ----

    @Test fun cipherSuitesAndUnsafeFingerprint() {
        val link = "vless://6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41@example.com:443?security=tls&sni=example.com&fp=unsafe&cs=TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256:TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256:bogus#x"
        val n = (ShareLinkParser.parse(link) as ParseResult.Ok).node
        val tls = n.outbound["tls"]!!.jsonObject
        assertNull(tls["utls"])
        assertEquals(listOf("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"), tls["cipher_suites"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertNull(n.outbound["multiplex"]) // Mux stays off unless a link asks for it
        val chrome = (ShareLinkParser.parse(link.replace("fp=unsafe", "fp=chrome")) as ParseResult.Ok).node.outbound["tls"]!!.jsonObject
        assertEquals("chrome", chrome["utls"]!!.jsonObject["fingerprint"]!!.jsonPrimitive.content)
        fixture("node-cipher-suites", SingBoxConfig.proxy(Upstream.Node(n.outbound), 18081, "a", "b"))
    }

    // ---- quality ----

    @Test fun qualityPrefersThroughputAndLoadOverPing() {
        val fastPing = QualitySample(true, pageLoadMs = 2500, bytesPerSecond = 80_000, latencyMs = 60)
        val fastReal = QualitySample(true, pageLoadMs = 700, bytesPerSecond = 1_800_000, latencyMs = 300)
        val broken = QualitySample(false, latencyMs = 20, failedProbe = "www.youtube.com")
        assertTrue(QualityScore.score(fastReal) > QualityScore.score(fastPing))
        assertEquals(0, QualityScore.score(broken))
        assertEquals("b", QualityScore.best(listOf("a" to fastPing, "b" to fastReal, "c" to broken)))
        assertNull(QualityScore.best(listOf("c" to broken)))
        assertTrue(QualityScore.score(QualitySample(true, 500, 3_000_000, 10)) >= 95)
    }

    // ---- update check ----

    @Test fun updateCheckPicksNewerVerifiedRelease() {
        assertTrue(UpdateCheck.compare("1.0.10", "V1.0.9") > 0)
        assertEquals(0, UpdateCheck.compare("V1.0.1", "1.0.1"))
        val releases = """[
          {"tag_name":"V1.0.7","draft":false,"prerelease":false,"html_url":"h7","assets":[
            {"name":"MAXIMUS-VPN-V1.0.3-Windows-x64.msi","size":10,"browser_download_url":"u-msi"},
            {"name":"MAXIMUS-VPN-V1.0.3-Windows-x64-Setup.exe","size":11,"browser_download_url":"u-setup"},
            {"name":"SHA256SUMS-windows.txt","size":3,"browser_download_url":"u-sums"},
            {"name":"MAXIMUS-VPN-V1.0.7-arm64.apk","size":5,"browser_download_url":"apk"}]},
          {"tag_name":"V1.0.8","draft":true,"assets":[]},
          {"tag_name":"V1.0.5","draft":false,"prerelease":false,"assets":[
            {"name":"MAXIMUS-VPN-V1.0.1-Windows-x64.msi","size":10,"browser_download_url":"old"},
            {"name":"SHA256SUMS-windows.txt","size":3,"browser_download_url":"s"}]}]"""
        val o = UpdateCheck.pick(releases, "1.0.1", preferSetup = true)!!
        assertEquals("1.0.3", o.version); assertEquals("u-setup", o.installer.url); assertEquals("u-sums", o.sums.url)
        assertEquals("u-msi", UpdateCheck.pick(releases, "1.0.1", preferSetup = false)!!.installer.url)
        assertNull(UpdateCheck.pick(releases, "1.0.3", true))
        val f = Files.createTempFile("upd", ".bin").toFile().apply { writeText("hello") }
        val sha = UpdateCheck.sha256(f.inputStream())
        val asset = UpdateCheck.Asset("MAXIMUS-VPN-V1.0.3-Windows-x64.msi", 5, "u")
        val sums = "$sha  MAXIMUS-VPN-V1.0.3-Windows-x64.msi\r\n${"0".repeat(64)}  other\n"
        assertEquals(UpdateCheck.Verdict.Ok, UpdateCheck.verify(f, asset, sums))
        assertTrue(UpdateCheck.verify(f, asset.copy(size = 6), sums) is UpdateCheck.Verdict.WrongSize)
        assertTrue(UpdateCheck.verify(f, asset, sums.replace(sha, "f".repeat(64))) is UpdateCheck.Verdict.WrongHash)
        assertEquals(UpdateCheck.Verdict.NoSum, UpdateCheck.verify(f, asset.copy(name = "x.msi"), sums))
    }

    // ---- config finder ----

    @Test fun finderExtractsDedupesFiltersAndSorts() {
        val page = """<div class="tgme_widget_message_text">vless://6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41@a.example.com:443?security=tls&amp;sni=a.example.com#One<br/>
            vless://6f3a8f0e-4d2b-4b7e-9d61-2a5c3e9b7a41@a.example.com:443?security=tls&amp;sni=a.example.com#Same server, other name
            trojan://pw@b.example.com:443?sni=b.example.com#Two) broken://x</div>"""
        val links = ConfigFinder.extractLinks(page)
        assertEquals(3, links.size)
        assertTrue(links[0].contains("&sni="))
        val cands = ConfigFinder.candidates(links, "tg:test")
        assertEquals(2, cands.size)
        val b64 = java.util.Base64.getEncoder().encodeToString(links.joinToString("\n").toByteArray())
        assertEquals(3, ConfigFinder.extractLinks(b64).size)
        val results = listOf(
            ConfigFinder.Result("k1", "One", "l1", "s", true, 300, "DE"),
            ConfigFinder.Result("k2", "Two", "l2", "s", true, 120, "NL"),
            ConfigFinder.Result("k3", "Three", "l3", "s", false, null, null, error = "timeout"),
            ConfigFinder.Result("k4", "Four", "l4", "s", true, 900, "DE"))
        assertEquals(listOf("k2", "k1", "k4"), ConfigFinder.view(results, null, null, ConfigFinder.Sort.LATENCY).map { it.key })
        assertEquals(listOf("k1"), ConfigFinder.view(results, "de", 500, ConfigFinder.Sort.LATENCY).map { it.key })
        assertEquals(listOf("DE" to 2, "NL" to 1), ConfigFinder.countries(results))
        val merged = ConfigFinder.merge(results.associateBy { it.key }, listOf(results[2].copy(ok = true, latencyMs = 50, country = "FI")))
        assertEquals(true, merged["k3"]!!.ok)
        assertEquals(400, ConfigFinder.defaultChannels().size)
        assertTrue(ConfigFinder.Source("tg:v2ray_free_conf").valid)
        assertFalse(ConfigFinder.Source("tg:../x").valid)
        assertFalse(ConfigFinder.Source("http://insecure.example/sub").valid)
        assertEquals("/s/abc?_x_tr_sl=auto&_x_tr_tl=en&_x_tr_hl=en&_x_tr_pto=wapp", ConfigFinder.channelPath("abc"))
        assertEquals("\uD83C\uDDE9\uD83C\uDDEA", Flags.emoji("de"))
        assertEquals("\uD83C\uDF10", Flags.emoji(null))
    }

    // ---- system proxy, LAN gateway, clean IPs, ECH, public IP, stats, wizard ----

    @Test fun systemProxyStateIsRestoredOnlyWhenStillOurs() {
        val ours = SystemProxyPlan.ours(10809, iranDirect = true)
        assertEquals("127.0.0.1:10809", ours.proxyServer)
        assertTrue(ours.proxyOverride!!.endsWith("*.ir"))
        assertTrue(SystemProxyPlan.isOurs(ours, 10809))
        assertTrue(SystemProxyPlan.isOurs(ours, null))
        assertFalse(SystemProxyPlan.isOurs(ProxyState(1, "proxy.corp:8080"), null))
        val saved = ProxyState(1, "proxy.corp:8080", "<local>", "http://wpad/x.pac")
        assertEquals(saved, SystemProxyPlan.restoreTarget(saved))
        assertEquals(ProxyState(), SystemProxyPlan.restoreTarget(null))
        assertFalse(SystemProxyPlan.bypass(false).contains("*.ir"))
    }

    @Test fun lanAddressSkipsTheTunnel() {
        val c = listOf("MAXIMUS" to InetAddress.getByName("172.19.0.1"), "Ethernet" to InetAddress.getByName("10.0.0.5"),
            "Wi-Fi" to InetAddress.getByName("192.168.1.20"), "Public" to InetAddress.getByName("8.8.8.8"))
        assertEquals("192.168.1.20", LanAddress.pick(c))
        assertEquals("10.0.0.5", LanAddress.pick(c.filter { it.first != "Wi-Fi" }))
        assertNull(LanAddress.pick(listOf("MAXIMUS" to InetAddress.getByName("172.19.0.1"))))
    }

    @Test fun cleanIpSamplesStayInCloudflareRanges() {
        val ips = CleanIpFinder.sample(200, Random(7))
        assertEquals(200, ips.size)
        assertTrue(ips.all { CleanIpFinder.inRanges(it) && !it.endsWith(".0") && !it.endsWith(".255") })
        assertFalse(CleanIpFinder.inRanges("8.8.8.8"))
        val ranked = CleanIpFinder.rank(listOf(CleanIpFinder.Probe("a", true, 90), CleanIpFinder.Probe("b", false, null), CleanIpFinder.Probe("c", true, 40)))
        assertEquals(listOf("c", "a"), ranked.map { it.ip })
    }

    @Test fun echCacheHonoursTtl() {
        var now = 1_000_000L
        val cache = EchCache({ now }, maxEntries = 2)
        cache.put("Example.com.", "AEX+/=abcd", 120)
        assertEquals("AEX+/=abcd", cache.get("example.com"))
        now += 121_000
        assertNull(cache.get("example.com"))
        cache.put("a.com", "AAAAAAAAAA", 600); cache.put("b.com", "BBBBBBBBBB", 600); cache.put("c.com", "CCCCCCCCCC", 600)
        assertEquals(2, cache.size())
        assertEquals("AEXabc+/=", EchCache.echFromHttpsRecord("1 . alpn=\"h2,h3\" ech=\"AEXabc+/=\" ipv4hint=1.1.1.1"))
    }

    @Test fun publicIpTrafficAndWizard() {
        val ip = PublicIpLookup.parse("""{"ip":"203.0.113.7","success":true,"country":"Germany","country_code":"de","city":"Frankfurt","connection":{"asn":13335,"org":"Cloudflare"}}""")!!
        assertEquals("DE", ip.countryCode); assertEquals("AS13335", ip.asn); assertEquals("Frankfurt", ip.city)
        assertNull(PublicIpLookup.parse("""{"success":false}"""))
        assertEquals("1.5 KB", TrafficFormat.bytes(1536)); assertEquals("2.00 GB", TrafficFormat.bytes(2L * 1024 * 1024 * 1024))
        assertEquals("1:02:09", TrafficFormat.duration(3_729_000)); assertEquals("0:42", TrafficFormat.duration(42_000))
        assertEquals(12L to 34L, TrafficFormat.parseTraffic("""{"up":12,"down":34}"""))
        assertEquals(100L to 200L, TrafficFormat.parseTotals("""{"downloadTotal":200,"uploadTotal":100,"connections":[]}"""))
        val blockedCf = NetworkWizard.advise(NetworkWizard.Facts(0, 4, foreignHttpsOk = false, youtubeOk = false, dnsHijacked = true, hasPersonalConfigs = true))
        assertEquals("psiphon-lantern", blockedCf.selection)
        assertEquals(NetworkWizard.Mode.SYSTEM_PROXY, NetworkWizard.advise(NetworkWizard.Facts(3, 4, true, true, false, false, canElevate = false)).mode)
        assertTrue(NetworkWizard.looksHijacked(listOf("10.10.34.35")))
        assertFalse(NetworkWizard.looksHijacked(listOf("142.250.1.1")))
    }
}
