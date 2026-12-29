package com.example.vpn.netaware

import com.example.data.model.VlessProfile
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #463, section 3.6 (gap left by the first pass): failover tore the tunnel down first and then searched, so the
 * user sat on a dead tunnel for the whole search. With [MakeBeforeBreak] the replacement carries a real request through
 * a separate test core while the old tunnel stands, and only then is the tunnel rebuilt on it. Each test is named after
 * the failure mode it guards against; the fake tunnel records what happened in which order, on virtual time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FailoverMakeBeforeBreakTest {
    private val reality = NetAwareFixtures.reality()
    private val xhttp = NetAwareFixtures.xhttp()
    private val ws = NetAwareFixtures.ws()
    private val grpc = NetAwareFixtures.grpc()
    private val hy2 = NetAwareFixtures.hy2()

    /** The running tunnel and what happened to it. */
    private class FakeTunnel {
        var oldUp = true
        var running: String? = "tunnel-reality"
        val events = mutableListOf<String>()
    }

    /** Fake network: per config id, the latency of a real request, or null when it carries nothing. */
    private fun verifier(tunnel: FakeTunnel, latency: Map<String, Long?>, slowMs: Long = 7_000L): suspend (List<VlessProfile>) -> List<Long?> = { paths ->
        tunnel.events += "verify ${paths.joinToString(",") { it.id }} oldUp=${tunnel.oldUp}"
        val worst = paths.maxOf { latency[it.id] ?: slowMs }
        delay(worst)
        paths.map { latency[it.id] }
    }

    /** The switch: the old tunnel stops only here (the service's connect tears it down and builds the TUN again). */
    private fun switcher(tunnel: FakeTunnel, rebuildMs: Long = 1_500L, onSwitch: (MakeBeforeBreak.Prepared<VlessProfile>) -> Unit = {}):
        suspend (MakeBeforeBreak.Prepared<VlessProfile>) -> Unit = { prepared ->
        onSwitch(prepared)
        tunnel.events += "stop old"
        tunnel.oldUp = false
        delay(rebuildMs)
        tunnel.running = prepared.winner?.owner?.id ?: "search"
        tunnel.events += "start ${tunnel.running}"
    }

    @Test fun replacementIsVerifiedBeforeTheOldTunnelIsStopped() = runTest {
        val tunnel = FakeTunnel()
        val mbb = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime })
        val prepared = mbb.run(listOf(ws, xhttp), { it.name }, resolve = { it },
            verify = verifier(tunnel, mapOf("tunnel-ws" to 1_100L, "tunnel-xhttp" to 900L)), stop = { false },
            switchTo = switcher(tunnel))
        assertEquals(MakeBeforeBreak.Switch.VERIFIED_SWAP, prepared.switch)
        assertEquals("the fastest verified replacement wins", "tunnel-xhttp", prepared.winner?.owner?.id)
        assertEquals(listOf("tunnel-ws"), prepared.runnersUp.map { it.owner.id })
        assertTrue("verified while the old tunnel stood: ${tunnel.events}", tunnel.events.first().endsWith("oldUp=true"))
        assertEquals(listOf("stop old", "start tunnel-xhttp"), tunnel.events.drop(1))
    }

    @Test fun deadWindowIsOnlyTheRebuildWhenTheReplacementWasVerified() = runTest {
        val tunnel = FakeTunnel()
        val clock = { testScheduler.currentTime }
        var stoppedAt = -1L
        MakeBeforeBreak<VlessProfile>(clock = clock).run(listOf(xhttp, ws), { it.name }, resolve = { it },
            verify = verifier(tunnel, mapOf("tunnel-xhttp" to 900L, "tunnel-ws" to 1_100L)), stop = { false },
            switchTo = switcher(tunnel, rebuildMs = 1_500L) { stoppedAt = clock() })
        val dead = clock() - stoppedAt
        assertEquals("tunnel down only for the rebuild", 1_500L, dead)
        // The old flow: teardown first, then the same race, then the rebuild: the race sat inside the dead window.
        val oldFlowDead = 1_100L + 1_500L
        assertTrue(dead < oldFlowDead)
        assertTrue("preparation within its budget", stoppedAt <= MakeBeforeBreak.PREPARE_MS)
    }

    @Test fun nothingVerifiedFallsBackToTheSearchAfterTeardownAndSaysSo() = runTest {
        val tunnel = FakeTunnel()
        var seen: MakeBeforeBreak.Prepared<VlessProfile>? = null
        val prepared = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).run(listOf(ws, xhttp), { it.name },
            resolve = { it }, verify = verifier(tunnel, emptyMap(), slowMs = 2_000L), stop = { false },
            switchTo = switcher(tunnel) { seen = it })
        assertEquals(MakeBeforeBreak.Switch.SEARCH_AFTER_TEARDOWN, prepared.switch)
        assertNotNull("the failover search still runs", seen)
        assertEquals(2, prepared.tried)
        assertTrue(prepared.describe { it.name }.contains("no replacement verified"))
        assertEquals("search", tunnel.running)
    }

    @Test fun manualStopDuringPreparationWinsAtOnceAndNothingIsSwitched() = runTest {
        val tunnel = FakeTunnel()
        var stopped = false
        launch { delay(1_000L); stopped = true }
        var switched = false
        val prepared = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).run(listOf(ws, xhttp), { it.name },
            resolve = { it }, verify = verifier(tunnel, emptyMap(), slowMs = 60_000L), stop = { stopped },
            switchTo = { switched = true })
        assertEquals(MakeBeforeBreak.Switch.STOPPED, prepared.switch)
        assertTrue("stopped after ${prepared.elapsedMs} ms", prepared.elapsedMs <= 1_000L + 2 * BudgetedRace.STOP_POLL_MS)
        assertFalse("a stopped preparation never switches", switched)
        assertTrue("the preparation itself never touches the old tunnel", tunnel.oldUp)
    }

    @Test fun stopBeforeThePreparationStartsReturnsAtOnce() = runTest {
        val prepared = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).prepare(listOf(ws), { it.name },
            resolve = { it }, verify = { listOf(1L) }, stop = { true })
        assertEquals(MakeBeforeBreak.Switch.STOPPED, prepared.switch)
        assertEquals(0L, prepared.elapsedMs)
    }

    @Test fun stuckReplacementCannotHoldThePreparationPastItsBudget() = runTest {
        val tunnel = FakeTunnel()
        val prepared = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).prepare(listOf(ws, xhttp), { it.name },
            resolve = { it }, verify = verifier(tunnel, emptyMap(), slowMs = Long.MAX_VALUE / 2), stop = { false })
        assertEquals(MakeBeforeBreak.Switch.SEARCH_AFTER_TEARDOWN, prepared.switch)
        assertTrue("prepared for ${prepared.elapsedMs} ms", prepared.elapsedMs <= MakeBeforeBreak.PREPARE_MS)
    }

    @Test fun slowDnsForOneReplacementDoesNotEliminateTheOthers() = runTest {
        val tunnel = FakeTunnel()
        val prepared = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).prepare(listOf(ws, xhttp), { it.name },
            resolve = { p -> if (p.id == "tunnel-ws") { delay(60_000L); p } else p },
            verify = verifier(tunnel, mapOf("tunnel-ws" to 300L, "tunnel-xhttp" to 900L)), stop = { false })
        assertEquals("tunnel-xhttp", prepared.winner?.owner?.id)
        assertTrue(prepared.laps.any { it.contains("unresolved") })
        assertTrue(prepared.elapsedMs <= MakeBeforeBreak.PREPARE_MS)
    }

    @Test fun replacementCandidatesPutTheFailoverPickFirstAndLeaveOutTheDeadPathAndUdp() {
        val udpFiltered = true
        val candidates = MakeBeforeBreak.candidates(first = ws, scored = listOf(hy2, reality, ws, xhttp, grpc),
            exclude = setOf("tunnel-reality"), id = { it.id },
            skip = { udpFiltered && NetAwareFixtures.family(it) == PathFamily.Family.UDP })
        assertEquals(listOf("tunnel-ws", "tunnel-xhttp", "grpc-fast"), candidates.map { it.id })
        assertTrue(candidates.size <= MakeBeforeBreak.WIDTH)
        assertNull(MakeBeforeBreak.candidates<VlessProfile>(null, emptyList(), emptySet(), { it.id }, { false }).firstOrNull())
    }
}
