package com.example.ui.vip

import com.example.vpn.subscription.VipAccountProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/** The plan, its time left and the 72-hour test as the gold card shows them, and where servers are. */
class VipPlanTest {
    private val day = VipPlan.DAY_MS
    private val now = 1_766_600_000_000L

    @Test fun daysLeftRoundUpAndHoursTakeOverUnderADay() {
        val s = VipPlan.status("vip_1m", false, "active", now - 28 * day, now + 2 * day - 3_600_000L, now)
        assertEquals(VipPlan.Kind.MONTH_1, s.kind)
        assertEquals(2, s.daysLeft)
        assertFalse(s.expired)
        assertTrue(s.hasExpiry)
        assertEquals(47f / 719f, s.remaining!!, 0.001f)
        val hours = VipPlan.status("vip_3m", false, "active", now - 89 * day, now + 5 * 3_600_000L - 1, now)
        assertTrue(hours.lessThanADay)
        assertEquals(5, hours.hoursLeft)
    }

    @Test fun expiredAndFreeMode() {
        val expired = VipPlan.status("trial", false, "active", now - 30 * day, now - 1, now)
        assertTrue(expired.expired)
        assertEquals(0, expired.daysLeft)
        assertEquals(0f, expired.remaining!!, 0f)
        // Free mode never expires, whatever the dates say.
        val free = VipPlan.status("launch_free", true, "active", now - 40 * day, now - day, now)
        assertEquals(VipPlan.Kind.FREE_MODE, free.kind)
        assertFalse(free.expired)
        assertFalse(free.hasExpiry)
        // No expiry from the server: nothing to count down.
        assertFalse(VipPlan.status("vip_1m", false, "active", 0L, 0L, now).hasExpiry)
        assertNull(VipPlan.status("vip_1m", false, "active", 0L, now + day, now).remaining)
        assertTrue(VipPlan.status("vip_1m", false, "blocked", 0L, now + day, now).blocked)
    }

    @Test fun planKinds() {
        assertEquals(VipPlan.Kind.TRIAL, VipPlan.kind("trial", false, trial72hClaimed = false))
        assertEquals(VipPlan.Kind.TRIAL_72H, VipPlan.kind("trial", false, trial72hClaimed = true))
        assertEquals(VipPlan.Kind.TRIAL_72H, VipPlan.kind("trial3", false, trial72hClaimed = false))
        assertEquals(VipPlan.Kind.MONTH_3, VipPlan.kind("vip_3m", false, false))
        assertEquals(VipPlan.Kind.LAUNCH, VipPlan.kind("launch_free", false, false))
        assertEquals(VipPlan.Kind.OTHER, VipPlan.kind("gift_7d", false, false))
    }

    @Test fun jalaliDates() {
        assertEquals(Triple(1405, 10, 4), VipPlan.gregorianToJalali(2026, 12, 25))
        assertEquals(Triple(1405, 1, 1), VipPlan.gregorianToJalali(2026, 3, 21))
        assertEquals(Triple(1404, 12, 29), VipPlan.gregorianToJalali(2026, 3, 20))
        assertEquals(Triple(1403, 1, 1), VipPlan.gregorianToJalali(2024, 3, 20))
        val tehran = TimeZone.getTimeZone("Asia/Tehran")
        // 2026-12-27 12:00 Tehran.
        val dec27 = 1_798_360_200_000L
        assertEquals("۶ دی", VipPlan.shortDate(dec27, Locale("fa"), tehran))
        assertEquals("۱۴۰۵/۱۰/۰۶", VipPlan.fullDate(dec27, Locale("fa"), tehran))
        assertEquals("Dec 27", VipPlan.shortDate(dec27, Locale.US, tehran))
        assertEquals("2026-12-27", VipPlan.fullDate(dec27, Locale.US, tehran))
        assertEquals("", VipPlan.shortDate(0L, Locale.US))
    }

