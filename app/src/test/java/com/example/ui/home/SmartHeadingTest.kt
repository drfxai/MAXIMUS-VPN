package com.example.ui.home

import com.example.vpn.smart.SearchProgress
import com.example.vpn.smart.SearchStage
import com.example.vpn.smart.StageReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 183 (Build 182 device test): the heading went from "Stage F of G" back to "Stage C of G". */
class SmartHeadingTest {
    @Test fun theStageLetterNeverGoesBack() {
        val all = SearchStage.values()
        val late = all[all.size - 2]
        val early = all[2]
        val p = SearchProgress("a", all.map { s ->
            when (s) {
                late -> StageReport(s, StageReport.Outcome.FAILED)
                early -> StageReport(s, StageReport.Outcome.RUNNING)
                else -> StageReport(s)
            }
        })
        val h = SmartConnectRows.heading(p, early)
        assertTrue(h, h.startsWith("Stage ${late.letter} of"))
        assertTrue(h.contains(early.title))
        val fresh = SearchProgress("b", all.map { StageReport(it) })
        assertEquals(SmartConnectRows.heading(early), SmartConnectRows.heading(fresh, early))
    }
}
