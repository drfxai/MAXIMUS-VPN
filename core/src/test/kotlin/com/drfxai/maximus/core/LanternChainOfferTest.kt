package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.ipc.TunnelState
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class LanternChainOfferTest {
    private val all = EngineId.entries.toSet()

    @Test fun failedDirectPicksOfferTheSameEngineOverLantern() {
        assertEquals(EngineId.PSIPHON_OVER_LANTERN, SmartConnectPlanner.lanternChainOffer("psiphon", TunnelState.FAILED, all))
        assertEquals(EngineId.SHIROKHORSHID_OVER_LANTERN, SmartConnectPlanner.lanternChainOffer("shirokhorshid", TunnelState.FAILED, all))
    }

    @Test fun onlyAfterAFailure() {
        assertNull(SmartConnectPlanner.lanternChainOffer("psiphon", TunnelState.CONNECTED, all))
        assertNull(SmartConnectPlanner.lanternChainOffer("psiphon", null, all))
    }

    @Test fun neverForSmartConnectOtherPicksOrMissingEngines() {
        assertNull(SmartConnectPlanner.lanternChainOffer("smart", TunnelState.FAILED, all))
        assertNull(SmartConnectPlanner.lanternChainOffer("lantern", TunnelState.FAILED, all))
        assertNull(SmartConnectPlanner.lanternChainOffer("psiphon-lantern", TunnelState.FAILED, all))
        assertNull(SmartConnectPlanner.lanternChainOffer("psiphon", TunnelState.FAILED, all - EngineId.PSIPHON_OVER_LANTERN))
    }
}
