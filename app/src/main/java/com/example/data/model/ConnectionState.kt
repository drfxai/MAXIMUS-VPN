package com.example.data.model

import com.example.vpn.diagnostics.FailureStage

/**
 * Each step of a connection, in order. CONNECTED is reported only after real traffic went through the
 * tunnel; a tunnel that exists but carries nothing is TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED.
 *
 * Plan names: STARTING = PREPARING/CONNECTING, TUN_ESTABLISHED = VPN_INTERFACE_ESTABLISHED.
 */
enum class ConnectionStatus {
    DISCONNECTED,
    PREPARING,
    CONNECTING,
    /** The Android TUN interface exists; nothing runs on it yet. */
    VPN_INTERFACE_ESTABLISHED,
    /** The proxy engine reported a successful start. */
    ENGINE_STARTED,
    PROXY_CONNECTING,
    /** The packet loop runs; a real request through the tunnel is being made. */
    VERIFYING,
    /** The tunnel is up but no request has gone through it. Never shown as connected. */
    TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED,
    /** A request went through the tunnel; [ConnectionState.verifiedAt] says when. */
    CONNECTED,
    /** It was verified, but the latest checks through the tunnel failed. */
    DEGRADED,
    RECONNECTING,
    DISCONNECTING,
    FAILED,
    /** Failover is moving the session to a backup; the old tunnel's PASS no longer counts. */
    SWITCHING,
    /**
     * The phone's own network changed under a running tunnel. Traffic stays inside the tunnel, but the
     * earlier PASS was measured on the old network, so the tunnel is re-verified before it counts again.
     */
    NETWORK_CHANGED
}

