package com.example.vpn.tunnels

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 229: reading maximus-autopilot's state for the Tunnels tab, and the owner-only relay scripts. */
class RelayAutopilotBuild229Test {
    companion object {
        /** The shape maximus-autopilot's Pilot.state() writes (scripts/tunnel-autopilot/maximus-autopilot). */
        val STATE = """
        {"current": "m-rv", "since": 1000, "warm": ["m-rv", "m-xdrive"], "pin": "m-rv", "switches_last_hour": 2,
         "paths": {
          "m-rv": {"family": "reverse", "class": "tcp", "score": 900000, "ewma_bps": 2000000, "ttfb": 0.42, "reliability": 0.92,
                   "live": true, "live_fails": 0, "quarantined_s": 0, "quarantine_step": 0, "family_hold": false, "tier_hold": null,
                   "unit": "maximus-tunnel", "crash": null, "last_bulk": 1500, "last_bulk_verdict": "ok", "last_bulk_reason": ""},
          "m-xdrive": {"family": "m-xdrive", "class": "m-xdrive", "score": 100, "ewma_bps": 1500000, "ttfb": 1.9, "reliability": 0.8,
                   "live": true, "live_fails": 0, "quarantined_s": 0, "quarantine_step": 0, "family_hold": false, "tier_hold": null,
                   "unit": null, "crash": null, "last_bulk": 1400, "last_bulk_verdict": "degraded", "last_bulk_reason": "slowest stream 90 KB/s"},
          "m-hytun": {"family": "quic", "class": "udp", "score": 0, "ewma_bps": 0, "ttfb": 1.0, "reliability": 0.2,
                   "live": false, "live_fails": 4, "quarantined_s": 300, "quarantine_step": 2, "family_hold": true, "tier_hold": "parked",
                   "unit": "maximus-tunnel-hy", "crash": {"since": 10, "restarts": 9, "climbed": 6, "last_error": "bind: address in use",
                   "stopped": true, "retry_at": 2000, "state": "crash-looping"}, "last_bulk": 0, "last_bulk_verdict": "", "last_bulk_reason": ""},
          "m-dns": {"family": "dns", "class": "dns", "score": 0, "ewma_bps": 60000, "ttfb": 2.5, "reliability": 0.5, "live": true,
                   "live_fails": 0, "quarantined_s": 0, "quarantine_step": 0, "family_hold": false, "tier_hold": "standby", "unit": "maximus-hd-dnstt-client",
                   "crash": null, "last_bulk": 0, "last_bulk_verdict": "", "last_bulk_reason": ""},
          "m-bal": {"family": "xray-tcp", "class": "tcp", "score": 10, "ewma_bps": 100, "ttfb": 0.5, "reliability": 0.5, "live": true,
                   "live_fails": 0, "quarantined_s": 0, "quarantine_step": 0, "family_hold": false, "tier_hold": "owner", "unit": "maximus-tunnel",
                   "crash": null, "last_bulk": 0, "last_bulk_verdict": "", "last_bulk_reason": ""}
         },
         "families": {}, "tier": {"name": "nin", "park": ["quic"], "standby": [], "age": 4, "last_resort": false},
         "owner_parked": ["m-bal"], "units": {}, "ts": 1600}
        """.trimIndent()
    }

    @Test fun parsesEveryPathAndTheTier() {
        val ap = RelayAutopilot.parse(STATE)!!
        assertEquals("m-rv", ap.current)
        assertEquals("m-rv", ap.pin)
        assertEquals("nin", ap.tierName)
        assertEquals(5, ap.paths.size)
        val hy = ap.path("m-hytun")!!
        assertTrue(hy.crashLooping)
        assertEquals("bind: address in use", hy.crashError)
        assertEquals(CarrierType.UDP, hy.carrier)
        assertEquals(setOf("maximus-tunnel", "maximus-tunnel-hy", "maximus-hd-dnstt-client"), ap.units)
        assertNull(RelayAutopilot.parse("not json"))
        assertNull(RelayAutopilot.parse("{}"))
        assertTrue(ap.stale(1600 + RelayAutopilot.STALE_AFTER_S + 1))
        assertFalse(ap.stale(1610))
    }

