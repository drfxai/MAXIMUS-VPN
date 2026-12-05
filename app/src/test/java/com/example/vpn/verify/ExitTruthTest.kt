package com.example.vpn.verify

import com.example.vpn.verify.ExitTruth.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase A UX: the country a config's name claims vs the exit measured through the tunnel. Shared with core. */
class ExitTruthTest {
    @Test fun `flag emoji is the claim`() {
        assertEquals("DE", ExitTruth.claimedCountry("\uD83C\uDDE9\uD83C\uDDEA Frankfurt VLESS"))
        assertEquals("NL", ExitTruth.claimedCountry("fast \uD83C\uDDF3\uD83C\uDDF1 #3"))
    }

    @Test fun `relay names claim their last flag, never Iran`() {
        // "🇮🇷 → 🇩🇪": the entry is in Iran, the exit is meant to be Germany.
        assertEquals("DE", ExitTruth.claimedCountry("\uD83C\uDDEE\uD83C\uDDF7 \u2192 \uD83C\uDDE9\uD83C\uDDEA MCI relay"))
        assertNull(ExitTruth.claimedCountry("\uD83C\uDDEE\uD83C\uDDF7 Iran tunnel"))
    }

    @Test fun `free list prefix and bracketed codes`() {
        assertEquals("DE", ExitTruth.claimedCountry("DE \u00B7 VLESS 12 \u00B7 YT TG X"))
        assertEquals("IN", ExitTruth.claimedCountry("IN \u00B7 Trojan 4"))
        assertEquals("FR", ExitTruth.claimedCountry("my server [FR]"))
        assertEquals("NL", ExitTruth.claimedCountry("hetzner (NL)"))
        assertEquals("GB", ExitTruth.claimedCountry("london [UK]"))
    }

    @Test fun `names without an explicit marker claim nothing`() {
        // Bare codes, country names and TLDs are guesses: they gave false mismatches before.
        assertNull(ExitTruth.claimedCountry("US-1 reality"))
        assertNull(ExitTruth.claimedCountry("Germany 3 ws"))
        assertNull(ExitTruth.claimedCountry("SS-1"))
        assertNull(ExitTruth.claimedCountry("LA 2"))
        assertNull(ExitTruth.claimedCountry("AI Fast"))
        assertNull(ExitTruth.claimedCountry("stream.tv node"))
        assertNull(ExitTruth.claimedCountry("MCI-Iran \u2192 DE"))
        assertNull(ExitTruth.claimedCountry("Iran Tunnel"))
        assertNull(ExitTruth.claimedCountry("my server (it) [fr]"))
    }

    @Test fun `tags and transport words are never claims, even bracketed`() {
        assertNull(ExitTruth.claimedCountry("relay [SS]"))
        assertNull(ExitTruth.claimedCountry("[LA] west"))
        assertNull(ExitTruth.claimedCountry("SS \u00B7 node"))
        assertNull(ExitTruth.claimedCountry("CF relay WS"))
        assertNull(ExitTruth.claimedCountry("GO FAST MY VPN"))
        assertNull(ExitTruth.claimedCountry("Lantern / Radiance"))
        assertNull(ExitTruth.claimedCountry("Aether WARP \u00B7 MASQUE HTTP/2"))
        assertNull(ExitTruth.claimedCountry(null))
        assertNull(ExitTruth.claimedCountry("   "))
    }

    @Test fun `match, mismatch, no claim, unmeasured, tor`() {
        assertEquals(Verdict.MATCH, ExitTruth.of("DE", "\uD83C\uDDE9\uD83C\uDDEA Berlin").verdict)
        val m = ExitTruth.of("US", "\uD83C\uDDE9\uD83C\uDDEA Berlin")
        assertEquals(Verdict.MISMATCH, m.verdict)
        assertTrue(m.warn)
        assertEquals("DE", m.claimed)
        assertEquals("US", m.measured)
        assertEquals(Verdict.NO_CLAIM, ExitTruth.of("NL", "Lantern / Radiance").verdict)
        // A name-only guess never produces a mismatch.
        assertEquals(Verdict.NO_CLAIM, ExitTruth.of("DE", "LA 2 fast").verdict)
        assertEquals(Verdict.NO_CLAIM, ExitTruth.of("DE", "Iran Tunnel").verdict)
        assertEquals(Verdict.NOT_MEASURED, ExitTruth.of(null, "[DE] x").verdict)
        assertEquals(Verdict.NOT_MEASURED, ExitTruth.of("ZZ9", "[DE] x").verdict)
        val tor = ExitTruth.of("T1", "[DE] x")
        assertEquals(Verdict.TOR, tor.verdict)
        assertFalse(tor.warn)
    }

    @Test fun `measured code is case-insensitive and the first claiming name wins`() {
        assertEquals(Verdict.MATCH, ExitTruth.of("de", null, "plain name", "DE \u00B7 x").verdict)
    }

    @Test fun `describe names both countries`() {
        assertEquals("exit US differs from the claimed DE", ExitTruth.describe(ExitTruth.compare("DE", "US")))
        assertEquals("exit not measured; claimed DE", ExitTruth.describe(ExitTruth.compare("DE", null)))
    }
}
