package com.example.vpn.agent

import com.example.vpn.autopilot.NetworkConditions
import com.example.vpn.autopilot.NetworkConditions.Tri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.TimeZone

class AgentPolicyTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val t0 = 1_800_000_000_000L
    private val filtered = NetworkConditions(transport = "cellular", udp = Tri.NO, cloudflare = Tri.YES, sniFiltered = Tri.YES,
        dnsPoisoned = Tri.YES, internationalOk = 2, internationalTried = 3, domesticReachable = Tri.YES, measuredAt = t0)
    private val reality = AgentArm("reality", "tcp")
    private val ech = AgentArm("ech-cdn", "xhttp")

    @Test
    fun betaSamplesHaveTheRightMean() {
        val rnd = Random(1)
        val mean = (1..20_000).map { ThompsonBook.sampleBeta(3.0, 7.0, rnd) }.average()
        assertEquals(0.3, mean, 0.01)
        val small = (1..20_000).map { ThompsonBook.sampleBeta(0.5, 0.5, rnd) }.average()
        assertEquals(0.5, small, 0.02)
    }

    @Test
    fun learnsWhichArmWorksOnANetwork() {
        val p = AgentPolicy(PolicyParams(exploration = 0.0), Random(3))
        val ctx = AgentContext.of("cell:43235", filtered, t0, utc)
        repeat(20) { i ->
            p.learn(ctx, reality, 0.0, t0 + i, death = i % 2 == 0)
            p.learn(ctx, ech, AgentReward.of(true, 3_000), t0 + i)
        }
        val a = p.advice(ctx, ech, t0 + 100)
        val b = p.advice(ctx, reality, t0 + 100)
        assertTrue("ech $a > reality $b", a > 5 && b < -5)
        assertEquals("ech-cdn/xhttp", p.best("cell:43235", t0 + 100)!!.first)
    }

    @Test
    fun linearModelTransfersToANewNetworkWithTheSameFingerprint() {
        val p = AgentPolicy(PolicyParams(exploration = 0.0), Random(4))
        listOf("cell:43235", "cell:43211", "wifi:aa").forEach { n ->
            val ctx = AgentContext.of(n, filtered, t0, utc)
            repeat(15) { p.learn(ctx, ech, 0.9, t0); p.learn(ctx, reality, 0.05, t0) }
        }
        val fresh = AgentContext.of("cell:43220", filtered, t0, utc)
        assertTrue(p.advice(fresh, ech, t0) > p.advice(fresh, reality, t0) + 5)
    }

    @Test
    fun adviceStaysInsideItsBoundsForAnyInput() {
        val rnd = Random(9)
        val p = AgentPolicy(PolicyParams(exploration = 1.0, maxPoints = 15.0), rnd)
        repeat(3_000) { i ->
            val c = if (rnd.nextBoolean()) filtered else null
            val ctx = AgentContext.of("n${rnd.nextInt(5)}", c, t0 + i * 997L, utc)
            val arm = AgentArm(listOf("reality", "ech-cdn", "udp", "relay")[rnd.nextInt(4)], fragment = rnd.nextBoolean())
            p.learn(ctx, arm, rnd.nextDouble(), t0 + i, death = rnd.nextInt(10) == 0, weight = rnd.nextDouble() * 10)
            val a = p.advice(ctx, arm, t0 + i, conditionsPreference = rnd.nextGaussian() * 30)
            assertTrue("$a", a in -15.0..15.0 && !a.isNaN())
        }
        assertTrue(PolicyParams(maxPoints = 500.0).clamp().maxPoints <= PolicyParams.MAX_POINTS)
        assertTrue(PolicyParams.MAX_POINTS < com.example.vpn.autopilot.AutopilotScore.MAX_BONUS)
    }

    @Test
    fun noPositiveAdviceIntoWhatTheMeasurementRulesOutWithoutOwnEvidence() {
        val p = AgentPolicy(PolicyParams(exploration = 1.0), Random(5))
        val ctx = AgentContext.of("cell:1", filtered, t0, utc)
        // Optimistic cross-network evidence for UDP...
        val other = AgentContext.of("cell:2", filtered, t0, utc)
        repeat(30) { p.learn(other, AgentArm("udp"), 1.0, t0) }
        repeat(200) { assertTrue(p.advice(ctx, AgentArm("udp"), t0, conditionsPreference = -40.0) <= 0.0) }
        // ...but once it worked here itself, the agent may say so.
        repeat(5) { p.learn(ctx, AgentArm("udp"), 1.0, t0) }
        assertTrue(p.advice(ctx, AgentArm("udp"), t0, conditionsPreference = -40.0) > 0.0)
    }

    @Test
    fun quarantineSinksAndDeathsWeighDouble() {
        val p = AgentPolicy(PolicyParams(exploration = 0.0), Random(6))
        val ctx = AgentContext.of("cell:1", filtered, t0, utc)
        assertEquals(-p.params.maxPoints, p.advice(ctx, reality, t0, quarantined = true), 1e-9)
        p.learn(ctx, reality, 0.0, t0, death = true)
        assertEquals(2.0, p.thompson.get("cell:1", reality.key, t0, p.params.halfLifeMs).b, 1e-9)
    }

    @Test
    fun evidenceFadesWithTheHalfLife() {
        val p = AgentPolicy(PolicyParams(halfLifeMs = 1_000L).clamp(), Random(7))
        val ctx = AgentContext.of("cell:1", null, t0, utc)
        p.learn(ctx, reality, 1.0, t0)
        val hl = p.params.halfLifeMs
        assertEquals(0.5, p.thompson.get("cell:1", reality.key, t0 + hl, hl).a, 1e-6)
    }

    @Test
    fun armKeysRoundTripAndContextIsWellFormed() {
        val arm = AgentArm("ech-cdn", "xhttp", fragment = true, mux = false, sniPool = true)
        assertEquals("ech-cdn/xhttp+frag+sni", arm.key)
        assertEquals(arm, AgentArm.parse(arm.key))
        assertEquals(AgentArm("engine"), AgentArm.parse("engine"))
        val ctx = AgentContext.of("cell:43235", filtered, t0, utc)
        assertEquals(AgentContext.DIM, ctx.features.size)
        assertTrue(ctx.features.all { it in -1.0..1.0 })
        assertEquals(NetworkConditions.Severity.HEAVY, ctx.severity)
    }

    @Test
    fun rewardRespectsTheQualityFloor() {
        assertEquals(409L, AgentReward.FLOOR_KBPS)
        assertEquals(0.0, AgentReward.of(false), 0.0)
        assertEquals(0.2, AgentReward.of(true, 100), 1e-9)
        assertTrue(AgentReward.of(true, 20_000) > AgentReward.of(true, 1_000))
        assertTrue(AgentReward.of(true, null, 30_000) < AgentReward.of(true, null, 1_000))
    }

    @Test
    fun policyStateSurvivesAReload() {
        val p = AgentPolicy(PolicyParams(exploration = 0.0), Random(8))
        val ctx = AgentContext.of("cell:1", filtered, t0, utc)
        repeat(10) { p.learn(ctx, ech, 0.9, t0) }
        val q = AgentPolicy(rnd = Random(8)).apply { load(p.toJson()) }
        assertEquals(p.estimate(ctx, ech, t0, false).mean, q.estimate(ctx, ech, t0, false).mean, 1e-9)
    }
}
