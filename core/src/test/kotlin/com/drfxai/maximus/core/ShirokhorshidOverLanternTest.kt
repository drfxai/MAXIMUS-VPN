package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.EngineBudgets
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse

class ShirokhorshidOverLanternTest {
    @Test fun keyRoundTripsAndStartsLanternFirst() {
        val e = EngineId.fromKey("shirokhorshid-lantern")
        assertEquals(EngineId.SHIROKHORSHID_OVER_LANTERN, e)
        assertEquals(listOf(EngineId.RADIANCE, EngineId.SHIROKHORSHID_EXE), e!!.sidecars)
        assertFalse(e.needsNode); assertFalse(e.isChain)
    }

    @Test fun budgetMatchesAndroidChainAndSmartOrderIsUnchanged() {
        assertEquals(140, EngineBudgets.seconds(EngineId.SHIROKHORSHID_OVER_LANTERN))
        assertFalse(EngineId.SHIROKHORSHID_OVER_LANTERN in SmartConnectPlanner.BUILT_IN_ORDER)
    }
}