    @Test fun samplesShowTheDesignedCard() {
        val s = VipSamples.account.planStatus(System.currentTimeMillis())
        assertEquals(VipPlan.Kind.TRIAL_72H, s.kind)
        assertEquals(2, s.daysLeft)
        assertTrue(VipSamples.accountTrialOffer.trialOffered)
        assertFalse(VipSamples.account.trialOffered)
    }

    @Test fun countryFromNameFlagCodeOrMeasuredExit() {
        // The card from the field: nothing in the name, so it waits for a measured exit.
        assertNull(VipCountry.resolve("VIP Trojan Fast", null))
        assertEquals("DE", VipCountry.resolve("VIP Trojan Fast", null, measuredExit = "de"))
        assertEquals("US", VipCountry.resolve("VIP Trojan Fast", "NL", measuredExit = "US"))
        assertEquals("NL", VipCountry.resolve("anything", "nl"))
        assertEquals("DE", VipCountry.fromName("DE · VLESS 12 · YT TG"))
        assertEquals("US", VipCountry.fromName("\uD83C\uDDFA\uD83C\uDDF8 VIP Hysteria2 Fast"))
        assertEquals("US", VipCountry.fromName("VIP US Fast"))
        assertEquals("GB", VipCountry.fromName("VIP UK 2"))
        assertEquals("US", VipCountry.fromName("VIP New York 01"))
        assertEquals("US", VipCountry.fromName("San Jose · Hysteria2"))
        assertEquals("DE", VipCountry.fromName("Frankfurt-02"))
        assertEquals("DE", VipCountry.fromName("سرور آلمان"))
        assertEquals("NL", VipCountry.fromName("Нидерланды 1"))
        assertEquals("CA", VipCountry.fromName("Toronto"))
        // Words and protocol bits are not countries.
        assertNull(VipCountry.fromName("VIP IN TLS"))
        assertNull(VipCountry.fromName("Reality WS fast"))
        assertNull(VipCountry.clean("XX"))
    }

    @Test fun storeCarriesTheTrialAndTheFingerprintIsAHash() {
        val store = VipAccountProtocol.parseStore(
            """{"sales":true,"mode":"paid","buy_available":true,"card_coming_soon":true,"trial_days":30,"trial3_days":3,
               "plans":[{"id":"vip_1m","days":30,"unlimited":true,"price_usd":2,"price_ton":2.8}],
               "methods":{"usdt":true,"usdt_bep20":true,"ton":true,"card":false}}"""
        )
        assertEquals(30, store.trialDays)
        assertEquals(3, store.trial3Days)
        assertEquals(72, store.trial3Hours)
        assertEquals(0, VipAccountProtocol.parseStore("""{"plans":[]}""").trial3Days)
        val fp = VipAccountProtocol.trialFingerprint("9774d56d682e549c")
        assertTrue(fp.matches(Regex("[0-9a-f]{64}")))
        assertFalse(fp.contains("9774d56d682e549c"))
        assertEquals(fp, VipAccountProtocol.trialFingerprint(" 9774D56D682E549C "))
    }

    @Test fun accountViewKeepsWhatTheAnswerLeavesOut() {
        val before = VipAccountProtocol.AccountView("trial", "paid", "active", now - day, now + 29 * day, 1, 3)
        val after = VipAccountProtocol.parseAccountView(
            """{"account_id":"x","plan":"trial","plan_started":${now - day},"plan_expires":${now + 32 * day},"trial_days":3}""", before
        )
        assertEquals(now + 32 * day, after.planExpires)
        assertEquals("paid", after.mode)
        assertEquals(1, after.devices)
        val issued = VipAccountProtocol.parseIssued(
            """{"account_id":"0123456789abcdef0123456789abcdef","device_id":"d","token":"${"a".repeat(43)}","plan":"trial",
               "mode":"paid","status":"active","plan_started":$now,"plan_expires":${now + 30 * day},"devices":1,"device_limit":3}"""
        )
        assertEquals(now, issued.planStarted)
        assertEquals("active", issued.status)
    }
}
