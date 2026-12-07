package com.example.vpn.sidecar

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-07: the post-quantum badge follows the key exchange the MASQUE handshake negotiated, never the settings. */
class PostQuantumStatusTest {
    private val a = Any()
    private val b = Any()

    @After fun tearDown() {
        PostQuantumStatus.clear(a)
        PostQuantumStatus.clear(b)
    }

    @Test fun parsesOnlyTheEnginesFixedLine() {
        assertEquals(PostQuantumStatus.Report("h2", 0x11EC), PostQuantumStatus.parse("MAXIMUS_AETHER_TLS_GROUP:h2:4588"))
        assertEquals(PostQuantumStatus.Report("h3", 29), PostQuantumStatus.parse("  MAXIMUS_AETHER_TLS_GROUP:h3:29 "))
        assertNull(PostQuantumStatus.parse("MAXIMUS_AETHER_TLS_GROUP:h2:0"))
        assertNull(PostQuantumStatus.parse("MAXIMUS_AETHER_TLS_GROUP:wg:4588"))
        assertNull(PostQuantumStatus.parse("MAXIMUS_AETHER_TLS_GROUP:h2:99999999"))
        assertNull(PostQuantumStatus.parse("MAXIMUS_AETHER_TLS_GROUP:h2:4588 extra"))
        assertNull(PostQuantumStatus.parse("[h2] tls group X25519MLKEM768"))
    }

    @Test fun onlyHybridGroupsCount() {
        assertTrue(PostQuantumStatus.isHybrid(0x11EC))
        assertTrue(PostQuantumStatus.isHybrid(PostQuantumStatus.SECP256R1_MLKEM768))
        assertFalse(PostQuantumStatus.isHybrid(0x001D)) // X25519 fallback
        assertFalse(PostQuantumStatus.isHybrid(0x0017)) // P-256
        assertFalse(PostQuantumStatus.isHybrid(null))
        assertEquals("X25519MLKEM768", PostQuantumStatus.name(0x11EC))
        assertEquals("X25519", PostQuantumStatus.name(0x001D))
    }

    @Test fun badgeNeedsAConnectedAetherTunnelThatNegotiatedHybrid() {
        assertTrue(PostQuantumStatus.badgeVisible(connected = true, activeEngineIsAether = true, negotiatedHybrid = true))
        assertFalse(PostQuantumStatus.badgeVisible(connected = false, activeEngineIsAether = true, negotiatedHybrid = true))
        assertFalse(PostQuantumStatus.badgeVisible(connected = true, activeEngineIsAether = false, negotiatedHybrid = true))
        assertFalse(PostQuantumStatus.badgeVisible(connected = true, activeEngineIsAether = true, negotiatedHybrid = false))
    }

    @Test fun flagFollowsTheRunningHandshakes() {
        assertFalse("nothing negotiated yet: no badge from configuration alone", PostQuantumStatus.negotiatedHybrid.value)
        PostQuantumStatus.report(a, PostQuantumStatus.X25519_MLKEM768)
        assertTrue(PostQuantumStatus.negotiatedHybrid.value)
        // Reconnect fell back to X25519: hidden.
        PostQuantumStatus.report(a, 0x001D)
        assertFalse(PostQuantumStatus.negotiatedHybrid.value)
        PostQuantumStatus.report(a, PostQuantumStatus.X25519_MLKEM768)
        // A racing candidate with a classical group keeps it hidden until that program stops.
        PostQuantumStatus.report(b, 0x001D)
        assertFalse(PostQuantumStatus.negotiatedHybrid.value)
        PostQuantumStatus.clear(b)
        assertTrue(PostQuantumStatus.negotiatedHybrid.value)
        // The engine stopped (other engine took over, or disconnect): hidden.
        PostQuantumStatus.clear(a)
        assertFalse(PostQuantumStatus.negotiatedHybrid.value)
    }

    @Test fun everyTlsProfileExceptChrome120OffersTheHybridGroupFirstWithX25519Next() {
        for (name in AetherTlsProfiles.names.filter { it != "chrome-120" }) {
            val args = AetherTlsProfiles.arguments(name)
            val groups = args[args.indexOf("--tls-groups") + 1].split(':')
            assertEquals(name, listOf("X25519MLKEM768", "X25519"), groups.take(2))
        }
    }
}
