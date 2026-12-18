package com.example.vpn.smart

import com.example.data.model.ConnectionStatus
import com.example.vpn.ConnectDeadline
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.sidecar.PsiphonSidecar
import com.example.vpn.sidecar.RadianceSidecar
import com.example.vpn.sidecar.ShirokhorshidSidecar
import com.example.vpn.sidecar.TorSidecar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 184: Psiphon and Shir o Khorshid search up to 3 minutes in Smart Connect only, and are retried every 5 minutes. */
class SmartLongSearchTest {
    private val psiphon = listOf(PsiphonSidecar.ID)
    private val sok = listOf(ShirokhorshidSidecar.ID)

    @Test fun smartConnectGivesPsiphonAndShirOKhorshidThreeMinutes() {
        assertEquals(180_000L, ConnectDeadline.budgetFor(psiphon, manual = false, directPsiphon = true, smart = true))
        assertEquals(180_000L, ConnectDeadline.budgetFor(sok, manual = false, directPsiphon = false, smart = true))
        assertEquals(180_000L, SmartLongSearch.budgetMs(ConnectDeadline.ENGINE_MS, psiphon, smart = true, manual = false))
    }

    @Test fun manualPicksAndOtherSessionsKeepTodaysBudgets() {
        // The user's own pick: unchanged (its region rotation for direct Psiphon, the engine window otherwise).
        assertEquals(ConnectDeadline.budgetFor(psiphon, manual = true, directPsiphon = true),
            ConnectDeadline.budgetFor(psiphon, manual = true, directPsiphon = true, smart = true))
        assertEquals(ConnectDeadline.PSIPHON_MANUAL_MS, ConnectDeadline.budgetFor(psiphon, manual = true, directPsiphon = true, smart = true))
        // Build 201: a manual Shir o Khorshid pick gets the same window as direct Psiphon (Build 200 Iran rig: cut at 42 s).
        assertEquals(ConnectDeadline.SHIROKHORSHID_MANUAL_MS, ConnectDeadline.budgetFor(sok, manual = true, directPsiphon = false, smart = true))
        // Not Smart Connect (auto failover, Always-on): unchanged.
        assertEquals(ConnectDeadline.ENGINE_MS, ConnectDeadline.budgetFor(psiphon, manual = false, directPsiphon = true))
        assertEquals(ConnectDeadline.ENGINE_MS, ConnectDeadline.budgetFor(sok, manual = false, directPsiphon = false, smart = false))
    }

    @Test fun otherEnginesAndChainsAreNotLengthened() {
        assertEquals(ConnectDeadline.ENGINE_MS, ConnectDeadline.budgetFor(listOf(AetherSidecar.ID), manual = false, directPsiphon = false, smart = true))
        assertEquals(ConnectDeadline.TOR_MS, ConnectDeadline.budgetFor(listOf(TorSidecar.ID), manual = false, directPsiphon = false, smart = true))
        // Psiphon over Lantern keeps the chain budget; Shir o Khorshid over Lantern its own chain budget.
        assertEquals(ConnectDeadline.CHAIN_MS, ConnectDeadline.budgetFor(listOf(PsiphonSidecar.ID, RadianceSidecar.id), manual = false,
            directPsiphon = false, smart = true))
        assertEquals(ConnectDeadline.SHIROKHORSHID_CHAIN_MS, ConnectDeadline.budgetFor(listOf(ShirokhorshidSidecar.ID, RadianceSidecar.id),
            manual = false, directPsiphon = false, smart = true))
        assertFalse(SmartLongSearch.applies(emptyList(), smart = true, manual = false))
    }

    @Test fun theEngineWindowLeavesRoomForTheTrafficCheck() {
        val window = SmartLongSearch.engineWindowMs(ShirokhorshidSidecar.SCAN_READY_TIMEOUT_MS, ShirokhorshidSidecar.ID, smart = true, manual = false)
        assertEquals(SmartLongSearch.ATTEMPT_MS - ConnectDeadline.VERIFY_MARGIN_MS, window)
        assertTrue(window + ConnectDeadline.VERIFY_MARGIN_MS <= SmartLongSearch.ATTEMPT_MS)
        // Never shorter than the engine's own window; unchanged for a manual pick, a chain hop or another engine.
        assertEquals(500_000L, SmartLongSearch.engineWindowMs(500_000L, PsiphonSidecar.ID, smart = true, manual = false))
        assertEquals(120_000L, SmartLongSearch.engineWindowMs(120_000L, ShirokhorshidSidecar.ID, smart = true, manual = true))
        assertEquals(120_000L, SmartLongSearch.engineWindowMs(120_000L, ShirokhorshidSidecar.ID, smart = true, manual = false, chained = true))
        assertEquals(120_000L, SmartLongSearch.engineWindowMs(120_000L, AetherSidecar.ID, smart = true, manual = false))
        assertEquals(120_000L, SmartLongSearch.engineWindowMs(120_000L, PsiphonSidecar.ID, smart = false, manual = false))
    }

