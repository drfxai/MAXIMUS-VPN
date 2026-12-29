package com.example.vpn.netaware

import com.example.vpn.netaware.NetAwareFixtures.HOME_WIFI
import com.example.vpn.netaware.NetAwareFixtures.IRANCELL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463, section 3.2: scoring per network profile. */
class PathScorerTest {
    private var now = 1_800_000_000_000L
    private val store = NetAwareFixtures.MemoryStore()
    private val book = NetworkProfileBook(store.load, store.save, clock = { now })

    private fun cand(p: com.example.data.model.VlessProfile) =
        PathScorer.Candidate(p, p.effectiveFingerprint, NetAwareFixtures.family(p), p.name)

    @Test fun udpConfigIsExcludedOnAUdpFilteredProfile() {
        book.recordUdp(IRANCELL, filtered = true)
        val r = PathScorer.rank(listOf(cand(NetAwareFixtures.hy2()), cand(NetAwareFixtures.xhttp())), book.profile(IRANCELL), now)
        assertEquals(listOf("tunnel-xhttp"), r.eligible.map { it.candidate.item.id })
        assertEquals(PathScorer.SkipReason.UDP_FILTERED, r.skipped.single().skip)
        assertTrue(r.skipped.single().score < 0)
    }

    @Test fun udpConfigIsEligibleOnAnOpenProfile() {
        book.recordUdp(IRANCELL, filtered = true)
        book.recordUdp(HOME_WIFI, filtered = false)
        val r = PathScorer.rank(listOf(cand(NetAwareFixtures.hy2()), cand(NetAwareFixtures.xhttp())), book.profile(HOME_WIFI), now)
        assertEquals("the penalty is per network, never global", 2, r.eligible.size)
        assertTrue(r.skipped.isEmpty())
    }

    @Test fun midSessionDeathIsPenalisedMoreThanAFastConnectFailure() {
        val dies = NetAwareFixtures.reality()
        val failsFast = NetAwareFixtures.ws()
        book.recordMidSessionDeath(IRANCELL, dies.effectiveFingerprint, PathFamily.Family.TCP, sessionMs = 150_000)
        book.recordConnectFailure(IRANCELL, failsFast.effectiveFingerprint, PathFamily.Family.TCP)
        now += PathScorer.RECENT_DEATH_HOLD_MS   // past the short hold, both compete again
        val p = book.profile(IRANCELL)
        val sDies = PathScorer.score(PathFamily.Family.TCP, p.configs[dies.effectiveFingerprint], p, now)
        val sFast = PathScorer.score(PathFamily.Family.TCP, p.configs[failsFast.effectiveFingerprint], p, now)
        assertTrue("mid-session death ($sDies) must cost more than a connect failure ($sFast)", sDies < sFast)
    }

    @Test fun aPathThatJustDiedHereIsHeldBackBriefly() {
        val dies = NetAwareFixtures.reality()
        book.recordMidSessionDeath(IRANCELL, dies.effectiveFingerprint, PathFamily.Family.TCP, sessionMs = 150_000)
        val r = PathScorer.rank(listOf(cand(dies), cand(NetAwareFixtures.xhttp())), book.profile(IRANCELL), now)
        assertEquals(PathScorer.SkipReason.DIED_HERE_RECENTLY, r.skipped.single().skip)
    }

    @Test fun penaltiesDecayOverTime() {
        val ws = NetAwareFixtures.ws()
        book.recordConnectFailure(IRANCELL, ws.effectiveFingerprint, PathFamily.Family.TCP)
        val p = book.profile(IRANCELL)
        val fresh = PathScorer.score(PathFamily.Family.TCP, p.configs[ws.effectiveFingerprint], p, now)
        val later = PathScorer.score(PathFamily.Family.TCP, p.configs[ws.effectiveFingerprint], p, now + 3 * PathScorer.PENALTY_HALF_LIFE_MS)
        assertTrue(later > fresh)
        assertEquals(0.5, PathScorer.decay(PathScorer.PENALTY_HALF_LIFE_MS, PathScorer.PENALTY_HALF_LIFE_MS), 1e-9)
    }

    @Test fun lastGoodPathGoesFirstThenScoreOrder() {
        val xhttp = NetAwareFixtures.xhttp()
        val reality = NetAwareFixtures.reality()
        // Reality is faster on paper, but XHTTP is the last path that carried traffic here.
        book.recordSuccess(IRANCELL, reality.effectiveFingerprint, PathFamily.Family.TCP, 1_000, 200)
        book.recordSuccess(IRANCELL, xhttp.effectiveFingerprint, PathFamily.Family.TCP, 6_000, 1_244)
        val r = PathScorer.rank(listOf(cand(reality), cand(NetAwareFixtures.ws()), cand(xhttp)), book.profile(IRANCELL), now)
        assertEquals(listOf("tunnel-xhttp", "tunnel-reality", "tunnel-ws"), r.eligible.map { it.candidate.item.id })
        assertTrue(r.eligible.first().lastGood)
    }

    @Test fun timeToTrafficLatencyAndThroughputMove_theScore() {
        val p = book.profile(IRANCELL)
        val slow = NetworkProfileBook.ConfigStats(successes = 3, lastSuccessAt = now, timeToTrafficMs = 20_000, latencyMs = 1_500)
        val quick = NetworkProfileBook.ConfigStats(successes = 3, lastSuccessAt = now, timeToTrafficMs = 2_000, latencyMs = 200,
            throughputKbps = 2_000)
        assertTrue(PathScorer.score(PathFamily.Family.TCP, quick, p, now) > PathScorer.score(PathFamily.Family.TCP, slow, p, now))
    }

    @Test fun describeNamesScoresAndSkipsWithoutAddresses() {
        book.recordUdp(IRANCELL, filtered = true)
        val r = PathScorer.rank(listOf(cand(NetAwareFixtures.hy2()), cand(NetAwareFixtures.xhttp())), book.profile(IRANCELL), now)
        val lines = PathScorer.describe(r)
        assertTrue(lines.any { it.startsWith("US · VIP Tunnel XHTTP: ") })
        assertTrue(lines.any { it == "US · VIP Hysteria2 Fast: skipped (udp filtered on this network)" })
        assertFalse(lines.any { it.contains("example.org") })
    }
}
