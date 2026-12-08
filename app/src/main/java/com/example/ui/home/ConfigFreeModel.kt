package com.example.ui.home

import com.example.R
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod

/** What the "Connect without a config" button says (HomeScreen.ConfigFreeConnectButton). */
internal enum class ConfigFreeStatus(val detail: Int?) {
    READY(null),
    CHECKING(R.string.config_free_checking),
    /** The tunnel is up but no request went through it yet; the connect deadline is still running. */
    NO_TRAFFIC(R.string.config_free_no_traffic),
    RECONNECTING(R.string.config_free_reconnecting),
    VERIFIED(R.string.config_free_verified),
    LIMITED(R.string.config_free_limited),
    INTERRUPTED(R.string.config_free_interrupted),
    /** The attempt ended FAILED (build 177 said "Connection interrupted" for a pick that never connected). */
    FAILED(R.string.config_free_failed),
    STOPPING(R.string.config_free_stopping)
}

/**
 * The button's state from the connection state. Pure, so the mapping is unit-tested.
 *
 * 2026-11-25 engine test: manual picks from Advanced options stayed on "Finding a path" / "Checking connection and
 * device traffic" while traffic flowed. The main cause was the state of every Connect pressed a few seconds after a
 * Disconnect being dropped (fixed in #285); here, a tunnel that is up without traffic now says so ([NO_TRAFFIC]) instead
 * of "checking", and device traffic seen on the TUN → engine hop ([ConnectionState.deviceTrafficSeen]) counts as
 * verified device traffic for engine programs, whose own TUN check cannot run (the app is outside its own tunnel).
 */
internal object ConfigFreeStatusModel {
    fun deviceVerified(state: ConnectionState): Boolean {
        val evidence = state.trafficEvidence?.takeIf { it.appliesTo(state) }
        return evidence != null && evidence.path == com.example.vpn.verify.ProbePath.TUN && evidence.bidirectional ||
            state.deviceTrafficSeen
    }

    fun of(requested: Boolean, state: ConnectionState): ConfigFreeStatus = when {
        !requested -> ConfigFreeStatus.READY
        state.status == ConnectionStatus.FAILED -> ConfigFreeStatus.FAILED
        state.status == ConnectionStatus.DEGRADED -> ConfigFreeStatus.INTERRUPTED
        state.status in setOf(ConnectionStatus.RECONNECTING, ConnectionStatus.SWITCHING,
            ConnectionStatus.NETWORK_CHANGED) -> ConfigFreeStatus.RECONNECTING
        state.status == ConnectionStatus.DISCONNECTING -> ConfigFreeStatus.STOPPING
        state.status == ConnectionStatus.CONNECTED && deviceVerified(state) -> ConfigFreeStatus.VERIFIED
        state.status == ConnectionStatus.CONNECTED -> ConfigFreeStatus.LIMITED
        state.status == ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED -> ConfigFreeStatus.NO_TRAFFIC
        state.isTunnelUp || state.isBusy -> ConfigFreeStatus.CHECKING
        else -> ConfigFreeStatus.READY
    }
}

/**
 * Whether Home's "Advanced options" opens. Build 197 Iran test: it was greyed out while connected, so the only way to
 * switch engines without disconnecting was Nodes. It now opens while a connection is up and settled; a pick then switches
 * through the same path a pick in Nodes uses (VpnController.startVpn, exact, no disconnect first). While a connect,
 * reconnect, switch or disconnect is still running it stays closed and says why. Pure.
 */
internal object ConfigFreeAdvanced {
    enum class Access { OPEN, SWITCH, WAIT }

    private val SETTLED = setOf(ConnectionStatus.CONNECTED, ConnectionStatus.DEGRADED,
        ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED)

    fun access(state: ConnectionState): Access = when {
        !state.isTunnelUp && !state.isBusy -> Access.OPEN
        !state.isBusy && state.status in SETTLED -> Access.SWITCH
        else -> Access.WAIT
    }

    fun hint(access: Access): Int? = when (access) {
        Access.OPEN -> null
        Access.SWITCH -> R.string.config_free_advanced_switch_hint
        Access.WAIT -> R.string.config_free_advanced_wait_hint
    }
}

/**
 * The counts on the picker's two tabs: the connections each tab lists. 2026-11-25 engine test: the "Aether & chains"
 * tab read "1" while it listed 8 connections. The count was 10 (8 rows plus the two setup cards) and the label took
 * the whole tab, so the second digit was cut off. The tab now counts only the connections it lists (setup cards are not
 * connections) and the label gives way to the count.
 */
