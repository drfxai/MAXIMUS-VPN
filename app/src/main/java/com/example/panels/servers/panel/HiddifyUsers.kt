package com.example.panels.servers.panel

import java.util.Locale

/** Search, filter and counts for the Hiddify users list on the phone (the panel sends the whole list). */
object HiddifyUsers {
    enum class Filter { ALL, ONLINE, ACTIVE, DISABLED, EXPIRED, NO_DATA }

    data class Counts(val total: Int, val online: Int, val active: Int, val disabled: Int, val expired: Int, val noData: Int)

    fun counts(users: List<HiddifyAdminApi.User>, nowMs: Long) = Counts(
        total = users.size,
        online = users.count { it.online(nowMs) },
        active = users.count { it.status == "active" },
        disabled = users.count { it.status == "disabled" },
        expired = users.count { it.status == "expired" },
        noData = users.count { it.status == "no_data" }
    )

    /** Users matching [query] (name, comment or UUID prefix, case-insensitive) and [filter]; online users first. */
    fun select(users: List<HiddifyAdminApi.User>, query: String, filter: Filter, nowMs: Long): List<HiddifyAdminApi.User> {
        val q = query.trim().lowercase(Locale.ROOT)
        return users.filter { u ->
            (q.isEmpty() || u.name.lowercase(Locale.ROOT).contains(q) || u.comment.lowercase(Locale.ROOT).contains(q) || u.uuid.startsWith(q)) &&
                when (filter) {
                    Filter.ALL -> true
                    Filter.ONLINE -> u.online(nowMs)
                    Filter.ACTIVE -> u.status == "active"
                    Filter.DISABLED -> u.status == "disabled"
                    Filter.EXPIRED -> u.status == "expired"
                    Filter.NO_DATA -> u.status == "no_data"
                }
        }.sortedByDescending { it.online(nowMs) }
    }

    /** "12.4 GB", "850 MB", "∞" for a limit of 0 or less. */
    fun gb(value: Double, unlimitedWhenZero: Boolean = false): String = when {
        unlimitedWhenZero && value <= 0.0 -> "∞"
        value < 1.0 -> String.format(Locale.US, "%.0f MB", value * 1024)
        value < 100.0 -> String.format(Locale.US, "%.1f GB", value)
        else -> String.format(Locale.US, "%.0f GB", value)
    }

    /** Parses a days field: whole days in 1..10000. */
    fun parseDays(text: String): Int? = ascii(text).takeIf { it.matches(Regex("\\d{1,5}")) }?.toInt()?.takeIf { it in 1..HiddifyAdminApi.MAX_DAYS }

    /** Parses a traffic field in GB: up to two decimals, in (0, 1,000,000]. Accepts a comma as the decimal mark and Persian digits. */
    fun parseGb(text: String): Double? {
        val t = ascii(text)
        if (!t.matches(Regex("\\d{1,7}(\\.\\d{1,2})?"))) return null
        return t.toDouble().takeIf { it > 0.0 && it <= HiddifyAdminApi.MAX_GB }
    }

    private fun ascii(text: String): String = text.trim().map { c ->
            when (c) {
                in '۰'..'۹' -> '0' + (c - '۰')
                in '٠'..'٩' -> '0' + (c - '٠')
                ',', '٫' -> '.'
                else -> c
            }
        }.joinToString("")
}
