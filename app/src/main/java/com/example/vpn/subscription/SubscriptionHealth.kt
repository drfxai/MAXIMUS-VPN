package com.example.vpn.subscription

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * What a subscription's last syncs said, kept beside the subscription row (no database change):
 *
 * - Usage and expiry from the `subscription-userinfo` header panels send (`upload=..; download=..; total=..; expire=..`),
 *   and the update interval from `profile-update-interval` (hours), when the source sends them.
 * - Failures in a row and the next automatic retry. Build 190 diagnostic: a subscription answering HTTP 404 was fetched
 *   again after every connect. After the first failure the next connect may try once more; from the second failure in
 *   a row automatic retries back off: a link that answers 401/403/404/410 (a broken link) from [PERMANENT_BASE_MS]
 *   doubling to [PERMANENT_MAX_MS], other failures (timeouts, 5xx, TLS) from [TRANSIENT_BASE_MS] to [TRANSIENT_MAX_MS].
 *   The user's own Update or Retry always runs.
 */
object SubscriptionHealth {
    const val TRANSIENT_BASE_MS = 5 * 60_000L
    const val TRANSIENT_MAX_MS = 6 * 3_600_000L
    const val PERMANENT_BASE_MS = 30 * 60_000L
    const val PERMANENT_MAX_MS = 24 * 3_600_000L
    /** A permanent answer this many times in a row marks the link broken. */
    const val BROKEN_AFTER = 2
    val PERMANENT_CODES = setOf(401, 403, 404, 410)

    data class Usage(val upload: Long?, val download: Long?, val total: Long?, val expire: Long?) {
        val used: Long? get() = if (upload == null && download == null) null else (upload ?: 0L) + (download ?: 0L)
        /** Bytes left; null when the plan has no total (0 or missing means unlimited). */
        val remaining: Long? get() = total?.takeIf { it > 0 }?.let { t -> (t - (used ?: 0L)).coerceAtLeast(0L) }
        val unlimited: Boolean get() = total == null || total <= 0
        /** Expiry in epoch milliseconds; null when there is none (0 means never). */
        val expiresAtMs: Long? get() = expire?.takeIf { it > 0 }?.let { if (it < 100_000_000_000L) it * 1000 else it }
    }

    data class State(
        val failures: Int = 0,
        val lastCode: Int? = null,
        val lastError: String? = null,
        val lastAttemptAt: Long = 0L,
        val lastSuccessAt: Long = 0L,
        val nextRetryAt: Long = 0L,
        val usage: Usage? = null,
        val updateIntervalHours: Int? = null,
        /** Configurations found by the last successful sync. */
        val lastFound: Int? = null,
        val lastAdded: Int? = null,
        /** The panel's `profile-title` and `support-url` from the last answer that sent them. */
        val title: String? = null,
        val supportUrl: String? = null
    ) {
        val permanent: Boolean get() = lastCode != null && lastCode in PERMANENT_CODES
        val broken: Boolean get() = failures >= BROKEN_AFTER && permanent
        /** An automatic refresh may run now (the user's own Update always may). */
        fun mayAutoRetry(now: Long): Boolean = failures == 0 || now >= nextRetryAt
    }

    /** Parses `upload=1; download=2; total=3; expire=4` (any order, spaces, missing fields). Null when nothing is there. */
    fun parseUserInfo(header: String?): Usage? = SubscriptionLink.usage(header)?.let { Usage(it.upload, it.download, it.total, it.expire) }

    /** `profile-update-interval` in hours, 1..168. */
    fun parseUpdateInterval(header: String?): Int? = SubscriptionLink.updateIntervalHours(header)

    /** The HTTP status in a failure text ("HTTP 404", "HTTP 503: ..."). */
    fun httpCode(reason: String?): Int? = reason?.let { Regex("HTTP (\\d{3})").find(it)?.groupValues?.get(1)?.toIntOrNull() }

    /**
     * The code that describes a failed sync: permanent only when every source that answered with HTTP said a permanent
     * code and none failed for a network reason (a mirror timing out says nothing about the link).
     */
    fun codeOf(failures: List<Pair<String, String>>): Int? {
        val codes = failures.map { httpCode(it.second) }
        if (codes.isEmpty()) return null
        if (codes.all { it != null && it in PERMANENT_CODES }) return codes.first()
        return codes.firstOrNull { it != null && it !in PERMANENT_CODES }
    }