internal object ConfigFreePickerCounts {
    fun methods(): Int = ConfigFreeMethod.entries.count { it.aetherTransport == null }
    fun chains(): Int = ConfigFreeMethod.entries.count { it.aetherTransport != null }
}

/**
 * Home's headline after a failed Connect: "Connection failed" and the specific reason, shortened to its first clause,
 * instead of "Not connected / Tap the button to connect" with the reason far below the fold (build 177, B7). Pure.
 */
internal object HomeFailure {
    const val MAX_REASON = 160

    /**
     * The reason to show under the headline, or null when the state is not a failure with a message. When the message
     * ends with one of [blockNotices] (traffic blocked by the Kill Switch or the mode, or the block released), that
     * sentence follows on its own line, so Home always says whether apps have internet (build 177, B2 and B20).
     */
    fun reason(state: ConnectionState, blockNotices: List<String> = emptyList()): String? {
        if (state.status != ConnectionStatus.FAILED) return null
        val message = state.errorMessage ?: return null
        val notice = blockNotices.filter { it.isNotBlank() && message.contains(it) }.maxByOrNull { it.length }
        val rest = if (notice == null) message else message.replace(notice, "").trim()
        val first = short(rest)
        return when {
            notice == null -> first
            first == null -> notice
            else -> first + "\n" + notice
        }
    }

    /**
     * Build 179 device test (N1): the tunnel is up and carries nothing (the VPN holds every app's traffic). Home shows a
     * busy "No traffic yet" with the Stop hint, never "Not connected".
     */
    fun holdsTraffic(state: ConnectionState): Boolean = state.status == ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED

    /** Build 179 device test (N10): Unlock mode's failure, shown in the header instead of only below the fold. */
    fun unlockReason(state: ConnectionState): String? =
        if (state.status != ConnectionStatus.FAILED) null else short(state.errorMessage)

    /**
     * Build 183: whether a failure is shown in [current] mode. A failure is shown only in the mode it happened in
     * ([failedIn]); null (not recorded yet) shows it. Pure.
     */
    fun belongsTo(failedIn: com.example.data.model.OperationalMode?, current: com.example.data.model.OperationalMode): Boolean =
        failedIn == null || failedIn == current

    /** Build 183: a mode switch releases a failure left by the previous mode. Pure. */
    fun releaseOnSwitch(from: com.example.data.model.OperationalMode, to: com.example.data.model.OperationalMode): Boolean = from != to

    /**
     * V1.0.5: the one-tap offer a FAILED state carries (the profile id and its name: Psiphon over Lantern after a failed
     * direct Psiphon pick, Lantern after a failed Aether pick), shown under the header's reason; null when there is none.
     * Never started by itself: only the user's tap connects it. Pure.
     */
    fun offer(state: ConnectionState): Pair<String, String>? {
        if (state.status != ConnectionStatus.FAILED) return null
        val id = state.suggestedProfileId?.takeIf { it.isNotBlank() } ?: return null
        val name = state.suggestedProfileName?.takeIf { it.isNotBlank() } ?: return null
        return id to name
    }

    /** The message up to its first sentence end (or [MAX_REASON] characters). */
    fun short(message: String?): String? {
        val text = message?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val end = Regex("[.!?。](\\s|$)").find(text)?.range?.first?.plus(1) ?: text.length
        val first = text.substring(0, end).trim()
        return if (first.length <= MAX_REASON) first else first.take(MAX_REASON - 1).trimEnd() + "…"
    }
}

/**
 * The picker's line under each built-in connection, as a string resource (build 177, B19: the Russian picker showed the
 * catalogue's English descriptions). [ConfigFreeMethod.description] stays English for logs. Pure.
 */
