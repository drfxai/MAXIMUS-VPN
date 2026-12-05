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
                    val w: Int = 1120, val h: Int = 760, val page: com.drfxai.maximus.desktop.ui.SettingsPage? = null, val dark: Boolean = true,
                    val sheet: Boolean = false, val share: Boolean = false, val lab: com.drfxai.maximus.desktop.ui.LabSection? = null,
                    val unlock: Boolean = false, val setup: (AppController) -> Unit = {})

    // --- V1.4 (Android parity stage 2) example data: made up, documentation ranges and example.com only ---
    val plan = listOf(com.drfxai.maximus.core.ipc.PlanStep("lantern", "Lantern / Radiance"), com.drfxai.maximus.core.ipc.PlanStep("psiphon-lantern", "Psiphon over Lantern"),
        com.drfxai.maximus.core.ipc.PlanStep("psiphon", "Psiphon"), com.drfxai.maximus.core.ipc.PlanStep("node:n1", "Frankfurt · Reality"))
    val smartSearching = HelperStatus(TunnelState.CONNECTING, "psiphon-lantern", "Psiphon over Lantern", attempts = attempts.take(1), cloudflare = CloudflareState(0, 6),
        smart = true, plan = plan)
    val smartConnected = connectedStats.copy(current = "psiphon-lantern", smart = true, plan = plan, message = "verified", attempts = listOf(
        Attempt("lantern", "Lantern / Radiance", false, 58, Failure(FailureCode.LANTERN_NO_ROUTE)), Attempt("psiphon-lantern", "Psiphon over Lantern", true, 21)))
    val offer = com.drfxai.maximus.core.update.UpdateCheck.Offer("V1.0.6", "1.0.2",
        com.drfxai.maximus.core.update.UpdateCheck.Asset("MAXIMUS-VPN-V1.0.2-Windows-x64.msi", 131_400_000, "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/x.msi"),
        com.drfxai.maximus.core.update.UpdateCheck.Asset("SHA256SUMS-windows.txt", 300, "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/s.txt"), null)
    fun q(lat: Long, load: Long, bps: Long?) = com.drfxai.maximus.core.quality.QualitySample(true, load, bps, lat)
    val bench = listOf(
        com.drfxai.maximus.core.bench.Benchmark.Result("n1", com.drfxai.maximus.core.bench.Benchmark.Mode.DEEP, now - 600_000, listOf(q(84, 690, 2_400_000), q(92, 720, 2_100_000), q(88, 700, 2_300_000))),
        com.drfxai.maximus.core.bench.Benchmark.Result("n2", com.drfxai.maximus.core.bench.Benchmark.Mode.BALANCED, now - 500_000, listOf(q(132, 1_050, 1_200_000))),
        com.drfxai.maximus.core.bench.Benchmark.Result("n4", com.drfxai.maximus.core.bench.Benchmark.Mode.DEEP, now - 400_000, listOf(q(61, 640, 900_000), q(140, 900, 700_000), q(75, 700, 820_000))),
        com.drfxai.maximus.core.bench.Benchmark.Result("n3", com.drfxai.maximus.core.bench.Benchmark.Mode.BALANCED, now - 300_000,
            listOf(com.drfxai.maximus.core.quality.QualitySample(false, failedProbe = "www.youtube.com")), "real-path check failed at www.youtube.com"),
    ).associateBy { it.nodeId }
    val subsBook = NodeBook(nodes + listOf(
        Node("n5", "Paris · VLESS WS", NodeProtocol.VLESS, "fr5.example.com", 443, "{}", subscriptionId = "s2"),
        Node("n6", "Tokyo · Trojan", NodeProtocol.TROJAN, "jp6.example.com", 443, "{}", subscriptionId = "s2"),
        Node("n7", "Toronto · SS", NodeProtocol.SHADOWSOCKS, "ca7.example.com", 8388, "{}", subscriptionId = "s2"),
        Node("n8", "Madrid · Hysteria2", NodeProtocol.HYSTERIA2, "es8.example.com", 8443, "{}", subscriptionId = "s3")),
        listOf(Subscription("s1", "sub.example.com", "https://sub.example.com/link", lastUpdatedAt = now - 2 * 3_600_000L),
            Subscription("s2", "Example Provider", "https://provider.example.net/api/v1/client/subscribe?token=example", lastUpdatedAt = now - 20 * 60_000L),
            Subscription("s3", "Backup list", "https://backup.example.org/list.txt", lastError = "HTTP 404")))
    val firstRun: (AppController) -> Unit = { it.updateSettings { s -> s.copy(languageChosen = false, tourSeen = false) } }
    val tourOnly: (AppController) -> Unit = { it.updateSettings { s -> s.copy(tourSeen = false) } }
    val community: (AppController) -> Unit = { it.updateSettings { s -> s.copy(communityHidden = false) } }
    val updatePopup: (AppController) -> Unit = { it.update.value = offer }
    val sheetIdle: (AppController) -> Unit = { it.update.value = offer; it.updateSheet.value = true }
    val sheetDownloading: (AppController) -> Unit = { it.update.value = offer; it.updateSheet.value = true; it.updDownloading.value = true
        it.updPercent.value = 46; it.updStatus.value = "Received ${131_400_000L * 46 / 100 / 1024} / ${131_400_000L / 1024} KiB" }
    val readyFile = Files.createTempFile("maximus-preview-update", ".msi").toFile()
    val sheetReady: (AppController) -> Unit = { it.update.value = offer; it.updateSheet.value = true; it.updVerified.value = readyFile }
    val benchData: (AppController) -> Unit = { it.benchResults.value = bench }
    val benchRunning: (AppController) -> Unit = { it.benchResults.value = bench; it.benchRunning.value = true; it.benchProgress.value = 2 to 4
        it.benchCurrent.value = listOf("Helsinki · Trojan"); it.benchFeed.value = listOf(bench.getValue("n2"), bench.getValue("n1")) }
    val subsData: (AppController) -> Unit = { it.book.value = subsBook }
    val longIp: (AppController) -> Unit = { it.publicIp.value = com.drfxai.maximus.core.net.PublicIp("203.0.113.42", "DE", "Germany", "Frankfurt am Main", "AS64500",
        "Example Hosting and Cloud Networks International GmbH") }
    // --- V1.5 (Android parity stage 3) example data: made up, documentation ranges and example.com only ---
    val linkNodes = listOf(
        Node("l1", "Frankfurt · WS TLS", NodeProtocol.VLESS, "edge.example.com", 443, "{}", link = "vless://11111111-2222-3333-4444-555555555555@edge.example.com:443?type=ws&security=tls&host=cdn.example.com&path=%2Fws&sni=cdn.example.com&fp=chrome#Frankfurt%20%C2%B7%20WS%20TLS",
            lastTestOk = true, lastTestAt = now - 600_000, lastLatencyMs = 96),
        Node("l2", "Amsterdam · Reality", NodeProtocol.VLESS, "nl.example.com", 443, "{}", link = "vless://11111111-2222-3333-4444-555555555556@nl.example.com:443?type=tcp&security=reality&pbk=ExamplePublicKeyExamplePublicKeyExample00000&sid=ab12&sni=www.example.org&fp=chrome&flow=xtls-rprx-vision#Amsterdam%20%C2%B7%20Reality",
            lastTestOk = true, lastTestAt = now - 900_000, lastLatencyMs = 121),
        Node("l3", "Helsinki · Trojan", NodeProtocol.TROJAN, "fi.example.com", 443, "{}", link = "trojan://example-password@fi.example.com:443?security=tls&sni=fi.example.com#Helsinki",
            lastTestOk = false, lastTestAt = now - 1_200_000, lastError = "TLS handshake timed out"),
    )
    val stage3: (AppController) -> Unit = { ctl ->
        ctl.book.value = NodeBook(linkNodes + nodes.take(2), listOf(Subscription("s1", "sub.example.com", "https://sub.example.com/link", lastUpdatedAt = 1L)))
        val (key, label) = ctl.s3.network()
        ctl.s3.labBook.value = com.drfxai.maximus.core.lab.LabBook(
            networks = listOf(com.drfxai.maximus.core.lab.NetworkSeen(key, label, now - 86_400_000L, now - 60_000, 6, 9, 2),
                com.drfxai.maximus.core.lab.NetworkSeen("b1c2d3e4f5a6", "Wi-Fi · b1c2", now - 5 * 86_400_000L, now - 2 * 86_400_000L, 3, 2, 3)),
            experiments = listOf(com.drfxai.maximus.core.lab.LabExperiment("e1", com.drfxai.maximus.core.lab.ExperimentKind.SHADOWLINK, key, "ShadowLink",
                com.drfxai.maximus.core.lab.ExperimentState.PASSED, "FILTERED", now - 120_000),
                com.drfxai.maximus.core.lab.LabExperiment("e2", com.drfxai.maximus.core.lab.ExperimentKind.REVIVE, key, if (ctl.lang.value == "fa") "احیای کانفیگ‌ها" else "Revive configs",
                com.drfxai.maximus.core.lab.ExperimentState.FAILED, "0/1", now - 3_600_000)),
            discoveries = listOf(com.drfxai.maximus.core.lab.LabDiscovery(com.drfxai.maximus.core.lab.DiscoveryKind.DNS_TAMPERED, key, "DNS", "a censored name came back with a filter address", now - 120_000),
                com.drfxai.maximus.core.lab.LabDiscovery(com.drfxai.maximus.core.lab.DiscoveryKind.TRANSPORT_WORKS, key, "VLESS WS TLS", "median 96 ms, 3/3 rounds", now - 400_000)),
            verified = listOf(com.drfxai.maximus.core.lab.VerifiedProfile("l1", "Frankfurt · WS TLS", key, 4, 1, 96, now - 600_000, state = com.drfxai.maximus.core.lab.PromotionState.VERIFIED)),
            lastShadowLink = com.drfxai.maximus.core.lab.ShadowLinkReport(key, label, com.drfxai.maximus.core.lab.Egress.FILTERED, "NONE", false, true, true,
                listOf("YouTube", "Telegram"), listOf("GitHub"), null, listOf(
                    com.drfxai.maximus.core.lab.TransportHint(com.drfxai.maximus.core.lab.Transport.TCP_TLS, "DNS is tampered; TLS to an IP or CDN edge still opens"),
                    com.drfxai.maximus.core.lab.TransportHint(com.drfxai.maximus.core.lab.Transport.UDP, "UDP answers: QUIC transports (Hysteria2, TUIC, WireGuard) may pass")),
                emptyList(), 0.78, now - 120_000),
            lastServices = com.drfxai.maximus.core.lab.ServiceReport(listOf(
                com.drfxai.maximus.core.lab.ServiceRow("youtube", "YouTube", "FILTERED", "redirected to a filter page", null),
                com.drfxai.maximus.core.lab.ServiceRow("github", "GitHub", "WORKS", "200", 240),
                com.drfxai.maximus.core.lab.ServiceRow("gemini", "Gemini", "REGION_BLOCKED", "not available in this region", 610)), null, null, false, now - 300_000))
        ctl.s3.liveRows.value = listOf(Stage3.LiveRow(linkNodes[0], listOf("DNS" to true, "TCP" to true, "Tunnel + page" to true), 96),
            Stage3.LiveRow(linkNodes[2], listOf("DNS" to true, "TCP" to false), null), Stage3.LiveRow(linkNodes[1], emptyList(), null))
        ctl.s3.autoStatus.value = mapOf(com.drfxai.maximus.core.lab.AutoTask.NETWORK_CHECK to com.drfxai.maximus.core.lab.AutoStatus(com.drfxai.maximus.core.lab.AutoTask.NETWORK_CHECK, now - 120_000, key,
            com.drfxai.maximus.core.lab.AutoOutcome.OK, 2), com.drfxai.maximus.core.lab.AutoTask.CLEAN_IP_SCAN to com.drfxai.maximus.core.lab.AutoStatus(com.drfxai.maximus.core.lab.AutoTask.CLEAN_IP_SCAN,
            now - 110_000, key, com.drfxai.maximus.core.lab.AutoOutcome.OK, 2))
        ctl.updateSettings { it.copy(labAutomation = true) }
    }
    val analyticsData: (AppController) -> Unit = { ctl ->
        stage3(ctl)
        val start = now - 900_000L
        var down = 0L; var up = 0L
        for (i in 0 until 60) {
            down += 200_000L + (i % 7) * 90_000L; up += 20_000L + (i % 5) * 8_000L
            ctl.s3.analytics.record(connectedStats.copy(connectedSinceMs = start, downloadBytes = down, uploadBytes = up, state = if (i == 31) TunnelState.CONNECTING else TunnelState.CONNECTED),
                80L + (i * 37 % 60), start + i * 15_000L)
        }
        ctl.s3.analyticsTick.value++
    }
    val chatData: (AppController) -> Unit = { ctl ->
        ctl.s3.chatNuke()
        ctl.s3.chatOpen(com.example.chat.CryptoE2ee.generateAtomicId(), "Agent Nova")
        ctl.s3.chatOpen(com.example.chat.CryptoE2ee.generateAtomicId(), "Orbit")
    }
    val godMode: (AppController) -> Unit = { ctl -> stage3(ctl); ctl.updateSettings { it.copy(operatingMode = com.drfxai.maximus.core.modes.OperatingMode.GOD) } }
    val ghostMode: (AppController) -> Unit = { ctl -> stage3(ctl); ctl.updateSettings { it.copy(operatingMode = com.drfxai.maximus.core.modes.OperatingMode.GHOST, ghostHop = "l1") } }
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
        // V1.4 Android parity stage 2
        Shot("v14-language-picker-fa", "fa", Screen.HOME, HelperStatus(), h = 860, setup = firstRun),
        Shot("v14-language-picker-en", "en", Screen.HOME, HelperStatus(), h = 860, setup = firstRun),
        Shot("v14-language-picker-light-fa", "fa", Screen.HOME, HelperStatus(), h = 860, dark = false, setup = firstRun),
        Shot("v14-language-picker-light-en", "en", Screen.HOME, HelperStatus(), h = 860, dark = false, setup = firstRun),
        Shot("v14-tour-fa", "fa", Screen.HOME, HelperStatus(), h = 900, setup = tourOnly),
        Shot("v14-tour-en", "en", Screen.HOME, HelperStatus(), h = 900, setup = tourOnly),
        Shot("v14-tour-light-fa", "fa", Screen.HOME, HelperStatus(), h = 900, dark = false, setup = tourOnly),
        Shot("v14-tour-light-en", "en", Screen.HOME, HelperStatus(), h = 900, dark = false, setup = tourOnly),
        Shot("v14-community-popup-fa", "fa", Screen.HOME, HelperStatus(), h = 860, setup = community),
        Shot("v14-community-popup-en", "en", Screen.HOME, HelperStatus(), h = 860, setup = community),
        Shot("v14-community-popup-light-en", "en", Screen.HOME, HelperStatus(), h = 860, dark = false, setup = community),
        Shot("v14-update-popup-fa", "fa", Screen.HOME, HelperStatus(), h = 820, setup = updatePopup),
        Shot("v14-update-popup-en", "en", Screen.HOME, HelperStatus(), h = 820, setup = updatePopup),
        Shot("v14-update-sheet-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 860, setup = sheetIdle),
        Shot("v14-update-sheet-en", "en", Screen.SETTINGS, HelperStatus(), h = 860, setup = sheetIdle),
        Shot("v14-update-sheet-downloading-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 860, setup = sheetDownloading),
        Shot("v14-update-sheet-downloading-light-en", "en", Screen.SETTINGS, HelperStatus(), h = 860, dark = false, setup = sheetDownloading),
        Shot("v14-update-sheet-ready-en", "en", Screen.SETTINGS, HelperStatus(), h = 860, setup = sheetReady),
        Shot("v14-update-sheet-ready-light-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 860, dark = false, setup = sheetReady),
        Shot("v14-home-smart-searching-fa", "fa", Screen.HOME, smartSearching),
        Shot("v14-home-smart-searching-en", "en", Screen.HOME, smartSearching),
        Shot("v14-smart-sheet-searching-fa", "fa", Screen.HOME, smartSearching, h = 860, sheet = true),
        Shot("v14-smart-sheet-searching-en", "en", Screen.HOME, smartSearching, h = 860, sheet = true),
        Shot("v14-smart-sheet-searching-light-en", "en", Screen.HOME, smartSearching, h = 860, sheet = true, dark = false),
        Shot("v14-smart-sheet-connected-fa", "fa", Screen.HOME, smartConnected, h = 860, sheet = true),
        Shot("v14-smart-sheet-connected-light-fa", "fa", Screen.HOME, smartConnected, h = 860, sheet = true, dark = false),
        Shot("v14-smart-sheet-connected-en", "en", Screen.HOME, smartConnected, h = 860, sheet = true),
        Shot("v14-home-public-ip-fa", "fa", Screen.HOME, smartConnected, h = 900, setup = longIp),
        Shot("v14-home-public-ip-en", "en", Screen.HOME, smartConnected, h = 900, setup = longIp),
        Shot("v14-home-public-ip-compact-light-fa", "fa", Screen.HOME, smartConnected, w = 900, h = 900, dark = false, setup = longIp),
        Shot("v14-personal-configs-fa", "fa", Screen.NODES, HelperStatus(), selection = "node:n1", setup = subsData),
        Shot("v14-personal-configs-light-en", "en", Screen.NODES, HelperStatus(), dark = false, setup = subsData),
        Shot("v14-top10-fa", "fa", Screen.TOP10, HelperStatus(), setup = benchData),
        Shot("v14-top10-en", "en", Screen.TOP10, HelperStatus(), setup = benchData),
        Shot("v14-top10-light-fa", "fa", Screen.TOP10, HelperStatus(), dark = false, setup = benchData),
        Shot("v14-top10-empty-light-en", "en", Screen.TOP10, HelperStatus(), dark = false),
        Shot("v14-benchmark-fa", "fa", Screen.BENCHMARK, HelperStatus(), h = 900, setup = benchData),
        Shot("v14-benchmark-en", "en", Screen.BENCHMARK, HelperStatus(), h = 900, setup = benchData),
        Shot("v14-benchmark-running-light-fa", "fa", Screen.BENCHMARK, HelperStatus(), h = 900, dark = false, setup = benchRunning),
        Shot("v14-benchmark-running-en", "en", Screen.BENCHMARK, HelperStatus(), h = 900, setup = benchRunning),
        Shot("v14-import-fa", "fa", Screen.IMPORT, HelperStatus(), h = 900),
        Shot("v14-import-en", "en", Screen.IMPORT, HelperStatus(), h = 900),
        Shot("v14-import-light-en", "en", Screen.IMPORT, HelperStatus(), h = 900, dark = false),
        Shot("v14-subscriptions-fa", "fa", Screen.SUBSCRIPTIONS, HelperStatus(), h = 1000, setup = subsData),
        Shot("v14-subscriptions-en", "en", Screen.SUBSCRIPTIONS, HelperStatus(), h = 1000, setup = subsData),
        Shot("v14-subscriptions-light-fa", "fa", Screen.SUBSCRIPTIONS, HelperStatus(), h = 1000, dark = false, setup = subsData),
        Shot("v14-subscriptions-empty-light-en", "en", Screen.SUBSCRIPTIONS, HelperStatus(), dark = false, setup = { it.book.value = NodeBook(nodes, emptyList()) }),
        Shot("v14-settings-about-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.ABOUT, h = 900),
        // --- V1.5: Android parity stage 3 ---
        Shot("v15-lab-hub-fa", "fa", Screen.LAB, HelperStatus(), h = 1000, setup = stage3),
        Shot("v15-lab-hub-en", "en", Screen.LAB, HelperStatus(), h = 1000, setup = stage3),
        Shot("v15-lab-hub-light-fa", "fa", Screen.LAB, HelperStatus(), h = 1000, dark = false, setup = stage3),
        Shot("v15-lab-hub-light-en", "en", Screen.LAB, HelperStatus(), h = 1000, dark = false, setup = stage3),
        Shot("v15-lab-shadowlink-fa", "fa", Screen.LAB, HelperStatus(), h = 900, lab = com.drfxai.maximus.desktop.ui.LabSection.SHADOWLINK, setup = stage3),
        Shot("v15-lab-shadowlink-light-en", "en", Screen.LAB, HelperStatus(), h = 900, dark = false, lab = com.drfxai.maximus.desktop.ui.LabSection.SHADOWLINK, setup = stage3),
        Shot("v15-lab-services-en", "en", Screen.LAB, HelperStatus(), lab = com.drfxai.maximus.desktop.ui.LabSection.SERVICES, setup = stage3),
        Shot("v15-lab-live-fa", "fa", Screen.LAB, HelperStatus(), lab = com.drfxai.maximus.desktop.ui.LabSection.LIVE, setup = stage3),
        Shot("v15-lab-fronting-en", "en", Screen.LAB, HelperStatus(), h = 900, lab = com.drfxai.maximus.desktop.ui.LabSection.FRONTING, setup = stage3),
        Shot("v15-lab-verified-light-fa", "fa", Screen.LAB, HelperStatus(), dark = false, lab = com.drfxai.maximus.desktop.ui.LabSection.VERIFIED, setup = stage3),
        Shot("v15-lab-networks-en", "en", Screen.LAB, HelperStatus(), lab = com.drfxai.maximus.desktop.ui.LabSection.NETWORKS, setup = stage3),
        Shot("v15-lab-transport-light-en", "en", Screen.LAB, HelperStatus(), dark = false, lab = com.drfxai.maximus.desktop.ui.LabSection.TRANSPORT_TOOLS, setup = stage3),
        Shot("v15-editor-fa", "fa", Screen.EDITOR, HelperStatus(), h = 1100, setup = stage3),
        Shot("v15-editor-en", "en", Screen.EDITOR, HelperStatus(), h = 1100, setup = stage3),
        Shot("v15-editor-light-fa", "fa", Screen.EDITOR, HelperStatus(), h = 1100, dark = false, setup = stage3),
        Shot("v15-scan-fa", "fa", Screen.SCAN, HelperStatus(), setup = stage3),
        Shot("v15-scan-light-en", "en", Screen.SCAN, HelperStatus(), dark = false, setup = stage3),
        Shot("v15-share-fa", "fa", Screen.NODES, HelperStatus(), h = 900, share = true, setup = stage3),
        Shot("v15-share-en", "en", Screen.NODES, HelperStatus(), h = 900, share = true, setup = stage3),
        Shot("v15-share-light-en", "en", Screen.NODES, HelperStatus(), h = 900, share = true, dark = false, setup = stage3),
        Shot("v15-nodes-hub-fa", "fa", Screen.NODES, HelperStatus(), setup = stage3),
        Shot("v15-nodes-hub-light-en", "en", Screen.NODES, HelperStatus(), dark = false, setup = stage3),
        Shot("v15-analytics-fa", "fa", Screen.ANALYTICS, connectedStats, h = 1200, setup = analyticsData),
        Shot("v15-analytics-en", "en", Screen.ANALYTICS, connectedStats, h = 1200, setup = analyticsData),
        Shot("v15-analytics-light-fa", "fa", Screen.ANALYTICS, connectedStats, h = 1200, dark = false, setup = analyticsData),
        Shot("v15-chat-fa", "fa", Screen.CHAT, HelperStatus(), h = 1000, setup = chatData),
        Shot("v15-chat-en", "en", Screen.CHAT, HelperStatus(), h = 1000, setup = chatData),
        Shot("v15-chat-light-en", "en", Screen.CHAT, HelperStatus(), h = 1000, dark = false, setup = chatData),
        Shot("v15-browser-fa", "fa", Screen.BROWSER, connectedStats, h = 1000, setup = stage3),
        Shot("v15-browser-en", "en", Screen.BROWSER, connectedStats, h = 1000, setup = stage3),
        Shot("v15-browser-light-fa", "fa", Screen.BROWSER, HelperStatus(), h = 1000, dark = false, setup = stage3),
        Shot("v15-protocols-fa", "fa", Screen.PROTOCOLS, HelperStatus(), h = 900, setup = stage3),
        Shot("v15-protocols-light-en", "en", Screen.PROTOCOLS, HelperStatus(), h = 900, dark = false, setup = stage3),
        Shot("v15-free-en", "en", Screen.FREE, HelperStatus(), setup = stage3),
        Shot("v15-free-light-fa", "fa", Screen.FREE, HelperStatus(), dark = false, setup = stage3),
        Shot("v15-vip-fa", "fa", Screen.VIP, HelperStatus(), h = 900, setup = stage3),
        Shot("v15-vip-light-en", "en", Screen.VIP, HelperStatus(), h = 900, dark = false, setup = stage3),
        Shot("v15-home-god-fa", "fa", Screen.HOME, HelperStatus(), h = 1000, setup = godMode),
        Shot("v15-home-god-light-en", "en", Screen.HOME, HelperStatus(), h = 1000, dark = false, setup = godMode),
        Shot("v15-home-ghost-en", "en", Screen.HOME, connectedStats, h = 1100, setup = ghostMode),
        Shot("v15-unlock-sheet-fa", "fa", Screen.HOME, HelperStatus(), h = 900, unlock = true, setup = stage3),
        Shot("v15-settings-hub-fa", "fa", Screen.SETTINGS, HelperStatus(), h = 900, setup = stage3),
        Shot("v15-settings-privacy-fa", "fa", Screen.SETTINGS, HelperStatus(), page = SettingsPage.PRIVACY, h = 900, setup = stage3),
        Shot("v15-settings-hub-light-en", "en", Screen.SETTINGS, HelperStatus(), h = 900, dark = false, setup = stage3),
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
        // Stage 2 state: onboarded, no pop-ups, nothing benchmarked, unless the shot sets it up.
        c.updateSettings { it.copy(languageChosen = true, tourSeen = true, communityHidden = true, updateSnoozedVersion = "", updateSnoozedUntil = 0,
            operatingMode = com.drfxai.maximus.core.modes.OperatingMode.DAILY, ghostHop = null, labAutomation = false) }
        c.launchSession.value = AppController.LaunchSession()
        c.update.value = null; c.updateSheet.value = false; c.updDownloading.value = false; c.updPercent.value = 0; c.updStatus.value = null
        c.updVerified.value = null; c.updError.value = null
        c.benchResults.value = emptyMap(); c.benchRunning.value = false; c.benchFeed.value = emptyList(); c.benchCurrent.value = emptyList()
        c.book.value = NodeBook(nodes, listOf(Subscription("s1", "sub.example.com", "https://sub.example.com/link", lastUpdatedAt = 1L)))
        c.publicIp.value = com.drfxai.maximus.core.net.PublicIp("203.0.113.42", "DE", "Germany", "Frankfurt", "AS64500", "Example Hosting")
        s.setup(c)
        val scene = ImageComposeScene((s.w * density).toInt(), (s.h * density).toInt(), Density(density)) { androidx.compose.runtime.CompositionLocalProvider(com.drfxai.maximus.desktop.ui.LocalPreviewMode provides true) { MaximusApp(c, s.screen, s.page, smartSheetOpen = s.sheet, shareOpen = s.share, labSection = s.lab, unlockSheetOpen = s.unlock) } }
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
