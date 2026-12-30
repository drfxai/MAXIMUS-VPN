package com.example.vpn.safety

import com.example.data.model.OperationalMode
import com.example.vpn.safety.UnprotectedWarning.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463 (build 222): a failover's failed attempt or a Connect verified earlier is never released silently. */
class UnprotectedWarningTest {
    private fun decide(user: Boolean = true, failover: Boolean = false, verified: Boolean = false,
                       mode: OperationalMode = OperationalMode.DAILY, killSwitch: Boolean = false, protection: Boolean = true) =
        UnprotectedWarning.decide(protection, user, failover, verified, mode, killSwitch)

    @Test fun theUsersOwnConnectThatNeverWorkedIsReleasedAsBefore() {
        assertEquals(Decision.RELEASE, decide())
        assertTrue(UnprotectedWarning.releases(Decision.RELEASE))
    }

    @Test fun aFailoverAttemptIsHeldAndTheUserIsAsked() {
        // Build 222: the failover's attempt inherited userSession = true and released the block silently.
        assertEquals(Decision.WARN_AND_HOLD, decide(failover = true))
        assertFalse(UnprotectedWarning.releases(Decision.WARN_AND_HOLD))
        assertFalse(UnprotectedWarning.startedByUser(userSession = true, failoverStarted = true))
        assertTrue(UnprotectedWarning.startedByUser(userSession = true, failoverStarted = false))
    }

    @Test fun aConnectVerifiedEarlierIsNeverReleasedSilently() {
        assertEquals(Decision.WARN_AND_HOLD, decide(verified = true))
    }

    @Test fun modesKillSwitchAndAutomaticStartsKeepTheBlockUnchanged() {
        assertEquals(Decision.KEEP_BLOCK, decide(killSwitch = true))
        assertEquals(Decision.KEEP_BLOCK, decide(mode = OperationalMode.GOD_MODE, failover = true))
        assertEquals(Decision.KEEP_BLOCK, decide(user = false))
        assertEquals(Decision.NO_BLOCK, decide(protection = false, failover = true))
    }
}