data class ConnectionState(
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    /** The profile the session belongs to (what the screen shows as the server in use). */
    val activeProfile: VlessProfile? = null,
    val activeEngineName: String? = null,
    /** Actual resolved runtime route; cleared for every new attempt. */
    val activeRoute: String? = null,
    /**
     * Which variant of the connection carried the traffic that verified this attempt ([com.example.vpn.smart.ConnectedVia]):
     * "As saved", a stealth alternate ("TLS handshake split into small pieces"), a chain, a revived copy. Null until verified.
     */
    val connectedVia: String? = null,
    /** [connectedVia]'s kind for the report: as-saved, fragment, tls-profile, junk-packets, ech, record-slice, chain, revived. */
    val connectedViaKind: String? = null,
    /** Why the network-aware engine picked this path (issue #463): network, skipped configs, chosen one, reason. */
    val networkDecision: com.example.vpn.netaware.DecisionReason? = null,
    val connectedDurationSeconds: Long = 0,
    val uploadBytes: Long = 0,
    val downloadBytes: Long = 0,
    val uploadSpeedBps: Long = 0,
    val downloadSpeedBps: Long = 0,
    val pingMs: Long? = null,
    val exitCountryCode: String? = null,
    /** The exit address websites see, measured through the tunnel; null until measured. */
    val exitIp: String? = null,
    /**
     * Every exit country the tunnel's traces found in this attempt (oldest first, at most a few). Build 200 Iran rig:
     * Lantern showed "United States" while other connections left through Germany; Lantern spreads connections over
     * several proxies, so more than one country here is shown as such ([ConnectionRoute.withExitCountry]).
     */
    val exitCountriesSeen: List<String> = emptyList(),
    val pingCheckedAt: Long? = null,
    val vpnIp: String? = null,
    val errorMessage: String? = null,
    val lastConnectedTime: Long? = null,
    /** From the user's Connect until Disconnect; failover and reconnects keep it. */
    val sessionId: String? = null,
    /** One per connection attempt (each failover or reconnect starts a new one). */
    val attemptId: String? = null,
    /** The profile the user chose for this session. */
    val selectedProfileId: String? = null,
    /** The profile this attempt actually tried (failover or Smart Connect can pick another). */
    val attemptedProfileId: String? = null,
    /** When traffic last went through the tunnel in this attempt; null while unverified. */
    val verifiedAt: Long? = null,
    /** Where the last failure happened, when the status is FAILED, unverified or degraded. */
    val failureStage: FailureStage? = null,
    /** Checks through the tunnel that failed in a row (two in a row turn CONNECTED into DEGRADED). */
    val probeFailures: Int = 0,
    /** Bumped when the phone's own network changes: results measured before it no longer hold. */
    val networkGeneration: Int = 0,
    /** The last connect stopped because the server failed its real test; "Connect anyway" may override. */
    val canConnectAnyway: Boolean = false,
    /**
     * The user's own Aether pick failed fast on a network where another connection carried verified traffic recently:
     * that connection's profile id and label, offered as a one-tap "Connect with ..." (never switched to silently).
     */
    val suggestedProfileId: String? = null,
    val suggestedProfileName: String? = null,
    /**
     * A pinned session's tunnel stopped carrying traffic and the same config is being restarted (PinnedRecovery): the
     * config's display name, for "<name> stopped carrying traffic — reconnecting". Null otherwise.
     */
    val pinnedRestartOf: String? = null,
    /** Where the connect's recovery escalation stands (RecoveryStage title), for display only. */
    val recoveryStage: String? = null,
    /** Config revival is running for this attempt. */
    val reviving: Boolean = false,
    /** This attempt runs on a revived (derived) copy of a dead configuration. */
    val revived: Boolean = false,
    /** The attempt failed after every available recovery method was tested on this network. */
    val recoveryExhausted: Boolean = false,
    /** The upload and download check for this attempt; ignored once the attempt or network changes. */
    val trafficEvidence: com.example.vpn.verify.TrafficEvidence? = null,
    val lastVerifiedPath: com.example.vpn.verify.ProbePath? = null,
    /** The Smart Connect search of this attempt, stage by stage: what was tested and what carried traffic. */
    val search: com.example.vpn.smart.SearchProgress? = null,
    /** The session was started with the Smart Connect button (not the power button or a tile). */
    val smartSession: Boolean = false,
    /**
     * Other apps' traffic went both ways through this attempt's TUN → engine hop (tun.forwarded VERIFIED): device traffic
     * is verified for an engine program, whose bind-based TUN check cannot run while the app is outside its own tunnel.
     */
    val deviceTrafficSeen: Boolean = false,
    /**
     * The attempt whose TUN → engine hop handed the engine program flows that never brought data back (tun.forwarded
     * NO_DATA or FAILED) while the app's own check through the engine's local port passed: the session is not shown as
     * verified for that attempt until device traffic is seen ([ConnectionVerification.onDevicePathDead]).
     */
    val devicePathDeadAttempt: String? = null,
    /**
     * The attempt whose filtered-site probe was partial (some filtered sites answered, others did not); shown only while
     * it is still this attempt ([filteredSitesPartial]).
     */
    val filteredPartialAttempt: String? = null,
    /**
     * Who stopped the session and when (StopGuard.reason), set by the Stop and kept on the DISCONNECTED state until the
     * next Connect, so diagnostics never show a session that ended with no reason (build 178 field report).
     */
    val stopReason: String? = null
) {
    /** Some filtered sites are still blocked through this attempt (FilteredSiteProbe PARTIAL). */
    val filteredSitesPartial: Boolean get() = filteredPartialAttempt != null && filteredPartialAttempt == attemptId

    val isConnected: Boolean get() = status == ConnectionStatus.CONNECTED

    /**
     * Connected, but this attempt's transfer check found bulk downloads stalling (or the ~16 KB freeze) and
     * no switch is under way: small requests pass, large downloads do not. See [ConnectionVerification.bulkLimited].
     */
    val bulkLimited: Boolean get() = ConnectionVerification.bulkLimited(this)

    /** How strongly the route is proven (see RouteVerification); never stronger than the checks. */
    val verification: com.example.vpn.verify.RouteVerification get() = com.example.vpn.verify.RouteVerification.of(this)

    /** A tunnel exists (verified or not); the user is protected and can disconnect. */
    val isTunnelUp: Boolean get() = status in TUNNEL_UP

    val isVpnInterfaceActive: Boolean get() = isTunnelUp

    val isBusy: Boolean get() = status in BUSY

    /** The key a measured PASS belongs to: it stops counting when any part changes. */
    val passKey: String get() = "$attemptId|$networkGeneration|${activeProfile?.id}|${status == ConnectionStatus.CONNECTED || status == ConnectionStatus.DEGRADED}"

    /** Short words for the status, never "connected" before traffic was verified. */
    val statusLabel: String get() = when (status) {
        ConnectionStatus.CONNECTED -> if (verification == com.example.vpn.verify.RouteVerification.ENGINE_PROXY_VERIFIED)
            "ENGINE PROXY VERIFIED" else "VPN CONNECTED"
        ConnectionStatus.DEGRADED -> "CONNECTED · CHECKS FAILING"
        ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED -> "TUNNEL UP · NO TRAFFIC YET"
        ConnectionStatus.VERIFYING -> "VERIFYING TRAFFIC"
        ConnectionStatus.ENGINE_STARTED, ConnectionStatus.PROXY_CONNECTING -> "STARTING PROXY"
        ConnectionStatus.VPN_INTERFACE_ESTABLISHED -> "TUNNEL CREATED"
        ConnectionStatus.PREPARING, ConnectionStatus.CONNECTING -> "CONNECTING"
        ConnectionStatus.RECONNECTING -> "RECONNECTING"
        ConnectionStatus.SWITCHING -> "SWITCHING SERVER"
        ConnectionStatus.NETWORK_CHANGED -> "NETWORK CHANGED · RE-CHECKING"
        ConnectionStatus.DISCONNECTING -> "DISCONNECTING"
        ConnectionStatus.FAILED -> "FAILED"
        ConnectionStatus.DISCONNECTED -> "DISCONNECTED"
    }

    companion object {
        val TUNNEL_UP = setOf(
            ConnectionStatus.VPN_INTERFACE_ESTABLISHED, ConnectionStatus.ENGINE_STARTED, ConnectionStatus.PROXY_CONNECTING,
            ConnectionStatus.VERIFYING, ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED, ConnectionStatus.CONNECTED,
            ConnectionStatus.DEGRADED, ConnectionStatus.RECONNECTING, ConnectionStatus.SWITCHING, ConnectionStatus.NETWORK_CHANGED
        )
        val BUSY = setOf(
            ConnectionStatus.CONNECTING, ConnectionStatus.PREPARING, ConnectionStatus.VPN_INTERFACE_ESTABLISHED,
            ConnectionStatus.ENGINE_STARTED, ConnectionStatus.PROXY_CONNECTING, ConnectionStatus.VERIFYING,
            ConnectionStatus.RECONNECTING, ConnectionStatus.DISCONNECTING, ConnectionStatus.SWITCHING
        )
    }
}

