package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.IpcClient
import com.drfxai.maximus.core.ipc.IpcOp
import com.drfxai.maximus.core.ipc.IpcResponse
import com.drfxai.maximus.core.link.Node
import com.example.vpn.subscription.SubscriptionLink
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import com.drfxai.maximus.core.verify.ExitInfo
import com.drfxai.maximus.core.verify.TrafficVerifier
import com.drfxai.maximus.desktop.helper.HelperLog
import com.drfxai.maximus.desktop.helper.HelperMain
import com.drfxai.maximus.desktop.helper.LogBook
import com.drfxai.maximus.desktop.helper.Ports
import com.drfxai.maximus.desktop.helper.Sidecar
import com.drfxai.maximus.desktop.win.Elevation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.util.UUID

/** UI-side link to the privileged helper: starts it elevated when it is not running, then talks IPC. */
class HelperClient(private val controlDir: File = AppPaths.controlDir) {
    private val token = HelperMain.ensureToken(controlDir)

    private fun port(): Int? = File(controlDir, HelperMain.PORT_FILE).takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()

    fun reachable(): Boolean = runCatching { call(IpcOp.PING, start = false).ok }.getOrDefault(false)

    /** Calls the helper; when [start] and it is not running, starts it (UAC prompt) and waits up to 60 s. */
    fun call(op: IpcOp, connect: ConnectRequest? = null, start: Boolean = true,
             update: com.drfxai.maximus.core.ipc.UpdateInstallRequest? = null, engine: com.drfxai.maximus.core.ipc.EngineInstallRequest? = null,
             answerTimeoutMs: Int = 10_000): IpcResponse {
        fun send(p: Int) = IpcClient(p, token).call(op, connect, update, engine, answerTimeoutMs)
        port()?.let { p -> runCatching { return send(p) } }
        if (!start) throw IOException("helper is not running")
        File(controlDir, HelperMain.PORT_FILE).delete()
        HelperLog.clearError(controlDir)
        if (!Elevation.startHelper(controlDir)) throw HelperStartException(HelperStartException.Reason.REFUSED, null, logPath())
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(500)
            // The helper stopped at start-up and said why: show that, not a timeout.
            HelperLog.readError(controlDir)?.let { throw HelperStartException(HelperStartException.Reason.CRASHED, it, logPath()) }
            val p = port() ?: continue
            runCatching { return send(p) }
        }
        throw HelperStartException(HelperStartException.Reason.NO_ANSWER, HelperLog.readError(controlDir), logPath())
    }

    private fun logPath(): String = runCatching { HelperLog.file.absolutePath }.getOrDefault("%ProgramData%\\MAXIMUS VPN\\logs\\helper.log")
}

/** The helper could not be started or stopped at start-up; [detail] is its own error note, [logPath] its log. */
class HelperStartException(val reason: Reason, val detail: String?, val logPath: String) :
    IOException(HelperStartException.text(reason, detail, logPath, "en")) {
    enum class Reason { REFUSED, CRASHED, NO_ANSWER }

    companion object {
        /** The message for the UI's notice bar, in [lang] (fa/en). Pure, tested. */
        fun text(reason: Reason, detail: String?, logPath: String, lang: String): String {
            val fa = lang == "fa"
            val head = when (reason) {
                Reason.REFUSED -> if (fa) "سرویس دارای دسترسی مدیر اجرا نشد (اجازهٔ UAC داده نشد یا ویندوز آن را رد کرد)." else "The administrator helper was not started (UAC was declined or Windows refused it)."
                Reason.CRASHED -> if (fa) "سرویس دارای دسترسی مدیر هنگام شروع متوقف شد." else "The administrator helper stopped while starting."
                Reason.NO_ANSWER -> if (fa) "سرویس دارای دسترسی مدیر در ۶۰ ثانیه پاسخ نداد." else "The administrator helper did not answer within 60 seconds."
            }
            val reasonLine = detail?.lineSequence()?.firstOrNull { it.isNotBlank() && !it.startsWith("log:") }?.take(240)
            val log = if (fa) "گزارش: $logPath" else "Log: $logPath"
            return listOfNotNull(head, reasonLine, log).joinToString("\n")
        }
    }
}