    /**
     * Wait before the next automatic try after [failures] failures in a row: none after the first (one failure is often
     * the network of the moment, and the next connect may reach it), then the base doubling up to the cap.
     */
    fun backoffMs(failures: Int, permanent: Boolean): Long {
        if (failures <= 1) return 0L
        val base = if (permanent) PERMANENT_BASE_MS else TRANSIENT_BASE_MS
        val max = if (permanent) PERMANENT_MAX_MS else TRANSIENT_MAX_MS
        val n = (failures - 2).coerceIn(0, 20)
        return minOf(max, base shl n)
    }

    /** The interval an automatic refresh uses: the user's own, or the source's `profile-update-interval` when the user kept the default. */
    fun intervalMs(subscription: com.example.data.model.SubscriptionInfo, state: State): Long {
        val own = subscription.refreshIntervalMinutes.coerceAtLeast(15) * 60_000L
        val source = state.updateIntervalHours?.let { it * 3_600_000L }
        return if (subscription.refreshIntervalMinutes == DEFAULT_INTERVAL_MINUTES && source != null) source else own
    }

    /**
     * Whether an automatic refresh of [subscription] runs now: a failing one when its backoff ended, a healthy one
     * when its interval passed since the last successful update.
     */
    fun isDue(subscription: com.example.data.model.SubscriptionInfo, state: State, now: Long): Boolean {
        if (state.failures > 0) return now >= state.nextRetryAt
        val since = maxOf(state.lastSuccessAt, subscription.lastUpdated)
        // A subscription that failed before this record existed is retried once, then backs off here.
        if (subscription.lastError != null && state.lastAttemptAt == 0L) return true
        return now - since >= intervalMs(subscription, state)
    }

    const val DEFAULT_INTERVAL_MINUTES = 1440

    /** Update intervals the user can pick, in minutes (0 = automatic updates off). */
    val INTERVAL_CHOICES = listOf(360, 720, 1440, 2880, 10080)

    /** "1.5 GB" style size. Pure. */
    fun bytes(n: Long): String {
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var v = n.toDouble(); var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return if (i == 0 || v >= 100) "${v.toLong()} ${units[i]}" else String.format(java.util.Locale.US, "%.1f %s", v, units[i])
    }

    /** "12.0 GB of 50.0 GB used · 38.0 GB left" / "3.0 GB used · unlimited", or null without usage. Pure. */
    fun usageLine(u: Usage): String? {
        val used = u.used
        return when {
            u.unlimited && used == null -> null
            u.unlimited -> "${bytes(used!!)} used · unlimited"
            else -> "${bytes(used ?: 0L)} of ${bytes(u.total!!)} used · ${bytes(u.remaining ?: 0L)} left"
        }
    }

    /** "expires in 12 days", "expires today", "expired 3 days ago", or null when the plan does not expire. Pure. */
    fun expiryLine(u: Usage, now: Long): String? {
        val at = u.expiresAtMs ?: return null
        val days = (at - now) / 86_400_000L
        return when {
            at <= now -> ((now - at) / 86_400_000L).let { if (it <= 0) "expired today" else "expired $it day${if (it == 1L) "" else "s"} ago" }
            days <= 0 -> "expires today"
            else -> "expires in $days day${if (days == 1L) "" else "s"}"
        }
    }

    /** The plan ran out: no data left or past its expiry. Pure. */
    fun exhausted(u: Usage, now: Long): Boolean = (u.remaining == 0L && !u.unlimited) || (u.expiresAtMs?.let { it <= now } == true)

    fun afterFailure(prev: State, code: Int?, error: String, now: Long): State {
        val failures = prev.failures + 1
        val permanent = code != null && code in PERMANENT_CODES
        return prev.copy(failures = failures, lastCode = code, lastError = error, lastAttemptAt = now,
            nextRetryAt = now + backoffMs(failures, permanent))
    }

    fun afterSuccess(prev: State, usage: Usage?, intervalHours: Int?, found: Int, added: Int, now: Long,
                     title: String? = null, supportUrl: String? = null): State =
        State(failures = 0, lastCode = null, lastError = null, lastAttemptAt = now, lastSuccessAt = now, nextRetryAt = 0L,
            usage = usage ?: prev.usage, updateIntervalHours = intervalHours ?: prev.updateIntervalHours,
            lastFound = found, lastAdded = added, title = title ?: prev.title, supportUrl = supportUrl ?: prev.supportUrl)

