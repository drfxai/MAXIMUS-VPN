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
    val c = AppController()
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
        "MAXIMUS VPN desktop ${BuildInfo.VERSION}, Windows 11 amd64, Java 21",
        "helper: started (elevated)", "cloudflare probe: cf=0/6", "smart: trying Lantern / Radiance (60 s)",
        "lantern: no route (LANTERN_NO_ROUTE)", "smart: trying Psiphon over Lantern (120 s)",
        "psiphon: tunnel established via lantern", "verify: HTTPS trace ok, exit DE (FRA), 86 ms", "tun: MAXIMUS adapter up, routes set",
    )

    data class Shot(val name: String, val lang: String, val screen: Screen, val status: HelperStatus?, val selection: String = "smart",
                    val w: Int = 1120, val h: Int = 760)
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
    )
    val density = 1.25f
    for (s in shots) {
        c.updateSettings { it.copy(language = s.lang, selection = s.selection) }
        c.status.value = s.status
        c.message.value = null
        val scene = ImageComposeScene((s.w * density).toInt(), (s.h * density).toInt(), Density(density)) { MaximusApp(c, s.screen) }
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
