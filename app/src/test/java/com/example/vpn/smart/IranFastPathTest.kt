package com.example.vpn.smart

import com.example.vpn.connectivity.NetworkFirewalls.Firewall
import com.example.vpn.lab.NetworkState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-12-07 Iranian-link test: Smart Connect races Lantern first on a link that looks like Iran's filter. */
class IranFastPathTest {
    private fun first(
        smart: Boolean = true, lock: Boolean = false, force: Boolean = false, lantern: Boolean = true,
        firewall: Firewall = Firewall.OTHER, cf: Boolean = false, level: NetworkEnvironment.Level? = null,
        states: Set<NetworkState> = emptySet()
    ) = IranFastPath.lanternFirst(smart, lock, force, lantern, firewall, cf, level, states)

    @Test fun anyIranSignalRacesLanternFirst() {
        assertTrue(first(firewall = Firewall.IRANCELL))
        assertTrue(first(firewall = Firewall.MCI))
        assertTrue(first(cf = true))
        assertTrue(first(level = NetworkEnvironment.Level.HEAVY))
        assertTrue(first(level = NetworkEnvironment.Level.NO_VERIFIED_EGRESS))
        assertTrue(first(states = setOf(NetworkState.TLS_PATH_FAILURE)))
        assertTrue(first(states = setOf(NetworkState.SNI_INTERFERENCE_SUSPECTED)))
    }

    @Test fun anOpenLinkOrAPinnedSessionKeepsTheUsualOrder() {
        assertFalse(first())
        assertFalse(first(level = NetworkEnvironment.Level.OPEN, states = setOf(NetworkState.NORMAL)))
        assertFalse(first(level = NetworkEnvironment.Level.FILTERED))
        assertFalse(first(cf = true, smart = false))
        assertFalse(first(cf = true, lock = true))
        assertFalse(first(cf = true, force = true))
        assertFalse(first(cf = true, lantern = false))
    }

    @Test fun budgetsStayShort() {
        assertTrue(IranFastPath.LANTERN_FIRST_MS in 25_000L..60_000L)
        assertTrue(IranFastPath.STAGE_C_CAP_MS in 30_000L..120_000L)
    }
}