    fun toJson(s: State): JSONObject = JSONObject()
        .put("f", s.failures).put("at", s.lastAttemptAt).put("ok", s.lastSuccessAt).put("next", s.nextRetryAt)
        .apply {
            s.lastCode?.let { put("code", it) }
            s.lastError?.let { put("err", it) }
            s.updateIntervalHours?.let { put("ih", it) }
            s.lastFound?.let { put("found", it) }
            s.lastAdded?.let { put("added", it) }
            s.title?.let { put("title", it) }
            s.supportUrl?.let { put("support", it) }
            s.usage?.let { u ->
                put("u", JSONObject().apply {
                    u.upload?.let { put("up", it) }; u.download?.let { put("down", it) }
                    u.total?.let { put("total", it) }; u.expire?.let { put("exp", it) }
                })
            }
        }

    fun fromJson(o: JSONObject): State {
        fun long(obj: JSONObject, k: String) = if (obj.has(k)) obj.optLong(k) else null
        val u = o.optJSONObject("u")
        return State(
            failures = o.optInt("f"), lastCode = if (o.has("code")) o.optInt("code") else null,
            lastError = o.optString("err").takeIf { o.has("err") }, lastAttemptAt = o.optLong("at"), lastSuccessAt = o.optLong("ok"),
            nextRetryAt = o.optLong("next"),
            usage = u?.let { Usage(long(it, "up"), long(it, "down"), long(it, "total"), long(it, "exp")) },
            updateIntervalHours = if (o.has("ih")) o.optInt("ih") else null,
            lastFound = if (o.has("found")) o.optInt("found") else null,
            lastAdded = if (o.has("added")) o.optInt("added") else null,
            title = o.optString("title").takeIf { o.has("title") },
            supportUrl = o.optString("support").takeIf { o.has("support") }
        )
    }
}

/** Where [SubscriptionHealth.State] is kept, by subscription id. */
interface SubscriptionHealthStore {
    fun get(id: String): SubscriptionHealth.State
    fun put(id: String, state: SubscriptionHealth.State)
    fun remove(id: String)
    fun all(): Map<String, SubscriptionHealth.State>

    class InMemory : SubscriptionHealthStore {
        private val map = ConcurrentHashMap<String, SubscriptionHealth.State>()
        override fun get(id: String) = map[id] ?: SubscriptionHealth.State()
        override fun put(id: String, state: SubscriptionHealth.State) { map[id] = state }
        override fun remove(id: String) { map.remove(id) }
        override fun all(): Map<String, SubscriptionHealth.State> = map.toMap()
    }

    class Prefs(private val prefs: android.content.SharedPreferences) : SubscriptionHealthStore {
        override fun get(id: String): SubscriptionHealth.State = prefs.getString(id, null)
            ?.let { runCatching { SubscriptionHealth.fromJson(JSONObject(it)) }.getOrNull() } ?: SubscriptionHealth.State()
        override fun put(id: String, state: SubscriptionHealth.State) { prefs.edit().putString(id, SubscriptionHealth.toJson(state).toString()).apply() }
        override fun remove(id: String) { prefs.edit().remove(id).apply() }
        override fun all(): Map<String, SubscriptionHealth.State> = prefs.all.keys.associateWith { get(it) }
    }
}

/** The User-Agent each subscription is fetched with, by subscription id (absent: [SubscriptionLink.DEFAULT_USER_AGENT]). */
interface SubscriptionUserAgentStore {
    fun get(id: String): String?
    fun put(id: String, userAgent: String?)

    class InMemory : SubscriptionUserAgentStore {
        private val map = ConcurrentHashMap<String, String>()
        override fun get(id: String): String? = map[id]
        override fun put(id: String, userAgent: String?) { if (userAgent.isNullOrBlank()) map.remove(id) else map[id] = userAgent }
    }

    class Prefs(private val prefs: android.content.SharedPreferences) : SubscriptionUserAgentStore {
        override fun get(id: String): String? = prefs.getString(id, null)
        override fun put(id: String, userAgent: String?) {
            if (userAgent.isNullOrBlank()) prefs.edit().remove(id).apply() else prefs.edit().putString(id, userAgent).apply()
        }
    }
}