/** Latency / connect test of one node, without admin rights: sing-box as a local proxy, then Cloudflare's trace. */
class NodeTester(private val singbox: File = AppPaths.engine(EngineId.SINGBOX), private val log: LogBook = LogBook(200)) {
    private val json = Json { ignoreUnknownKeys = true }
    /** The test sing-box processes running now: a Windows child process outlives the app unless it is stopped. */
    private val live = java.util.concurrent.ConcurrentHashMap.newKeySet<Sidecar>()

    init { Runtime.getRuntime().addShutdownHook(Thread({ stopAll() }, "node-tester-stop")) }

    /** False when sing-box.exe is missing, so every test would fail for that reason, not the network's. */
    fun ready(): Boolean = singbox.isFile

    /** Stops every test sing-box still running (app exit). */
    fun stopAll() { live.toList().forEach { runCatching { it.stop() } }; live.clear() }

    fun test(node: Node, timeoutSeconds: Long = 15): Result<ExitInfo> {
        if (!singbox.isFile) return Result.failure(IOException("sing-box.exe is missing"))
        val outbound = runCatching { json.parseToJsonElement(node.outbound) as JsonObject }.getOrElse { return Result.failure(IOException("invalid outbound JSON")) }
        val port = Ports.free(); val user = UUID.randomUUID().toString().take(8); val pass = UUID.randomUUID().toString()
        // One folder per test: the same config can be tested twice at once (Protocols and Live tests), and a shared
        // folder had one test's clean-up delete the other's config file and cache under it.
        val dir = testDir(AppPaths.userDir, node.id)
        val cfg = File(dir, "test.json")
        val s = Sidecar("test", listOf(singbox.absolutePath, "run", "-c", cfg.absolutePath, "-D", dir.absolutePath, "--disable-color"),
            emptyMap(), dir, log, Regex("sing-box started"))
        return try {
            cfg.writeText(SingBoxConfig.render(SingBoxConfig.proxy(Upstream.Node(outbound, node.endpoint), port, user, pass)))
            live += s
            s.start()
            if (!s.awaitReady(timeoutSeconds) { false }) Result.failure(IOException(s.lastLines().lastOrNull() ?: "sing-box did not start"))
            else TrafficVerifier().viaSocks(port, user, pass, timeoutMs = (timeoutSeconds * 1000).toInt())
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { s.stop() }; live -= s; dir.deleteRecursively()
        }
    }

    companion object {
        /** A fresh folder for one test of [nodeId] under [userDir]/test (unique per call). */
        fun testDir(userDir: File, nodeId: String): File =
            File(userDir, "test/${nodeId.filter { it.isLetterOrDigit() || it == '-' }.take(36)}-${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
    }
}

/**
 * The random per-install id behind the `x-hwid` header provider panels get with a subscription
 * ([SubscriptionLink.deviceHeaders]), kept in the user's data folder; no hardware id goes into it. The headers also
 * name the OS ("Windows") and its version; the PC model is not sent.
 */
object SubscriptionDeviceId {
    private val file: File get() = File(AppPaths.userDir, "subscription-device-id")

    @Synchronized fun installId(): String {
        runCatching { file.readText().trim() }.getOrNull()?.takeIf { SubscriptionLink.isValidInstallId(it) }?.let { return it }
        return SubscriptionLink.newInstallId().also { id -> runCatching { file.writeText(id) } }
    }

    fun headers(url: String): Map<String, String> = runCatching {
        SubscriptionLink.deviceHeaders(url, installId(), "Windows", System.getProperty("os.version"), null)
    }.getOrDefault(emptyMap())
}

/**
 * Fetches a subscription URL (through whatever route the system has, so through the tunnel when connected).
 *
 * Every hop is checked before it is opened: http(s) only, never a loopback, private or link-local host or an address a
 * name resolves to there ([SubscriptionLink], the Android policy), and redirects are followed by hand (at most
 * [MAX_REDIRECTS]) so a redirect cannot reach a local service. The answer's panel headers come back as [Fetched.meta].
 */
object SubscriptionFetcher {
    const val MAX_BYTES = 4 * 1024 * 1024
    const val MAX_REDIRECTS = 5

