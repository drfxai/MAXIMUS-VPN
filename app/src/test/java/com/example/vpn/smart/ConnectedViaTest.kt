package com.example.vpn.smart

import com.example.vpn.smart.ConnectedVia.Input
import org.junit.Assert.assertEquals
import org.junit.Test

/** Phase A UX: "Connected via" names the variant that carried the verified traffic. */
class ConnectedViaTest {
    @Test fun `as saved when nothing else won`() {
        assertEquals(ConnectedVia.AS_SAVED, ConnectedVia.describe(Input()))
        assertEquals("as-saved", ConnectedVia.kindOf(null))
    }

    @Test fun `stealth alternates use their own label, else the key's`() {
        assertEquals("TLS handshake split into small pieces",
            ConnectedVia.describe(Input(variantKey = "fragment", variantLabel = "TLS handshake split into small pieces")))
        assertEquals("Firefox TLS fingerprint", ConnectedVia.describe(Input(variantKey = "fingerprint-firefox")))
        assertEquals("Burst of junk packets before the handshake", ConnectedVia.describe(Input(variantKey = "noise-burst")))
        assertEquals("tls-profile", ConnectedVia.kindOf("fingerprint-chrome"))
        assertEquals("junk-packets", ConnectedVia.kindOf("noise"))
        assertEquals("fragment", ConnectedVia.kindOf("double-fragment"))
        assertEquals("fragment", ConnectedVia.kindOf("split-first-three"))
        assertEquals("record-slice", ConnectedVia.kindOf("record-sni-dot-3"))
        assertEquals("ech", ConnectedVia.kindOf("ech"))
    }

    @Test fun `chains name every hop, entry first`() {
        assertEquals("Chain: Lantern / Radiance › Psiphon",
            ConnectedVia.describe(Input(chainHops = listOf("Lantern / Radiance", "Psiphon"), variantKey = "fragment")))
        // A single hop is not a chain.
        assertEquals(ConnectedVia.AS_SAVED, ConnectedVia.describe(Input(chainHops = listOf("Psiphon"))))
    }

    @Test fun `revived copies say so`() {
        assertEquals("Revived copy of the saved config", ConnectedVia.describe(Input(recovered = true)))
        assertEquals("ECH (revived copy)", ConnectedVia.describe(Input(variantKey = "ech", variantLabel = "ECH", recovered = true)))
    }

    @Test fun `built-in engines report their own variant from the route`() {
        assertEquals("Fragment A", ConnectedVia.describe(Input(engine = true, engineRoute = "Direct Serverless · Fragment A")))
        assertEquals("MASQUE HTTP/2", ConnectedVia.describe(Input(engine = true, engineRoute = "Aether WARP · MASQUE HTTP/2")))
        assertEquals(ConnectedVia.AS_SAVED, ConnectedVia.describe(Input(engine = true, engineRoute = "Direct Serverless · method not reported")))
        assertEquals(ConnectedVia.AS_SAVED, ConnectedVia.describe(Input(engine = true, engineRoute = "Tor")))
    }
}