    @Test fun itemsCarryStatusCarrierAndNumbers() {
        val ap = RelayAutopilot.parse(STATE)!!.copy(ownerParked = setOf("m-bal"))
        val items = ap.paths.associate { it.tag to TunnelItem.ofRelay(it, ap) }
        val rv = items.getValue("m-rv")
        assertEquals(TunnelItem.Status.RUNNING, rv.status)
        assertTrue(rv.current && rv.pinned)
        assertEquals(CarrierType.REVERSE, rv.carrier)
        assertEquals(16_000_000L, rv.throughputBps)
        assertEquals(420L, rv.latencyMs)
        assertEquals(600L, rv.uptimeS)
        assertEquals(TunnelItem.Status.STANDBY, items.getValue("m-xdrive").status)
        assertEquals("slowest stream 90 KB/s", items.getValue("m-xdrive").lastError)
        assertEquals(TunnelItem.Status.CRASH, items.getValue("m-hytun").status)
        assertEquals(TunnelItem.Status.STANDBY, items.getValue("m-dns").status)
        assertEquals(CarrierType.DNS, items.getValue("m-dns").carrier)
        assertEquals(TunnelItem.Status.PARKED, items.getValue("m-bal").status)
        val health = TunnelHealth.of(items.values.toList())
        assertEquals(TunnelHealth.Level.HEALTHY, health.level)
        assertEquals(1, health.running)
    }

    @Test fun healthIsDownWithoutALivePath() {
        val dead = listOf(TunnelItem("a", "a", TunnelItem.Source.PHONE, CarrierType.REALITY, TunnelItem.Status.DOWN),
            TunnelItem("b", "b", TunnelItem.Source.PHONE, CarrierType.DNS, TunnelItem.Status.QUARANTINED))
        assertEquals(TunnelHealth.Level.DOWN, TunnelHealth.of(dead).level)
        assertEquals(TunnelHealth.Level.NONE, TunnelHealth.of(emptyList()).level)
    }

    @Test fun scriptsRefuseAnythingButStrictTagsAndUnits() {
        assertTrue(RelayAutopilotScripts.validTag("m-xdrive"))
        listOf("m-rv; rm -rf /", "m-\$(id)", "x-rv", "m-", "m-rv'", "M-RV").forEach {
            assertFalse(it, RelayAutopilotScripts.validTag(it))
            assertThrows(IllegalArgumentException::class.java) { RelayAutopilotScripts.park(it, true) }
        }
        assertThrows(IllegalArgumentException::class.java) { RelayAutopilotScripts.unit("x-ui; reboot", "restart") }
        assertThrows(IllegalArgumentException::class.java) { RelayAutopilotScripts.unit("maximus-tunnel", "disable") }
        assertEquals(setOf("m-bal"), RelayAutopilot.parseParked("m-bal\n\$(reboot)\n"))
    }

    @Test fun scriptsTouchOnlyTheAutopilotFiles() {
        val pin = RelayAutopilotScripts.pin("m-rv").text
        assertTrue(pin.contains("/run/maximus-autopilot/pin"))
        assertTrue(RelayAutopilotScripts.pin(null).text.contains("rm -f /run/maximus-autopilot/pin"))
        val park = RelayAutopilotScripts.park("m-bal", true).text
        assertTrue(park.contains("/run/maximus-autopilot/park") && park.contains("'m-bal'"))
        assertTrue(RelayAutopilotScripts.bulk(listOf("m-rv", "m-rv", "m-dns")).text.contains("for t in m-rv m-dns;"))
        val read = RelayAutopilotScripts.read().text
        assertTrue(read.contains("state.json") && read.contains("base64"))
        assertFalse(read.contains("§"))
        assertEquals("héllo\n", RelayAutopilotScripts.decode(java.util.Base64.getEncoder().encodeToString("héllo\n".toByteArray())))
        assertEquals("", RelayAutopilotScripts.decode("%%%"))
    }
}
