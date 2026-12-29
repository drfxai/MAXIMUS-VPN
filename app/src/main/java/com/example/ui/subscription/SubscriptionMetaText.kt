package com.example.ui.subscription

import android.content.res.Resources
import com.example.R
import com.example.vpn.subscription.SubscriptionHealth

/**
 * What a subscription's provider reported (subscription-userinfo, profile-update-interval, profile-title), worded in
 * the app language. Used by the Subscriptions list and by the message after a subscription is added from Nodes > Add.
 */
object SubscriptionMetaText {
    fun usage(res: Resources, u: SubscriptionHealth.Usage): String? {
        val used = u.used
        return when {
            u.unlimited && used == null -> null
            u.unlimited -> res.getString(R.string.ps_usage_unlimited, SubscriptionHealth.bytes(used!!))
            else -> res.getString(R.string.ps_usage_of_total, SubscriptionHealth.bytes(used ?: 0L),
                SubscriptionHealth.bytes(u.total!!), SubscriptionHealth.bytes(u.remaining ?: 0L))
        }
    }

    fun expiry(res: Resources, u: SubscriptionHealth.Usage, now: Long): String? {
        val at = u.expiresAtMs ?: return null
        val days = ((at - now) / 86_400_000L).toInt()
        return when {
            at <= now -> ((now - at) / 86_400_000L).toInt().let {
                if (it <= 0) res.getString(R.string.ps_expired_today) else res.getQuantityString(R.plurals.ps_expired_days_ago, it, it)
            }
            days <= 0 -> res.getString(R.string.ps_expires_today)
            else -> res.getQuantityString(R.plurals.ps_expires_in_days, days, days)
        }
    }

    /** "Provider updates it every 12 h" from profile-update-interval, or null. */
    fun interval(res: Resources, state: SubscriptionHealth.State): String? =
        state.updateIntervalHours?.let { res.getString(R.string.nodes_sub_update_interval, it) }

    /** One line for the message after an import: title, usage, expiry and interval, whichever the provider sent. */
    fun summary(res: Resources, state: SubscriptionHealth.State?, now: Long = System.currentTimeMillis()): String? {
        state ?: return null
        val parts = listOfNotNull(
            state.title,
            state.usage?.let { usage(res, it) },
            state.usage?.let { expiry(res, it, now) },
            interval(res, state)
        )
        return parts.joinToString(" · ").ifEmpty { null }
    }
}
