package com.drfxai.maximus.core.lab

import kotlinx.serialization.Serializable

/**
 * The Android LAB automation (vpn/automation: AutomationTask, AutomationTrigger, SkipReason and the status card) for
 * the upkeep tasks a PC can run: a network check (ShadowLink), a clean-IP scan and config revival. Android's resolver
 * scan, DNS-tunnel ladder and geo update belong to engines this build does not have. A task runs on a network change or
 * when asked, never while a VPN is up, and at most once per [MIN_GAP_MS] on the same network unless asked.
 */
@Serializable enum class AutoTask { NETWORK_CHECK, CLEAN_IP_SCAN, CONFIG_REVIVAL }
@Serializable enum class AutoTrigger { NETWORK_CHANGED, MANUAL }
@Serializable enum class AutoOutcome { OK, FAILED, SKIPPED }
@Serializable enum class AutoSkip { VPN_ACTIVE, FRESH, NOTHING_TO_DO, BUSY }

@Serializable
data class AutoStatus(val task: AutoTask, val lastRunAt: Long = 0L, val network: String = "", val outcome: AutoOutcome? = null,
                      val found: Int = 0, val skip: AutoSkip? = null)

object AutoLab {
    const val MIN_GAP_MS = 6 * 60 * 60 * 1000L

    /** Why [task] must not run now, or null when it should. */
    fun skip(task: AutoTask, last: AutoStatus?, trigger: AutoTrigger, network: String, vpnOn: Boolean, busy: Boolean, failingConfigs: Int, now: Long): AutoSkip? = when {
        vpnOn -> AutoSkip.VPN_ACTIVE
        busy -> AutoSkip.BUSY
        task == AutoTask.CONFIG_REVIVAL && failingConfigs == 0 -> AutoSkip.NOTHING_TO_DO
        trigger == AutoTrigger.MANUAL -> null
        last != null && last.outcome == AutoOutcome.OK && last.network == network && now - last.lastRunAt < MIN_GAP_MS -> AutoSkip.FRESH
        else -> null
    }

    /** The status after a run or a skip. */
    fun record(task: AutoTask, network: String, now: Long, skip: AutoSkip?, ok: Boolean, found: Int, previous: AutoStatus?): AutoStatus =
        if (skip != null) (previous ?: AutoStatus(task)).copy(skip = skip, outcome = previous?.outcome ?: AutoOutcome.SKIPPED)
        else AutoStatus(task, now, network, if (ok) AutoOutcome.OK else AutoOutcome.FAILED, found, null)

    /** True when the network key moved since the last check (the first key seen counts as a change). */
    fun networkChanged(previous: String?, current: String): Boolean = previous != current
}
