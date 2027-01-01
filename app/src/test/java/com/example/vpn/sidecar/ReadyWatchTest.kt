package com.example.vpn.sidecar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2027-01-01: 45 s silent-stall guard and the UDP-carrier window when UDP is disrupted. */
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

    @Test fun udpCarrierGetsAShortWindowOnlyWhenUdpIsDisrupted() {
        assertEquals(25_000L, ReadyWatch.udpCarrierReadyMs(90_000L, udpDisrupted = true))
        assertEquals(90_000L, ReadyWatch.udpCarrierReadyMs(90_000L, udpDisrupted = false))
        assertEquals(10_000L, ReadyWatch.udpCarrierReadyMs(10_000L, udpDisrupted = true))
    }
}
