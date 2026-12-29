package com.example.ui.vip

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * What the gold VIP card says about the subscription: which plan is active, how long it has left and how much of it
 * is used. Pure code, shared with the tests; the values come from the Worker (`plan`, `mode`, `plan_started`,
 * `plan_expires`), as the register/recover/redeem/claim/trial answers and the signed personal manifest carry them.
 */
object VipPlan {
    const val DAY_MS = 86_400_000L
    const val HOUR_MS = 3_600_000L

    enum class Kind {
        /** VIP_MODE=free on the server: nothing expires during launch. */
        FREE_MODE,
        /** The 30 free days every new account gets (plan "trial"). */
        TRIAL,
        /** The free days plus the one-time 72-hour test (plan "trial3", or "trial" after the test was claimed). */
        TRIAL_72H,
        MONTH_1,
        MONTH_3,
        /** Phase-1 "launch_free" accounts. */
        LAUNCH,
        OTHER
    }

    data class Status(
        val kind: Kind,
        /** The server's plan id, for plans this build does not know by name. */
        val planId: String,
        /** 0 when the server sent no expiry. */
        val expiresAt: Long,
        /** Whole days left, rounded up (a plan with 30 h left has 2 days); 0 once expired. */
        val daysLeft: Int,
        /** Whole hours left, rounded up; used when less than a day is left. */
        val hoursLeft: Int,
        val expired: Boolean,
        /** Share of the plan still left, 0..1, or null when the start is unknown. */
        val remaining: Float?,
        val blocked: Boolean
    ) {
        val hasExpiry: Boolean get() = expiresAt > 0L && kind != Kind.FREE_MODE
        val lessThanADay: Boolean get() = hasExpiry && !expired && daysLeft <= 1 && hoursLeft < 24
    }

    fun kind(plan: String, freeMode: Boolean, trial72hClaimed: Boolean): Kind = when {
        freeMode -> Kind.FREE_MODE
        plan == "trial3" -> Kind.TRIAL_72H
        plan == "trial" -> if (trial72hClaimed) Kind.TRIAL_72H else Kind.TRIAL
        plan == "vip_1m" -> Kind.MONTH_1
        plan == "vip_3m" -> Kind.MONTH_3
        plan == "launch_free" -> Kind.LAUNCH
        else -> Kind.OTHER
    }

    fun status(
        plan: String,
        freeMode: Boolean,
        accountStatus: String,
        started: Long,
        expires: Long,
        now: Long,
        trial72hClaimed: Boolean = false
    ): Status {
        val left = expires - now
        val expired = expires > 0L && left <= 0L && !freeMode
        val days = if (expires <= 0L || left <= 0L) 0 else ((left + DAY_MS - 1) / DAY_MS).toInt()
        val hours = if (expires <= 0L || left <= 0L) 0 else ((left + HOUR_MS - 1) / HOUR_MS).toInt()
        val remaining = if (expires > 0L && started in 1 until expires) {
            (left.toFloat() / (expires - started).toFloat()).coerceIn(0f, 1f)
        } else null
        return Status(
            kind = kind(plan, freeMode, trial72hClaimed),
            planId = plan,
            expiresAt = expires,
            daysLeft = days,
            hoursLeft = hours,
            expired = expired,
            remaining = remaining,
            blocked = accountStatus == "blocked"
        )
    }

    /** "Dec 27" (English), "27 дек." (Russian) or "۶ دی" (Persian, solar Hijri calendar), in [zone]. */
    fun shortDate(epochMs: Long, locale: Locale, zone: TimeZone = TimeZone.getDefault()): String {
        if (epochMs <= 0L) return ""
        if (locale.language == "fa") {
            val (_, m, d) = jalali(epochMs, zone)
            return VipFormat.digits("$d ${JALALI_MONTHS[m - 1]}", persian = true)
        }
        val pattern = if (locale.language == "ru") "d MMM" else "MMM d"
        return java.text.SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(java.util.Date(epochMs))
    }

    /** "1405/10/06" in Persian, "2026-12-27" otherwise: the full expiry date in the sheet. */
    fun fullDate(epochMs: Long, locale: Locale, zone: TimeZone = TimeZone.getDefault()): String {
        if (epochMs <= 0L) return ""
        if (locale.language == "fa") {
            val (y, m, d) = jalali(epochMs, zone)
            return VipFormat.digits(String.format(Locale.US, "%04d/%02d/%02d", y, m, d), persian = true)
        }
        return java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = zone }.format(java.util.Date(epochMs))
    }

    private val JALALI_MONTHS = listOf(
        "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور", "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند"
    )

    /** The solar Hijri (Jalali) date of [epochMs] in [zone]: year, month 1..12, day. */
    fun jalali(epochMs: Long, zone: TimeZone = TimeZone.getDefault()): Triple<Int, Int, Int> {
        val cal = Calendar.getInstance(zone, Locale.US).apply { timeInMillis = epochMs }
        return gregorianToJalali(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    }

    /** The well-known arithmetic conversion (valid for 1600..3000). */
    fun gregorianToJalali(gy: Int, gm: Int, gd: Int): Triple<Int, Int, Int> {
        val gdm = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
        val gy2 = if (gm > 2) gy + 1 else gy
        var days = 355666 + 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400 + gd + gdm[gm - 1]
        var jy = -1595 + 33 * (days / 12053)
        days %= 12053
        jy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) {
            jy += (days - 1) / 365
            days = (days - 1) % 365
        }
        val jm: Int
        val jd: Int
        if (days < 186) {
            jm = 1 + days / 31
            jd = 1 + days % 31
        } else {
            jm = 7 + (days - 186) / 30
            jd = 1 + (days - 186) % 30
        }
        return Triple(jy, jm, jd)
    }
}
