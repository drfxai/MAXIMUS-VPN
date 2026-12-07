package com.example.fixes

import com.example.data.model.ServerTestStatus
import com.example.data.model.SubscriptionInfo
import com.example.data.model.VlessProfile
import com.example.ui.subscription.SubscriptionViewModel
import com.example.vpn.health.NodeHealth
import com.example.vpn.verify.TunForwarded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bugs found testing V1.0.7 on 2026-12-06/07 (Ping all after Stop, device traffic label, stale subscription banner). */
class V108BugFixesTest {
    private fun node(i: Int) = VlessProfile(
        id = "n$i", name = "Sub $i", address = "s$i.example.com", port = 443, uuid = "8b0e2c4a-9f6d-4c1e-a7b3-2d5f8e1c0a9b",
        transport = "ws", security = "tls", sni = "s$i.example.com", host = "s$i.example.com", path = "/", fingerprint = "chrome",
        subscriptionUrl = "https://sub.example.com/x"
    )

    @Test fun stoppedPingAllCountsOnlyNodesItTested() {
        val nodes = (1..6).map(::node)
        // n1..n3 failed in an earlier TCP run; the Real-delay run was stopped after testing n1 and n4.
        val results = mapOf(
            "n1" to ServerTestStatus.Unavailable("Timed out (25 s)"),
            "n2" to ServerTestStatus.Unavailable("TCP refused"),
            "n3" to ServerTestStatus.Unavailable("TCP refused"),
            "n4" to ServerTestStatus.Unavailable("Timed out (25 s)"),
        )
        assertEquals(listOf("n1", "n4"), NodeHealth.unreachable(nodes, results, null, setOf("n1", "n4")).map { it.id })
        // Nothing tested yet in a run that was stopped at once: nothing to remove.
        assertTrue(NodeHealth.unreachable(nodes, results, null, emptySet()).isEmpty())
        // No Ping all this session: the remembered results count as before.
        assertEquals(4, NodeHealth.unreachable(nodes, results, null, null).size)
    }

    @Test fun deviceTrafficKeepsBeingWatchedAfterAQuietFirstWindow() {
        assertTrue(TunForwarded.keepWatching(TunForwarded.State.WAITING, deviceTrafficSeen = false))
        assertFalse(TunForwarded.keepWatching(TunForwarded.State.WAITING, deviceTrafficSeen = true))
        assertFalse(TunForwarded.keepWatching(TunForwarded.State.VERIFIED, deviceTrafficSeen = false))
        assertFalse(TunForwarded.keepWatching(TunForwarded.State.UNAVAILABLE, deviceTrafficSeen = false))
        TunForwarded.State.entries.filter { TunForwarded.deviceRouteDead(it) }.forEach {
            assertFalse(it.name, TunForwarded.keepWatching(it, deviceTrafficSeen = false))
        }
    }

    @Test fun subscriptionErrorBannerGoesAfterACleanSync() {
        val shownAt = 1_000L
        val failed = SubscriptionInfo(id = "a", name = "Free", url = "https://x.example/sub", lastUpdated = 500L, lastError = "Free configs are off in Settings")
        assertFalse(SubscriptionViewModel.errorResolved(shownAt, listOf(failed)))
        assertFalse(SubscriptionViewModel.errorResolved(shownAt, listOf(failed.copy(lastUpdated = 2_000L))))
        assertTrue(SubscriptionViewModel.errorResolved(shownAt, listOf(failed.copy(lastUpdated = 2_000L, lastError = null))))
        assertFalse(SubscriptionViewModel.errorResolved(0L, listOf(failed.copy(lastUpdated = 2_000L, lastError = null))))
    }
}
