package com.example.xray

import com.example.data.model.AppSettings
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * libXray v26.12.31 (Xray-core #7505) refuses `settings.vnext` / `settings.servers`: every config the app hands it
 * (runXray and pingBatch) must be in the flat form. Checked against the real v26.12.31 binary: the nested VLESS form
 * fails with `The feature VLESS outbound "settings.vnext" has been removed`, the flat form loads on 26.12.31 and 26.11.9.
 */
class LibXrayFormatTest {
    private val reality = VlessProfile(
        name = "r", address = "203.0.113.9", port = 443, uuid = "8b0e2c4a-9f6d-4c1e-a7b3-2d5f8e1c0a9b",
        transport = "tcp", security = "reality", sni = "www.microsoft.com", publicKey = "D9nm81UOWNlV8Gw2Yx3ZK6HX7V5EttJ5d5jC5XvDm1M",
        shortId = "0123456789abcdef", flow = "xtls-rprx-vision", fingerprint = "chrome"
    )

    private fun proxy(config: String): JSONObject {
        val outs = JSONObject(config).getJSONArray("outbounds")
        return (0 until outs.length()).map { outs.getJSONObject(it) }.first { it.optString("tag") == "proxy" }
    }

    @Test fun vlessOutboundIsFlatForLibXray() {
        val built = XrayConfigBuilder.buildJson(reality, AppSettings())
        val s = proxy(LibXrayFormat.config(built)).getJSONObject("settings")
        assertFalse(s.has("vnext"))
        assertEquals("203.0.113.9", s.getString("address")); assertEquals(443, s.getInt("port"))
        assertEquals(reality.uuid, s.getString("id")); assertEquals("xtls-rprx-vision", s.getString("flow"))
        assertEquals("none", s.getString("encryption"))
    }

    @Test fun trojanOutboundIsFlatForLibXray() {
        val trojan = reality.copy(protocolType = ProtocolType.TROJAN, security = "tls", transport = "ws", flow = "", publicKey = "", shortId = "")
        val s = proxy(LibXrayFormat.config(XrayConfigBuilder.buildJson(trojan, AppSettings()))).getJSONObject("settings")
        assertFalse(s.has("servers"))
        assertEquals("203.0.113.9", s.getString("address"))
    }

    @Test fun pingBatchItemsAreFlattened() {
        val built = XrayConfigBuilder.buildJson(reality, AppSettings())
        assertTrue(built.contains("\"vnext\""))
        val request = RealDelayProbe.buildRequest(listOf(built, built), 6).toString()
        val sent = JSONObject(LibXrayFormat.request(request)).getJSONObject("payload").getJSONArray("configs")
        for (i in 0 until sent.length()) {
            val cfg = sent.getJSONObject(i).getString("xrayJson")
            assertFalse(cfg.contains("\"vnext\""))
            assertEquals("proxy", sent.getJSONObject(i).getString("outboundTag"))
        }
        // Other requests and non-JSON configs pass through unchanged.
        val version = JSONObject().put("apiVersion", 3).put("method", "xrayVersion").toString()
        assertEquals(version, LibXrayFormat.request(version))
        assertEquals("not json", LibXrayFormat.config("not json"))
    }

    @Test fun flatAndNonProxyOutboundsStayAsTheyAre() {
        val cfg = JSONObject().put("outbounds", JSONArray()
            .put(JSONObject().put("tag", "direct").put("protocol", "freedom"))
            .put(JSONObject().put("tag", "proxy").put("protocol", "vless").put("settings", JSONObject().put("address", "a").put("port", 1).put("id", "u"))))
        val out = JSONObject(LibXrayFormat.config(cfg.toString())).getJSONArray("outbounds")
        assertEquals("freedom", out.getJSONObject(0).getString("protocol"))
        assertEquals("a", out.getJSONObject(1).getJSONObject("settings").getString("address"))
    }
}
