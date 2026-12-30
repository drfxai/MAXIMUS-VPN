package com.example.vpn.netaware

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463 (build 222): a replacement check that never ran is never logged as "1 checked in 5-8 ms". */
class ReplacementCheckTest {
    @Test fun aBatchInWhichNothingRanIsNotRun() {
        assertEquals("core running", ReplacementCheck.notRunReason(listOf("core running", "core running")))
        assertNull("one path was really checked", ReplacementCheck.notRunReason(listOf("core running", null)))
        assertNull(ReplacementCheck.notRunReason(emptyList()))
    }

    @Test fun makeBeforeBreakReportsANonRunHonestly() = runTest {
        val clock = { testScheduler.currentTime }
        val prepared = MakeBeforeBreak<String>(clock = clock).prepare(listOf("a", "b"), { it },
            resolve = { it }, verify = { throw MakeBeforeBreak.NotRun("the VPN's Xray core is running") }, stop = { false })
        assertNull(prepared.winner)
        assertEquals("nothing was checked", 0, prepared.tried)
        assertEquals("the VPN's Xray core is running", prepared.notRun)
        assertEquals(MakeBeforeBreak.Switch.SEARCH_AFTER_TEARDOWN, prepared.switch)
        val line = prepared.describe { it }
        assertTrue(line, line.contains("not run"))
        assertFalse(line, line.contains("checked"))
    }

    @Test fun aRealFailureIsStillACheck() = runTest {
        val clock = { testScheduler.currentTime }
        val prepared = MakeBeforeBreak<String>(clock = clock).prepare(listOf("a"), { it },
            resolve = { it }, verify = { listOf(null) }, stop = { false })
        assertNull(prepared.notRun)
        assertEquals(1, prepared.tried)
    }
}
