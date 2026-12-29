package com.example.vpn.smart

import com.example.data.model.VlessProfile

/**
 * A subscription as one auto-selecting group, like Hiddify's `auto/` link (a sing-box `urltest` over every
 * protocol the panel offers): "Auto" on a subscription's header in Nodes starts Smart Connect with the race
 * limited to that subscription's configs. The limit stays for the session, so failover after a stall or a
 * freeze also picks from the same group; it falls back to every saved server only when the group has no
 * config left that may be raced.
 */
object SubscriptionGroup {
    /** The group a config belongs to: the subscription it came from, or null for configs added by hand. */
    fun key(p: VlessProfile): String? = (p.subscriptionUrl ?: p.sourceSubscription)?.trim()?.takeIf { it.isNotEmpty() }

    /** [all] limited to [group]; [all] itself when there is no group or none of its configs is in [all]. */
    fun limit(all: List<VlessProfile>, group: String?): List<VlessProfile> {
        val g = group?.trim()?.takeIf { it.isNotEmpty() } ?: return all
        val members = all.filter { key(it) == g }
        return members.ifEmpty { all }
    }

    /**
     * The config Smart Connect starts from: the first one that carried traffic on this network ([working]),
     * else the selected one when it is in the group, else the first of the group.
     */
    fun start(members: List<VlessProfile>, selectedId: String?, working: (VlessProfile) -> Boolean): VlessProfile? =
        members.firstOrNull(working) ?: members.firstOrNull { it.id == selectedId } ?: members.firstOrNull()

    /** A short, safe label of a group for the log (never the subscription address with its token). */
    fun describe(group: String): String = "subscription #" + Integer.toHexString(group.hashCode()).takeLast(6)
}
