package com.example.vpn.autopilot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2027-01-02 hardening: how the Autopilot's path preference reads the three hardest Iranian conditions
 * (UDP dead, international throttled, national-network-only whitelist). Pure.
 */
class HarshNetworkPreferenceTest {
    private val now = 10L * 24 * 60 * 60 * 1000

    private fun conditions(
        udpBlocked: Boolean = false, intlOk: Int? = 3, domestic: Boolean? = true, domMs: Long? = null, intlMs: Long? = null
    ) = NetworkConditions.from(
        NetworkConditions.Reading("cellular", udpBlocked, false, null, null, null, intlOk, 3, domestic),
        NetworkConditions.LinkTiming(emptyMap(), domMs, intlMs, null), now)

    @Test fun udpDeadLiftsTcpCarriersOnly() {
        val open = conditions()
        val dead = conditions(udpBlocked = true)
        for (k in NetworkConditions.TCP_CARRIERS)
            assertEquals(k.name, open.preference(k) + NetworkConditions.UDP_DEAD_TCP_BONUS, dead.preference(k), 1e-9)
        assertTrue(dead.preference(PathKind.UDP) <= -40)
        assertEquals(open.preference(PathKind.DNS_TUNNEL), dead.preference(PathKind.DNS_TUNNEL), 1e-9)
        assertEquals(open.preference(PathKind.ENGINE), dead.preference(PathKind.ENGINE), 1e-9)
    }

    @Test fun throttledInternationalPrefersTheDomesticEntry() {
        val throttled = conditions(domMs = 40, intlMs = 900)
        val clear = conditions(domMs = 40, intlMs = 120)
        assertEquals(true, throttled.throttled)
        assertTrue(throttled.preference(PathKind.RELAY_TUNNEL) > clear.preference(PathKind.RELAY_TUNNEL))
        assertTrue(throttled.preference(PathKind.REVERSE_TUNNEL) > clear.preference(PathKind.REVERSE_TUNNEL))
        assertTrue(throttled.preference(PathKind.RELAY_TUNNEL) > throttled.preference(PathKind.TLS_DIRECT))
    }

    @Test fun whitelistRanksRelayThenDnsTunnelThenTheRest() {
        val wl = conditions(intlOk = 0, udpBlocked = true)
        assertTrue(wl.whitelist)
        val relay = wl.preference(PathKind.RELAY_TUNNEL)
        val dns = wl.preference(PathKind.DNS_TUNNEL)
        assertTrue(relay > dns)
        assertTrue(dns >= NetworkConditions.WHITELIST_DNS_BONUS)
        for (k in listOf(PathKind.REALITY, PathKind.ECH_CDN, PathKind.TLS_DIRECT, PathKind.UDP, PathKind.XHTTP_SPLIT))
            assertTrue(k.name, wl.preference(k) < 0)
        // Outside a whitelist a DNS tunnel stays a last resort.
        assertTrue(conditions().preference(PathKind.DNS_TUNNEL) < 0)
    }
}
