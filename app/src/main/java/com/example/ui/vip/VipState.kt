package com.example.ui.vip

import com.example.data.model.ProtocolType
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import java.util.Locale

/** What encrypts this server's traffic, for the lock tag, or null when it travels readable (plain VLESS or Trojan without TLS). */
fun FreeNode.secureLabel(): String? = when (profile.protocolType) {
    ProtocolType.HYSTERIA2, ProtocolType.TUIC -> "QUIC"
    ProtocolType.WIREGUARD -> "WireGuard"
    ProtocolType.SHADOWSOCKS -> "AEAD"
    else -> when (profile.security.lowercase(Locale.ROOT)) {
        "reality" -> "REALITY"
        "tls", "ssl" -> "TLS"
        else -> if (profile.protocolType == ProtocolType.VMESS) "AEAD" else null
    }
}

/** The anonymous VIP account card: plan, devices and the recovery code. No usage numbers in phase 1. */
data class VipAccountUi(
    val status: com.example.vpn.subscription.VipAccounts.Status = com.example.vpn.subscription.VipAccounts.Status.NONE,
    val plan: String = "launch_free",
    /** VIP_MODE=free on the server: everything is free during launch and the expiry is not enforced. */
    val freeMode: Boolean = true,
    val devices: Int = 0,
    val deviceLimit: Int = 3,
    /** The plan's end (epoch ms) from the account/manifest `plan_expires`; 0 when it has none. */
    val planExpires: Long = 0L,
    /** The server says this account's VIP time is over. */
    val expired: Boolean = false,
    val recoveryCode: String? = null,
    val codeBusy: Boolean = false,
    val codeMessage: String? = null,
    /** How [codeMessage] reads: true for a success, false for an error, null for a neutral note. */
    val codeOk: Boolean? = null,
    /** The account's devices as the server lists them; empty until loaded. */
    val deviceItems: List<com.example.vpn.subscription.VipAccountProtocol.DeviceInfo> = emptyList(),
    val devicesBusy: Boolean = false,
    /** Live store (plans, prices, methods); null until loaded or when unreachable. */
    val store: com.example.vpn.subscription.VipAccountProtocol.Store? = null,
    val order: com.example.vpn.subscription.VipAccountProtocol.Order? = null,
    val buyBusy: Boolean = false,
    val buyMessage: String? = null,
    val buyOk: Boolean? = null,
    /** One-time gift code from a paid gift order; shown once, copy or share it now. */
    val giftCode: String? = null,
    /** When the plan started (epoch ms; 0 = unknown), as the Worker last reported it. */
    val planStarted: Long = 0L,
    /** "active", or "blocked" by the admin. */
    val accountStatus: String = "active",
    /** The one-time 72-hour test was granted to (or already used by) this account or phone. */
    val trial72hClaimed: Boolean = false,
    val trialBusy: Boolean = false,
    val trialMessage: String? = null,
    val trialOk: Boolean? = null
) {
    /** The plan, its days left and how much of it is used, at [now]. */
    fun planStatus(now: Long): VipPlan.Status =
        VipPlan.status(plan, freeMode, accountStatus, planStarted, planExpires, now, trial72hClaimed)

    /** The server offers the one-time test, and this account has not had it. */
    val trialOffered: Boolean
        get() = (store?.trial3Days ?: 0) > 0 && !trial72hClaimed && status == com.example.vpn.subscription.VipAccounts.Status.READY


    companion object {
        fun from(s: com.example.vpn.subscription.VipAccounts.State, previous: VipAccountUi = VipAccountUi()): VipAccountUi {
            val r = s.record
            return previous.copy(
                status = s.status,
                plan = r?.plan ?: previous.plan,
                freeMode = (r?.mode ?: "free") != "paid",
                codeMessage = s.error ?: previous.codeMessage,
                codeOk = if (s.error != null) false else previous.codeOk,
                devices = r?.devices ?: 0,
                planExpires = r?.planExpires ?: previous.planExpires,
                expired = r?.expired ?: previous.expired,
                deviceLimit = r?.deviceLimit ?: previous.deviceLimit,
                recoveryCode = r?.recoveryCode,
                planStarted = r?.planStarted ?: 0L,
                accountStatus = r?.accountStatus ?: "active",
                trial72hClaimed = r?.trial72hClaimed ?: false
            )
        }
    }
}

