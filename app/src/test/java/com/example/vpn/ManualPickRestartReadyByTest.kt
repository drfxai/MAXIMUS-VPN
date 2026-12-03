package com.example.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A restart of a manual pick keeps the first window as a floor and still honours the restarted attempt's later window. */
class ManualPickRestartReadyByTest {
    private val since = 1_000_000L

    @Test fun aRestartedTorPickWaitsForItsStillAdvancingBootstrap() {
        val firstWindow = since + 180_000L          // first attempt: "ready within 180s"
        val restartedBootstrap = since + 300_000L   // restarted attempt: bootstrap 68 %, still advancing
        val readyBy = ConnectDeadline.manualReadyBy(firstWindow, restartedBootstrap)
        assertEquals(restartedBootstrap, readyBy)
        val budget = ConnectDeadline.effectiveBudget(ConnectDeadline.ENGINE_MS, since, readyBy, manual = true)
        assertEquals(restartedBootstrap + ConnectDeadline.VERIFY_MARGIN_MS - since, budget)
    }

    @Test fun theFirstWindowStaysAFloorAfterARestart() {
        assertEquals(since + 180_000L, ConnectDeadline.manualReadyBy(since + 180_000L, since + 60_000L))
        assertEquals(since + 180_000L, ConnectDeadline.manualReadyBy(since + 180_000L, null))
        assertEquals(since + 60_000L, ConnectDeadline.manualReadyBy(null, since + 60_000L))
        assertNull(ConnectDeadline.manualReadyBy(null, null))
    }
}
