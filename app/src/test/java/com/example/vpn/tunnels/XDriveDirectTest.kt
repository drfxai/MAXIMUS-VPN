package com.example.vpn.tunnels

import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.VlessProfile
import com.example.vpn.autopilot.CarrierRanker
import com.example.vpn.engine.XDriveImport
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 229: XDRIVE direct mode (config shape, link, import) and the session telemetry feeding the ranker. */
class XDriveDirectTest {
    private val params = XDriveDirect.Params(
        remoteFolder = "folderId123", secrets = listOf("client-id", "client-secret", "refresh-token"),
        uuid = "bf000d23-0752-40b4-affe-68f7707a9661", encryption = "mlkem768x25519plus.native.0rtt.AAAA"
    )

    @Test fun builtConfigMeetsXrayXdriveRulesAndImports() {
        val cfg = XDriveDirect.build(params)
        val ob = cfg.getJSONArray("outbounds").getJSONObject(0)
        assertNull(XDriveImport.problem(ob))
        assertEquals("xdrive", ob.getJSONObject("streamSettings").getString("network"))
        val p = XDriveDirect.import(cfg.toString()).getOrThrow()
        assertTrue(XDriveImport.isXDrive(p))
        assertTrue(XDriveDirect.isDirect(p))
        assertTrue(XDriveImport.googleFronted(p))
    }

    @Test fun linkRoundTrips() {
        val cfg = XDriveDirect.build(params)
        val link = XDriveDirect.link(cfg)
        assertTrue(link.startsWith(XDriveDirect.LINK_PREFIX))
        assertEquals(cfg.toString(), XDriveDirect.parseLink(link))
        assertTrue(XDriveDirect.import(link).isSuccess)
        assertNull(XDriveDirect.parseLink("vless://x@y:1"))
        assertTrue(XDriveDirect.import("hello").isFailure)
    }

    @Test fun refusesWhatXrayWouldRefuse() {
        assertThrows(IllegalArgumentException::class.java) { XDriveDirect.build(params.copy(encryption = "none")) }
        assertThrows(IllegalArgumentException::class.java) { XDriveDirect.build(params.copy(secrets = emptyList())) }
        assertThrows(IllegalArgumentException::class.java) { XDriveDirect.build(params.copy(uuid = "nope")) }
    }

    @Test fun switchIsOffWithoutTheApp() {
        assertFalse(XDriveDirect.enabled())
    }

    // ---------------------------------------------------------------- telemetry

    private fun profile(id: String) = VlessProfile(id = id, name = id, address = "203.0.113.1", port = 443, uuid = "u")

    @Test fun telemetryFeedsTheRanker() {
        val r = CarrierRanker { 1_000_000L }
        val ok = ConnectionState(status = ConnectionStatus.CONNECTED, activeProfile = profile("tele-a"), pingMs = 120, downloadSpeedBps = 500_000,
            attemptId = "a1")
        TunnelTelemetry.observe(ok, "net", 1_000_000L, r)
        assertEquals(1, r.stats("net", "tele-a")!!.samples)
        assertEquals(4_000_000.0, r.stats("net", "tele-a")!!.throughputBps, 0.0)
        // sampled at most every SAMPLE_MS
        TunnelTelemetry.observe(ok, "net", 1_000_500L, r)
        assertEquals(1, r.stats("net", "tele-a")!!.samples)
        val failed = ConnectionState(status = ConnectionStatus.FAILED, attemptedProfileId = "tele-b", attemptId = "a2")
        TunnelTelemetry.observe(failed, "net", 1_001_000L, r)
        TunnelTelemetry.observe(failed, "net", 1_002_000L, r) // the same attempt counts once
        assertEquals(1, r.stats("net", "tele-b")!!.failsInRow)
    }
}
