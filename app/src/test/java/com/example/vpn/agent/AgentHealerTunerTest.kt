package com.example.vpn.agent

import com.example.data.model.AppSettings
import com.example.vpn.netaware.ConnectBudget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class AgentHealerTunerTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun dead(fp: String, pinned: Boolean = false) = ConfigHealth(fp, consecutiveFailures = 8, networksFailed = 2,
        lastSuccessAt = now - 5 * day, pinned = pinned)

    @Test
    fun deadConfigIsSoftQuarantinedButNeverThePinnedPick() {
        val plan = SelfHealer().plan(HealthSnapshot(now, "cell:1", configs = listOf(dead("a"), dead("pin", pinned = true),
            ConfigHealth("b", 8, 1, now - 5 * day), ConfigHealth("c", 8, 3, now - day))))
        assertEquals(listOf("a"), plan.filter { it.kind == HealAction.Kind.QUARANTINE_CONFIG }.map { it.target })
    }

    @Test
    fun stuckCoreOnlyWhenTheWatchdogIsNotAlreadyOnIt() {
        val h = SelfHealer()
        assertTrue(h.plan(HealthSnapshot(now, noTrafficForMs = 90_000)).any { it.kind == HealAction.Kind.RESTART_CORE })
        assertFalse(h.plan(HealthSnapshot(now, noTrafficForMs = 90_000, watchdogActive = true)).any { it.kind == HealAction.Kind.RESTART_CORE })
        assertFalse(h.plan(HealthSnapshot(now, noTrafficForMs = 20_000)).any { it.kind == HealAction.Kind.RESTART_CORE })
        assertTrue(h.plan(HealthSnapshot(now, connectingForMs = 130_000)).any { it.kind == HealAction.Kind.RESTART_CORE })
    }

    @Test
    fun dnsSubscriptionsSettingsCleanIpAndAllFailingRules() {
        val plan = SelfHealer().plan(HealthSnapshot(now, "cell:1", dohMeasured = true, dohInUse = "1.1.1.1",
            dohReachable = listOf("8.8.8.8"), subscriptionLastOkAt = now - 2 * day,
            settingIssues = listOf(SettingsDoctor.Issue("mtu", "bad")), cdnFailuresLastHour = 4, cleanIpLastScanAt = now - 10 * day,
            kindsFailedRecently = 4, anySuccessRecently = false, aggregatesConsistent = false))
        val kinds = plan.map { it.kind }.toSet()
        assertTrue(kinds.containsAll(setOf(HealAction.Kind.SWITCH_DOH, HealAction.Kind.REFRESH_SUBSCRIPTION, HealAction.Kind.RESET_SETTING,
            HealAction.Kind.RESCAN_CLEAN_IP, HealAction.Kind.PREFER_RESILIENT)))
        assertEquals("8.8.8.8", plan.first { it.kind == HealAction.Kind.SWITCH_DOH }.target)
        // A healthy snapshot plans nothing.
        assertTrue(SelfHealer().plan(HealthSnapshot(now, "cell:1", subscriptionLastOkAt = now)).isEmpty())
    }

    @Test
    fun coolDownsAndTheHourlyCapStopThrashing() {
        val h = SelfHealer()
        val s = HealthSnapshot(now, noTrafficForMs = 90_000)
        val first = h.plan(s).single()
        h.commit(first, now)
        assertTrue(h.plan(s.copy(now = now + 60_000)).isEmpty())
        assertEquals(1, h.plan(s.copy(now = now + 6 * 60_000)).size)
        val h2 = SelfHealer()
        val many = HealthSnapshot(now, settingIssues = (1..20).map { SettingsDoctor.Issue("k$it", "bad") })
        val p = h2.plan(many)
        assertEquals(SelfHealer.MAX_ACTIONS_PER_HOUR, p.size)
        p.forEach { h2.commit(it, now) }
        assertTrue(h2.plan(many.copy(now = now + 1_000)).isEmpty())
    }

    @Test
    fun settingsDoctorRepairsOnlyTechnicalValues() {
        val broken = AppSettings(mtu = 9000, dnsServer = "  ", failoverThresholdMs = -5, benchmarkConcurrency = 0,
            localProxyPort = 80, hotspotSharePort = 1, autopilotEnabled = false, autoFailoverEnabled = false, selectedProfileId = "mine")
        val issues = SettingsDoctor.check(broken)
        assertEquals(setOf("mtu", "dns_server", "failover_threshold", "benchmark_concurrency", "local_proxy_port", "hotspot_share_port"),
            issues.map { it.key }.toSet())
        val fixed = SettingsDoctor.repair(broken, issues)
        assertTrue(SettingsDoctor.check(fixed).isEmpty())
        assertEquals("mine", fixed.selectedProfileId)
        assertFalse(fixed.autopilotEnabled)
        assertFalse(fixed.autoFailoverEnabled)
        assertTrue(SettingsDoctor.check(AppSettings()).isEmpty())
    }

    private class FakeHost(private val have: Set<AgentCapability>) : AgentActionHost {
        val ran = mutableListOf<HealAction>()
        override fun available(capability: AgentCapability) = capability in have
        override fun run(action: HealAction): String { ran += action; return "ok" }
    }

    @Test
    fun brainRunsRepairsThroughTheHostAndJournalsThem() {
        val store = InMemoryJournalStore()
        val brain = AgentBrain(store, clock = { now }, rnd = Random(1))
        val host = FakeHost(setOf(AgentCapability.SUBSCRIPTION_REFRESH))
        val recs = brain.heal(HealthSnapshot(now, "cell:1", configs = listOf(dead("zz")), subscriptionLastOkAt = now - 2 * day,
            dohMeasured = true, dohInUse = "1.1.1.1", dohReachable = listOf("9.9.9.9")), host)
        assertEquals(setOf(HealAction.Kind.QUARANTINE_CONFIG, HealAction.Kind.REFRESH_SUBSCRIPTION, HealAction.Kind.SWITCH_DOH), recs.map { it.action.kind }.toSet())
        assertTrue(recs.first { it.action.kind == HealAction.Kind.SWITCH_DOH }.result.startsWith("advised"))
        assertEquals(listOf(HealAction.Kind.REFRESH_SUBSCRIPTION), host.ran.map { it.kind })
        assertTrue(brain.quarantined("zz"))
        assertTrue(brain.advice("cell:1", "zz", AgentArm("reality")) <= -brain.policy.params.maxPoints + 1e-9)
        assertEquals(3, store.scan(0, 100).count { it.type == AgentEvent.Type.HEAL })
        // A success lifts the quarantine at once.
        brain.onOutcome("cell:1", "zz", "reality", AgentBrain.Outcome.SUCCESS, 900, 120)
        assertFalse(brain.quarantined("zz"))
    }

    @Test
    fun tunerAlwaysStaysInsideItsBounds() {
        val rnd = Random(11)
        var t = AgentTunables()
        repeat(20_000) {
            val attempts = rnd.nextInt(200)
            t = ParameterTuner.tune(t, ParameterTuner.Observed(attempts, if (attempts == 0) 0 else rnd.nextInt(attempts + 1),
                rnd.nextInt(100), rnd.nextDouble() * 48, rnd.nextInt(100)))
            assertTrue(t.raceWidth in ConnectBudget.MIN_RACE_WIDTH..ConnectBudget.MAX_RACE_WIDTH)
            assertTrue(t.standbyRefreshMs in AgentTunables.MIN_STANDBY_MS..AgentTunables.MAX_STANDBY_MS)
        }
        assertEquals(AgentTunables(ConnectBudget.MAX_RACE_WIDTH, AgentTunables.MAX_STANDBY_MS),
            AgentTunables(99, Long.MAX_VALUE).clamp())
        // Garbage in the saved state is clamped on load.
        assertEquals(ConnectBudget.MIN_RACE_WIDTH, AgentTunables.fromJson(org.json.JSONObject().put("w", -4).put("s", 1)).raceWidth)
    }

    @Test
    fun tunerMovesOneStepAtATime() {
        val bad = ParameterTuner.Observed(attempts = 20, failures = 18, deathsLastDay = 30, hoursObserved = 10.0, successesLastDay = 2)
        val t1 = ParameterTuner.tune(AgentTunables(ConnectBudget.MIN_RACE_WIDTH, 120_000), bad)
        assertEquals(ConnectBudget.MIN_RACE_WIDTH + 1, t1.raceWidth)
        assertEquals(105_000L, t1.standbyRefreshMs)
        var t = t1
        repeat(10) { t = ParameterTuner.tune(t, bad) }
        assertEquals(AgentTunables(ConnectBudget.MAX_RACE_WIDTH, 30_000L), t)
    }

    @Test
    fun fixedRulesAreNotTunable() {
        assertEquals(50L * 1024, com.example.vpn.autopilot.QualityFloor.FLOOR_BYTES_PER_SECOND)
        // The slowest standby re-proof plus the direct-switch window stays well inside the 15 s failover target logic:
        // a standby is only used directly when proven < 10 s ago; the tuner never touches that window.
        assertEquals(10_000L, com.example.vpn.autopilot.WarmStandby.DIRECT_SWITCH_MS)
    }

    @Test
    fun upgraderAdoptsOnlyClearlyBetterParamsAndRollsBack() {
        val up = PolicyUpgrader()
        val rnd = Random(2)
        val arms = listOf(AgentArm("reality"), AgentArm("ech-cdn"))
        // A world that flips halfway: short memory predicts it better.
        val samples = (0 until 400).map { i ->
            val arm = arms[i % 2]
            val good = if (i < 200) arm.kind == "reality" else arm.kind == "ech-cdn"
            PolicyUpgrader.Sample("cell:1", arm, AgentContext.of("cell:1", null, 0L).features,
                if (good) 0.9 else if (rnd.nextInt(10) == 0) 0.9 else 0.0, i * 60L * 60 * 1000, false)
        }
        val current = PolicyParams(halfLifeMs = PolicyParams.MAX_HALF_LIFE_MS)
        val d = up.propose(current, samples)!!
        assertTrue(d.params.halfLifeMs < current.halfLifeMs || d.params.priorStrength != current.priorStrength)
        assertEquals(current.version + 1, d.params.version)
        assertTrue(d.brier < d.baseline)
        assertTrue(up.guarding)
        // Live predictions much worse than promised → roll back to the previous parameters.
        var back: PolicyParams? = null
        repeat(PolicyUpgrader.GUARD_OUTCOMES) { back = up.observe(0.9, 0.0, d.params) ?: back }
        assertEquals(current.halfLifeMs, back!!.halfLifeMs)
        assertEquals(d.params.version + 1, back!!.version)
        assertEquals(null, up.propose(current, samples.take(10)))
    }

    @Test
    fun brainRebuildsItsDerivedTablesFromTheJournal() {
        val store = InMemoryJournalStore()
        var t = now
        val brain = AgentBrain(store, clock = { t }, rnd = Random(3))
        repeat(30) { i ->
            t += 1_000
            brain.registerArm("fp$i", AgentArm("ech-cdn", "xhttp"))
            brain.onOutcome("cell:1", "fp$i", "ech-cdn", if (i % 5 == 0) AgentBrain.Outcome.FAILURE else AgentBrain.Outcome.SUCCESS, 800, 90)
            brain.onThroughput("cell:1", "fp$i", 2_000)
        }
        val before = brain.aggregate("cell:1", "ech-cdn/xhttp")!!
        val read = brain.rebuildAggregates()
        assertEquals(store.count(), read)
        assertEquals(before.copy(lastAt = 0), brain.aggregate("cell:1", "ech-cdn/xhttp")!!.copy(lastAt = 0))
        val st = brain.status()
        assertEquals("ech-cdn/xhttp", st.networks.single().bestArm)
        assertEquals(30, st.networks.single().attempts)
        // State survives a reload.
        val again = AgentBrain(store, clock = { t }, rnd = Random(3)).apply { loadState(brain.stateJson()) }
        assertEquals(brain.status().networks, again.status().networks)
    }
}
