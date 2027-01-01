package com.example.vpn.sidecar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2027-01-01: 45 s silent-stall guard and the one-minute no-traffic ceiling for config-free engines. */
class ReadyWatchTest {
    @Test fun silentStartEndsAfter45Seconds() {
        assertFalse(ReadyWatch.silentStall(startedMs = 0, lastOutputMs = 0, nowMs = 44_999))
        assertTrue(ReadyWatch.silentStall(startedMs = 0, lastOutputMs = 0, nowMs = 45_000))
        // Output from before this start does not count as progress.
        assertTrue(ReadyWatch.silentStall(startedMs = 10_000, lastOutputMs = 1_000, nowMs = 55_000))
        assertFalse(ReadyWatch.silentStall(startedMs = 10_000, lastOutputMs = 1_000, nowMs = 54_999))
    }

    @Test fun anEngineThatPrintsIsNotStalled() {
        assertFalse(ReadyWatch.silentStall(startedMs = 0, lastOutputMs = 30_000, nowMs = 60_000))
        assertTrue(ReadyWatch.silentStall(startedMs = 0, lastOutputMs = 30_000, nowMs = 75_000))
        assertTrue(ReadyWatch.silentStallReason("psiphon").contains("45s"))
    }

    @Test fun noConfigFreeEngineWaitsMoreThanAMinute() {
        // Psiphon / Shir o Khorshid 120 s, Aether 75–240 s (WARP-in-WARP 90 s), Lantern 90 s → 60 s.
        for ((engine, requested) in listOf("psiphon" to 120_000L, "shirokhorshid" to 120_000L, "aether" to 150_000L,
            "aether" to 75_000L, "aether" to 90_000L, "radiance" to 90_000L, "masque" to 90_000L, "lab-psiphon" to 120_000L)) {
            assertEquals("$engine $requested", 60_000L, ReadyWatch.capFor(engine, requested))
        }
        assertEquals(30_000L, ReadyWatch.capFor("aether", 30_000L))
    }

    @Test fun otherEnginesKeepTheirWindow() {
        assertEquals(120_000L, ReadyWatch.capFor("tor", 120_000L))
        assertEquals(90_000L, ReadyWatch.capFor("fork-xray", 90_000L))
        assertEquals(90_000L, ReadyWatch.capFor("dns-tunnel", 90_000L))
    }

    @Test fun udpCarrierGetsAShortWindowOnlyWhenUdpIsDisrupted() {
        assertEquals(25_000L, ReadyWatch.udpCarrierReadyMs(90_000L, udpDisrupted = true))
        assertEquals(90_000L, ReadyWatch.udpCarrierReadyMs(90_000L, udpDisrupted = false))
        assertEquals(10_000L, ReadyWatch.udpCarrierReadyMs(10_000L, udpDisrupted = true))
    }
}
