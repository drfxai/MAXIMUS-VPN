package com.example.vpn.connections

import com.example.vpn.sidecar.AetherSidecar
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Build 184: the noise setting and tunnel type that worked on a network are scored there and tried first next time. */
class AetherRouteScoresTest {
    private val store = linkedMapOf<String, String>()
    private val scores = AetherRouteScores
    private val noise = { m: String -> if (m == ConnectionEngineRunner.WIREGUARD_NOIZE) ConnectionEngineRunner.WIREGUARD_NOIZE_PROFILE else "auto" }
    private val t0 = 1_700_000_000_000L

    @Before fun setUp() {
        BuiltinMethodMemory.read = { store[it] }
        BuiltinMethodMemory.write = { k, v -> if (v == null) store.remove(k) else store[k] = v }
        BuiltinMethodMemory.keys = { store.keys.toSet() }
    }

    @After fun tearDown() {
        BuiltinMethodMemory.read = { null }
        BuiltinMethodMemory.write = { _, _ -> }
        BuiltinMethodMemory.keys = { emptySet() }
    }

    private fun route(method: String) = AetherRouteScores.Route(method, noise(method))

    @Test fun aVerifiedRouteScoresAndAFailureCosts() {
        scores.record("cell:43235", route("h2"), verified = true, now = t0)
        scores.record("cell:43235", route("h2"), verified = true, now = t0)
        scores.record("cell:43235", route("h3"), verified = false, now = t0)
        assertEquals(2.0, scores.score("cell:43235", "h2", "auto", t0), 1e-9)
        assertEquals(-0.5, scores.score("cell:43235", "h3", "auto", t0), 1e-9)
        // A win after failures starts from zero, not from the debt.
        scores.record("cell:43235", route("h3"), verified = true, now = t0)
        assertEquals(1.0, scores.score("cell:43235", "h3", "auto", t0), 1e-9)
        // The same tunnel type with another noise setting is another route.
        assertEquals(0.0, scores.score("cell:43235", "h2", "gfw", t0), 1e-9)
    }

    @Test fun scoresArePerNetworkAndFadeWithAge() {
        scores.record("cell:43235", route("wireguard"), verified = true, now = t0)
        assertEquals(0.0, scores.score("cell:43211", "wireguard", "auto", t0), 1e-9)
        assertEquals(0.5, scores.score("cell:43235", "wireguard", "auto", t0 + AetherRouteScores.HALF_LIFE_MS), 1e-9)
        assertTrue(scores.scores("cell:43235", t0 + AetherRouteScores.TTL_MS).isEmpty())
        assertTrue(scores.scores(null, t0).isEmpty())
        scores.record(null, route("h2"), verified = true, now = t0)
        assertTrue(store.keys.all { it.startsWith(AetherRouteScores.PREFIX + "cell:43235") })
    }

    @Test fun positivelyScoredRoutesGoFirstBestFirst() {
        val ladder = listOf("h2", "h3", "wireguard", "h2-split")
        val s = mapOf("wireguard|auto" to 2.0, "h3|auto" to 0.8, "h2|auto" to -1.0)
        assertEquals(listOf("wireguard", "h3", "h2", "h2-split"), scores.reorder(ladder, s, preferred = null, noiseOf = noise))
        // The method verified most recently stays first.
        assertEquals(listOf("h2-split", "wireguard", "h3", "h2"), scores.reorder(ladder, s, preferred = "h2-split", noiseOf = noise))
        // A method that failed here minutes ago is not moved up.
        assertEquals(listOf("h3", "h2", "wireguard", "h2-split"), scores.reorder(ladder, s, null, noise, demoted = setOf("wireguard")))
        // No evidence: the ladder's own order.
        assertEquals(ladder, scores.reorder(ladder, emptyMap(), null, noise))
    }

    @Test fun theNoiseFollowUpLeadsWhenItScoredBest() {
        val base = listOf("h2", "h3", "wireguard")
        val followUps = listOf(ConnectionEngineRunner.WIREGUARD_NOIZE, ConnectionEngineRunner.WIREGUARD_MTU)
        val s = mapOf("wireguard-noize|gfw" to 1.6, "wireguard|auto" to 0.4)
        assertEquals(ConnectionEngineRunner.WIREGUARD_NOIZE, scores.leadingFollowUp(followUps, base, s, noise))
        // A carrier that scored as well keeps its place; nothing scored: no lead.
        assertNull(scores.leadingFollowUp(followUps, base, s + ("h2|auto" to 1.6), noise))
        assertNull(scores.leadingFollowUp(followUps, base, emptyMap(), noise))
        // Scored with the default noise it is a different route.
        assertNull(scores.leadingFollowUp(followUps, base, mapOf("wireguard-noize|auto" to 3.0), noise))
    }

    @Test fun theNoiseOfACandidateIsWhatItRunsWith() {
        val plain = AetherSidecar.profile(transport = "wireguard")
        assertEquals("auto", ConnectionEngineRunner.routeNoise(plain))
        assertEquals(ConnectionEngineRunner.WIREGUARD_NOIZE_PROFILE,
            ConnectionEngineRunner.routeNoise(ConnectionEngineRunner.obfuscatedWireGuard(plain)))
    }

    @Test fun storedScoresAreBoundedAndValidated() {
        repeat(AetherRouteScores.MAX_ROUTES + 5) { i -> scores.record("wifi", AetherRouteScores.Route("m$i", "auto"), verified = true, now = t0 + i) }
        val kept = scores.scores("wifi", t0 + 100)
        assertEquals(AetherRouteScores.MAX_ROUTES, kept.size)
        assertTrue("the newest are kept", "m${AetherRouteScores.MAX_ROUTES + 4}|auto" in kept)
        val bad = JSONObject().put("nopipe", JSONObject().put("s", 1.0).put("at", t0))
            .put("h2|auto", JSONObject().put("s", "x").put("at", t0))
            .put("h3|auto", JSONObject().put("s", 1.0).put("at", t0))
        assertEquals(setOf("h3|auto"), AetherRouteScores.decode(bad.toString(), t0).keys)
        assertTrue(AetherRouteScores.decode("not json", t0).isEmpty())
        assertTrue(scores.describe(mapOf("wireguard-noize|gfw" to 1.84, "h2|auto" to -1.0)).startsWith("wireguard-noize/gfw 1.8"))
    }

    @Test fun scoresAreClearedWithTheOtherNetworkData() {
        scores.record("wifi", route("h2"), verified = true, now = t0)
        BuiltinMethodMemory.clearPrefixes()
        assertTrue(store.keys.none { it.startsWith(AetherRouteScores.PREFIX) })
    }
}
