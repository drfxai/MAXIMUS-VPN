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
        assertEquals("VLESS · REALITY", tags["fra"])
        assertEquals("Trojan · TLS", tags["nyc"])
        assertEquals("WireGuard", tags["rtm"])
        assertEquals("Trojan · TLS", tags["ist"])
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

    // ---- plan name + days left + end date on the account card (build 216 report)

    private val tehran = TimeZone.getTimeZone("Asia/Tehran")
    private val day = 86_400_000L

    @Test fun solarHijriDates() {
        assertEquals(Triple(1405, 10, 5), VipFormat.gregorianToJalali(2026, 12, 26))
        assertEquals(Triple(1403, 1, 1), VipFormat.gregorianToJalali(2024, 3, 20))
        assertEquals(Triple(1403, 12, 30), VipFormat.gregorianToJalali(2025, 3, 20))
        assertEquals(Triple(1405, 1, 1), VipFormat.gregorianToJalali(2026, 3, 21))
    }

    @Test fun planTimeDaysLeftAndEndDate() {
        // 2026-12-26 10:00 UTC (13:30 Tehran); a 3-day trial started now ends 2026-12-29.
        val now = 1_798_279_200_000L
        val t = VipFormat.planTime(now + 3 * day, expired = false, now = now, persian = true, zone = tehran)
        assertEquals(VipFormat.PlanLeft.DAYS, t.left)
        assertEquals(3, t.days)
        assertEquals("۸ دی ۱۴۰۵", t.date)
        assertEquals("۸ دی", t.shortDate)
        val en = VipFormat.planTime(now + 3 * day - 1, expired = false, now = now, persian = false, locale = java.util.Locale.US, zone = tehran)
        assertEquals(3, en.days)
        assertEquals("29 Dec 2026", en.date)
        assertEquals("29 Dec", en.shortDate)
        assertEquals(VipFormat.PlanLeft.ONE_DAY, VipFormat.planTime(now + day, false, now, false, zone = tehran).left)
        assertEquals(VipFormat.PlanLeft.UNDER_A_DAY, VipFormat.planTime(now + 3_600_000L, false, now, false, zone = tehran).left)
        assertEquals(2, VipFormat.planTime(now + day + 1, false, now, false, zone = tehran).days)
    }

    @Test fun planTimeWithoutAnEndOrAlreadyOver() {
        val now = 1_798_279_200_000L
        val none = VipFormat.planTime(0L, expired = false, now = now, persian = true)
        assertEquals(VipFormat.PlanLeft.NO_EXPIRY, none.left)
        assertEquals("", none.date)
        val over = VipFormat.planTime(now - day, expired = false, now = now, persian = false, locale = java.util.Locale.US, zone = tehran)
        assertEquals(VipFormat.PlanLeft.EXPIRED, over.left)
        assertEquals("25 Dec 2026", over.date)
        // The server's own expired flag wins over a clock that says time is left.
        assertEquals(VipFormat.PlanLeft.EXPIRED, VipFormat.planTime(now + day, expired = true, now = now, persian = false).left)
    }

    @Test fun planTimeIsHiddenInFreeModeAndWhileSettingUp() {
        val now = 1_798_279_200_000L
        val ready = VipAccountUi(status = com.example.vpn.subscription.VipAccounts.Status.READY, plan = "trial", freeMode = false, planExpires = now + 2 * day)
        assertEquals(2, planTimeOf(ready, persian = false, now = now)?.days)
        assertEquals(null, planTimeOf(ready.copy(freeMode = true), persian = false, now = now))
        assertEquals(null, planTimeOf(ready.copy(status = com.example.vpn.subscription.VipAccounts.Status.REGISTERING), persian = false, now = now))
        assertEquals(VipFormat.PlanLeft.NO_EXPIRY, planTimeOf(ready.copy(planExpires = 0L), persian = false, now = now)?.left)
    }

    @Test fun trojanRealityTagNamesTheProtocol() {
        val p = com.example.data.model.VlessProfile(id = "t", name = "VIP Trojan Fast", address = "203.0.113.1", port = 443, uuid = "x",
            security = "reality", protocolType = com.example.data.model.ProtocolType.TROJAN)
        assertEquals("Trojan · REALITY", VipFormat.protocolTag(com.example.ui.freeconfigs.FreeNode(profile = p, country = "US", latencyMs = null, health = NodeHealth.QUEUED)))
    }
}
