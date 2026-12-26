package com.example.ui.vip

import com.example.data.model.ProtocolType
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import java.util.Locale

/** Numbers, latency and names the way the VIP screen shows them. Pure code, shared with the tests. */
object VipFormat {

    /** Persian (Extended Arabic-Indic) digits for the fa locale; Latin digits elsewhere. Codes are never passed here. */
    fun digits(text: String, persian: Boolean): String {
        if (!persian) return text
        val out = StringBuilder(text.length)
        for (ch in text) out.append(if (ch in '0'..'9') '\u06F0' + (ch - '0') else ch)
        return out.toString()
    }

    fun num(n: Long, persian: Boolean): String = digits(n.toString(), persian)
    fun num(n: Int, persian: Boolean): String = digits(n.toString(), persian)

    /** How healthy a latency reads: green below 120 ms, amber from 120 ms, nothing without a measurement. */
    enum class Tier { GOOD, SLOW, NONE }

    const val SLOW_FROM_MS = 120L

    fun tier(ms: Long?): Tier = when {
        ms == null || ms < 0 -> Tier.NONE
        ms < SLOW_FROM_MS -> Tier.GOOD
        else -> Tier.SLOW
    }

    /** Lit segments of the 5-segment latency bar: <50 ms 5, <80 ms 4, <120 ms 3, slower 2, unmeasured 0. */
    fun segments(ms: Long?): Int = when {
        ms == null || ms < 0 -> 0
        ms < 50 -> 5
        ms < 80 -> 4
        ms < SLOW_FROM_MS -> 3
        else -> 2
    }

    /** A session length as hh:mm:ss (LTR-isolated by the caller). */
    fun duration(seconds: Long, persian: Boolean): String {
        val s = seconds.coerceAtLeast(0)
        return digits(String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60), persian)
    }

    /** A clock time hh:mm in [zone]; empty for 0 (never updated). */
    fun clock(epochMs: Long, persian: Boolean, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
        if (epochMs <= 0L) return ""
        val f = java.text.SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = zone }
        return digits(f.format(java.util.Date(epochMs)), persian)
    }

    /** The country's name in [locale] (Persian names come from the platform's ICU data), or null. */
    fun countryName(code: String?, locale: Locale): String? {
        if (code == null || code.length != 2) return null
        val name = Locale("", code.uppercase(Locale.ROOT)).getDisplayCountry(locale)
        return name.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) }
    }

    /**
     * The second line of a location card: the server's own name without flag emoji, which usually names the city
     * ("Amsterdam 02"). Never the address.
     */
    fun serverLabel(name: String): String {
        val cleaned = buildString {
            var i = 0
            while (i < name.length) {
                val cp = name.codePointAt(i)
                // Regional-indicator letters (flags) and variation selectors.
                if (cp !in 0x1F1E6..0x1F1FF && cp != 0xFE0F) appendCodePoint(cp)
                i += Character.charCount(cp)
            }
        }
        return cleaned.replace(Regex("\\s+"), " ").trim().trim('-', '|', '·', '_').trim().take(28)
    }

    /**
     * The protocol tag on a card: the protocol people know for UDP protocols, otherwise the protocol and what
     * encrypts it ("Trojan · REALITY", "VLESS · TLS"), so a Trojan server never reads as a VLESS REALITY one.
     */
    fun protocolTag(node: FreeNode): String = when (node.profile.protocolType) {
        ProtocolType.HYSTERIA2 -> "Hysteria2"
        ProtocolType.WIREGUARD -> "WireGuard"
        ProtocolType.TUIC -> "TUIC"
        else -> node.secureLabel()?.let { "${node.protocol} · $it" } ?: node.protocol
    }

    /** How a location card is drawn. */
    enum class CardState { CONNECTED, TESTING, WAITING, UNTESTED, OFFLINE, ONLINE }

    fun cardState(node: FreeNode, state: VipUiState): CardState = when {
        state.connectedId != null && node.profile.id == state.connectedId -> CardState.CONNECTED
        state.testing && node.profile.id == state.testingId -> CardState.TESTING
        node.health == NodeHealth.OFFLINE -> CardState.OFFLINE
        node.health == NodeHealth.QUEUED -> if (state.testing) CardState.WAITING else CardState.UNTESTED
        else -> CardState.ONLINE
    }

    // ---------------------------------------------------------------- plan time

    private const val DAY_MS = 86_400_000L

    /** What the account card says about the plan's time. */
    enum class PlanLeft { NO_EXPIRY, DAYS, ONE_DAY, UNDER_A_DAY, EXPIRED }

    /** [days] left (rounded up), and the end date long ("8 Dey 1405" / "28 Dec 2026") and short (no year). */
    data class PlanTime(val left: PlanLeft, val days: Int, val date: String, val shortDate: String)

    /**
     * The plan's remaining time from the manifest/account `plan_expires` (epoch ms). 0 or less means no end date
     * (unlimited, or free during launch). Persian dates use the Solar Hijri calendar and Persian digits.
     */
    fun planTime(
        expires: Long, expired: Boolean, now: Long, persian: Boolean,
        locale: Locale = Locale.getDefault(), zone: java.util.TimeZone = java.util.TimeZone.getDefault()
    ): PlanTime {
        if (expires <= 0L) return PlanTime(PlanLeft.NO_EXPIRY, 0, "", "")
        val date = expiryDate(expires, persian, locale, zone, withYear = true)
        val short = expiryDate(expires, persian, locale, zone, withYear = false)
        val remaining = expires - now
        if (expired || remaining <= 0L) return PlanTime(PlanLeft.EXPIRED, 0, date, short)
        val days = ((remaining + DAY_MS - 1) / DAY_MS).toInt()
        val left = when {
            remaining < DAY_MS -> PlanLeft.UNDER_A_DAY
            days == 1 -> PlanLeft.ONE_DAY
            else -> PlanLeft.DAYS
        }
        return PlanTime(left, days, date, short)
    }

    private val PERSIAN_MONTHS = listOf(
        "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
        "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند"
    )

    /** A calendar date in [zone]: Solar Hijri with Persian digits ("۸ دی ۱۴۰۵"), otherwise "28 Dec 2026" in [locale]. */
    fun expiryDate(epochMs: Long, persian: Boolean, locale: Locale, zone: java.util.TimeZone, withYear: Boolean): String {
        if (!persian) {
            val f = java.text.SimpleDateFormat(if (withYear) "d MMM yyyy" else "d MMM", locale).apply { timeZone = zone }
            return f.format(java.util.Date(epochMs))
        }
        val cal = java.util.GregorianCalendar(zone).apply { timeInMillis = epochMs }
        val (jy, jm, jd) = gregorianToJalali(cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH) + 1, cal.get(java.util.Calendar.DAY_OF_MONTH))
        val text = if (withYear) "$jd ${PERSIAN_MONTHS[jm - 1]} $jy" else "$jd ${PERSIAN_MONTHS[jm - 1]}"
        return digits(text, true)
    }

    /** Gregorian to Solar Hijri (Jalali) date: year, month 1..12, day. */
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
        return if (days < 186) Triple(jy, 1 + days / 31, 1 + days % 31)
        else Triple(jy, 7 + (days - 186) / 30, 1 + (days - 186) % 30)
    }
}
