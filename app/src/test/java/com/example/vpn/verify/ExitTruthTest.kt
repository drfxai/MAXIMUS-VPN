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

    @Test fun `free list prefix, brackets and leading codes`() {
        assertEquals("DE", ExitTruth.claimedCountry("DE \u00B7 VLESS 12 \u00B7 YT TG X"))
        assertEquals("IN", ExitTruth.claimedCountry("IN \u00B7 Trojan 4"))
        assertEquals("FR", ExitTruth.claimedCountry("my server [fr]"))
        assertEquals("US", ExitTruth.claimedCountry("US-1 reality"))
        assertEquals("GB", ExitTruth.claimedCountry("UK london"))
    }

    @Test fun `country names count, ambiguous words do not`() {
        assertEquals("DE", ExitTruth.claimedCountry("Germany 3 ws"))
        assertEquals("KR", ExitTruth.claimedCountry("South Korea gaming"))
        assertEquals("NL", ExitTruth.claimedCountry("netherlands-hetzner"))
        assertNull(ExitTruth.claimedCountry("Jordan's box"))
        assertNull(ExitTruth.claimedCountry("Germanyx"))
    }

    @Test fun `transport words and tags are not countries`() {
        assertNull(ExitTruth.claimedCountry("CF relay WS"))
        assertNull(ExitTruth.claimedCountry("GO FAST MY VPN"))
        assertNull(ExitTruth.claimedCountry("Lantern / Radiance"))
        assertNull(ExitTruth.claimedCountry("Aether WARP · MASQUE HTTP/2"))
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
        assertEquals(Verdict.NOT_MEASURED, ExitTruth.of(null, "Germany").verdict)
        assertEquals(Verdict.NOT_MEASURED, ExitTruth.of("ZZ9", "Germany").verdict)
        val tor = ExitTruth.of("T1", "Germany")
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