/**
 * How a check through the tunnel changes the state. Pure, so the rules are tested without a phone.
 * A result for another attempt is ignored: a stale background check never overwrites a new session.
 */
object ConnectionVerification {
    const val DEGRADE_AFTER = 2

    fun afterCheck(
        state: ConnectionState,
        attemptId: String?,
        success: Boolean,
        latencyMs: Long?,
        now: Long,
        stage: FailureStage? = null,
        path: com.example.vpn.verify.ProbePath? = null,
        /**
         * Issue #463 (build 222): the failover watchdog's own real checks are failing right now. One passing probe from
         * another check must not bring a DEGRADED (or unverified) session back to CONNECTED meanwhile; the watchdog's next
         * real pass does. An already CONNECTED session only gets its ping updated.
         */
        watchdogFailing: Boolean = false
    ): ConnectionState {
        if (attemptId == null || attemptId != state.attemptId) return state
        val live = state.status == ConnectionStatus.VERIFYING || state.status == ConnectionStatus.CONNECTED ||
            state.status == ConnectionStatus.DEGRADED || state.status == ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED ||
            state.status == ConnectionStatus.NETWORK_CHANGED
        if (!live) return state
        if (success && path != com.example.vpn.verify.ProbePath.TUN && state.devicePathDeadAttempt == attemptId &&
            !state.deviceTrafficSeen) {
            // The engine's local port still answers, but other apps' traffic through the Android VPN carries nothing:
            // an engine-port pass does not bring the session back to CONNECTED.
            return state.copy(pingMs = latencyMs ?: state.pingMs, pingCheckedAt = now)
        }
        if (success && watchdogFailing && state.status != ConnectionStatus.VERIFYING) {
            return state.copy(pingMs = latencyMs ?: state.pingMs, pingCheckedAt = now)
        }
        if (success) {
            return state.copy(
                status = ConnectionStatus.CONNECTED,
                verifiedAt = now,
                lastVerifiedPath = path ?: state.lastVerifiedPath,
                lastConnectedTime = state.lastConnectedTime ?: now,
                pingMs = latencyMs ?: state.pingMs,
                pingCheckedAt = now,
                probeFailures = 0,
                failureStage = null,
                errorMessage = null
            )
        }
        val failures = state.probeFailures + 1
        return when (state.status) {
            ConnectionStatus.VERIFYING, ConnectionStatus.NETWORK_CHANGED -> state.copy(
                status = ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED,
                probeFailures = failures, failureStage = stage ?: FailureStage.UNKNOWN,
                errorMessage = "The tunnel is up but no request went through it (${(stage ?: FailureStage.UNKNOWN).name})."
            )
            ConnectionStatus.CONNECTED -> if (failures >= DEGRADE_AFTER) state.copy(
                status = ConnectionStatus.DEGRADED, probeFailures = failures, failureStage = stage, pingMs = null, pingCheckedAt = now
            ) else state.copy(probeFailures = failures, pingCheckedAt = now)
            else -> state.copy(probeFailures = failures, failureStage = stage ?: state.failureStage, pingMs = null, pingCheckedAt = now)
        }
    }

