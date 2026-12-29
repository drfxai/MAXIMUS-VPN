package com.example.vpn.autopilot

import com.example.data.model.VlessProfile
import com.example.vpn.autopilot.AutopilotFixtures.IRANCELL
import com.example.vpn.connectivity.SmartFailoverPolicy
import com.example.vpn.netaware.MakeBeforeBreak
import com.example.vpn.netaware.NetworkAware
import com.example.vpn.netaware.NetworkProfileBook
import com.example.vpn.netaware.PathFamily
import com.example.vpn.netaware.PathScorer
import com.example.vpn.netaware.ResolveLadder
import com.example.vpn.smart.RecoveryEngineCaps
import com.example.vpn.smart.ServerRace
import com.example.vpn.smart.WatchPolicy
import com.example.vpn.stealth.StealthVariants
import com.example.xray.RealDelayProbe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Regression scenarios from the build 221 Irancell diagnostic (2026-12-30 00:47-00:59, issue #463 comment). Each test is
 * named after the field failure it brings back if it regresses.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Build221RegressionTest {
    private var now = 1_800_000_000_000L
    private val store = AutopilotFixtures.MemoryStore()
    private val book = NetworkProfileBook(store.load, store.save, clock = { now })
    private val family: (VlessProfile) -> PathFamily.Family =
        { if (it.protocolType == com.example.data.model.ProtocolType.HYSTERIA2) PathFamily.Family.UDP else PathFamily.Family.TCP }

    // ---- P0-1: DNS drop eliminated 25-31 candidates with "address not resolved" ------------------------------------

    @Test fun slowDnsNoLongerDropsMostOfAThirtyServerPool() {
        // Each lookup takes 1.6 s (system DNS times out, DoH answers). The old pool of 6 threads in a 6 s window resolved
        // at most 18 of 30; the parallel ladder resolves all of them inside the same window.
        val pool = (1..30).map { AutopilotFixtures.reality("s$it") }
        val unresolved = mutableListOf<VlessProfile>()
        val probed = AtomicInteger()
        val race = ServerRace(probe = { list, _ -> probed.addAndGet(list.size); list.map { RealDelayProbe.Outcome.Failed("blocked") } },
            log = {}, onUnresolved = { unresolved += it })
        race.run(pool, { p -> Thread.sleep(1_600); p.copy(address = "203.0.113.1") }, timeoutSec = 4, maxBatches = 12)
        assertTrue("every candidate got a ladder answer: unresolved ${unresolved.size}", unresolved.isEmpty())
        assertTrue("all 30 were raced ($probed probes)", probed.get() >= 30)
        assertTrue(ServerRace.RESOLVE_THREADS >= 16)
    }

    @Test fun aCandidateWithoutDnsUsesTheCacheRungAndNoneIsDroppedSilently() {
        val pool = listOf(AutopilotFixtures.reality("a"), AutopilotFixtures.ws("b"), AutopilotFixtures.grpc("c"))
        val unresolved = mutableListOf<VlessProfile>()
        val logs = mutableListOf<String>()
        val raced = mutableListOf<String>()
        ServerRace(probe = { list, _ -> raced += list.map { it.id }; list.map { RealDelayProbe.Outcome.Failed("x") } },
            log = { logs += it },
            // The network-free rungs: a verified cache entry for "a", a paired clean IP for "b", nothing for "c".
            fallback = { p -> when (p.id) { "a" -> p.copy(address = "203.0.113.5"); "b" -> p.copy(address = "203.0.113.6"); else -> null } },
            onUnresolved = { unresolved += it }
        ).run(pool, { throw java.net.UnknownHostException("network DNS blocked") }, timeoutSec = 4)
        assertTrue("a" in raced && "b" in raced)
        assertEquals(listOf("c"), unresolved.map { it.id })
        assertFalse("no bare 'address not resolved' drop", logs.any { it.contains("address not resolved") })
        assertTrue(logs.any { it.contains("kept for the clean-IP and DNS-tunnel rungs") })
        assertFalse("logs carry no address", logs.any { it.contains("203.0.113") })
    }

    @Test fun ladderAsksTheCacheFirstAndRejectsAPoisonedSystemAnswer() {
        val asked = mutableListOf<ResolveLadder.Step>()
        val answer = ResolveLadder.walk("vip.example.org", mapOf(
            ResolveLadder.Step.CACHE to { _: String -> null },
            ResolveLadder.Step.DOH to { _: String -> throw java.io.IOException("DoH blocked") },
            ResolveLadder.Step.SYSTEM to { _: String -> "10.10.34.34" },                  // a block-page address
            ResolveLadder.Step.CLEAN_IP to { _: String -> "203.0.113.7" }
        ), poisoned = { it.startsWith("10.") }, onStep = { s, _ -> asked += s })
        assertEquals(listOf(ResolveLadder.Step.CACHE, ResolveLadder.Step.DOH, ResolveLadder.Step.SYSTEM, ResolveLadder.Step.CLEAN_IP), asked)
        assertEquals(ResolveLadder.Step.CLEAN_IP, answer?.step)
        assertEquals(ResolveLadder.Step.CACHE, ResolveLadder.AUTOPILOT_ORDER.first())
        assertEquals(ResolveLadder.Step.DNSTT, ResolveLadder.AUTOPILOT_ORDER.last())
    }

    @Test fun cleanIpIsOnlyUsedPairedWithItsOwnSniAndHost() {
        assertTrue(CleanIpPairing.allowed("edge.example.org", "", "edge.example.org", "edge.example.org"))
        assertTrue(CleanIpPairing.allowed("edge.example.org", "edge.example.org", "x.example.org", "edge.example.org"))
        assertFalse("an IP verified for another name", CleanIpPairing.allowed("edge.example.org", "", "edge.example.org", "other.example.org"))
        assertFalse("Host header fronting another site", CleanIpPairing.allowed("edge.example.org", "hidden.example.net", "edge.example.org", "edge.example.org"))
    }

    @Test fun prefetchedAnswersAreServedPerNetworkWithoutAnyDnsWait() {
        var t = 0L
        val cache = HostPrefetch { t }
        cache.put(IRANCELL, "VIP.example.org", "203.0.113.9", ResolveLadder.Step.DOH)
        assertEquals("203.0.113.9", cache.fresh(IRANCELL, "vip.example.org")?.address)
        assertEquals(null, cache.fresh(AutopilotFixtures.MCI, "vip.example.org"))
        t += HostPrefetch.FRESH_MS
        assertEquals(null, cache.fresh(IRANCELL, "vip.example.org"))
        assertEquals(listOf("a.example.org", "b.example.org"),
            HostPrefetch.distinctHosts(listOf("A.example.org", "[b.example.org]", "a.example.org", "203.0.113.4", "2001:db8::1")))
        assertTrue("WARP registration names are prefetched too", "api.cloudflareclient.com" in HostPrefetch.WARP_API_HOSTS)
    }

    @Test fun failoverWithDeadDnsStillChecksReplacementsFromTheCache() = runTest {
        // Build 221 failover: "No replacement carried traffic before the switch (0 checked in 5006 ms)": every name timed
        // out on DNS. With the prefetch cache the names answer at once and the replacements are checked.
        val cache = HostPrefetch { testScheduler.currentTime }
        AutopilotFixtures.pool.forEach { cache.put(IRANCELL, it.address, "203.0.113.20", ResolveLadder.Step.DOH) }
        val prepared = MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).prepare(
            AutopilotFixtures.pool.take(4), { it.name },
            resolve = { p -> cache.fresh(IRANCELL, p.address)?.let { p.copy(address = it.address) } ?: run { delay(10_000); null } },
            verify = { paths -> delay(1_200); paths.map { if (it.id == "w1") 900L else null } }, stop = { false })
        assertEquals(4, prepared.tried)
        assertEquals("w1", prepared.winner?.owner?.id)
        assertTrue("${prepared.elapsedMs} ms", prepared.elapsedMs < 2_000)
    }

    // ---- P0-2 / P0-5: Hysteria2 verified, then died ~107 s later; UDP must be excluded --------------------------------

    @Test fun hysteria2DeathAt107sMarksUdpFilteredAndRemovesItFromEveryAutomaticPlan() {
        val hy2 = AutopilotFixtures.hy2()
        val r1 = AutopilotFixtures.reality("r1")
        val w1 = AutopilotFixtures.ws("w1")
        fun rank() = PathScorer.rank(listOf(hy2, r1, w1).map { PathScorer.Candidate(it, it.effectiveFingerprint, family(it), it.name) },
            book.profile(IRANCELL), now)
        // Unknown network: UDP not proven open, so Hysteria2 races last, behind every TCP path.
        assertEquals("hy2", rank().eligible.last().candidate.item.id)
        // The manual Hysteria2 session (75 KB/s) died 107 s after verification.
        book.recordSuccess(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, 5_897, 900)
        now += 107_000
        book.recordMidSessionDeath(IRANCELL, hy2.effectiveFingerprint, PathFamily.Family.UDP, sessionMs = 107_000, bytes = 8_000_000)
        val p = book.profile(IRANCELL)
        assertTrue(p.udpFiltered(now))
        assertEquals(listOf(107_000L), p.deathMs)
        assertEquals(PathScorer.SkipReason.UDP_FILTERED, rank().skipped.single().skip)
        val (pool, left) = NetworkAware.withoutUdpWhereFiltered(listOf(hy2, r1, w1), p.udpFiltered(now), family)
        assertEquals(listOf("hy2"), left.map { it.id })
        val plan = SmartFailoverPolicy.plan(r1, PathSafety.forBackup(pool).first, { 1.0 }, diverseKindFallback = true)
        assertFalse(listOfNotNull(plan.backupA, plan.backupB).any { it.profile.id == "hy2" })
    }

    @Test fun aPathThatJustDiedIsNotRacedInTheImmediateFailoverEvenWithUdpLast() {
        val r1 = AutopilotFixtures.reality("r1")
        val w1 = AutopilotFixtures.ws("w1")
        val g1 = AutopilotFixtures.grpc("g1")
        val hy2 = AutopilotFixtures.hy2()
        book.recordSuccess(IRANCELL, r1.effectiveFingerprint, PathFamily.Family.TCP, 3_000, 600)
        // Same clock reading for the success and the death (a fast death, or a coarse clock): it still counts as died here.
        book.recordMidSessionDeath(IRANCELL, r1.effectiveFingerprint, PathFamily.Family.TCP, sessionMs = 60_000)
        val ranking = PathScorer.rank(listOf(hy2, r1, w1, g1).map { PathScorer.Candidate(it, it.effectiveFingerprint, family(it), it.name) },
            book.profile(IRANCELL), now)
        assertEquals(PathScorer.SkipReason.DIED_HERE_RECENTLY, ranking.skipped.single { it.candidate.item.id == "r1" }.skip)
        assertEquals(listOf("w1", "g1", "hy2"), ranking.eligible.map { it.candidate.item.id })
    }

    @Test fun threeDeathsAround107sTeachARotationThatComesBeforeTheKillWindow() {
        listOf(107_000L, 112_000L, 125_000L).forEach {
            now += 600_000
            book.recordMidSessionDeath(IRANCELL, "fp-$it", PathFamily.Family.TCP, sessionMs = it, bytes = 9_000_000)
        }
        val p = book.profile(IRANCELL)
        for (j in listOf(0.0, 0.5, 1.0)) {
            val plan = RotationPolicy.plan(p.deathMs, p.deathBytes, hard = false, lastDeathAt = p.lastDeathAt, now = now, pick = 0.5, jitter = j)
            assertEquals(RotationPolicy.Basis.LEARNED, plan.basis)
            assertTrue("jitter $j: ${plan.intervalMs} ms", plan.intervalMs!! < 107_000 && plan.intervalMs!! >= RotationPolicy.FLOOR_MS)
        }
        // The learned profile survives a restart (persisted with the network profile).
        val reloaded = NetworkProfileBook(store.load, store.save, clock = { now })
        assertEquals(p.deathMs, reloaded.profile(IRANCELL).deathMs)
    }

    // ---- P0-2: failover took ~90 s and tore the tunnel down first -----------------------------------------------------

    @Test fun failoverToAWarmStandbyStaysUnder15sInTheWorstDetectionCase() = runTest {
        val clock = { testScheduler.currentTime }
        val standby = WarmStandby<VlessProfile>(clock)
        val running = AutopilotFixtures.reality("r1")
        val next = AutopilotFixtures.ws("w1")
        val deathAt = 0L
        // Worst case: the path dies just after a passed check; nothing passive says so.
        val firstFailAt = deathAt + WatchPolicy.HEALTHY_INTERVAL_MS + WatchPolicy.PROBE_CAP_MS
        // The Autopilot notices the strike on its next tick and proves the standby (one real request).
        val provenAt = firstFailAt + AutopilotLoop.TICK_MS + 1_400L
        testScheduler.advanceTimeBy(provenAt); testScheduler.runCurrent()
        standby.offer(next, next, IRANCELL, next.id, 1_400L)
        val declaredAt = firstFailAt + WatchPolicy.RECHECK_INTERVAL_MS + WatchPolicy.PROBE_CAP_MS
        testScheduler.advanceTimeBy(declaredAt - provenAt); testScheduler.runCurrent()
        val direct = standby.direct(IRANCELL, running.id)
        assertNotNull("the standby is fresh enough for a direct switch at the verdict", direct)
        val hotSwapMs = 1_000L                                   // core stop + start on the kept TUN + one real request
        val total = declaredAt - deathAt + hotSwapMs
        assertEquals(WatchPolicy.WORST_CASE_DETECTION_MS, declaredAt - deathAt)
        assertTrue("death to traffic on the standby: $total ms", total < 15_000)
    }

    @Test fun makeBeforeBreakNeverStopsTheOldPathBeforeAReplacementIsVerified() = runTest {
        val events = mutableListOf<String>()
        var oldUp = true
        MakeBeforeBreak<VlessProfile>(clock = { testScheduler.currentTime }).run(AutopilotFixtures.pool.take(3), { it.id },
            resolve = { it }, verify = { paths -> events += "verify oldUp=$oldUp"; delay(1_000); paths.map { 800L } },
            stop = { false }) { prepared -> events += "switch to ${prepared.winner?.owner?.id}"; oldUp = false }
        assertEquals(listOf("verify oldUp=true", "switch to r1"), events)
    }

    // ---- P0-4: "Escalation summary: no engine was tried → stopped" (twice) ----------------------------------------

    @Test fun anEarlyWarpStepCanNoLongerStarveTheEngineRounds() {
        // The rescue box (25 s): WARP wanted 10 s first, then the light and heavy rounds and the deferred Cloudflare rung.
        val slots = RescueLadder.schedule(25_000L, early = true, light = true, heavy = true, deferred = true)
        val rounds = slots.map { it.round }
        assertEquals(listOf(RescueLadder.Round.EARLY, RescueLadder.Round.LIGHT, RescueLadder.Round.HEAVY, RescueLadder.Round.DEFERRED), rounds)
        slots.forEach { assertTrue("${it.round} gets ${it.endMs - it.startMs} ms", it.endMs - it.startMs >= RescueLadder.MIN_SLOT_MS) }
        assertTrue(slots.last().endMs <= 25_000L)
        // The old behaviour: WARP 10 s, light round 10 s, prep 2 s: 3 s left, under the 4 s an engine needs.
        val oldLeftForHeavy = 25_000L - 2_000L - 10_000L - 10_000L
        assertTrue(oldLeftForHeavy < RescueLadder.MIN_SLOT_MS)
    }

    @Test fun theEscalationLineNeverSaysNoEngineWasTried() {
        val s = RecoveryEngineCaps.EscalationSummary()
        s.begin("parallel(dnstt+aether)", atMs = 0)
        s.add("parallel(dnstt+aether)", 6_000, "nothing carried traffic")
        s.begin("psiphon", atMs = 6_000)
        // The box deadline (or a Stop) cut Psiphon: it is listed as cut, not forgotten.
        val line = s.line("stopped", now = 14_000)
        assertFalse(line.contains("no engine was tried"))
        assertTrue(line, line.contains("psiphon 8.0s cut by the deadline or a Stop"))
        assertTrue(s.anyStarted())
        val empty = RecoveryEngineCaps.EscalationSummary()
        empty.skip("no other saved config or recovery engine is available on this network")
        assertTrue(empty.line("no path").contains("no engine ran (no other saved config"))
        assertTrue(RescueLadder.summary(emptyList(), RescueLadder.SEAMS, "no path").contains("reverse tunnel"))
    }

    @Test fun everyRescueRungHasAPlaceAndEnginesMapToTheirRungs() {
        assertEquals(RescueLadder.Rung.SAVED_TCP, RescueLadder.ORDER.first())
        assertEquals(RescueLadder.Rung.CHAIN, RescueLadder.ORDER.last())
        assertTrue(RescueLadder.ORDER.indexOf(RescueLadder.Rung.MASQUE_H2) < RescueLadder.ORDER.indexOf(RescueLadder.Rung.DNSTT))
        assertTrue(RescueLadder.ORDER.indexOf(RescueLadder.Rung.DNSTT) < RescueLadder.ORDER.indexOf(RescueLadder.Rung.PSIPHON))
        assertTrue(RescueLadder.ORDER.indexOf(RescueLadder.Rung.PSIPHON) < RescueLadder.ORDER.indexOf(RescueLadder.Rung.TOR))
        assertEquals(RescueLadder.Rung.PSIPHON, RescueLadder.rungOf(listOf("psiphon")))
        assertEquals(RescueLadder.Rung.TOR, RescueLadder.rungOf(listOf("tor")))
        assertEquals(RescueLadder.Rung.DNSTT, RescueLadder.rungOf(listOf("dnstt")))
        assertEquals(RescueLadder.Rung.MASQUE_H2, RescueLadder.rungOf(listOf("aether")))
        assertEquals(RescueLadder.Rung.CHAIN, RescueLadder.rungOf(listOf("aether", "psiphon")))
        assertTrue(RescueLadder.Rung.REVERSE_TUNNEL in RescueLadder.SEAMS && RescueLadder.Rung.MASQUE_H3 in RescueLadder.SEAMS)
    }

    // ---- P0-8: a stealth variant built "Trojan without TLS" -------------------------------------------------------

    @Test fun noVariantOfATrojanConfigIsEverBuiltWithoutTls() {
        assertTrue(StealthVariants.of(AutopilotFixtures.trojanPlain()).isEmpty())
        val tlsVariants = StealthVariants.of(AutopilotFixtures.trojanTls())
        assertTrue(tlsVariants.isNotEmpty())
        tlsVariants.forEach { assertEquals(it.key, "tls", it.profile.security) }
        assertTrue(PathSafety.trojanWithoutTls(AutopilotFixtures.trojanPlain()))
        assertFalse(PathSafety.mayGenerateVariant(AutopilotFixtures.trojanTls(), AutopilotFixtures.trojanTls().copy(security = "none")))
    }

    @Test fun plainPathsNeverEnterABackupPlan() {
        val plainVless = AutopilotFixtures.ws("plain").copy(security = "none")
        val insecure = AutopilotFixtures.ws("insecure").copy(allowInsecure = true)
        val (ok, left) = PathSafety.forBackup(listOf(AutopilotFixtures.reality("r1"), plainVless, AutopilotFixtures.trojanPlain(),
            insecure, AutopilotFixtures.hy2(), AutopilotFixtures.ws("w1")))
        assertEquals(setOf("r1", "hy2", "w1"), ok.map { it.id }.toSet())
        assertEquals(setOf("plain", "trojan-plain", "insecure"), left.map { it.id }.toSet())
        // VLESS Encryption (its own post-quantum layer) is not plain.
        assertFalse(PathSafety.plainCredentials(plainVless.copy(encryption = "mlkem768x25519plus.native.0rtt.K")))
    }
}
