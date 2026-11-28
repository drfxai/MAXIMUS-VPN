package com.example.ui.home

import com.example.data.model.OperationalMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 183 (Build 182 device test): the Unlock tab showed "Unlock DNS failed" with the last WARP error. */
class ModeFailureTest {
    @Test fun aFailureShowsOnlyInItsOwnMode() {
        assertTrue(HomeFailure.belongsTo(null, OperationalMode.UNLOCK))
        assertTrue(HomeFailure.belongsTo(OperationalMode.UNLOCK, OperationalMode.UNLOCK))
        assertFalse(HomeFailure.belongsTo(OperationalMode.entries.first { it != OperationalMode.UNLOCK }, OperationalMode.UNLOCK))
    }

    @Test fun aModeSwitchReleasesTheOldFailure() {
        val other = OperationalMode.entries.first { it != OperationalMode.UNLOCK }
        assertTrue(HomeFailure.releaseOnSwitch(other, OperationalMode.UNLOCK))
        assertFalse(HomeFailure.releaseOnSwitch(OperationalMode.UNLOCK, OperationalMode.UNLOCK))
    }
}
