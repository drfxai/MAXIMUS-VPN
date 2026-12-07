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

class IranFastPathFetchAndProgressTest {
    @Test fun lanternIsDownloadedFirstOnlyWhenMissingAndOnAnIranLink() {
        assertTrue(IranFastPath.fetchLantern(true, false, false, lanternInstalled = false, lanternDownloadable = true, iranLike = true))
        assertFalse(IranFastPath.fetchLantern(true, false, false, lanternInstalled = true, lanternDownloadable = true, iranLike = true))
        assertFalse(IranFastPath.fetchLantern(true, false, false, lanternInstalled = false, lanternDownloadable = false, iranLike = true))
        assertFalse(IranFastPath.fetchLantern(true, false, false, lanternInstalled = false, lanternDownloadable = true, iranLike = false))
        assertFalse(IranFastPath.fetchLantern(false, false, false, lanternInstalled = false, lanternDownloadable = true, iranLike = true))
        assertTrue(IranFastPath.LANTERN_FETCH_MS in 20_000L..120_000L)
    }

    @Test fun aRunningStageShowsTheRequestsUnderWay() {
        val plan = SmartConnectPlan.of(SmartConnectPlan.Input(godMode = false, lockExit = false, force = false, mayMove = true, reading = null))
        var last: SearchProgress? = null
        val t = SearchTracker("a", plan) { last = it }
        t.start(SearchStage.SAME_SERVER)
        t.testing(5)
        assertTrue(last!!.inFlight == 5)
        assertTrue(com.example.ui.home.SmartConnectRows.running(last!!.of(SearchStage.SAME_SERVER)) == "Testing 5 now · 0 tested so far")
        t.count(carried = false, paths = 5)
        t.testingDone(5)
        assertTrue(last!!.inFlight == 0)
        assertTrue(com.example.ui.home.SmartConnectRows.running(last!!.of(SearchStage.SAME_SERVER)) == "5 tested so far")
    }
}
