package com.example

import com.example.data.model.AppSettings
import com.example.data.model.OperationalMode
import com.example.data.model.RoutingMode
import com.example.ui.home.HomeRouting
import com.example.ui.home.HomeRoutingPolicy
import com.example.xray.XrayConfigBuilder
import com.example.xray.XrayConfigParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Home's Global / Iran mode switch and its rules for engine (XRAY_JSON) configs. */
class IranModeTest {
    private val base = AppSettings(dnsServer = "https://8.8.8.8/dns-query")
    // What SidecarChain.xrayProfile hands Xray for Psiphon, Tor, Lantern, WARP...: one SOCKS outbound.
    private val engine = """{"outbounds":[{"tag":"proxy","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":1080}]}}]}"""

    private fun rules(json: String) = JSONObject(json).getJSONObject("routing").getJSONArray("rules").let { a ->
        (0 until a.length()).map { a.getJSONObject(it) }
    }

    @Test fun globalLeavesEngineConfigsWithoutDirectRules() {
        val out = XrayConfigParser.sanitizeForExecution(engine, base.copy(routingMode = RoutingMode.RULE_BYPASS_LAN))
        assertTrue(rules(out).none { it.optString("outboundTag") == XrayConfigBuilder.IRAN_DIRECT_TAG })
        assertFalse(out.contains("geoip:ir"))
    }

    @Test fun iranModeSendsIranianSitesDirectForEngines() {
        val out = XrayConfigParser.sanitizeForExecution(engine, base.copy(routingMode = RoutingMode.IRAN_DIRECT))
        val root = JSONObject(out)
        val outbounds = root.getJSONArray("outbounds")
        assertEquals("proxy", outbounds.getJSONObject(0).getString("tag")) // unmatched traffic still uses the engine
        assertTrue((0 until outbounds.length()).any { outbounds.getJSONObject(it).optString("tag") == XrayConfigBuilder.IRAN_DIRECT_TAG })
        val direct = rules(out).filter { it.optString("outboundTag") == XrayConfigBuilder.IRAN_DIRECT_TAG }
        assertTrue(direct.any { it.optJSONArray("ip")?.toString()?.contains("geoip:ir") == true })
        assertTrue(direct.any { it.optJSONArray("domain")?.toString()?.let { d -> d.contains("domain:ir") && d.contains("geosite:category-ir") } == true })
        // DNS stays private: the port 53 rule comes before the Iran rules.
        val firstIran = rules(out).indexOfFirst { it.optString("outboundTag") == XrayConfigBuilder.IRAN_DIRECT_TAG }
        val dns = rules(out).indexOfFirst { it.optString("outboundTag") == "private-dns-out" }
        assertTrue(dns in 0 until firstIran)
    }

    @Test fun iranModeReusesAConfigsOwnDirectOutbound() {
        val raw = """{"outbounds":[{"tag":"proxy","protocol":"socks","settings":{"servers":[{"address":"127.0.0.1","port":1080}]}},{"tag":"direct","protocol":"freedom"}]}"""
        val out = XrayConfigParser.sanitizeForExecution(raw, base.copy(routingMode = RoutingMode.IRAN_DIRECT))
        assertTrue(rules(out).any { it.optString("outboundTag") == "direct" && it.optJSONArray("ip")?.toString()?.contains("geoip:ir") == true })
        assertFalse(out.contains(XrayConfigBuilder.IRAN_DIRECT_TAG))
    }

    @Test fun godModeIgnoresIranMode() {
        val out = XrayConfigParser.sanitizeForExecution(engine,
            base.copy(routingMode = RoutingMode.IRAN_DIRECT, operationalMode = OperationalMode.GOD_MODE))
        assertFalse(out.contains("geoip:ir"))
        assertTrue(HomeRoutingPolicy.forcedGlobal(base.copy(operationalMode = OperationalMode.GOD_MODE)))
        assertFalse(HomeRoutingPolicy.forcedGlobal(base))
    }

    @Test fun homeSwitchMapsToRoutingModes() {
        assertEquals(HomeRouting.GLOBAL, HomeRoutingPolicy.of(AppSettings().routingMode)) // default stays Global
        assertEquals(RoutingMode.IRAN_DIRECT, HomeRoutingPolicy.modeFor(HomeRouting.IRAN, RoutingMode.RULE_BYPASS_LAN))
        assertNull(HomeRoutingPolicy.modeFor(HomeRouting.IRAN, RoutingMode.IRAN_DIRECT_BLOCK_ADS))
        assertEquals(RoutingMode.RULE_BYPASS_LAN, HomeRoutingPolicy.modeFor(HomeRouting.GLOBAL, RoutingMode.IRAN_DIRECT))
        assertNull(HomeRoutingPolicy.modeFor(HomeRouting.GLOBAL, RoutingMode.GLOBAL))
    }
}
