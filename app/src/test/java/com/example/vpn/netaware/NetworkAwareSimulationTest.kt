package com.example.vpn.netaware

import com.example.data.model.VlessProfile
import com.example.vpn.connectivity.DiversitySelector
import com.example.vpn.connectivity.SmartFailoverPolicy
import com.example.vpn.netaware.NetAwareFixtures.HOME_WIFI
import com.example.vpn.netaware.NetAwareFixtures.IRANCELL
import com.example.vpn.smart.PassiveHealth
import com.example.vpn.smart.StrikeWindow
import com.example.vpn.smart.WatchPolicy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #463, section 5: simulated integration tests on a fake network layer. Each test is named after the failure mode
 * it guards against, so a regression names the field report it brings back.
 *
 * The fake network decides, per config, whether a real request gets through and how fast; the real engine pieces
 * (profile book, scorer, first wave, watchdog policy, race, rescue plan, backup plan) make the decisions.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkAwareSimulationTest {
    private var now = 1_800_000_000_000L
    private val store = NetAwareFixtures.MemoryStore()
    private val book = NetworkProfileBook(store.load, store.save, clock = { now })

    private val hy2 = NetAwareFixtures.hy2()
    private val reality = NetAwareFixtures.reality()
    private val xhttp = NetAwareFixtures.xhttp()
    private val ws = NetAwareFixtures.ws()
    private val grpc = NetAwareFixtures.grpc()
    private val saved = listOf(hy2, reality, xhttp, ws, grpc)

    /** The fake network: which configs carry a request (and in how many ms); DNS answers or not. */
    private class FakeNetwork(val latencyMs: Map<String, Long>, val dnsWorks: Boolean = true, val cached: Map<String, String> = emptyMap(),
                              val clean: Map<String, String> = emptyMap()) {
        fun carries(p: VlessProfile): Long? = latencyMs[p.id]
        fun resolve(p: VlessProfile): ResolveLadder.Answer? = ResolveLadder.resolve(p.address,
            system = { if (dnsWorks) "203.0.113.10" else null }, doh = { if (dnsWorks) "203.0.113.10" else null },
            cache = { cached[it] }, cleanIp = { clean[it] })
    }

    private fun wave(network: String) = NetworkAware.firstWave(saved, book.profile(network), now, family = NetAwareFixtures.family,
        label = { it.name })

    /** Races the first wave through the fake network with the real BudgetedRace; virtual time stands in for the probe. */
    private suspend fun raceWave(net: FakeNetwork, network: String, clock: () -> Long): Pair<BudgetedRace.Result<VlessProfile>, List<VlessProfile>> {
        val w = wave(network)
        val race = BudgetedRace<VlessProfile>(ConnectBudget.PER_RACER_MS, ConnectBudget.LEARNED_NETWORK_MS, clock)
        val result = race.run(w.racers.map { p ->
            BudgetedRace.Racer<VlessProfile>(p.name) {
                net.resolve(p) ?: return@Racer null           // no answer on any rung: this racer fails, the others go on
                val ms = net.carries(p)
                if (ms == null) { delay(ConnectBudget.PER_RACER_MS + 1); null } else { delay(ms); p }
            }
        })
        return result to w.racers
    }

    // 1. Irancell: UDP filtered, Hysteria2 connects then dies at ~150 s.

    @Test fun irancellHysteria2IsNotAutoSelectedOnceUdpIsKnownFiltered() = runTest {
        book.recordUdp(IRANCELL, filtered = true)
        book.recordHeavy(IRANCELL, true)
        val net = FakeNetwork(mapOf("hy2-fast" to 200L, "tunnel-xhttp" to 1_244L, "tunnel-reality" to 2_000L))
        val (result, racers) = raceWave(net, IRANCELL) { testScheduler.currentTime }
        assertFalse("Hysteria2 is never raced automatically here", racers.any { it.id == "hy2-fast" })
        assertEquals("tunnel-xhttp", result.winner?.id)
        assertTrue(result.elapsedMs <= ConnectBudget.LEARNED_NETWORK_MS)
        val reason = NetworkAware.decision("Irancell", book.profile(IRANCELL), now, result.winner, wave(IRANCELL).ranking.skipped,
            DecisionReason.Why.RACE_WINNER, name = { it.name })
        assertEquals("Irancell: UDP filtered, heavy filtering; US · VIP Hysteria2 Fast skipped; US · VIP Tunnel XHTTP selected; " +
            "fastest verified path in the race.", reason.englishLine())
    }

    @Test fun irancellManualHysteria2DeathFailsOverInUnder15sAndTheNextConnectStartsOnTcp() {
        // The user forced Hysteria2 by hand: it verified, then real traffic died about 150 s later.
        book.recordSuccess(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, 2_000, 300)
        val deathAt = 150_000L
        val detectedAt = simulateWatchdog(deathAt = deathAt, nativePassive = false)
        assertTrue("detection-to-switch ${detectedAt - deathAt} ms", detectedAt - deathAt < 15_000)
        // The switch records the penalty (FailoverManager.onDeclaredDead → recordMidSessionDeath).
        book.recordMidSessionDeath(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, sessionMs = deathAt)
        val p = book.profile(IRANCELL)
        assertTrue(p.udpFiltered(now))
        assertEquals(1, p.configs.getValue(hy2.effectiveFingerprint).midSessionDeaths)
        assertTrue("next connect starts on TCP", wave(IRANCELL).racers.none { NetAwareFixtures.family(it) == PathFamily.Family.UDP })
    }

    @Test fun irancellBackupPlanNeverHoldsQuic() {
        book.recordUdp(IRANCELL, filtered = true)
        val (pool, leftOut) = NetworkAware.withoutUdpWhereFiltered(listOf(hy2, ws, grpc, xhttp), book.profile(IRANCELL).udpFiltered(now),
            NetAwareFixtures.family)
        assertEquals(listOf("hy2-fast"), leftOut.map { it.id })
        val plan = SmartFailoverPolicy.plan(reality, pool, { 1.0 }, diverseKindFallback = true)
        listOfNotNull(plan.backupA, plan.backupB).forEach { assertFalse(it.kind == "QUIC") }
    }

    // 2. DNS failure at connect: system DNS and DoH both fail.

    @Test fun dnsOutageStillConnectsATcpConfigThroughCacheOrCleanIp() = runTest {
        book.recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, 4_000, 1_244)
        val net = FakeNetwork(mapOf("tunnel-xhttp" to 1_200L, "tunnel-ws" to 900L), dnsWorks = false,
            cached = mapOf("xhttp.example.org" to "203.0.113.30"), clean = mapOf("ws.example.org" to "203.0.113.40"))
        assertEquals(ResolveLadder.Step.CACHE, net.resolve(xhttp)?.step)
        assertEquals(ResolveLadder.Step.CLEAN_IP, net.resolve(ws)?.step)
        val (result, racers) = raceWave(net, IRANCELL) { testScheduler.currentTime }
        assertNotNull("a DNS outage still ends on a working TCP path", result.winner)
        assertTrue(result.winner!!.id in setOf("tunnel-xhttp", "tunnel-ws"))
        // No candidate was dropped only because its name did not resolve: every racer got its own ladder walk.
        assertEquals(racers.size, result.laps.size)
    }

    // 3. Failover timing: the active path blackholes mid-session.

    @Test fun blackholedPathIsDetectedRacedAndVerifiedInUnder15s() = runTest {
        book.recordSuccess(IRANCELL, reality.effectiveFingerprint, PathFamily.Family.TCP, 3_000, 600)
        book.recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, 4_000, 900)
        // Detection with a capped request on the native core: a failure while nothing came back is re-checked at once and
        // the second failure switches (issue #463: never on one failed check).
        val deathAt = 60_000L
        val detectedAt = simulateWatchdog(deathAt = deathAt, nativePassive = true)
        // The failed path is penalised and left out; the race picks among the rest.
        book.recordMidSessionDeath(IRANCELL, reality.effectiveFingerprint, PathFamily.Family.TCP, sessionMs = deathAt)
        val net = FakeNetwork(mapOf("tunnel-xhttp" to 900L, "tunnel-ws" to 1_100L))
        val (result, racers) = raceWave(net, IRANCELL) { testScheduler.currentTime }
        assertFalse(racers.any { it.id == "tunnel-reality" })
        val total = (detectedAt - deathAt) + result.elapsedMs
        assertTrue("detection + race + verified traffic = $total ms", total < 15_000)
    }

    // 4. Healthy Wi-Fi: UDP open.

    @Test fun healthyWifiLetsHysteria2CompeteAndTheFastestPathWins() = runTest {
        book.recordUdp(IRANCELL, filtered = true)                 // Irancell's verdict never leaks onto the Wi-Fi
        book.recordUdp(HOME_WIFI, filtered = false)
        book.recordSuccess(HOME_WIFI, hy2.effectiveFingerprint, PathFamily.Family.UDP, 1_000, 120)
        val net = FakeNetwork(mapOf("hy2-fast" to 120L, "tunnel-xhttp" to 400L, "tunnel-reality" to 300L, "tunnel-ws" to 350L))
        val (result, racers) = raceWave(net, HOME_WIFI) { testScheduler.currentTime }
        assertTrue(racers.any { it.id == "hy2-fast" })
        assertEquals("hy2-fast", result.winner?.id)
    }

    // 5. Metered discipline.

    @Test fun meteredRaceAndCleanIpScanStayInsideTheDocumentedBudget() {
        val budget = com.example.vpn.cleanip.CleanScanBudget.METERED
        val bytes = ConnectBudget.meteredBytes(racers = ConnectBudget.MAX_RACE_WIDTH, scanSamples = budget.samples * budget.configs,
            scanVerifies = budget.verifyTop * budget.configs)
        assertTrue("$bytes bytes", bytes <= ConnectBudget.METERED_CONNECT_BUDGET_BYTES)
        assertEquals("no speed downloads on a metered link", 0, budget.speedTop)
    }

    // Comment 2026-12-29: no 166 s connects when a cached last-good path exists.

    @Test fun heavyFilterReplayNeverTakesMinutesWhenALastGoodPathExists() = runTest {
        // The report's network: DNS poisoned, TLS path failures, UDP filtered; two verified connects before.
        book.recordHeavy(IRANCELL, true)
        book.recordUdp(IRANCELL, filtered = true)
        book.recordDns(IRANCELL, NetworkProfileBook.DnsStatus.POISONED)
        book.recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, 166_436, 779)
        val w = wave(IRANCELL)
        assertEquals("the last good path is in the first wave, first", "tunnel-xhttp", w.racers.first().id)
        assertTrue(w.racers.size in ConnectBudget.MIN_RACE_WIDTH..ConnectBudget.MAX_RACE_WIDTH)
        val net = FakeNetwork(mapOf("tunnel-xhttp" to 1_244L), dnsWorks = false, cached = mapOf("xhttp.example.org" to "203.0.113.30"))
        val (result, _) = raceWave(net, IRANCELL) { testScheduler.currentTime }
        assertEquals("tunnel-xhttp", result.winner?.id)
        assertTrue("race starts at once and ends within the learned budget (${result.elapsedMs} ms)",
            result.elapsedMs <= ConnectBudget.LEARNED_NETWORK_MS)
        // Worst case even if the wave fails: wave + saved search + recovery, never minute-scale stages per tier.
        val worst = ConnectBudget.worstCaseMs(learned = true)
        assertTrue(worst < 166_436L / 2)
    }

    @Test fun rescueOrderNeverRunsPsiphonOrTorBeforeTheSavedRace() {
        assertNull(RescuePlan.violation(RescuePlan.ORDER))
        assertNotNull(RescuePlan.violation(listOf(RescuePlan.Tier.HEAVY_RECOVERY, RescuePlan.Tier.SAVED_TCP)))
        assertNull("tiers that do not exist here may be skipped",
            RescuePlan.violation(listOf(RescuePlan.Tier.SAVED_TCP, RescuePlan.Tier.HEAVY_RECOVERY),
                available = setOf(RescuePlan.Tier.SAVED_TCP, RescuePlan.Tier.HEAVY_RECOVERY)))
        assertEquals(RescuePlan.Tier.HEAVY_RECOVERY, RescuePlan.tierOfEngine("psiphon"))
        assertEquals(RescuePlan.Tier.HEAVY_RECOVERY, RescuePlan.tierOfEngine("tor"))
        assertEquals(RescuePlan.Tier.DNS_TUNNEL, RescuePlan.tierOfEngine("dnstt"))
        assertNull(RescuePlan.tierOfEngine(null))
        assertTrue(ConnectBudget.recoveryMs(timeBoxed = true, default = 300_000L) <= 25_000L)
        assertEquals(300_000L, ConnectBudget.recoveryMs(timeBoxed = false, default = 300_000L))
    }

    @Test fun flowingTrafficSuppressesWatchdogProbes() {
        var rx = 0L
        var t = 0L
        val passive = PassiveHealth(rxBytes = { rx }, clock = { t })
        passive.recordActiveSuccess()
        var probes = 0
        repeat(6) {
            t += WatchPolicy.HEALTHY_INTERVAL_MS
            rx += 512 * 1024                                         // the user is streaming
            if (!passive.maySkipActiveCheck()) probes++
        }
        assertTrue("at most the first look probes while traffic flows ($probes)", probes <= 1)
    }

    /**
     * The watchdog loop of FailoverManager on virtual time: checks every [WatchPolicy.nextCheckDelayMs], each failed
     * request costs [WatchPolicy.PROBE_CAP_MS], [StrikeWindow] decides. Returns when the switch was decided.
     * [nativePassive]: the native core's receive counter is available (zero throughput shortcuts the second check).
     */
    private fun simulateWatchdog(deathAt: Long, nativePassive: Boolean): Long {
        var t = 0L
        var rx = 0L
        val strikes = StrikeWindow(clock = { t })
        val passive = if (nativePassive) PassiveHealth(rxBytes = { rx }, clock = { t }) else null
        while (t < deathAt + 120_000) {
            // Issue #463: after a failure with nothing received the deciding second check follows at once.
            t += WatchPolicy.nextCheckDelayMs(strikes.consecutive(), strikes.nothingReceivedOnFailure())
            if (t < deathAt) rx += 4 * 1024                           // a few KB between looks while healthy and idle
            val nothing = passive?.receivedNothingSinceLastLook() == true
            val healthy = t < deathAt
            if (healthy) { strikes.pass(); continue }
            t += WatchPolicy.PROBE_CAP_MS                             // the capped request that failed
            strikes.fail(zeroThroughput = nothing)
            if (strikes.shouldSwitch()) return t
        }
        error("the watchdog never switched")
    }

    @Test fun watchdogWorstCaseIsUnderFifteenSeconds() {
        assertTrue(WatchPolicy.WORST_CASE_DETECTION_MS < 15_000)
        for (offset in 0L until WatchPolicy.HEALTHY_INTERVAL_MS step 500L) {
            val deathAt = 100_000L + offset
            val switchAt = simulateWatchdog(deathAt, nativePassive = false)
            assertTrue("death at +$offset ms switched after ${switchAt - deathAt} ms", switchAt - deathAt < 15_000)
        }
    }

    @Test fun diverseBackupPlanHoldsTwoPathsOfDifferentKinds() {
        // Everything on one CDN domain: the strict plan leaves B empty; the diverse fallback fills it with another kind.
        val traits = { p: VlessProfile ->
            DiversitySelector.Traits(failureDomain = if (p.id == "tunnel-reality") "net:a" else "cdn:one", kind = "", source = "",
                family = "", cdn = p.id != "tunnel-reality")
        }
        // A plain TLS config on the same front as the WebSocket one: another protocol family on the same host family.
        val tlsTcp = ws.copy(id = "tunnel-tls", name = "US · VIP Tunnel TLS", transport = "tcp", path = "")
        val strict = SmartFailoverPolicy.plan(reality, listOf(ws, grpc, tlsTcp), { 1.0 }, traits)
        assertNull(strict.backupB)
        val diverse = SmartFailoverPolicy.plan(reality, listOf(ws, grpc, tlsTcp), { 1.0 }, traits, diverseKindFallback = true)
        assertNotNull(diverse.backupA)
        assertNotNull(diverse.backupB)
        assertFalse("B is another kind than A", diverse.backupA!!.kind == diverse.backupB!!.kind)
    }
}