    @Test fun theRecoverySearchWindowGrowsOnlyForSmartConnect() {
        assertEquals(180_000L, RecoveryAttemptPolicy.window(PsiphonSidecar.ID, 300_000, smartLongSearch = true))
        assertEquals(180_000L, RecoveryAttemptPolicy.window(ShirokhorshidSidecar.ID, 300_000, smartLongSearch = true))
        assertEquals(90_000L, RecoveryAttemptPolicy.window(PsiphonSidecar.ID, 300_000))
        assertEquals(90_000L, RecoveryAttemptPolicy.window("masque", 300_000, smartLongSearch = true))
        assertEquals(RecoveryAttemptPolicy.TOR_WINDOW_MS, RecoveryAttemptPolicy.window("tor", 500_000, smartLongSearch = true))
        // Never past what is left of the search.
        assertEquals(70_000L, RecoveryAttemptPolicy.window(PsiphonSidecar.ID, 70_000, smartLongSearch = true))
    }

    @Test fun aFailedSmartSearchIsRetriedEveryFiveMinutesAtMostSixTimes() {
        assertEquals(5 * 60_000L, SmartLongSearch.RETRY_INTERVAL_MS)
        assertTrue(SmartLongSearch.retryAfterGiveUp(smart = true, manual = false, exitLocked = false, serviceStays = true, retriesSoFar = 0))
        assertTrue(SmartLongSearch.retryAfterGiveUp(smart = true, manual = false, exitLocked = false, serviceStays = true,
            retriesSoFar = SmartLongSearch.MAX_RETRIES - 1))
        assertFalse(SmartLongSearch.retryAfterGiveUp(smart = true, manual = false, exitLocked = false, serviceStays = true,
            retriesSoFar = SmartLongSearch.MAX_RETRIES))
    }

    @Test fun noRetryOutsideSmartConnect() {
        // The user's own pick never falls back and is never retried; nor a locked exit, nor a service that ended.
        assertFalse(SmartLongSearch.retryAfterGiveUp(smart = true, manual = true, exitLocked = false, serviceStays = true, retriesSoFar = 0))
        assertFalse(SmartLongSearch.retryAfterGiveUp(smart = false, manual = false, exitLocked = false, serviceStays = true, retriesSoFar = 0))
        assertFalse(SmartLongSearch.retryAfterGiveUp(smart = true, manual = false, exitLocked = true, serviceStays = true, retriesSoFar = 0))
        assertFalse(SmartLongSearch.retryAfterGiveUp(smart = true, manual = false, exitLocked = false, serviceStays = false, retriesSoFar = 0))
    }

    @Test fun aRetryFiresOnlyWhileTheSessionStillWaits() {
        assertTrue(SmartLongSearch.retryDue(smart = true, manual = false, current = true, status = ConnectionStatus.FAILED))
        // The user stopped or connected again, the session left Smart Connect, or something already connected.
        assertFalse(SmartLongSearch.retryDue(smart = true, manual = false, current = false, status = ConnectionStatus.FAILED))
        assertFalse(SmartLongSearch.retryDue(smart = false, manual = false, current = true, status = ConnectionStatus.FAILED))
        assertFalse(SmartLongSearch.retryDue(smart = true, manual = true, current = true, status = ConnectionStatus.FAILED))
        listOf(ConnectionStatus.CONNECTED, ConnectionStatus.DISCONNECTED, ConnectionStatus.CONNECTING, ConnectionStatus.DEGRADED).forEach {
            assertFalse("$it", SmartLongSearch.retryDue(smart = true, manual = false, current = true, status = it))
        }
    }

    private fun source(path: String): String =
        listOf("src/main/java/com/example/$path", "app/src/main/java/com/example/$path").map { java.io.File(it) }
            .first { it.isFile }.readText()

    @Test fun theServiceAppliesTheLongerSearchAndTheRetryOnlyToSmartConnect() {
        val service = source("vpn/RayVpnService.kt")
        assertTrue(service.contains("SmartLongSearch.applies(listOf(engine.id),\n                smart = smartStarted, manual = exactSession)"))
        assertTrue(service.contains("smartLongSearch = smartStarted && !exactSession"))
        assertTrue(service.contains("SmartLongSearch.retryAfterGiveUp(smart = smartStarted, manual = manual,"))
        assertTrue(service.contains("scheduleSmartRetry(lifecycle.current(), manual = exactSession,"))
        // The timer ends with the user's Stop, a new Connect and Unlock.
        assertTrue(service.split("cancelSmartRetry()").size - 1 >= 4)
        val lab = source("vpn/lab/LabController.kt")
        assertTrue(lab.contains("RecoveryAttemptPolicy.window(engine?.id, remaining, smartLongSearch)"))
    }

    @Test fun aRetryStartsDirectPsiphonFirst() {
        assertEquals(ConfigFreeMethod.PSIPHON.id, SmartLongSearch.retryProfile { true })
        assertEquals(ConfigFreeMethod.SHIROKHORSHID.id, SmartLongSearch.retryProfile { it != ConfigFreeMethod.PSIPHON.id })
        assertNull(SmartLongSearch.retryProfile { false })
        assertTrue(SmartLongSearch.scheduledText(2).contains("2 of ${SmartLongSearch.MAX_RETRIES}"))
    }
}
