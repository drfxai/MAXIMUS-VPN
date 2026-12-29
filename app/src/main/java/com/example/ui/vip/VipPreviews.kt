package com.example.ui.vip

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import com.example.vpn.subscription.VipAccounts

/** Fixed sample states shared by the previews and the VIP screenshot tests (the four designed states). */
internal object VipSamples {
    private fun node(id: String, country: String, name: String, type: ProtocolType, security: String, ms: Long?, health: NodeHealth) =
        FreeNode(
            VlessProfile(id = id, name = name, address = "203.0.113.10", port = 443, uuid = "u", security = security, protocolType = type, countryCode = country),
            country, ms, health
        )

    val nodes = listOf(
        node("ams", "NL", "Amsterdam 02", ProtocolType.HYSTERIA2, "none", 38, NodeHealth.FAST),
        node("fra", "DE", "Frankfurt 01", ProtocolType.VLESS, "reality", 42, NodeHealth.FAST),
        node("nyc", "US", "New York 01", ProtocolType.TROJAN, "tls", 61, NodeHealth.FAST),
        node("rtm", "NL", "Rotterdam 01", ProtocolType.WIREGUARD, "none", 74, NodeHealth.FAST),
        node("ist", "TR", "Istanbul 01", ProtocolType.TROJAN, "tls", 96, NodeHealth.FAST),
        node("dxb", "AE", "Dubai 01", ProtocolType.VLESS, "reality", 148, NodeHealth.FAST),
        node("nue", "DE", "Nuremberg 02", ProtocolType.HYSTERIA2, "none", null, NodeHealth.QUEUED),
        node("sjc", "US", "San Jose 01", ProtocolType.HYSTERIA2, "none", null, NodeHealth.OFFLINE)
    )

    private val now = System.currentTimeMillis()

    /** A paid-mode account on the free trial plus the 72-hour test: 2 days left of 33. */
    val account = VipAccountUi(
        status = VipAccounts.Status.READY, plan = "trial", freeMode = false, devices = 2, deviceLimit = 3,
        planStarted = now - 31 * 86_400_000L, planExpires = now + 2 * 86_400_000L - 3_600_000L, trial72hClaimed = true,
        recoveryCode = "MXR-7K2QD-H4M9P-X8V3N-W5T6K",
        deviceItems = listOf(
            com.example.vpn.subscription.VipAccountProtocol.DeviceInfo("a".repeat(32), 1L, 2L, true),
            com.example.vpn.subscription.VipAccountProtocol.DeviceInfo("b".repeat(32), 1L, 2L, false)
        ),
        store = com.example.vpn.subscription.VipAccountProtocol.Store(
            buyAvailable = true, cardComingSoon = true,
            plans = listOf(
                com.example.vpn.subscription.VipAccountProtocol.StorePlan("vip_1m", 30, 2.0, 2.8, true),
                com.example.vpn.subscription.VipAccountProtocol.StorePlan("vip_3m", 90, 5.0, 7.0, true)
            ),
            methods = setOf("usdt_bep20", "usdt", "ton"),
            trialDays = 30, trial3Days = 3
        )
    )

    /** The same account before it took the 72-hour test: the sheet and the list offer it. */
    val accountTrialOffer = account.copy(trial72hClaimed = false, planExpires = now + 23 * 86_400_000L - 3_600_000L)
    /** A paid month with 30 days left, the case whose end date used to be cut off on the card. */
    val account30 = account.copy(plan = "vip_1m", planExpires = System.currentTimeMillis() + 30L * 86_400_000L - 3_600_000L)

    /** Six servers in the United States (country from the "US · " name prefix), seen from Iran. */
    val usNodes = listOf(
        node("us1", "US", "US · VIP Reality Fast", ProtocolType.VLESS, "reality", 182, NodeHealth.FAST),
        node("us2", "US", "US · VIP Reality 2", ProtocolType.VLESS, "reality", 195, NodeHealth.FAST),
        node("us3", "US", "US · VIP Trojan", ProtocolType.TROJAN, "tls", 210, NodeHealth.FAST),
        node("us4", "US", "US · VIP Hysteria", ProtocolType.HYSTERIA2, "none", 240, NodeHealth.FAST),
        node("us5", "US", "US · VIP WireGuard", ProtocolType.WIREGUARD, "none", null, NodeHealth.QUEUED),
        node("us6", "US", "US · VIP Reality 3", ProtocolType.VLESS, "reality", null, NodeHealth.OFFLINE)
    )

    private val base = VipUiState(
        subscribed = true, loading = false, nodes = nodes, account = account, userCountry = "IR",
        lastUpdated = 1_766_500_920_000L, refreshIntervalMinutes = 60
    )

    val home = base
    val homeTrialOffer = base.copy(account = accountTrialOffer)
    val homeAmerica = base.copy(mapRegion = VipMapRegion.AMERICA)
    val homeEurope = base.copy(mapRegion = VipMapRegion.EUROPE)
    val homeUs = base.copy(nodes = usNodes, account = account30)
    val homeUsAndEurope = base.copy(nodes = usNodes.take(3) + nodes.take(3), account = account30)
    val connected = base.copy(connectedHere = true, connectedId = "ams", connectedSeconds = 252, connectedPingMs = 38)
    val testing = base.copy(
        testing = true, testingId = "rtm", testDone = 6, testTotal = 8,
        nodes = nodes.map { if (it.profile.id == "rtm") it.copy(latencyMs = null, health = NodeHealth.QUEUED) else it }
    )
}

@Composable
private fun VipPreviewFrame(dark: Boolean = true, content: @Composable () -> Unit) {
    Box(Modifier.background(if (dark) VipPalette.Dark.bg else VipPalette.Light.bg)) { content() }
}

@Preview(name = "VIP 1 · home", widthDp = 390, heightDp = 844, locale = "fa")
@Composable
private fun VipHomePreview() = VipPreviewFrame { VipContent(VipSamples.home, VipPalette.Dark, VipActions()) }

@Preview(name = "VIP 2 · connected", widthDp = 390, heightDp = 844, locale = "fa")
@Composable
private fun VipConnectedPreview() = VipPreviewFrame { VipContent(VipSamples.connected, VipPalette.Dark, VipActions()) }

@Preview(name = "VIP 3 · account sheet", widthDp = 390, heightDp = 844, locale = "fa")
@Composable
private fun VipAccountPreview() = VipPreviewFrame {
    Box(Modifier.padding(top = 16.dp).background(VipPalette.Dark.surface1)) {
        AccountSheetContent(VipPalette.Dark, VipSamples.account, persian = true, actions = VipActions(), onClose = {})
    }
}

@Preview(name = "VIP 4 · testing", widthDp = 390, heightDp = 844, locale = "fa")
@Composable
private fun VipTestingPreview() = VipPreviewFrame { VipContent(VipSamples.testing, VipPalette.Dark, VipActions()) }

@Preview(name = "VIP · home, light", widthDp = 390, heightDp = 844, locale = "fa")
@Composable
private fun VipHomeLightPreview() = VipPreviewFrame(dark = false) { VipContent(VipSamples.home, VipPalette.Light, VipActions()) }
