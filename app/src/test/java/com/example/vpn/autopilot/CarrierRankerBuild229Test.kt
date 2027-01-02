package com.example.vpn.autopilot

import com.example.vpn.tunnels.CarrierType
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 229: the in-app precision ranker (latency + throughput + loss, quarantine ladder, hysteresis) and NIN order. */
class CarrierRankerBuild229Test {
    private var now = 1_000_000L
    private val r = CarrierRanker { now }
    private val net = "irancell"

    @Test fun lossyPathRanksBelowASlowerCleanOne() {
        repeat(5) { r.success(net, "clean", 100, 4_000_000) }
        repeat(3) { r.success(net, "lossy", 60, 6_000_000); r.failure(net, "lossy"); now += 1 }
        r.success(net, "lossy", 60, 6_000_000)
        assertTrue(r.score(net, "clean") > r.score(net, "lossy"))
    }

    @Test fun fasterThroughputWinsAtEqualLatencyAndLoss() {
        repeat(3) { r.success(net, "a", 100, 20_000_000); r.success(net, "b", 100, 1_000_000) }
        assertTrue(r.score(net, "a") > r.score(net, "b"))
    }

    @Test fun quarantineLadderBacksOffAndResetsAfterHealthyTime() {
        r.failure(net, "p")
        assertFalse(r.quarantined(net, "p"))
        assertEquals(3 * 60_000L, run { r.failure(net, "p") })
        assertTrue(r.quarantined(net, "p"))
        assertEquals(0.0, r.score(net, "p"), 0.0)
        now += 3 * 60_000L
        assertFalse(r.quarantined(net, "p"))
        r.failure(net, "p")
        assertEquals(6 * 60_000L, r.failure(net, "p"))
        now += 6 * 60_000L
        r.failure(net, "p")
        assertEquals(15 * 60_000L, r.failure(net, "p"))
        now += 15 * 60_000L
        r.failure(net, "p")
        assertEquals(30 * 60_000L, r.failure(net, "p"))
        now += 30 * 60_000L
        r.failure(net, "p")
        assertEquals("capped at 30 min", 30 * 60_000L, r.failure(net, "p"))
        now += 30 * 60_000L
        // healthy for 10 min resets the ladder
        r.success(net, "p", 100, 1_000_000)
        now += CarrierRanker.HEALTHY_RESET_MS
        r.success(net, "p", 100, 1_000_000)
        assertEquals(0, r.stats(net, "p")!!.quarantineStep)
        r.failure(net, "p")
        assertEquals(3 * 60_000L, r.failure(net, "p"))
    }

    @Test fun memoryIsPerNetwork() {
        r.failure(net, "p"); r.failure(net, "p")
        assertTrue(r.quarantined(net, "p"))
        assertFalse(r.quarantined("wifi:home", "p"))
    }

    @Test fun hysteresisNeedsAClearlyBetterPathAndTheHoldTime() {
        repeat(3) { r.success(net, "cur", 150, 2_000_000); r.success(net, "slightly", 140, 2_400_000); r.success(net, "much", 60, 400_000_000) }
        val since = now
        assertFalse(r.shouldSwitch(net, "cur", "slightly", since))
        assertFalse("hold time not over", r.shouldSwitch(net, "cur", "much", since))
        now += CarrierRanker.MIN_HOLD_MS
        assertTrue(r.shouldSwitch(net, "cur", "much", since))
        assertFalse(r.shouldSwitch(net, "cur", "slightly", since))
        // a quarantined current path is left at once
        r.failure(net, "cur"); r.failure(net, "cur")
        assertTrue(r.shouldSwitch(net, "cur", "slightly", now))
    }

    @Test fun orderPutsQuarantinedLastAndKeepsEverything() {
        repeat(3) { r.success(net, "fast", 50, 50_000_000) }
        r.failure(net, "dead"); r.failure(net, "dead")
        val ordered = r.order(net, listOf("dead", "unknown", "fast"), { it })
        assertEquals(listOf("fast", "unknown", "dead"), ordered)
    }

    @Test fun raceModeOnlyRestsQuarantinedAndLossyPaths() {
        repeat(3) { r.success(net, "fast", 50, 50_000_000) }
        r.failure(net, "lossy"); r.success(net, "lossy", 50, 1_000_000); r.failure(net, "lossy")
        r.failure(net, "dead"); r.failure(net, "dead")
        val ordered = r.order(net, listOf("lossy", "unknown", "fast", "dead"), { it }, scoreOrder = false)
        assertEquals(listOf("unknown", "fast", "lossy", "dead"), ordered)
    }