    data class Fetched(val body: String, val meta: SubscriptionLink.Meta)

    fun fetch(url: String, timeoutMs: Int = 20_000): String = fetchWithMeta(url, null, timeoutMs).body

    /** [userAgent] null or blank: [SubscriptionLink.DEFAULT_USER_AGENT] (v2rayN-compatible, so panels send share links). */
    fun fetchWithMeta(url: String, userAgent: String?, timeoutMs: Int = 20_000,
                      resolve: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() },
                      /** Device headers for a provider's panel ([SubscriptionDeviceId]), computed per hop's URL. */
                      extraHeaders: (String) -> Map<String, String> = { emptyMap() }): Fetched {
        var current = url.trim()
        repeat(MAX_REDIRECTS + 1) {
            check(current, resolve)
            val c = URI(current).toURL().openConnection() as HttpURLConnection
            c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", SubscriptionLink.userAgent(userAgent))
            c.setRequestProperty("Accept", "*/*")
            for ((name, value) in extraHeaders(current)) c.setRequestProperty(name, value)
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    val location = c.getHeaderField("Location") ?: throw IOException("HTTP $code without a Location")
                    current = URI(current).resolve(location.trim()).toString()
                    return@repeat
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                val bytes = c.inputStream.use { it.readNBytes(MAX_BYTES + 1) }
                if (bytes.size > MAX_BYTES) throw IOException("subscription is larger than 4 MiB")
                return Fetched(String(bytes, Charsets.UTF_8), SubscriptionLink.meta { name -> c.getHeaderField(name) })
            } finally { c.disconnect() }
        }
        throw IOException("subscription redirected more than $MAX_REDIRECTS times")
    }

    /** Refuses [url] when its host, or any address its name resolves to, is local. */
    internal fun check(url: String, resolve: (String) -> List<java.net.InetAddress>) {
        SubscriptionLink.hostRefusal(url)?.let { throw IOException(it) }
        val host = URI(url).host.trim('[', ']')
        val addresses = runCatching { resolve(host) }.getOrElse { return } // the connection reports the lookup failure
        addresses.firstOrNull { SubscriptionLink.isRestrictedHost(it.hostAddress) }?.let {
            throw IOException("$host resolves to a local address (${it.hostAddress}); refused")
        }
    }
}

