package com.example.vpn.connections

import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherSettings
import com.example.vpn.sidecar.AetherSidecar
import org.junit.Assert.*
import org.junit.Test

/**
 * Iran VPS test 2026-12-10: MASQUE HTTP/2 served after 56–69 s with the balanced scan and after 3–8 s with turbo; the
 * filtered-link HTTP/2 window is 60 s. Automatic MASQUE attempts now take the first verified gateway on every network.
 */
class AetherFirstGatewayTest {
    private fun scanOf(p: com.example.data.model.VlessProfile) = ProfileExtras.read(p).optString("scan")

    @Test fun automaticMasqueCarriersTakeTheFirstVerifiedGateway() {
        val ladder = ConnectionEngineRunner.candidates(AetherSidecar.profile("auto", "auto"))
        val scans = ladder.associate { ProfileExtras.read(it).optString("carrier") to scanOf(AetherFirstGateway.forAttempt(it, automatic = true)) }
        assertEquals("turbo", scans["h2"])
        assertEquals("turbo", scans["h3"])
        assertEquals("WireGuard keeps its own scan", "balanced", scans["wireguard"])
        assertEquals("turbo", scanOf(AetherFirstGateway.forAttempt(AetherSidecar.profile("gool"), automatic = true)))
    }

    @Test fun aCarrierOrScanTheUserChoseIsKept() {
        assertEquals("a carrier the user picked is theirs", "balanced",
            scanOf(AetherFirstGateway.forAttempt(AetherSidecar.profile("h2"), automatic = false)))
        val thorough = AetherSidecar.profile("h2", advanced = AetherSettings(scan = "thorough"))
        assertEquals("thorough", scanOf(AetherFirstGateway.forAttempt(thorough, automatic = true)))
        val pinned = AetherSidecar.profile("h2", advanced = AetherSettings(endpoint = "192.0.2.1:443"))
        assertEquals("balanced", scanOf(AetherFirstGateway.forAttempt(pinned, automatic = true)))
        val tor = AetherSidecar.profile("h2", advanced = AetherSettings(tor = "reverse"))
        assertEquals("balanced", scanOf(AetherFirstGateway.forAttempt(tor, automatic = true)))
    }

    @Test fun rememberedGatewaysAreNotScannedAtAll() {
        val h2 = AetherSidecar.profile("h2")
        val clean = h2.copy(extraSettings = ProfileExtras.read(h2).put(AetherSidecar.CLEAN_H2_PEER, "162.159.198.72:443").toString())
        assertSame(clean, AetherFirstGateway.forAttempt(clean, automatic = true))
        val h3 = AetherSidecar.profile("h3")
        val cleanH3 = h3.copy(extraSettings = ProfileExtras.read(h3).put(AetherSidecar.CLEAN_PEER, "162.159.198.72:443").toString())
        assertSame(cleanH3, AetherFirstGateway.forAttempt(cleanH3, automatic = true))
    }

    @Test fun onlyTheScanChanges() {
        val h2 = AetherSidecar.profile("h2")
        val before = ProfileExtras.read(h2).apply { remove("scan") }.toString()
        val after = ProfileExtras.read(AetherFirstGateway.forAttempt(h2, automatic = true)).apply { remove("scan") }.toString()
        assertEquals(before, after)
        val turbo = AetherFirstGateway.forAttempt(h2, automatic = true)
        assertTrue("--scan turbo reaches the engine", AetherSettings.read(ProfileExtras.read(turbo)).scan == "turbo")
    }

    @Test fun aStoredFragmentCountsOnlyWhenTheUserChoseIt() {
        assertFalse("true saved under the old default is the old default", AetherSidecar.savedFragment(stored = true, chosen = false))
        assertTrue(AetherSidecar.savedFragment(stored = true, chosen = true))
        assertFalse(AetherSidecar.savedFragment(stored = false, chosen = true))
        assertEquals(AetherSidecar.DEFAULT_FRAGMENT, AetherSidecar.savedFragment(stored = false, chosen = false))
    }
}