    @Test fun persistsAcrossRestarts() {
        repeat(2) { r.success(net, "a", 90, 3_000_000) }
        r.failure(net, "b"); r.failure(net, "b")
        val copy = CarrierRanker { now }
        copy.load(JSONObject(r.toJson().toString()))
        assertEquals(r.score(net, "a"), copy.score(net, "a"), 0.0001)
        assertTrue(copy.quarantined(net, "b"))
    }

    @Test fun releaseLiftsTheQuarantineButKeepsTheStep() {
        r.failure(net, "p"); r.failure(net, "p")
        r.release(net, "p")
        assertFalse(r.quarantined(net, "p"))
        assertEquals(1, r.stats(net, "p")!!.quarantineStep)
    }

    // ---------------------------------------------------------------- NIN order

    private val carriers = mapOf("reality" to CarrierType.REALITY, "cdn" to CarrierType.CDN, "dns" to CarrierType.DNS,
        "xdrive" to CarrierType.XDRIVE, "relay" to CarrierType.RELAY, "reverse" to CarrierType.REVERSE)
    private val pool = listOf("reality", "cdn", "dns", "xdrive", "relay", "reverse")
    private val nin = NetworkConditions(internationalOk = 0, internationalTried = 4, domesticReachable = NetworkConditions.Tri.YES)

    @Test fun ninPutsDomesticCarriersFirstInOrder() {
        assertTrue(NinCarrierOrder.ninActive(nin))
        val out = NinCarrierOrder.apply(pool, net, nin, { carriers.getValue(it) }, { it }, xdriveDirect = true, ranker = null)
        assertEquals(listOf("reverse", "relay", "xdrive", "dns", "reality", "cdn"), out)
    }

    @Test fun xdriveStaysInPlaceUnlessDirectModeIsOn() {
        val out = NinCarrierOrder.apply(pool, net, nin, { carriers.getValue(it) }, { it }, xdriveDirect = false, ranker = null)
        assertEquals(listOf("reverse", "relay", "dns", "reality", "cdn", "xdrive"), out)
    }

    @Test fun normalNetworkKeepsTheOrder() {
        val normal = NetworkConditions(internationalOk = 4, internationalTried = 4, domesticReachable = NetworkConditions.Tri.YES)
        assertFalse(NinCarrierOrder.ninActive(normal))
        assertEquals(pool, NinCarrierOrder.apply(pool, net, normal, { carriers.getValue(it) }, { it }, true, ranker = null))
        assertEquals(pool, NinCarrierOrder.apply(pool, net, null, { carriers.getValue(it) }, { it }, true, ranker = null))
    }

    @Test fun relayCarriersMapFromAutopilotFamilies() {
        assertEquals(CarrierType.REVERSE, CarrierType.ofRelay("m-rv", "reverse"))
        assertEquals(CarrierType.XDRIVE, CarrierType.ofRelay("m-xdrive", "m-xdrive"))
        assertEquals(CarrierType.DNS, CarrierType.ofRelay("m-dns", "dns"))
        assertEquals(CarrierType.UDP, CarrierType.ofRelay("m-hytun", "quic"))
        assertEquals(CarrierType.FRP, CarrierType.ofRelay("m-frmux", "frp-mux"))
        assertEquals(CarrierType.REALITY, CarrierType.ofRelay("m-bal", "xray-tcp"))
        assertTrue(CarrierType.XDRIVE.domestic && CarrierType.DNS.domestic && CarrierType.REVERSE.domestic)
        assertFalse(CarrierType.REALITY.domestic)
    }

    @Test fun realityIsNeverGivenAHelloSplit() {
        // The existing fragment policy (BpbRecoveryEngine) offers no tlshello split for REALITY; build 229 keeps it so.
        val engine = com.example.vpn.connectivity.BpbRecoveryEngine(
            ledger = com.example.vpn.connectivity.RecoveryLedger({ null }, { }),
            clock = { com.example.vpn.connectivity.RecoveryProfiles.REVIEWED_AT + 1_000 })
        val reality = com.example.data.model.VlessProfile(
            id = "r1", name = "R", address = "203.0.113.9", port = 443, uuid = "11111111-1111-1111-1111-111111111111",
            transport = "tcp", security = "reality", sni = "www.example.com", canonicalFingerprint = "fp-r")
        assertTrue(engine.generate(reality, com.example.vpn.diagnostics.FailureStage.TLS_HANDSHAKE_FAILED, "wifi:v4=1,v6=0").isEmpty())
    }
}
