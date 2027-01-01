package com.example.vpn.smart

import com.example.vpn.ConnectDeadline
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2027-01-02: international answers only partly (throttled link): multiplexed engines first, Tor last. */
class ThrottledTierTest {
    private val normal = ConnectDeadline.CANDIDATES

    @After fun clear() = UdpDisruptionBook.clear()

    @Test fun partialInternationalIsThrottledOnlyWhenNothingStrongerApplies() {
        val t = SmartTiers.Signals(internationalPartial = true)
        assertEquals(SmartTiers.Tier.THROTTLED, SmartTiers.tier(t))
        assertEquals(SmartTiers.Tier.HEAVY, SmartTiers.tier(t.copy(cloudflareFiltered = true)))
        assertEquals(SmartTiers.Tier.UDP_DISRUPTED, SmartTiers.tier(t.copy(udpDisrupted = true)))
        assertEquals(SmartTiers.Tier.WHITELIST,
            SmartTiers.tier(t.copy(internationalReachable = false, domesticReachable = true)))
        assertEquals(SmartTiers.Tier.NORMAL, SmartTiers.tier(SmartTiers.Signals()))
    }

    @Test fun partialMeansSomePassedAndSomeFailed() {
        assertFalse(SmartTiers.internationalPartial(null))
        assertTrue(SmartTiers.internationalPartial(NetworkCapabilityProfile(internationalOk = 1, internationalTried = 3)))
        assertTrue(SmartTiers.internationalPartial(NetworkCapabilityProfile(internationalOk = 2, internationalTried = 3)))
        assertFalse(SmartTiers.internationalPartial(NetworkCapabilityProfile(internationalOk = 3, internationalTried = 3)))
        assertFalse(SmartTiers.internationalPartial(NetworkCapabilityProfile(internationalOk = 0, internationalTried = 3)))
        assertFalse(SmartTiers.internationalPartial(NetworkCapabilityProfile(internationalOk = 1, internationalTried = 1)))
        assertTrue(SmartTiers.internationalPartial(NetworkCapabilityProfile(uploadConstrained = true)))
        val s = SmartTiers.signals(NetworkCapabilityProfile(internationalOk = 1, internationalTried = 3, domesticReachable = true),
            "net-throttled", cloudflareFiltered = false)
        assertEquals(SmartTiers.Tier.THROTTLED, SmartTiers.tier(s))
    }

    @Test fun multiplexedEnginesLeadAndTorIsLast() {
        val c = SmartTiers.candidates(SmartTiers.Signals(internationalPartial = true), normal)
        assertEquals(listOf(ConfigFreeMethod.PERSONAL_ECH.id, ConfigFreeMethod.RADIANCE.id, ConfigFreeMethod.PSIPHON_RADIANCE.id), c.take(3))
        assertFalse(ConfigFreeMethod.CLOUDFLARE_RELAY.id in c)
        assertTrue(ConfigFreeMethod.CLOUDFLARE_RELAY.id in SmartTiers.candidates(SmartTiers.Signals(internationalPartial = true), normal, relay = true))
        assertEquals(listOf(ConfigFreeMethod.TOR_WEBTUNNEL.id, ConfigFreeMethod.TOR_SNOWFLAKE.id), c.takeLast(2))
        assertEquals(c.size, c.toSet().size)
    }
}
