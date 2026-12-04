package com.example.vpn.engine

import com.example.data.model.ProfileType
import com.example.vpn.subscription.SubscriptionPreset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** XDRIVE (storage transport) JSON import: Xray's VLESS Encryption + Mux rules, kept whole, never auto-selected. */
class XDriveImportTest {
    private fun outbound(
        protocol: String = "vless", encryption: String = "mlkem768x25519plus.native.0rtt.AAAA", flow: String = "",
        mux: Boolean? = true, service: String = "google-drive", folder: String = "folderId123", flat: Boolean = false,
    ): JSONObject {
        val user = JSONObject().put("id", "bf000d23-0752-40b4-affe-68f7707a9661").put("encryption", encryption)
        if (flow.isNotEmpty()) user.put("flow", flow)
        val settings = if (flat) JSONObject(user.toString()).put("address", "127.0.0.1").put("port", 1)
        else JSONObject().put("vnext", org.json.JSONArray().put(JSONObject().put("address", "drive.invalid").put("port", 443)
            .put("users", org.json.JSONArray().put(user))))
        return JSONObject().put("tag", "gd").put("protocol", protocol).put("settings", settings)
            .put("streamSettings", JSONObject().put("network", "xdrive").put("security", "tls")
                .put("xdriveSettings", JSONObject().put("service", service).put("remoteFolder", folder)
                    .put("secrets", org.json.JSONArray().put("a").put("b").put("c"))))
            .apply { if (mux != null) put("mux", JSONObject().put("enabled", mux).put("concurrency", 128)) }
    }
    private fun config(vararg obs: JSONObject) = JSONObject().put("outbounds", org.json.JSONArray().apply { obs.forEach { put(it) } }).toString()
    private val direct = JSONObject().put("tag", "direct").put("protocol", "freedom")

    @Test fun validConfigIsImportedWholeAndMarked() {
        val r = XDriveImport.parse(config(outbound())) as XDriveImport.Result.Ok
        val p = r.profile
        assertEquals(ProfileType.XRAY_JSON, p.profileType)
        assertEquals("xdrive", p.transport)
        assertEquals("gd", p.name)
        assertTrue(p.rawConfig.contains("xdriveSettings"))
        assertTrue(XDriveImport.isXDrive(p))
        assertTrue(XDriveImport.googleFronted(p))
        assertFalse("Smart must never pick an XDRIVE config", SubscriptionPreset.autoSelectable(p))
        assertTrue("a ping says nothing about XDRIVE", com.example.vpn.health.LatencyExempt.exempt(p))
    }

    @Test fun flatSettingsAndSingleOutboundAreAccepted() {
        assertTrue(XDriveImport.parse(config(outbound(flat = true))) is XDriveImport.Result.Ok)
        assertTrue(XDriveImport.parse(outbound().toString()) is XDriveImport.Result.Ok)
    }

    @Test fun xdriveOutboundIsMovedFirst() {
        val p = (XDriveImport.parse(config(direct, outbound())) as XDriveImport.Result.Ok).profile
        val first = JSONObject(p.rawConfig).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("xdrive", first.getJSONObject("streamSettings").getString("network"))
        assertEquals(2, JSONObject(p.rawConfig).getJSONArray("outbounds").length())
    }

    @Test fun otherStorageIsNotGoogleFronted() {
        val p = (XDriveImport.parse(config(outbound(service = "s3"))) as XDriveImport.Result.Ok).profile
        assertTrue(XDriveImport.isXDrive(p))
        assertFalse(XDriveImport.googleFronted(p))
        val legacy = (XDriveImport.parse(config(outbound(service = "Google Drive"))) as XDriveImport.Result.Ok).profile
        assertTrue(XDriveImport.googleFronted(legacy))
    }

    @Test fun refusesWhatXrayRefuses() {
        listOf(
            outbound(encryption = "none") to "Encryption",
            outbound(encryption = "") to "Encryption",
            outbound(mux = false) to "Mux",
            outbound(mux = null) to "Mux",
            outbound(flow = "xtls-rprx-vision") to "flow",
            outbound(protocol = "vmess") to "VLESS",
            outbound(folder = "") to "remoteFolder",
            outbound(service = "") to "service",
        ).forEach { (ob, word) ->
            val r = XDriveImport.parse(config(ob))
            assertTrue("$word: $r", r is XDriveImport.Result.Refused && r.reason.contains(word))
        }
    }

    @Test fun nonXDriveJsonIsLeftToTheNormalParser() {
        val ws = JSONObject().put("protocol", "vless").put("streamSettings", JSONObject().put("network", "ws"))
        assertNull(XDriveImport.parse(config(ws)))
        assertNull(XDriveImport.parse("not json"))
        assertFalse(XDriveImport.detect(config(ws)))
        assertTrue(XDriveImport.detect(config(outbound())))
    }

    @Test fun universalImportUsesIt() {
        val ok = UniversalImportEngine.importText(config(outbound()))
        assertEquals(1, ok.validProfiles.size)
        assertTrue(XDriveImport.isXDrive(ok.validProfiles.single()))
        val bad = UniversalImportEngine.importText(config(outbound(mux = false)))
        assertTrue(bad.validProfiles.isEmpty())
    }
}
