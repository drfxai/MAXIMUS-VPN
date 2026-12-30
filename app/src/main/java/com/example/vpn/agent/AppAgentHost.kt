package com.example.vpn.agent

import android.content.Context
import com.example.data.repository.ServerRepository
import com.example.data.repository.SettingsRepository
import com.example.data.repository.SubscriptionRepository
import com.example.vpn.subscription.SubscriptionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's side of the agent: which capabilities exist and how each repair runs, using the app's existing machinery
 * (never a second implementation):
 *
 * - REFRESH_SUBSCRIPTION → [SubscriptionManager.refreshDue] (its own back-off and due rules still apply);
 * - RESET_SETTING → [SettingsDoctor.repair] of the one impossible value through [SettingsRepository];
 * - RESTART_CORE → [com.example.vpn.VpnController.tryAnotherServer], the existing stall failover (never in a pinned
 *   session, make-before-break, the #468 rules);
 * - SWITCH_DOH → recorded only: [com.example.vpn.autopilot.EchDoh] already writes the resolver that answered into the
 *   config at build time; the agent journals that it happened;
 * - the path capabilities (ECH front, XHTTP split, relay, Maximus / reverse tunnel, DNSTT, Psiphon / WARP engines) are
 *   used through the ranking advice, because Smart Connect / the Autopilot own the actual connect;
 * - CLEAN_IP_SCAN is not wired as an action yet (the scanner runs inside the connect flow): advised only.
 */
class AppAgentHost(
    private val context: Context,
    private val settings: SettingsRepository,
    private val subscriptions: SubscriptionRepository,
    private val subscriptionManager: () -> SubscriptionManager?,
    private val servers: ServerRepository
) : AgentActionHost {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun available(capability: AgentCapability): Boolean = when (capability) {
        AgentCapability.SUBSCRIPTION_REFRESH, AgentCapability.SETTINGS_REPAIR, AgentCapability.CORE_RESTART,
        AgentCapability.DOH_SWITCH -> true
        AgentCapability.PSIPHON, AgentCapability.WARP, AgentCapability.DNSTT -> true   // engines ship in the app; Smart Connect runs them
        else -> false
    }

    override fun run(action: HealAction): String? = when (action.kind) {
        HealAction.Kind.REFRESH_SUBSCRIPTION -> {
            val m = subscriptionManager() ?: return null
            scope.launch {
                val results = runCatching { m.refreshDue() }.getOrDefault(emptyList())
                results.forEach { r -> AiAgent.onSubscription(r.isSuccess, r.totalFound, r.errorMessage) }
            }
            "refresh of due subscriptions started"
        }
        HealAction.Kind.RESET_SETTING -> {
            val cur = settings.getSettings()
            val issues = SettingsDoctor.check(cur).filter { it.key == action.target }
            if (issues.isEmpty()) "already valid" else { settings.updateSettings(SettingsDoctor.repair(cur, issues)); "reset ${action.target} to default" }
        }
        HealAction.Kind.RESTART_CORE -> { com.example.vpn.VpnController.tryAnotherServer(context); "asked the failover for a verified path" }
        HealAction.Kind.SWITCH_DOH -> "ECH DoH resolver ${action.target} used at the next core build (EchDoh)"
        else -> null
    }

    /** What the healer needs from the app's live state. */
    fun snapshot(now: Long, network: String, stalledForMs: Long?, unverifiedForMs: Long?): HealthSnapshot {
        val subs = runCatching { runBlocking { withTimeoutOrNull(2_000) { subscriptions.getAllOnce() } } }.getOrNull().orEmpty()
            .filter { it.autoRefresh && it.url.isNotBlank() }
        val st = runCatching { settings.getSettings() }.getOrNull()
        return HealthSnapshot(
            now = now, network = network,
            noTrafficForMs = stalledForMs, connectingForMs = unverifiedForMs,
            // DoH: EchDoh already swaps a silent resolver for one that answered at core build time; nothing to heal here.
            subscriptionLastOkAt = subs.filter { it.lastUpdated > 0 }.minOfOrNull { it.lastUpdated },
            subscriptionFailures = subs.count { it.lastError != null },
            settingIssues = st?.let { SettingsDoctor.check(it) }.orEmpty()
        )
    }

    /** The user's own pinned pick (its fingerprint), never quarantined. */
    fun pinnedFingerprints(): Set<String> {
        val id = runCatching { settings.getSettings().selectedProfileId }.getOrNull() ?: return emptySet()
        val p = runCatching { runBlocking { withTimeoutOrNull(2_000) { servers.getProfileById(id) } } }.getOrNull() ?: return emptySet()
        return setOf(p.effectiveFingerprint)
    }
}
