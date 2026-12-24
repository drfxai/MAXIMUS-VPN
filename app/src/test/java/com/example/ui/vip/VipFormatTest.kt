package com.example.ui.vip

import com.example.ui.freeconfigs.NodeHealth
import com.example.ui.vip.VipFormat.CardState
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

/** Persian digits, the latency bar, times and the card states of the VIP screen. */
class VipFormatTest {

    @Test fun persianDigitsOnlyInPersian() {
        assertEquals("۳۸", VipFormat.num(38L, persian = true))
        assertEquals("38", VipFormat.num(38L, persian = false))
        assertEquals("۰۱۲۳۴۵۶۷۸۹", VipFormat.digits("0123456789", persian = true))
        assertEquals("Amsterdam ۰۲", VipFormat.digits("Amsterdam 02", persian = true))
    }

    @Test fun latencySegmentsFollowTheSpec() {
        assertEquals(0, VipFormat.segments(null))
        assertEquals(5, VipFormat.segments(0))
        assertEquals(5, VipFormat.segments(49))
        assertEquals(4, VipFormat.segments(50))
        assertEquals(4, VipFormat.segments(79))
        assertEquals(3, VipFormat.segments(80))
        assertEquals(3, VipFormat.segments(119))
        assertEquals(2, VipFormat.segments(120))
        assertEquals(2, VipFormat.segments(2500))
    }

    @Test fun slowFrom120ms() {
        assertEquals(VipFormat.Tier.NONE, VipFormat.tier(null))
        assertEquals(VipFormat.Tier.GOOD, VipFormat.tier(119))
        assertEquals(VipFormat.Tier.SLOW, VipFormat.tier(120))
    }

    @Test fun durationAndClock() {
        assertEquals("00:04:12", VipFormat.duration(252, persian = false))
        assertEquals("۰۰:۰۴:۱۲", VipFormat.duration(252, persian = true))
        assertEquals("26:00:00", VipFormat.duration(93_600L, persian = false))
        assertEquals("00:00:00", VipFormat.duration(-5, persian = false))
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("۱۸:۴۲", VipFormat.clock(18L * 3_600_000 + 42L * 60_000, persian = true, zone = utc))
        assertEquals("", VipFormat.clock(0L, persian = true, zone = utc))
    }

    @Test fun serverLabelDropsFlags() {
        assertEquals("Amsterdam 02", VipFormat.serverLabel("\uD83C\uDDF3\uD83C\uDDF1 Amsterdam 02"))
        assertEquals("Dubai", VipFormat.serverLabel("  Dubai  - "))
    }

    @Test fun recoveryCodeIsMaskedLikeACardNumber() {
        assertEquals("MXR •••• •••• W5T6", maskRecoveryCode("MXR-7K2QD-H4M9P-X8V3N-W5T6K".dropLast(1)))
        assertEquals("MXR •••• •••• T6K2", maskRecoveryCode("MXR-7K2QD-H4M9P-X8V3N-W5T6K2"))
    }

    @Test fun protocolTags() {
        val tags = VipSamples.nodes.associate { it.profile.id to VipFormat.protocolTag(it) }
        assertEquals("Hysteria2", tags["ams"])
        assertEquals("REALITY", tags["fra"])
        assertEquals("TLS", tags["nyc"])
        assertEquals("WireGuard", tags["rtm"])
        assertEquals("TLS", tags["ist"])
    }

    @Test fun cardStates() {
        val home = VipSamples.home
        fun state(s: VipUiState, id: String) = VipFormat.cardState(s.nodes.first { it.profile.id == id }, s)
        assertEquals(CardState.ONLINE, state(home, "ams"))
        assertEquals(CardState.UNTESTED, state(home, "nue"))
        assertEquals(CardState.OFFLINE, state(home, "sjc"))
        assertEquals(CardState.CONNECTED, state(VipSamples.connected, "ams"))
        assertEquals(CardState.TESTING, state(VipSamples.testing, "rtm"))
        assertEquals(CardState.WAITING, state(VipSamples.testing, "nue"))
        assertEquals(NodeHealth.OFFLINE, VipSamples.testing.nodes.first { it.profile.id == "sjc" }.health)
    }
}