    /**
     * The app's own check passed through the engine's local port, but the TUN → engine hop carried no data for other
     * apps (2026-12-03 test: Serverless Direct and MASQUE HTTP/2 "verified" while every request through the Android VPN
     * failed). A CONNECTED session becomes DEGRADED with the reason; later engine-port passes keep it there until
     * device traffic is seen ([afterCheck] with [com.example.vpn.verify.ProbePath.TUN], or [ConnectionState.deviceTrafficSeen]).
     */
    fun onDevicePathDead(state: ConnectionState, attemptId: String?, detail: String): ConnectionState {
        if (attemptId == null || attemptId != state.attemptId || state.deviceTrafficSeen) return state
        val live = state.status == ConnectionStatus.CONNECTED || state.status == ConnectionStatus.DEGRADED ||
            state.status == ConnectionStatus.VERIFYING || state.status == ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED
        if (!live) return state
        return state.copy(
            status = if (state.status == ConnectionStatus.CONNECTED) ConnectionStatus.DEGRADED else state.status,
            devicePathDeadAttempt = attemptId,
            failureStage = FailureStage.TIMEOUT,
            errorMessage = "The engine answers its own check, but other apps' traffic through the VPN carries nothing ($detail)."
        )
    }

    /**
     * The phone's network changed. Measurements from the old network stop counting: a CONNECTED or
     * DEGRADED tunnel becomes NETWORK_CHANGED until a request through it passes again. A tunnel that is
     * still starting keeps its status; its own verification runs next.
     */
    fun onNetworkChanged(state: ConnectionState): ConnectionState {
        val next = state.copy(networkGeneration = state.networkGeneration + 1)
        return if (state.status == ConnectionStatus.CONNECTED || state.status == ConnectionStatus.DEGRADED) next.copy(
            status = ConnectionStatus.NETWORK_CHANGED, verifiedAt = null, lastVerifiedPath = null, pingMs = null, pingCheckedAt = null,
            probeFailures = 0, failureStage = null
        ) else next
    }

    /**
     * "Connected, but limited": the latest [ConnectionState.trafficEvidence] of this attempt and network shows a
     * bulk download that stalled or froze, while the session is CONNECTED (a SWITCHING, reconnecting or
     * re-verifying session is not limited, it is moving). Evidence of another attempt never counts.
     */
    fun bulkLimited(state: ConnectionState): Boolean {
        if (state.status != ConnectionStatus.CONNECTED) return false
        val evidence = state.trafficEvidence?.takeIf { it.appliesTo(state) } ?: return false
        return evidence.bulkStalled || evidence.fixedSizeFreeze
    }

    /** Failover begins moving a running session to a backup. The old PASS is cleared at once. */
    fun onSwitching(state: ConnectionState): ConnectionState =
        if (state.isTunnelUp) state.copy(status = ConnectionStatus.SWITCHING, verifiedAt = null, pingMs = null, pingCheckedAt = null)
        else state
}
