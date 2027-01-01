package com.example.vpn.smart

import com.example.vpn.ConnectDeadline
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2027-01-01 Iranian UDP disruption: TCP transports first, UDP-only carriers out, UDP carriers last. */
class UdpDisruptedTierTest {
    private val normal = ConnectDeadline.CANDIDATES

    @After fun clear() = UdpDisruptionBook.clear()

    @Test fun udpDisruptedOutranksHeavyButNotWhitelistOrShutdown() {
        assertEquals(SmartTiers.Tier.UDP_DISRUPTED, SmartTiers.tier(SmartTiers.Signals(udpDisrupted = true)))
        assertEquals(SmartTiers.Tier.UDP_DISRUPTED,
            SmartTiers.tier(SmartTiers.Signals(udpDisrupted = true, cloudflareFiltered = true, irancell = true)))
        assertEquals(SmartTiers.Tier.WHITELIST,
            SmartTiers.tier(SmartTiers.Signals(udpDisrupted = true, internationalReachable = false, domesticReachable = true)))
        assertEquals(SmartTiers.Tier.NEAR_SHUTDOWN,
            SmartTiers.tier(SmartTiers.Signals(udpDisrupted = true, internationalReachable = false, domesticReachable = false)))
    }

    @Test fun tcpTransportsLeadAndSnowflakeIsLast() {
        val c = SmartTiers.candidates(SmartTiers.Signals(udpDisrupted = true), normal)
        assertEquals(listOf(ConfigFreeMethod.PERSONAL_ECH.id, ConfigFreeMethod.PSIPHON_RADIANCE.id, ConfigFreeMethod.RADIANCE.id), c.take(3))
        assertTrue(c.indexOf(ConfigFreeMethod.AETHER_H2.id) < c.indexOf(ConfigFreeMethod.PSIPHON.id))
        assertTrue(c.indexOf(ConfigFreeMethod.PSIPHON.id) < c.indexOf(ConfigFreeMethod.TOR_WEBTUNNEL.id))
        assertEquals(ConfigFreeMethod.TOR_SNOWFLAKE.id, c.last())
    }

    @Test fun noUdpOnlyCarrierAndEveryUdpCarrierAfterEveryTcpOne() {
        val c = SmartTiers.candidates(SmartTiers.Signals(udpDisrupted = true), normal)
        for (id in SmartTiers.UDP_ONLY) assertFalse(id, id in c)
        val firstUdp = c.indexOfFirst { it in SmartTiers.UDP_CARRIERS }
        if (firstUdp >= 0) assertTrue(c.drop(firstUdp).all { it in SmartTiers.UDP_CARRIERS })
        assertFalse(ConfigFreeMethod.AETHER_WG.id in c)
        assertFalse(ConfigFreeMethod.AETHER_H3.id in c)
    }

    @Test fun quicSilentWhileDnsAnswersCountsAsDisrupted() {
        assertFalse(SmartTiers.udpDisrupted(null))
        assertTrue(SmartTiers.udpDisrupted(NetworkCapabilityProfile(quicStatus = "QUIC_BLOCKED_SUSPECTED", udpAvailable = true)))
        assertTrue(SmartTiers.udpDisrupted(NetworkCapabilityProfile(quicStatus = "QUIC_UNRESPONSIVE")))
        assertTrue(SmartTiers.udpDisrupted(NetworkCapabilityProfile(udpAvailable = false)))
        assertFalse(SmartTiers.udpDisrupted(NetworkCapabilityProfile(quicStatus = "QUIC_AVAILABLE", udpAvailable = true)))
    }

    @Test fun aUdpCarrierWithoutTrafficMarksTheNetworkUntilOneWorks() {
        assertFalse(UdpDisruptionBook.disrupted("net-a", now = 1_000))
        UdpDisruptionBook.recordNoTraffic("net-a", now = 1_000)
        assertTrue(UdpDisruptionBook.disrupted("net-a", now = 2_000))
        assertFalse(UdpDisruptionBook.disrupted("net-b", now = 2_000))
        assertFalse(UdpDisruptionBook.disrupted("net-a", now = 1_000 + UdpDisruptionBook.HOLD_MS))
        UdpDisruptionBook.recordNoTraffic("net-a", now = 5_000)
        UdpDisruptionBook.recordWorked("net-a")
        assertFalse(UdpDisruptionBook.disrupted("net-a", now = 6_000))
        UdpDisruptionBook.recordNoTraffic(null)
        assertFalse(UdpDisruptionBook.disrupted(null))
    }

    @Test fun udpCarriersAreWireGuardQuicAndWebRtc() {
        assertTrue(UdpDisruptionBook.isUdpCarrier(ConfigFreeMethod.AETHER_WG.id))
        assertTrue(UdpDisruptionBook.isUdpCarrier(ConfigFreeMethod.AETHER_H3.id))
        assertTrue(UdpDisruptionBook.isUdpCarrier(ConfigFreeMethod.TOR_SNOWFLAKE.id))
        assertFalse(UdpDisruptionBook.isUdpCarrier(ConfigFreeMethod.AETHER_H2.id))
        assertFalse(UdpDisruptionBook.isUdpCarrier(ConfigFreeMethod.PSIPHON.id))
        assertFalse(UdpDisruptionBook.isUdpCarrier(null))
    }
}
