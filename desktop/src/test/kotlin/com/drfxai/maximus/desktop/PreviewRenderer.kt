package com.drfxai.maximus.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.failure.Failure
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.Attempt
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.link.NodeSource
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.store.NodeBook
import com.drfxai.maximus.core.verify.ExitInfo
import com.drfxai.maximus.desktop.ui.MaximusApp
import com.drfxai.maximus.desktop.ui.Screen
import com.drfxai.maximus.desktop.ui.SettingsPage
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files

/**
 * Renders the desktop UI to PNGs without a window (Skia raster), with made-up example data only (documentation IP
 * ranges, example.com hosts): `./gradlew -p desktop renderPreviews` writes build/previews/ (CI uploads them).
 */
fun main(args: Array<String>) {
    val out = File(args.firstOrNull() ?: "build/previews").apply { mkdirs() }
    // A throwaway data directory, so previews never touch a real profile.
    System.setProperty("user.home", Files.createTempDirectory("maximus-preview").toFile().absolutePath)
    System.setProperty("maximus.preview.lanAddress", "192.0.2.10") // documentation range (RFC 5737), never the machine's own
    val c = AppController()
    c.updateSettings { it.copy(wizardDone = true, checkUpdates = false) }
    val nodes = listOf(
        Node("n1", "Frankfurt · Reality", NodeProtocol.VLESS, "de1.example.com", 443, "{}", source = NodeSource.LINK, lastTestOk = true, lastLatencyMs = 84),
        Node("n2", "Amsterdam · Hysteria2", NodeProtocol.HYSTERIA2, "nl2.example.com", 8443, "{}", subscriptionId = "s1", lastTestOk = true, lastLatencyMs = 132),
        Node("n3", "Helsinki · Trojan", NodeProtocol.TROJAN, "fi3.example.com", 443, "{}", subscriptionId = "s1", lastTestOk = false, lastError = "TLS handshake timed out"),
        Node("n4", "Home WireGuard", NodeProtocol.WIREGUARD, "198.51.100.20", 51820, "{}", endpoint = true),
    )
    c.book.value = NodeBook(nodes, listOf(Subscription("s1", "sub.example.com", "https://sub.example.com/link", lastUpdatedAt = 1L)))
    val now = System.currentTimeMillis()
    val attempts = listOf(
        Attempt("lantern", "Lantern / Radiance", false, 58, Failure(FailureCode.LANTERN_NO_ROUTE)),
        Attempt("psiphon-over-lantern", "Psiphon over Lantern", true, 21),
    )
    val connected = HelperStatus(TunnelState.CONNECTED, "psiphon-over-lantern", "Psiphon over Lantern",
        ExitInfo("203.0.113.42", "DE", "FRA", 86, "socks"), null, attempts, CloudflareState(0, 6), now - 754_000L, BuildInfo.VERSION)
    val connecting = HelperStatus(TunnelState.CONNECTING, "lantern", "Lantern / Radiance", attempts = attempts.take(1), cloudflare = CloudflareState(0, 6))
    val failed = HelperStatus(TunnelState.FAILED, "psiphon", "Psiphon", failure = Failure(FailureCode.PSIPHON_NO_TUNNEL, "no tunnel in 95 s"),
        attempts = listOf(Attempt("psiphon", "Psiphon", false, 95, Failure(FailureCode.PSIPHON_NO_TUNNEL))))
    c.logs.value = listOf(
        "10:02:11 [helper] helper started; engines ready", "10:02:11 [helper] Cloudflare reachability cf=0/6", "10:02:12 [helper] trying Lantern / Radiance",
        "10:02:13 [radiance] started", "10:03:10 [helper] Lantern / Radiance failed after 58s: LANTERN_NO_ROUTE", "10:03:10 [helper] trying Psiphon over Lantern",
        "10:03:22 [psiphon] {\"noticeType\":\"Tunnels\",\"data\":{\"count\":1}}", "10:03:24 [sing-box] sing-box started (1.2s)",
        "10:03:27 [helper] real-path check passed (YouTube and gstatic generate_204)", "10:03:27 [helper] connected via Psiphon over Lantern in 21s, exit DE",
        // A made-up user folder: the Logs screen must show it redacted (C:\Users\<user>\...).
        "10:03:28 [helper] helper started; engines in C:\\Users\\Example Person\\AppData\\Local\\MAXIMUS VPN\\app",
        "10:03:29 [sing-box] WARN outbound/socks[proxy]: dial tcp [2001:db8::10]:443: i/o timeout",
        "10:03:30 [sing-box] ERROR connection: open outbound connection: context deadline exceeded",
    )
    val connectedStats = HelperStatus(TunnelState.CONNECTED, "psiphon-over-lantern", "Psiphon over Lantern",
        ExitInfo("203.0.113.42", "DE", "FRA", 86, "socks"), null, attempts, CloudflareState(0, 6), now - 754_000L, BuildInfo.VERSION,
        uploadBytes = 18_400_000, downloadBytes = 412_000_000, gatewayAddress = "192.0.2.10:10808")
    val proxyMode = connectedStats.copy(mode = com.drfxai.maximus.core.ipc.ConnectionMode.SYSTEM_PROXY, localProxyPort = 10809, gatewayAddress = null)
    c.publicIp.value = com.drfxai.maximus.core.net.PublicIp("203.0.113.42", "DE", "Germany", "Frankfurt", "AS64500", "Example Hosting")
    c.finderResults.value = listOf(
        com.drfxai.maximus.core.finder.ConfigFinder.Result("k1", "DE · VLESS Reality", "vless://x@a.example.com:443", "tg:example_channel", true, 142, "DE"),
        com.drfxai.maximus.core.finder.ConfigFinder.Result("k2", "NL · Trojan WS", "trojan://x@b.example.com:443", "tg:example_channel", true, 96, "NL"),
        com.drfxai.maximus.core.finder.ConfigFinder.Result("k3", "FI · VMess", "vmess://x", "https://sub.example.com/list", true, 310, "FI"),
        com.drfxai.maximus.core.finder.ConfigFinder.Result("k4", "US · SS", "ss://x@c.example.com:8388", "tg:example_channel", true, 640, "US"),
        com.drfxai.maximus.core.finder.ConfigFinder.Result("k5", "broken", "vless://x@d.example.com:443", "tg:example_channel", false, error = "timeout"),
    ).associateBy { it.key }
    c.cleanIps.value = listOf(com.drfxai.maximus.core.net.CleanIpFinder.Probe("104.16.12.7", true, 38), com.drfxai.maximus.core.net.CleanIpFinder.Probe("172.64.33.81", true, 44))

    data class Shot(val name: String, val lang: String, val screen: Screen, val status: HelperStatus?, val selection: String = "smart",
                    val w: Int = 1120, val h: Int = 760, val page: com.drfxai.maximus.desktop.ui.SettingsPage? = null, val dark: Boolean = true)
    val shots = listOf(
        Shot("home-disconnected-fa", "fa", Screen.HOME, HelperStatus()),
        Shot("home-connecting-fa", "fa", Screen.HOME, connecting),
        Shot("home-connected-fa", "fa", Screen.HOME, connected),
        Shot("home-failed-fa", "fa", Screen.HOME, failed, selection = "psiphon"),
        Shot("home-disconnected-en", "en", Screen.HOME, null),
        Shot("home-connecting-en", "en", Screen.HOME, connecting),
        Shot("home-connected-en", "en", Screen.HOME, connected, selection = "psiphon-over-lantern"),
        Shot("home-compact-fa", "fa", Screen.HOME, connected, w = 900, h = 640),
        Shot("connection-fa", "fa", Screen.ENGINES, HelperStatus()),
        Shot("connection-en", "en", Screen.ENGINES, HelperStatus(), selection = "node:n1"),
        Shot("personal-configs-fa", "fa", Screen.NODES, HelperStatus(), selection = "node:n1"),
        Shot("personal-configs-en", "en", Screen.NODES, HelperStatus()),
        Shot("logs-en", "en", Screen.LOGS, connected),
        Shot("settings-fa", "fa", Screen.SETTINGS, HelperStatus()),
        Shot("settings-en", "en", Screen.SETTINGS, HelperStatus()),
        // V1.1 features
        Shot("v11-home-connected-stats-fa", "fa", Screen.HOME, connectedStats, selection = "psiphon-over-lantern"),
        Shot("v11-home-connected-stats-en", "en", Screen.HOME, connectedStats, selection = "psiphon-over-lantern"),
        Shot("v11-home-system-proxy-en", "en", Screen.HOME, proxyMode, selection = "chain-psiphon-node:n1"),
        Shot("v11-connection-chains-fa", "fa", Screen.ENGINES, HelperStatus(), selection = "chain-node-psiphon:n1", h = 1500),
        Shot("v11-connection-chains-en", "en", Screen.ENGINES, HelperStatus(), selection = "shirokhorshid", h = 1500),
        Shot("v11-config-finder-fa", "fa", Screen.FINDER, HelperStatus(), h = 1150),
        Shot("v11-config-finder-en", "en", Screen.FINDER, HelperStatus(), h = 1150),
        Shot("v11-routing-fa", "fa", Screen.ROUTING, HelperStatus(), h = 1000),
        Shot("v11-routing-en", "en", Screen.ROUTING, HelperStatus(), h = 1000),
        Shot("v11-settings-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 1800),
        Shot("v11-settings-en", "en", Screen.SETTINGS, HelperStatus(), h = 1800),
        Shot("v11-logs-grouped-en", "en", Screen.LOGS, connectedStats),
        Shot("v12-logs-fa", "fa", Screen.LOGS, connectedStats, h = 1100),
        Shot("v12-logs-en", "en", Screen.LOGS, connectedStats, h = 1100),
        Shot("v11-wizard-fa", "fa", Screen.HOME, HelperStatus()),
        Shot("v11-wizard-en", "en", Screen.HOME, HelperStatus()),
        // V1.3 Android parity: the Settings hub and pages, the light theme and the Home theme switch
        Shot("v13-settings-hub-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 980),
        Shot("v13-settings-hub-en", "en", Screen.SETTINGS, HelperStatus(), h = 980),
        Shot("v13-settings-hub-light-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 980, dark = false),
        Shot("v13-settings-hub-light-en", "en", Screen.SETTINGS, HelperStatus(), h = 980, dark = false),
        Shot("v13-settings-connection-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.CONNECTION),
        Shot("v13-settings-connection-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.CONNECTION),
        Shot("v13-settings-privacy-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.PRIVACY),
        Shot("v13-settings-privacy-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.PRIVACY),
        Shot("v13-settings-anticensorship-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ANTI_CENSORSHIP),
        Shot("v13-settings-anticensorship-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ANTI_CENSORSHIP),
        Shot("v13-settings-sharing-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.SHARING),
        Shot("v13-settings-sharing-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.SHARING),
        Shot("v13-settings-appearance-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.APPEARANCE),
        Shot("v13-settings-appearance-light-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.APPEARANCE, dark = false),
        Shot("v13-settings-updates-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.UPDATES),
        Shot("v13-settings-updates-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.UPDATES),
        Shot("v13-settings-engines-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ENGINES),
        Shot("v13-settings-engines-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ENGINES),
        Shot("v13-settings-diagnostics-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.DIAGNOSTICS),
        Shot("v13-settings-diagnostics-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.DIAGNOSTICS),
        Shot("v13-settings-windows-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.WINDOWS),
        Shot("v13-settings-windows-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.WINDOWS),
        Shot("v13-settings-about-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ABOUT),
        Shot("v13-settings-about-en", "en", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ABOUT),
        Shot("v13-home-connected-fa", "fa", Screen.HOME, connectedStats, selection = "psiphon-lantern"),
        Shot("v13-home-connected-light-fa", "fa", Screen.HOME, connectedStats, selection = "psiphon-lantern", dark = false),
        Shot("v13-home-disconnected-light-en", "en", Screen.HOME, HelperStatus(), dark = false),
        Shot("v13-home-failed-light-en", "en", Screen.HOME, failed, selection = "psiphon", dark = false),
        Shot("v13-connection-light-fa", "fa", Screen.ENGINES, HelperStatus(), dark = false),
        Shot("v13-logs-light-en", "en", Screen.LOGS, connectedStats, h = 1100, dark = false),
    )
    val density = 1.25f
    // PREVIEW_ONLY=<prefix> renders a subset (local runs).
    val only = System.getenv("PREVIEW_ONLY")
    for (s in shots.filter { only == null || it.name.startsWith(only) }) {
        c.updateSettings { it.copy(language = s.lang, selection = s.selection, wizardDone = !s.name.contains("wizard"), darkTheme = s.dark,
            killSwitch = s.name.startsWith("v13-settings"), psiphonRegion = if (s.name.startsWith("v13-settings")) "DE" else "",
            gatewayEnabled = s.name.contains("settings"), cdnEdgeIps = if (s.name.contains("settings")) "104.16.12.7 172.64.33.81" else "",
            routing = if (s.name.contains("routing")) com.drfxai.maximus.core.routing.RoutingSettings(rules = listOf(
                com.drfxai.maximus.core.routing.RouteRule("ads.example.com", com.drfxai.maximus.core.routing.RouteAction.BLOCK),
                com.drfxai.maximus.core.routing.RouteRule("bank.example", com.drfxai.maximus.core.routing.RouteAction.DIRECT),
                com.drfxai.maximus.core.routing.RouteRule("keyword:video", com.drfxai.maximus.core.routing.RouteAction.PROXY)), appBypass = listOf("game.exe")) else it.routing) }
        c.wizard.value = if (s.name.contains("wizard")) com.drfxai.maximus.core.net.NetworkWizard.advise(com.drfxai.maximus.core.net.NetworkWizard.Facts(0, 6, false, false, true, true)) else null
        c.status.value = s.status
        c.tunnelTest.value = if (s.name.startsWith("v12-logs")) true to "Tunnel traffic verified • exit DE • 86 ms" else null
        c.dnsTest.value = if (s.name.startsWith("v12-logs")) "DNS OK • 3/3 names public IPv4 • no IPv6 • 41 ms" else null
        c.message.value = null
        c.updateState.value = if (s.name.startsWith("v13-settings")) "none" else null
        val scene = ImageComposeScene((s.w * density).toInt(), (s.h * density).toInt(), Density(density)) { MaximusApp(c, s.screen, s.page) }
        // Run the animations (globe rotation, fades, pulses) for 2.5 s of scene time before the capture.
        var t = 0L
        repeat(150) { scene.render(t); t += 16_666_667L }
        val image = scene.render(t)
        File(out, "${s.name}.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
        println("wrote ${s.name}.png")
    }
    System.exit(0)
}
