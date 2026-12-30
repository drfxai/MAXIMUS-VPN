package com.example.xray

import com.example.core.AppResult
import com.example.data.model.AppSettings
import com.example.data.model.VlessProfile
import com.example.vless.VlessParser
import com.example.vpn.autopilot.EchDoh
import com.example.vpn.autopilot.NetworkConditions
import com.example.vpn.autopilot.PathKind
import com.example.vpn.sidecar.ForkConfigFormat
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Autopilot v2: the Cloudflare ECH front profile (VLESS over XHTTP packet-up or WebSocket, TLS + ECH with a DoH URL, the
 * shape of the MAXIMUS `cdn` front) is read from a share link and written to Xray as tested on the server side: ECH as a
 * DoH URL in tlsSettings.echConfigList, XHTTP mode packet-up, and the flat VLESS settings the Xray 26.12 fork requires.
 * Placeholder host and UUID only.
 */
class EchCdnProfileTest {
    @After fun reset() { EchDoh.clear() }

    private val uuid = "12345678-1234-1234-1234-123456789abc"
    private val xhttpLink = "vless://$uuid@cdn.example.org:443?encryption=none&security=tls&sni=cdn.example.org&alpn=h2&fp=chrome" +
        "&ech=https%3A%2F%2F1.1.1.1%2Fdns-query&type=xhttp&host=cdn.example.org&path=%2Fxh&mode=packet-up#CDN-XHTTP"
    private val wsLink = "vless://$uuid@cdn.example.org:443?encryption=none&security=tls&sni=cdn.example.org&alpn=http%2F1.1&fp=chrome" +
        "&ech=https%3A%2F%2F1.1.1.1%2Fdns-query&type=ws&host=cdn.example.org&path=%2Fws#CDN-WS"

    private fun parse(link: String): VlessProfile = when (val r = VlessParser.parse(link)) {
        is AppResult.Success -> r.data
        is AppResult.Error -> throw AssertionError(r.userFriendlyMessage)
    }

    private fun proxy(p: VlessProfile): JSONObject {
        val root = JSONObject(XrayConfigBuilder.buildJson(p, AppSettings(dnsServer = "1.1.1.1")))
        val outs = root.getJSONArray("outbounds")
        return (0 until outs.length()).map { outs.getJSONObject(it) }.first { it.optString("tag") == "proxy" }
    }

    @Test fun xhttpPacketUpWithEchDoh() {
        val p = parse(xhttpLink)
        assertEquals("https://1.1.1.1/dns-query", p.echConfigList)
        assertEquals(PathKind.ECH_CDN, PathKind.of(p))
        val stream = proxy(p).getJSONObject("streamSettings")
        assertEquals("xhttp", stream.getString("network"))
        val tls = stream.getJSONObject("tlsSettings")
        assertEquals("cdn.example.org", tls.getString("serverName").lowercase())
        assertEquals("https://1.1.1.1/dns-query", tls.getString("echConfigList"))
        assertEquals("chrome", tls.getString("fingerprint"))
        assertEquals("packet-up", stream.getJSONObject("xhttpSettings").getString("mode"))
        assertEquals("/xh", stream.getJSONObject("xhttpSettings").getString("path"))
    }

    @Test fun webSocketWithEchDoh() {
        val p = parse(wsLink)
        assertEquals(PathKind.ECH_CDN, PathKind.of(p))
        val stream = proxy(p).getJSONObject("streamSettings")
        assertEquals("ws", stream.getString("network"))
        assertEquals("https://1.1.1.1/dns-query", stream.getJSONObject("tlsSettings").getString("echConfigList"))
        assertEquals("/ws", stream.getJSONObject("wsSettings").getString("path"))
    }

    @Test fun flatVlessForTheXray26Fork() {
        val out = ForkConfigFormat.outbound(proxy(parse(xhttpLink)))
        val settings = out.getJSONObject("settings")
        assertFalse("Xray 26.12 refuses the nested form", settings.has("vnext"))
        assertEquals("cdn.example.org", settings.getString("address"))
        assertEquals(443, settings.getInt("port"))
        assertEquals(uuid, settings.getString("id"))
        assertEquals("none", settings.getString("encryption"))
        assertFalse(ForkConfigFormat.nested(out))
    }

    @Test fun deadResolverIsSwappedForOneThatAnswered() {
        val now = System.currentTimeMillis()
        EchDoh.record("cell:43235", NetworkConditions.from(null, NetworkConditions.LinkTiming(
            doh = mapOf("1.1.1.1" to null, "8.8.8.8" to 140L, "9.9.9.9" to null, "1.0.0.1" to null)), now))
        val tls = proxy(parse(xhttpLink)).getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals("https://8.8.8.8/dns-query", tls.getString("echConfigList"))
        // The saved profile itself is unchanged.
        assertTrue(parse(xhttpLink).echConfigList.contains("1.1.1.1"))
    }
}
