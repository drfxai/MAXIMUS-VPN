package com.example.vpn.smart

import com.example.vpn.diagnostics.FailureStage
import com.example.vpn.smart.QualityMonitor.Action
import com.example.vpn.verify.LegResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Smart Connect's quality monitor: slow Lantern rotates once, then the next candidate; manual picks never move. */
class QualityMonitorTest {
    private val slow = 1L * 1024
    private val fast = 100L * 1024

    private fun input(readings: List<Long?>, smart: Boolean = true, locked: Boolean = false, lantern: Boolean = true,
                      rotated: Boolean = false, actions: Int = 0) =
        QualityMonitor.Input(smart, locked, lantern, readings, rotated, actions)

    @Test fun oneSlowReadingOnlySchedulesARecheck() {
        assertEquals(Action.RECHECK, QualityMonitor.decide(input(listOf(slow))))
        assertEquals(Action.STAY, QualityMonitor.decide(input(listOf(fast))))
        assertEquals(Action.STAY, QualityMonitor.decide(input(listOf(slow, fast))))
        assertEquals("an unmeasured re-check is not slow", Action.STAY, QualityMonitor.decide(input(listOf(slow, null))))
    }

    @Test fun sustainedSlowLanternRotatesOnceThenMovesOn() {
        assertEquals(Action.ROTATE_LANTERN_EXIT, QualityMonitor.decide(input(listOf(slow, slow))))
        assertEquals(Action.NEXT_CANDIDATE, QualityMonitor.decide(input(listOf(slow, slow), rotated = true, actions = 1)))
        assertEquals(Action.NEXT_CANDIDATE, QualityMonitor.decide(input(listOf(slow, slow), lantern = false)))
        assertEquals(Action.STAY, QualityMonitor.decide(input(listOf(slow, slow), actions = QualityMonitor.MAX_ACTIONS)))
    }

    @Test fun theUsersOwnPickAndALockedExitNeverMove() {
        assertEquals(Action.STAY, QualityMonitor.decide(input(listOf(slow), smart = false)))
        assertEquals(Action.STAY, QualityMonitor.decide(input(listOf(slow, slow), smart = false)))
        assertEquals(Action.STAY, QualityMonitor.decide(input(listOf(slow, slow), locked = true)))
    }

    @Test fun aCutOffDownloadCountsAsALowerBoundRate() {
        assertEquals(64L * 1024, QualityMonitor.rate(LegResult.Passed(64 * 1024, 1_000), 10_000))
        assertEquals(1024L, QualityMonitor.rate(LegResult.Failed(FailureStage.TIMEOUT, 10 * 1024, false, "timeout"), 10_000))
        assertNull(QualityMonitor.rate(LegResult.NotTested("no reference"), 10_000))
        assertNull(QualityMonitor.rate(null, 10_000))
    }

    @Test fun aRecheckThatCarriedNothingIsNotMeasuredAndAvoidsCloudflare() {
        assertEquals(true, QualityMonitor.measured(LegResult.Passed(1024, 10)))
        assertEquals(true, QualityMonitor.measured(LegResult.Failed(FailureStage.TIMEOUT, 512, false, "cut")))
        assertEquals(false, QualityMonitor.measured(LegResult.Failed(FailureStage.TCP_CONNECT_FAILED, 0, false, "refused")))
        assertEquals(false, QualityMonitor.measured(LegResult.NotTested("x")))
        assertEquals(true, QualityMonitor.recheckTargets().isNotEmpty())
        assertEquals(true, QualityMonitor.recheckTargets().none { it.cloudflare })
    }
}
