package com.example.vpn.verify

import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.ConnectionVerification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-12-03 engine test: Serverless Direct and MASQUE HTTP/2 showed "connected · verified" (the app's check went through
 * the engine's local port) while every request through the Android VPN failed. A TUN → engine hop whose flows carry no
 * data must not leave the session verified.
 */
class DevicePathDeadTest {
    private fun window(flows: Int, dataFlows: Int, down: Long, windowMs: Long, unreachable: Int = 0) =
        TunForwardMeter.Snapshot(at = windowMs, startedAt = 0, downBytes = down, upBytes = flows * 300L, flows = flows,
            activeFlows = 0, dataFlows = dataFlows, engineUnreachable = unreachable, resets = 0)

    @Test fun manyFlowsWithNoDataOverTheWindowIsADeadDevicePath() {
        val v = TunForwarded.verdict(window(flows = 12, dataFlows = 0, down = 600, windowMs = 60_000))
        assertEquals(TunForwarded.State.NO_DATA, v)
        assertTrue(TunForwarded.deviceRouteDead(v))
        assertTrue(TunForwarded.deviceRouteDead(TunForwarded.State.FAILED))
    }

    @Test fun anIdlePhoneOrAShortWindowIsStillWaitingNeverDead() {
        assertEquals(TunForwarded.State.WAITING, TunForwarded.verdict(window(flows = 0, dataFlows = 0, down = 0, windowMs = 90_000)))
        assertEquals(TunForwarded.State.WAITING, TunForwarded.verdict(window(flows = 3, dataFlows = 0, down = 0, windowMs = 90_000)))
        assertEquals(TunForwarded.State.WAITING, TunForwarded.verdict(window(flows = 12, dataFlows = 0, down = 0, windowMs = 20_000)))
        // Some flow brought data back: not dead (it may still be slow).
        assertEquals(TunForwarded.State.WAITING, TunForwarded.verdict(window(flows = 12, dataFlows = 1, down = 3000, windowMs = 60_000)))
        assertFalse(TunForwarded.deviceRouteDead(TunForwarded.State.WAITING))
        assertFalse(TunForwarded.deviceRouteDead(TunForwarded.State.UNAVAILABLE))
    }

    private val connected = ConnectionState(status = ConnectionStatus.CONNECTED, attemptId = "a",
        lastVerifiedPath = ProbePath.ENGINE_PROXY)

    @Test fun aDeadDevicePathDegradesTheSessionAndEnginePortPassesDoNotRestoreIt() {
        val dead = ConnectionVerification.onDevicePathDead(connected, "a", "down 0 KB")
        assertEquals(ConnectionStatus.DEGRADED, dead.status)
        assertEquals("a", dead.devicePathDeadAttempt)
        assertTrue(dead.errorMessage!!.contains("carries nothing"))
        assertEquals(RouteVerification.DEGRADED, RouteVerification.of(dead))

        val enginePass = ConnectionVerification.afterCheck(dead, "a", true, 120, 1_000, path = ProbePath.ENGINE_PROXY)
        assertEquals(ConnectionStatus.DEGRADED, enginePass.status)

        // Traffic proven through the TUN brings it back.
        val tunPass = ConnectionVerification.afterCheck(dead, "a", true, 120, 1_000, path = ProbePath.TUN)
        assertEquals(ConnectionStatus.CONNECTED, tunPass.status)
        val seen = ConnectionVerification.afterCheck(dead.copy(deviceTrafficSeen = true), "a", true, 120, 1_000,
            path = ProbePath.ENGINE_PROXY)
        assertEquals(ConnectionStatus.CONNECTED, seen.status)
    }

    @Test fun anotherAttemptOrSeenDeviceTrafficIsLeftAlone() {
        assertEquals(connected, ConnectionVerification.onDevicePathDead(connected, "b", "x"))
        val seen = connected.copy(deviceTrafficSeen = true)
        assertEquals(seen, ConnectionVerification.onDevicePathDead(seen, "a", "x"))
        // A dead mark from an earlier attempt does not hold back a new attempt.
        val newAttempt = connected.copy(attemptId = "b", status = ConnectionStatus.VERIFYING, devicePathDeadAttempt = "a")
        assertEquals(ConnectionStatus.CONNECTED,
            ConnectionVerification.afterCheck(newAttempt, "b", true, 50, 1_000, path = ProbePath.ENGINE_PROXY).status)
    }
}
