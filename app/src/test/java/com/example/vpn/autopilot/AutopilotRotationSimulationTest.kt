package com.example.vpn.autopilot

import com.example.data.model.VlessProfile
import com.example.vpn.autopilot.AutopilotFixtures.IRANCELL
import com.example.vpn.autopilot.AutopilotFixtures.MCI
import com.example.vpn.netaware.NetworkProfileBook
import com.example.vpn.netaware.PathFamily
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The connected Autopilot on virtual time against a fake filtering network (design sections 4-5, P0 items 2, 3, 7):
 * every flow is cut [killMs] after it starts (the "three-minute" report of Irancell and MCI) or after [killBytes].
 * The real [AutopilotLoop], [RotationPolicy], [BurnedRoutes], [DiversityGuard], [WarmStandby] and make-before-break
 * preparation decide; the fake only says whether a path still carries traffic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutopilotRotationSimulationTest {
    private val pool = AutopilotFixtures.pool

    /** The fake network and the running session. */
    private class FakeNet(
        val scope: TestScope,
        val killMs: Long = 180_000L,
        val killBytes: Long = Long.MAX_VALUE,
        /** Received bytes per second while a path is alive. */
        val rateBps: Long = 200_000L,
        /** After this long on a path its rate drops to a tenth (a throttled flow), or never. */
        val throttleAfterMs: Long = Long.MAX_VALUE,
        val verifyMs: Long = 1_200L,
        val hotSwapMs: Long = 800L,
        val verifies: (List<VlessProfile>) -> List<Long?> = { paths -> paths.map { 900L } },
        val pool: List<VlessProfile> = AutopilotFixtures.pool
    ) {
        var current: VlessProfile = AutopilotFixtures.pool.first()
        var pathStartedAt = 0L
        var bytesBefore = 0L
        val deaths = mutableListOf<Pair<String, Long>>()
        val switches = mutableListOf<String>()
        val verifiedWhileOldAlive = mutableListOf<Boolean>()
        val leftAt = HashMap<String, Long>()
        val reusedTooSoon = mutableListOf<String>()
        val sessionsAtSwitch = mutableListOf<Long>()
        val now: Long get() = scope.testScheduler.currentTime
        fun age() = now - pathStartedAt
        fun pathBytes(): Long {
            val a = age().coerceAtMost(killMs)
            val fast = minOf(a, throttleAfterMs)
            val slow = (a - fast).coerceAtLeast(0)
            return (fast * rateBps + slow * rateBps / 10) / 1000
        }
        fun alive() = age() < killMs && pathBytes() < killBytes
        fun total() = bytesBefore + pathBytes()
        fun failedProbes() = if (alive()) 0 else 2

        fun hooks(stopAt: Long): AutopilotLoop.Hooks<VlessProfile> = AutopilotLoop.Hooks(
            running = { current },
            rxBytes = { total() },
            totalBytes = { total() },
            failedProbes = {
                if (!alive() && deaths.none { it.first == current.id && it.second >= pathStartedAt }) deaths += current.id to now
                failedProbes()
            },
            candidates = { pool },
            resolve = { it },
            verify = { paths -> verifiedWhileOldAlive += alive(); delay(verifyMs); verifies(paths) },
            switchTo = { owner, _, _, _ ->
                delay(hotSwapMs)
                sessionsAtSwitch += age()
                switches += "${current.id}>${owner.id}"
                leftAt[current.id] = now
                leftAt[owner.id]?.let { if (now - it < BurnedRoutes.MIN_COOLDOWN_MS) reusedTooSoon += owner.id }
                bytesBefore = total(); current = owner; pathStartedAt = now
                AutopilotLoop.SwitchResult.SWAPPED
            },
            stop = { now >= stopAt }
        )
    }

    private fun loop(scope: TestScope, network: String, hard: Boolean, plan: () -> RotationPolicy.Plan,
                     burned: BurnedRoutes = BurnedRoutes { scope.testScheduler.currentTime },
                     standby: WarmStandby<VlessProfile> = WarmStandby { scope.testScheduler.currentTime }) =
        AutopilotLoop<VlessProfile>(network, hard, { scope.testScheduler.currentTime }, burned, standby,
            routeId = { it.id }, signature = DiversityGuard::signatureOf, label = { it.id }, planFor = plan)

    @Test fun thirtyMinutesOnAThreeMinuteKillerWithoutASingleDeath() = runTest {
        // Nine routes on distinct hosts: with a rotation every ~2.3 min and a 10 min rest, a free route always exists.
        val bigPool = AutopilotFixtures.pool + listOf(AutopilotFixtures.reality("r3"), AutopilotFixtures.ws("w3"), AutopilotFixtures.grpc("g3"))
        val net = FakeNet(this, pool = bigPool)
        val random = Random(463)
        val loop = loop(this, IRANCELL, hard = true, plan = {
            RotationPolicy.plan(emptyList(), emptyList(), hard = true, lastDeathAt = 0, now = 0, pick = random.nextDouble(), jitter = random.nextDouble())
        })
        loop.run(net.hooks(stopAt = 30 * 60_000L))
        assertTrue("no flow reached the kill window: ${net.deaths}", net.deaths.isEmpty())
        assertTrue("${net.switches.size} switches", net.switches.size in 11..17)
        assertTrue("every switch came before the 180 s kill window: ${net.sessionsAtSwitch}", net.sessionsAtSwitch.all { it < 180_000L })
        assertTrue("every switch after at least the jittered 120 s floor: ${net.sessionsAtSwitch}",
            net.sessionsAtSwitch.all { it >= (RotationPolicy.DEFAULT_MIN_MS * (1 - RotationPolicy.JITTER)).toLong() })
        assertTrue("the jitter varies the interval", net.sessionsAtSwitch.distinct().size > 3)
        assertTrue("make-before-break: each next path was proven while the old one still carried traffic",
            net.verifiedWhileOldAlive.all { it })
        assertTrue("a route left rests at least 10 minutes: ${net.reusedTooSoon}", net.reusedTooSoon.isEmpty())
        val sigs = loop.rotations.mapNotNull { r -> r.to }.map { id -> DiversityGuard.signatureOf(bigPool.first { it.id == id }) }
        assertTrue(DiversityGuard.diverse(sigs) { it })
        println("autopilot-sim: 30 min, ${net.switches.size} rotations, session at switch ${net.sessionsAtSwitch.min() / 1000}-" +
            "${net.sessionsAtSwitch.max() / 1000} s, dead window per switch ${net.hotSwapMs} ms, 0 deaths")
    }

    @Test fun withoutTheAutopilotTheSameNetworkKillsEveryFlowAtThreeMinutes() = runTest {
        // Control: a plan with no timed rotation (a healthy-network plan) on the same killer network: deaths every 180 s.
        val net = FakeNet(this)
        val loop = loop(this, IRANCELL, hard = false, plan = { RotationPolicy.Plan(null, null, RotationPolicy.Basis.OFF) })
        // Early triggers stay on: the two failed probes after the death switch away (the failover's job, here simulated).
        loop.run(net.hooks(stopAt = 10 * 60_000L))
        assertTrue("deaths ${net.deaths.size}", net.deaths.size >= 3)
    }

    @Test fun learnedVolumeToDeathRotatesBeforeTheVolumeKill() = runTest {
        val store = AutopilotFixtures.MemoryStore()
        val book = NetworkProfileBook(store.load, store.save, clock = { testScheduler.currentTime })
        // MCI here kills flows after ~20 MB, whatever the time.
        listOf(20_000_000L, 21_000_000L, 24_000_000L).forEachIndexed { i, b ->
            book.recordMidSessionDeath(MCI, "fp$i", PathFamily.Family.TCP, sessionMs = 400_000L, bytes = b)
        }
        val net = FakeNet(this, killMs = Long.MAX_VALUE, killBytes = 20_000_000L, rateBps = 200_000L)
        val loop = loop(this, MCI, hard = false, plan = {
            val p = book.profile(MCI)
            RotationPolicy.plan(p.deathMs, p.deathBytes, hard = false, lastDeathAt = p.lastDeathAt, now = testScheduler.currentTime, pick = 0.5, jitter = 0.5)
        })
        assertEquals(14_000_000L, loop.plan.volumeBytes)
        loop.run(net.hooks(stopAt = 20 * 60_000L))
        assertTrue("no volume death: ${net.deaths}", net.deaths.isEmpty())
        assertTrue(loop.rotations.any { it.reason == RotationPolicy.Reason.VOLUME })
    }

    @Test fun eachNetworkLearnsItsOwnKillWindow() {
        var now = 1_800_000_000_000L
        val store = AutopilotFixtures.MemoryStore()
        val book = NetworkProfileBook(store.load, store.save, clock = { now })
        listOf(150_000L, 160_000L, 175_000L).forEach { now += 600_000; book.recordMidSessionDeath(IRANCELL, "fp$it", PathFamily.Family.TCP, sessionMs = it) }
        val irancell = book.profile(IRANCELL)
        val mci = book.profile(MCI)
        val pi = RotationPolicy.plan(irancell.deathMs, irancell.deathBytes, false, irancell.lastDeathAt, now, 0.5, 0.5)
        val pm = RotationPolicy.plan(mci.deathMs, mci.deathBytes, false, mci.lastDeathAt, now, 0.5, 0.5)
        assertEquals(RotationPolicy.Basis.LEARNED, pi.basis)
        assertEquals(120_000L, pi.intervalMs)                     // 10th percentile 150 s minus 20 %
        assertEquals("nothing learned on MCI and it looks healthy: no timed rotation", RotationPolicy.Basis.OFF, pm.basis)
        // A heavy verdict on MCI starts it on the default window instead.
        val pmHard = RotationPolicy.plan(mci.deathMs, mci.deathBytes, true, 0L, now, 0.0, 0.5)
        assertEquals(RotationPolicy.Basis.DEFAULT, pmHard.basis)
        assertEquals(120_000L, pmHard.intervalMs)
        // A day without deaths and no hard verdict: Irancell backs off to early triggers only.
        val later = now + RotationPolicy.HEALTHY_AFTER_MS
        assertEquals(RotationPolicy.Basis.OFF, RotationPolicy.plan(irancell.deathMs, irancell.deathBytes, false, irancell.lastDeathAt, later, 0.5, 0.5).basis)
    }

    @Test fun aThrottledFlowIsLeftEarlyOnTheThroughputTrigger() = runTest {
        val net = FakeNet(this, killMs = 400_000L, throttleAfterMs = 60_000L)
        val loop = loop(this, IRANCELL, hard = false, plan = { RotationPolicy.Plan(300_000L, null, RotationPolicy.Basis.LEARNED) })
        loop.run(net.hooks(stopAt = 150_000L))
        val first = loop.rotations.first()
        assertEquals(RotationPolicy.Reason.THROUGHPUT_DROP, first.reason)
        assertTrue("left ${first.sessionMs} ms in, soon after the 60 s throttle", first.sessionMs in 60_000L..90_000L)
    }

    @Test fun whenNoNextPathVerifiesTheRunningPathIsKeptAndRetriedLater() = runTest {
        val net = FakeNet(this, verifies = { paths -> paths.map { null } })
        val loop = loop(this, IRANCELL, hard = true, plan = { RotationPolicy.Plan(60_000L, null, RotationPolicy.Basis.DEFAULT) })
        loop.run(net.hooks(stopAt = 100_000L))
        assertTrue(net.switches.isEmpty())
        assertEquals("r1", net.current.id)
        val failed = loop.rotations.filter { it.result == AutopilotLoop.SwitchResult.FAILED }
        assertTrue(failed.size >= 2)
        assertTrue("retries are spaced", failed.zipWithNext().all { (a, b) -> b.atMs - a.atMs >= RotationPolicy.RETRY_AFTER_FAILED_PREPARE_MS })
    }

    @Test fun aManualStopEndsTheLoopWithinOneTick() = runTest {
        var stop = false
        val net = FakeNet(this)
        val hooks = net.hooks(Long.MAX_VALUE)
        val stoppable = AutopilotLoop.Hooks(hooks.running, hooks.rxBytes, hooks.totalBytes, hooks.rttMs, hooks.failedProbes,
            hooks.candidates, hooks.resolve, hooks.verify, hooks.switchTo, stop = { stop })
        val l = loop(this, IRANCELL, hard = true, plan = { RotationPolicy.Plan(120_000L, null, RotationPolicy.Basis.DEFAULT) })
        val job = launch { l.run(stoppable) }
        testScheduler.advanceTimeBy(30_000); testScheduler.runCurrent()
        stop = true
        val at = testScheduler.currentTime
        job.join()
        assertTrue("stopped ${testScheduler.currentTime - at} ms after the Stop", testScheduler.currentTime - at <= AutopilotLoop.TICK_MS)
        assertFalse(job.isActive)
    }

    @Test fun burnedRoutesRestTenMinutesAndDeathsLonger() {
        var t = 0L
        val b = BurnedRoutes { t }
        assertEquals(BurnedRoutes.MIN_COOLDOWN_MS, b.burn(IRANCELL, "r1", BurnedRoutes.Why.ROTATED))
        assertTrue(b.cooling(IRANCELL, "r1"))
        assertFalse("per network", b.cooling(MCI, "r1"))
        t += BurnedRoutes.MIN_COOLDOWN_MS - 1
        assertTrue(b.cooling(IRANCELL, "r1"))
        t += 1
        assertFalse(b.cooling(IRANCELL, "r1"))
        assertEquals(BurnedRoutes.DEATH_COOLDOWN_MS, b.burn(IRANCELL, "w1", BurnedRoutes.Why.DIED))
        assertTrue("a second burn rests longer", b.burn(IRANCELL, "r1", BurnedRoutes.Why.ROTATED) > BurnedRoutes.MIN_COOLDOWN_MS)
        // Never down to nothing: when every route rests, the one that is free soonest comes back.
        val b2 = BurnedRoutes { t }
        b2.burn(IRANCELL, "a", BurnedRoutes.Why.ROTATED)
        b2.burn(IRANCELL, "b", BurnedRoutes.Why.DIED)
        assertEquals(listOf("a"), b2.usable(IRANCELL, listOf("b", "a")) { it })
        assertEquals(listOf("c"), b2.usable(IRANCELL, listOf("b", "a", "c")) { it })
    }

    @Test fun diversityKeepsTwoConsecutivePathsOffTheSameHostSniProtocolAndCarrier() {
        val r1 = AutopilotFixtures.reality("r1", host = "same.example.org")
        val r1twin = AutopilotFixtures.reality("r1twin", host = "same.example.org")
        val w2 = AutopilotFixtures.ws("w2")
        val ordered = DiversityGuard.order(listOf(r1twin, w2), DiversityGuard.signatureOf(r1), null, DiversityGuard::signatureOf)
        assertEquals(listOf("w2"), ordered.map { it.id })
        // Only identical paths left: they are kept rather than leaving no path.
        assertEquals(listOf("r1twin"), DiversityGuard.order(listOf(r1twin), DiversityGuard.signatureOf(r1), null, DiversityGuard::signatureOf).map { it.id })
        // Same host but another carrier: allowed, but behind a fully different destination.
        val sameHostWs = AutopilotFixtures.ws("x", host = "same.example.org")
        assertEquals(listOf("w2", "x"), DiversityGuard.order(listOf(sameHostWs, w2), DiversityGuard.signatureOf(r1), null, DiversityGuard::signatureOf).map { it.id })
        assertFalse(DiversityGuard.signatureOf(r1).redacted.contains("example"))
    }
}