data class VipUiState(
    /** The MAXIMUS VIP subscription exists on this install. */
    val subscribed: Boolean = false,
    val loading: Boolean = true,
    val syncing: Boolean = false,
    val testing: Boolean = false,
    val syncError: String? = null,
    val lastUpdated: Long = 0L,
    val refreshIntervalMinutes: Int = 360,
    val nodes: List<FreeNode> = emptyList(),
    /** The VPN is connected through one of these servers right now. */
    val connectedHere: Boolean = false,
    val message: String? = null,
    val account: VipAccountUi = VipAccountUi(),
    /** The VIP server the VPN runs through right now, when [connectedHere]. */
    val connectedId: String? = null,
    val connectedSeconds: Long = 0L,
    /** The tunnel's own ping, when measured. */
    val connectedPingMs: Long? = null,
    /** A connection to a VIP server is being set up (or switched, or stopped). */
    val connectingHere: Boolean = false,
    /** The server "Test all" is measuring now, and how far the run is. */
    val testingId: String? = null,
    val testDone: Int = 0,
    val testTotal: Int = 0,
    /** Where this phone is (ISO code from the mobile network or SIM), for the "you" dot on the map; null when unknown. */
    val userCountry: String? = null,
    /** The last VIP list refresh failed at every address (get.drfxai.top, go.drfxai.top, workers.dev). */
    val listFailed: Boolean = false,
    /** This build carries a VIP bootstrap config ([com.example.vpn.subscription.VipBootstrap]). */
    val bootstrapConfigured: Boolean = false,
    /** This build can run the bootstrap tunnel. */
    val bootstrapAvailable: Boolean = false,
    /** "اتصال اولیه" ran on this screen and did not bring a list. */
    val bootstrapTried: Boolean = false,
    val bootstrapBusy: Boolean = false,
    /** Which part of the world the map frames: every server (World), Europe or the Americas. */
    val mapRegion: VipMapRegion = VipMapRegion.WORLD,
    /** Where the help state sends the user for an activation code or subscription link. */
    val telegramUrl: String = com.example.vpn.subscription.VipBootstrap.DEFAULT_TELEGRAM
) {
    /** What the screen shows while it has no servers; servers on the phone always win over a failed refresh. */
    val emptyStep: com.example.vpn.subscription.VipBootstrap.Step
        get() = com.example.vpn.subscription.VipBootstrap.decide(
            hasServers = nodes.isNotEmpty(),
            fetching = syncing || loading || bootstrapBusy,
            mirrorsAllFailed = listFailed,
            configured = bootstrapConfigured,
            runnerAvailable = bootstrapAvailable,
            bootstrapTried = bootstrapTried
        )

    val total: Int get() = nodes.size
    val online: List<FreeNode> get() = nodes.filter { it.online }
    val encrypted: Int get() = nodes.count { it.secureLabel() != null }
    val nextUpdate: Long get() = if (lastUpdated == 0L) 0L else lastUpdated + refreshIntervalMinutes * 60_000L

    /** Every server: online fastest first, then those waiting for a test, then those that did not answer. */
    val rows: List<FreeNode>
        get() = nodes.sortedWith(
            compareBy<FreeNode> {
                when (it.health) { NodeHealth.FAST, NodeHealth.SLOW -> 0; NodeHealth.QUEUED -> 1; NodeHealth.OFFLINE -> 2 }
            }.thenBy { it.latencyMs ?: Long.MAX_VALUE }
        )

    val connectedNode: FreeNode? get() = connectedId?.let { id -> nodes.firstOrNull { it.profile.id == id } }

    /** How many countries the servers are in (servers with an unknown country not counted). */
    val countryCount: Int get() = nodes.mapNotNull { it.country?.uppercase(java.util.Locale.ROOT) }.distinct().size

    /** The server "Connect VIP" uses: the fastest online one. */
    val best: FreeNode? get() = online.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
}

/** The map's region chips. */
enum class VipMapRegion { WORLD, EUROPE, AMERICA }