internal object ConfigFreeMethodText {
    fun description(method: ConfigFreeMethod): Int = when (method) {
        ConfigFreeMethod.AETHER_WARP -> R.string.picker_desc_aether_warp
        ConfigFreeMethod.TOR_SNOWFLAKE -> R.string.picker_desc_tor
        ConfigFreeMethod.TOR_WEBTUNNEL -> R.string.picker_desc_tor_webtunnel
        ConfigFreeMethod.SERVERLESS -> R.string.picker_desc_serverless
        ConfigFreeMethod.PSIPHON -> R.string.picker_desc_psiphon
        ConfigFreeMethod.SHIROKHORSHID -> R.string.picker_desc_shirokhorshid
        ConfigFreeMethod.PSIPHON_RADIANCE -> R.string.picker_desc_psiphon_radiance
        ConfigFreeMethod.RADIANCE -> R.string.picker_desc_radiance
        ConfigFreeMethod.AETHER_H2 -> R.string.picker_desc_aether_h2
        ConfigFreeMethod.AETHER_H3 -> R.string.picker_desc_aether_h3
        ConfigFreeMethod.AETHER_WG -> R.string.picker_desc_aether_wg
        ConfigFreeMethod.AETHER_GOOL -> R.string.picker_desc_aether_gool
        ConfigFreeMethod.AETHER_GOOL_CLASSIC -> R.string.picker_desc_aether_wiw
        ConfigFreeMethod.AETHER_MIM -> R.string.picker_desc_aether_mim
        ConfigFreeMethod.AETHER_PSIPHON -> R.string.picker_desc_aether_psiphon
        ConfigFreeMethod.AETHER_TOR -> R.string.picker_desc_aether_tor
        ConfigFreeMethod.SHIROKHORSHID_RADIANCE -> R.string.picker_desc_shirokhorshid_radiance
        ConfigFreeMethod.AETHER_LANTERN -> R.string.picker_desc_aether_lantern
        ConfigFreeMethod.SERVERLESS_LANTERN -> R.string.picker_desc_serverless_lantern
        ConfigFreeMethod.PERSONAL_ECH -> R.string.picker_desc_personal_ech
        ConfigFreeMethod.CLOUDFLARE_RELAY -> R.string.picker_desc_cloudflare_relay
        ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN -> R.string.picker_desc_cloudflare_relay_lantern
    }

    /** Build 183: a translated picker title where the catalogue's English one is not a product name; null = [ConfigFreeMethod.title]. */
    fun title(method: ConfigFreeMethod): Int? = when (method) {
        ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN -> R.string.picker_title_cloudflare_relay_lantern
        else -> null
    }
}

/**
 * Phase A UX: plain method labels. The picker's primary label says what a connection is good for, in words anyone can
 * pick from (Fast, Hard to block, Anonymous, Own server, Direct); the engine's name (Aether / WARP, Psiphon, Lantern, Tor,
 * Serverless...) moves to the detail row. Pure.
 */
internal enum class MethodCategory(val label: Int) {
    /** Aether / WARP and its carriers: Cloudflare's network, usually the fastest when it is not filtered. */
    FAST(R.string.method_fast),
    /** Psiphon, Shir o Khorshid, Lantern and their chains: built to get through filtering. */
    HARD_TO_BLOCK(R.string.method_hard_to_block),
    /** Tor (Snowflake, WebTunnel), and Tor reached through Aether. */
    ANONYMOUS(R.string.method_anonymous),
    /** The user's own server or relay (personal ECH server, Cloudflare relay). */
    OWN_SERVER(R.string.method_own_server),
    /** Serverless: direct access with the ISP's exit, DPI bypass only. */
    DIRECT(R.string.method_direct);

    companion object {
        fun of(method: ConfigFreeMethod): MethodCategory = when (method) {
            ConfigFreeMethod.AETHER_WARP, ConfigFreeMethod.AETHER_H2, ConfigFreeMethod.AETHER_H3, ConfigFreeMethod.AETHER_WG,
            ConfigFreeMethod.AETHER_GOOL, ConfigFreeMethod.AETHER_GOOL_CLASSIC, ConfigFreeMethod.AETHER_MIM -> FAST
            ConfigFreeMethod.PSIPHON, ConfigFreeMethod.SHIROKHORSHID, ConfigFreeMethod.PSIPHON_RADIANCE,
            ConfigFreeMethod.SHIROKHORSHID_RADIANCE, ConfigFreeMethod.RADIANCE, ConfigFreeMethod.AETHER_PSIPHON,
            ConfigFreeMethod.AETHER_LANTERN -> HARD_TO_BLOCK
            ConfigFreeMethod.TOR_SNOWFLAKE, ConfigFreeMethod.TOR_WEBTUNNEL, ConfigFreeMethod.AETHER_TOR -> ANONYMOUS
            ConfigFreeMethod.PERSONAL_ECH, ConfigFreeMethod.CLOUDFLARE_RELAY, ConfigFreeMethod.CLOUDFLARE_RELAY_LANTERN -> OWN_SERVER
            ConfigFreeMethod.SERVERLESS, ConfigFreeMethod.SERVERLESS_LANTERN -> DIRECT
        }

        /**
         * The picker row's title: the plain label, then the engine's name ("Fast · WARP H2"), so rows in the same
         * category stay distinct at a glance. The detail row keeps the engine's own description.
         */
        fun title(label: String, engineTitle: String): String =
            if (engineTitle.isBlank() || engineTitle == label) label else "$label \u00B7 $engineTitle"
    }
}
