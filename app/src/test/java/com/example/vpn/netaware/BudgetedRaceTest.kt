package com.example.vpn.netaware

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Issue #463, section 3.3: first verified wins, losers cancelled, per-racer timeout, Stop ends everything at once. */
@OptIn(ExperimentalCoroutinesApi::class)
class BudgetedRaceTest {

    @Test fun firstVerifiedWinsAndLosersAreCancelled() = runTest {
        val cancelled = AtomicInteger(0)
        val race = BudgetedRace<String>(perRacerMs = 7_000, totalMs = 15_000, clock = { testScheduler.currentTime })
        val result = race.run(listOf(
            BudgetedRace.Racer("Tunnel Reality") { try { delay(5_000); "reality" } catch (e: CancellationException) { cancelled.incrementAndGet(); throw e } },
            BudgetedRace.Racer("Tunnel XHTTP") { delay(800); "xhttp" },
            BudgetedRace.Racer("Tunnel WS") { delay(300); null },
            BudgetedRace.Racer("gRPC") { try { awaitCancellation() } catch (e: CancellationException) { cancelled.incrementAndGet(); throw e } }
        ))
        runCurrent()
        assertEquals("xhttp", result.winner)
        assertEquals("Tunnel XHTTP", result.winnerLabel)
        assertEquals(800L, result.elapsedMs)
        assertEquals(BudgetedRace.Outcome.FAILED, result.laps[2].outcome)
        assertEquals(BudgetedRace.Outcome.CANCELLED, result.laps[0].outcome)
        assertEquals("both losers still running were cancelled", 2, cancelled.get())
        assertFalse(result.stopped)
    }

    @Test fun perRacerTimeoutIsEnforced() = runTest {
        val race = BudgetedRace<String>(perRacerMs = 7_000, totalMs = 30_000, clock = { testScheduler.currentTime })
        val result = race.run(listOf(
            BudgetedRace.Racer("stuck in preparing") { awaitCancellation() },
            BudgetedRace.Racer("slow but inside") { delay(6_500); "ok" }
        ))
        assertEquals("ok", result.winner)
        val late = race.run(listOf(BudgetedRace.Racer("stuck") { delay(60_000); "never" }))
        assertNull(late.winner)
        assertEquals(BudgetedRace.Outcome.TIMED_OUT, late.laps.single().outcome)
        assertEquals("no racer may hang past its timeout", 7_000L, late.elapsedMs)
    }

    @Test fun totalBudgetEndsTheRace() = runTest {
        val race = BudgetedRace<String>(perRacerMs = 20_000, totalMs = 15_000, clock = { testScheduler.currentTime })
        val result = race.run(listOf(BudgetedRace.Racer("a") { delay(19_000); "late" }))
        assertNull(result.winner)
        assertTrue(result.budgetExceeded)
        assertEquals(15_000L, result.elapsedMs)
    }

    @Test fun manualStopDuringTheRaceEndsItImmediately() = runTest {
        val stop = AtomicBoolean(false)
        val race = BudgetedRace<String>(perRacerMs = 7_000, totalMs = 30_000, clock = { testScheduler.currentTime })
        val pending = async {
            race.run(listOf(BudgetedRace.Racer("preparing") { awaitCancellation() }, BudgetedRace.Racer("b") { delay(6_000); "b" }),
                stop = { stop.get() })
        }
        advanceTimeBy(1_000)
        stop.set(true)
        advanceTimeBy(BudgetedRace.STOP_POLL_MS + 1)
        val result = pending.await()
        assertTrue(result.stopped)
        assertNull("a Stop always wins: nothing is adopted", result.winner)
        assertTrue("stopped within one poll, not at a timeout (${result.elapsedMs} ms)", result.elapsedMs <= 1_000 + BudgetedRace.STOP_POLL_MS + 1)
    }

    @Test fun aStopBeforeTheStartRunsNothing() = runTest {
        val ran = AtomicBoolean(false)
        val result = BudgetedRace<String>().run(listOf(BudgetedRace.Racer("x") { ran.set(true); "x" }), stop = { true })
        assertTrue(result.stopped)
        assertFalse(ran.get())
    }

    @Test fun settleKeepsEveryAnswerWithinTheBudgets() = runTest {
        val race = BudgetedRace<String>(perRacerMs = 5_000, totalMs = 5_500, clock = { testScheduler.currentTime })
        val answers = race.settle(listOf(
            BudgetedRace.Racer("a") { delay(100); "203.0.113.1" },
            BudgetedRace.Racer("b") { delay(9_000); "late" },
            BudgetedRace.Racer("c") { null },
            BudgetedRace.Racer("d") { throw java.io.IOException("resolver blocked") }
        ))
        assertEquals(listOf("203.0.113.1", null, null, null), answers)
    }

    @Test fun describeHasTimingsAndNoAddress() = runTest {
        val race = BudgetedRace<String>(perRacerMs = 7_000, totalMs = 15_000, clock = { testScheduler.currentTime })
        val text = race.run(listOf(BudgetedRace.Racer("Tunnel XHTTP") { delay(812); "203.0.113.5" })).describe()
        assertTrue(text, text.contains("Tunnel XHTTP won in 812 ms"))
        assertFalse(text.contains("203.0.113.5"))
    }
}