@Serializable
data class DesktopSettings(
    val language: String = "fa",
    val killSwitch: Boolean = false,
    val includeNodesInSmart: Boolean = false,
    /** "smart", an engine key, or "node:<id>". */
    val selection: String = "smart",
    val verifiedHere: String? = null,
    /** TUN (all apps, admin) or Windows System Proxy (no admin; apps that honour the system proxy). */
    val mode: com.drfxai.maximus.core.ipc.ConnectionMode = com.drfxai.maximus.core.ipc.ConnectionMode.TUN,
    val routing: com.drfxai.maximus.core.routing.RoutingSettings = com.drfxai.maximus.core.routing.RoutingSettings(),
    /** Mobile/LAN Gateway: off by default. */
    val gatewayEnabled: Boolean = false,
    val gatewayPort: Int = 10808,
    /** System Proxy mode's local port on 127.0.0.1; 0 = automatic (a free port each Connect). */
    val localProxyPort: Int = 0,
    /**
     * Psiphon / Shir o Khorshid exit country; empty = Automatic (the Psiphon ladder rotates regions by what works on this
     * network). A fixed country narrows Psiphon's candidates to that region's servers.
     */
    val psiphonRegion: String = "",
    /** Set once the one-time reset of an older fixed Psiphon region to Automatic ran (see [parse]). */
    val psiphonRegionAuto: Boolean = true,
    val cdnEdgeIps: String = "",
    val cdnEdgeSni: String = "",
    /** Aether (downloadable): "auto" (its ladder, the default) or one carrier ([com.drfxai.maximus.core.engine.AetherLaunch.MODES]). */
    val aetherMode: String = "auto",
    /** sing-box `tls.spoof` on personal configs in TUN mode (off by default), with this allowed name. */
    val tlsSpoof: Boolean = false,
    val tlsSpoofSni: String = com.drfxai.maximus.core.singbox.TlsSpoof.DEFAULT_SNI,
    val preflight: Boolean = true,
    /** Smart Connect orders personal configs by a parallel real-path quality test first. */
    val qualitySmart: Boolean = true,
    val wizardDone: Boolean = false,
    /** Config finder sources (`tg:<channel>` or https URLs); empty = the bundled channel list. */
    val finderSources: List<String> = emptyList(),
    val checkUpdates: Boolean = true,
    /** Dark (default) or light theme, the Android app's two palettes (Settings > Appearance, or the sun/moon switch on Home). */
    val darkTheme: Boolean = true,
    /** First launch: the Android language picker runs until a language is chosen; then the landing tour once. */
    val languageChosen: Boolean = false,
    val tourSeen: Boolean = false,
    /** Launch pop-ups: "Don't show again" on the community pop-up; "Later" on the update pop-up hides that version a day. */
    val communityHidden: Boolean = false,
    val updateSnoozedVersion: String = "",
    val updateSnoozedUntil: Long = 0L,
    // --- Stage 3 (Android parity) ---
    /** The Android Home mode switch: Daily / Unlock / GOD / Trade / Ghost. */
    val operatingMode: com.drfxai.maximus.core.modes.OperatingMode = com.drfxai.maximus.core.modes.OperatingMode.DAILY,
    /** Trade mode's fixed exit (a personal config id); Ghost Rider's exit hop after Psiphon (null = Psiphon over Lantern). */
    val tradePin: String? = null,
    val ghostHop: String? = null,
    /** Unlock mode: auto-pick or the manual server, custom servers, query shaping, the last checks. */
    val unlock: com.drfxai.maximus.core.unlock.UnlockSettings = com.drfxai.maximus.core.unlock.UnlockSettings(),
    /** The Unlock list from a verified resolver pack (null = the list bundled in the app) and when it was installed. */
    val unlockList: List<String>? = null,
    val unlockListAt: Long? = null,
    /** Free configs (the Android "Free configs" setting): on unless the user turns it off. */
    val freeConfigs: Boolean = true,
    /** GOD browser: open sessions in a window without the Edge toolbar. */
    val browserAppWindow: Boolean = false,
    /** LAB automation (Android Auto LAB): network check, clean-IP scan and config revival when the network changes. */
    val labAutomation: Boolean = false,
) {
    /** Settings > Diagnostics > Reset all settings: defaults again, keeping the language, theme and first-run state. */
    fun reset(): DesktopSettings = DesktopSettings(language = language, darkTheme = darkTheme, wizardDone = wizardDone, selection = selection,
        languageChosen = languageChosen, tourSeen = tourSeen, communityHidden = communityHidden)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
        private val file get() = File(AppPaths.userDir, "settings.json")
        fun load(): DesktopSettings = runCatching { parse(file.readText()) }.getOrDefault(DesktopSettings())

        /**
         * A settings file written before the language picker existed belongs to someone who already uses the app: they
         * keep their language and skip the first-launch picker and tour.
         */
        fun parse(text: String): DesktopSettings {
            var s = json.decodeFromString(serializer(), text)
            if (!text.contains("\"languageChosen\"")) s = s.copy(languageChosen = true, tourSeen = true)
            // Settings written before the Psiphon ladder (2026-12-03) often carried a fixed exit country, which
            // narrows direct Psiphon to that region's few servers (real-PC test: 1-7 dials in 95 s). Once, it goes back
            // to Automatic; a country chosen after this stays.
            if (!text.contains("\"psiphonRegionAuto\"")) s = s.copy(psiphonRegion = "", psiphonRegionAuto = true)
            return s
        }
        fun save(s: DesktopSettings) { file.writeText(json.encodeToString(serializer(), s)) }
    }
}
