package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.finder.ConfigFinder
import com.drfxai.maximus.core.net.CleanIpFinder
import com.drfxai.maximus.core.net.NetworkWizard
import com.drfxai.maximus.core.net.PublicIp
import com.drfxai.maximus.core.net.PublicIpLookup
import com.drfxai.maximus.core.quality.QualitySample
import com.drfxai.maximus.core.quality.RealPathProber
import com.drfxai.maximus.core.quality.Via
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import com.drfxai.maximus.core.update.UpdateCheck
import com.drfxai.maximus.core.update.UpdateManifest
import com.drfxai.maximus.core.verify.CloudflareProbe
import com.drfxai.maximus.core.verify.ExitInfo
import com.drfxai.maximus.core.verify.MiniHttps
import com.drfxai.maximus.core.verify.Socks5
import com.drfxai.maximus.core.verify.TrafficVerifier
import com.drfxai.maximus.desktop.helper.LogBook
import com.drfxai.maximus.desktop.helper.Ports
import com.drfxai.maximus.desktop.helper.Sidecar
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One outbound tested INSIDE a real tunnel: its own sing-box as a local authenticated proxy, then a real HTTPS trace
 * (exit address, country) and, for quality, the real-path probes (YouTube generate_204 + gstatic, page load, speed).
 * Used by node tests, quality-based Smart Connect ordering and the config finder; runs without admin rights.
 */
class TunnelTester(
    private val singbox: File = AppPaths.engine(EngineId.SINGBOX),
    private val log: LogBook = LogBook(200),
    private val testRoot: File = File(AppPaths.userDir, "test"),
) {
    private val json = Json { ignoreUnknownKeys = true }

    companion object {
        /**
         * The test sing-box processes running now, across every TunnelTester (Smart Connect, config finder, benchmark
         * each make their own): a Windows child process outlives the app unless it is stopped.
         */
        private val live = java.util.concurrent.ConcurrentHashMap.newKeySet<Sidecar>()

        init { Runtime.getRuntime().addShutdownHook(Thread({ stopAll() }, "tunnel-tester-stop")) }

        /** Stops every test sing-box still running (app exit, JVM shutdown). */
        fun stopAll() { live.toList().forEach { runCatching { it.stop() } }; live.clear() }

        /** How many test sing-box processes are tracked now (tests). */
        fun running(): Int = live.size

        /** A fresh folder for one test under [root] (unique per call). */
        fun testDir(root: File): File = File(root, "tt-${UUID.randomUUID().toString().take(12)}").apply { mkdirs() }
    }

    data class Outcome(val exit: ExitInfo?, val quality: QualitySample?, val error: String?)

    fun test(outboundJson: String, endpoint: Boolean, quality: Boolean, timeoutSeconds: Long = 15): Outcome =
        run(outboundJson, endpoint, timeoutSeconds) { port, user, pass, exit ->
            val q = if (quality) RealPathProber().quality(Via.Socks(port, user, pass), timeoutMs = (timeoutSeconds * 1000).toInt(), speedBytes = 500_000) else null
            Outcome(exit, q, if (q != null && !q.ok) "real-path check failed at ${q.failedProbe}" else null)
        }

    /** Benchmark: one tunnel, then [rounds] real-path quality runs through it ([speedBytes] each; 0 for none). */
    data class Bench(val exit: ExitInfo?, val samples: List<QualitySample>, val error: String?)

    fun benchmark(outboundJson: String, endpoint: Boolean, rounds: Int, speedBytes: Int, timeoutSeconds: Long = 15): Bench {
        var samples: List<QualitySample> = emptyList()
        val o = run(outboundJson, endpoint, timeoutSeconds) { port, user, pass, exit ->
            samples = (1..rounds.coerceIn(1, 5)).map { RealPathProber().quality(Via.Socks(port, user, pass), timeoutMs = (timeoutSeconds * 1000).toInt(), speedBytes = speedBytes) }
            Outcome(exit, null, samples.firstOrNull { !it.ok }?.let { "real-path check failed at ${it.failedProbe}" })
        }
        // A tunnel that never carried the trace counts as one failed run.
        return Bench(o.exit, samples.ifEmpty { listOf(QualitySample(false, failedProbe = o.error)) }, o.error)
    }

    private fun run(outboundJson: String, endpoint: Boolean, timeoutSeconds: Long, probe: (Int, String, String, ExitInfo) -> Outcome): Outcome {
        if (!singbox.isFile) return Outcome(null, null, "sing-box.exe is missing")
        val outbound = runCatching { json.parseToJsonElement(outboundJson) as JsonObject }.getOrElse { return Outcome(null, null, "invalid outbound JSON") }
        val port = Ports.free(); val user = UUID.randomUUID().toString().take(8); val pass = UUID.randomUUID().toString()
        // One folder per test (tests run in parallel), removed in finally whatever happens.
        val dir = testDir(testRoot)
        val cfg = File(dir, "test.json")
        val s = Sidecar("test", listOf(singbox.absolutePath, "run", "-c", cfg.absolutePath, "-D", dir.absolutePath, "--disable-color"),
            emptyMap(), dir, log, Regex("sing-box started"))
        return try {
            cfg.writeText(SingBoxConfig.render(SingBoxConfig.proxy(Upstream.Node(outbound, endpoint), port, user, pass)))
            live += s
            s.start()
            if (!s.awaitReady(timeoutSeconds) { false }) return Outcome(null, null, s.lastLines().lastOrNull() ?: "sing-box did not start")
            val exit = TrafficVerifier().viaSocks(port, user, pass, timeoutMs = (timeoutSeconds * 1000).toInt())
                .getOrElse { return Outcome(null, null, (it.message ?: "no traffic").take(160)) }
            probe(port, user, pass, exit)
        } catch (e: Exception) {
            Outcome(null, null, (e.message ?: e.javaClass.simpleName).take(160))
        } finally {
            runCatching { s.stop() }; live -= s; dir.deleteRecursively()
        }
    }
}

/** Runs [tasks] on [threads] workers until done or [stop] is set; results arrive through [onResult] as they finish. */
fun <T, R> parallel(items: List<T>, threads: Int, stop: AtomicBoolean, onResult: (T, R) -> Unit, work: (T) -> R) {
    val pool = Executors.newFixedThreadPool(threads.coerceIn(1, 32)) { r -> Thread(r, "parallel").apply { isDaemon = true } }
    try {
        items.forEach { item -> pool.execute { if (!stop.get()) runCatching { work(item) }.onSuccess { if (!stop.get()) onResult(item, it) } } }
        pool.shutdown()
        while (!pool.awaitTermination(250, TimeUnit.MILLISECONDS)) if (stop.get()) { pool.shutdownNow(); break }
    } finally { pool.shutdownNow() }
}

/** Fetches config-finder sources: public subscription URLs directly, Telegram channels via the Google mirror. */
object FinderFetcher {
    fun fetch(source: ConfigFinder.Source, timeoutMs: Int = 15_000): String {
        source.channel?.let { ch ->
            return MiniHttps.request(null, ConfigFinder.GOOGLE_FRONT, ConfigFinder.TRANSLATE_HOST, ConfigFinder.channelPath(ch), timeoutMs, maxBody = 3_000_000)
        }
        val url = source.url ?: throw IOException("invalid source")
        return SubscriptionFetcher.fetch(url, timeoutMs)
    }
}

/** Clean Cloudflare IPs: TLS handshake time to random addresses in Cloudflare's ranges, straight from this network. */
object CleanIpScanner {
    fun scan(count: Int, threads: Int, stop: AtomicBoolean, sni: String = "speed.cloudflare.com", onResult: (CleanIpFinder.Probe) -> Unit) {
        parallel(CleanIpFinder.sample(count), threads, stop, { _, p: CleanIpFinder.Probe -> onResult(p) }) { ip ->
            val t0 = System.currentTimeMillis()
            val ok = CloudflareProbe.tlsHandshake(ip, sni, 2500)
            CleanIpFinder.Probe(ip, ok, if (ok) System.currentTimeMillis() - t0 else null)
        }
    }
}

/** The public IP card: through the tunnel (system route in TUN mode, the local proxy in System Proxy mode). */
object PublicIpService {
    fun lookup(localProxyPort: Int?, timeoutMs: Int = 10_000): PublicIp? = runCatching {
        val raw = localProxyPort?.let { Socks5.connect(it, PublicIpLookup.HOST, 443, null, null, timeoutMs) }
        PublicIpLookup.parse(MiniHttps.get(raw, PublicIpLookup.HOST, PublicIpLookup.PATH, timeoutMs))
    }.getOrNull()
}

/** The quick-start wizard's measurements, taken directly on the user's network (no tunnel). */
object WizardProbe {
    fun facts(hasPersonalConfigs: Boolean): NetworkWizard.Facts {
        val cf = runCatching { CloudflareProbe().probe(3000) }.getOrNull()
        fun loads(host: String, path: String) = runCatching { MiniHttps.get(null, host, path, 6000) }.isSuccess
        val dns = runCatching { InetAddress.getAllByName("www.youtube.com").map { it.hostAddress } }.getOrDefault(emptyList())
        return NetworkWizard.Facts(cf?.reached ?: 0, cf?.probed ?: 0, loads("www.google.com", "/generate_204"),
            loads("www.youtube.com", "/generate_204"), NetworkWizard.looksHijacked(dns), hasPersonalConfigs)
    }
}

/**
 * In-app updates (GitHub Releases): check, show the changelog, download, verify, then install through the elevated
 * helper. A download is accepted only against the release's signed manifest ([UpdateManifest]: ECDSA signature with
 * the key built into this app, release, newer version or same version with a higher build, size, SHA-256); the helper repeats every check on its own copy
 * and checks Authenticode before it runs the installer. A release without a signed manifest is not installed in-app.
 */
object UpdateService {
    private fun open(url: String, timeoutMs: Int): HttpURLConnection {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        c.setRequestProperty("User-Agent", "MAXIMUS-VPN-desktop/${BuildInfo.VERSION}")
        return c
    }

    private fun getBytes(url: String, timeoutMs: Int = 15_000, max: Int = 4_000_000): ByteArray {
        val c = open(url, timeoutMs)
        c.setRequestProperty("Accept", "application/vnd.github+json")
        return c.inputStream.use { it.readNBytes(max) }
    }

    /**
     * The newest update, with its changelog: the signed manifest's notes when the release has a manifest that checks
     * out (else the release text). Only display: the install checks the manifest again.
     */
    fun check(preferSetup: Boolean): UpdateCheck.Offer? {
        // A release of this same version is a candidate only for a build that knows its own build number; it is offered
        // only when its signed manifest verifies and names a higher build (a same-version rebuild, no version bump).
        val offer = UpdateCheck.pick(getBytes(UpdateCheck.API).toString(Charsets.UTF_8), BuildInfo.VERSION, preferSetup,
            sameVersion = BuildInfo.BUILD > 0) ?: return null
        val sameVersion = UpdateCheck.compare(offer.version, BuildInfo.VERSION) == 0
        // A newer version without a checkable manifest is still shown (the user is sent to the release page); the same
        // version never is.
        val fallback = if (sameVersion) null else offer
        val m = offer.manifest ?: return fallback
        val s = offer.signature ?: return fallback
        if (!ProjectDownloads.allowed(m.url, m.name) || !ProjectDownloads.allowed(s.url, s.name)) return fallback
        return runCatching {
            val manifest = UpdateManifest.verify(getBytes(m.url, max = 64 * 1024), getBytes(s.url, max = 8 * 1024).toString(Charsets.US_ASCII), BuildInfo.HUB_PUBLIC_KEY)
            UpdateCheck.withManifest(offer, manifest, BuildInfo.VERSION, BuildInfo.BUILD)
        }.getOrDefault(fallback)
    }

    /** A download that passed every check here; the helper checks it again before installing. */
    class Verified(val file: File, val manifestBytes: ByteArray, val signature: String, val tag: String)

    /** Downloads the signed manifest and the installer and verifies both; returns them or throws with the reason. */
    fun download(offer: UpdateCheck.Offer, onStatus: (String) -> Unit = {}, progress: (Long, Long) -> Unit = { _, _ -> }): Verified {
        val manifestAsset = offer.manifest ?: throw IOException("this release has no signed update manifest; download it from the release page")
        val sigAsset = offer.signature ?: throw IOException("this release's update manifest is not signed; download it from the release page")
        for (a in listOf(manifestAsset, sigAsset, offer.installer)) {
            if (!ProjectDownloads.allowed(a.url, a.name)) throw IOException("update rejected: ${a.name} is not a download from the project's releases")
        }
        val manifestBytes = getBytes(manifestAsset.url, max = 64 * 1024)
        val signature = getBytes(sigAsset.url, max = 8 * 1024).toString(Charsets.US_ASCII).trim()
        val m = UpdateManifest.verify(manifestBytes, signature, BuildInfo.HUB_PUBLIC_KEY)
        val entry = UpdateManifest.entryFor(m, offer.tag, BuildInfo.VERSION, offer.installer.name, BuildInfo.BUILD)
        val dir = File(AppPaths.userDir, "updates").apply { mkdirs() }
        val out = File(dir, entry.name)
        val c = open(offer.installer.url, 30_000)
        c.inputStream.use { inp -> out.outputStream().use { o ->
            if (c.url.protocol != "https") throw IOException("update rejected: insecure redirect")
            val buf = ByteArray(1 shl 16); var total = 0L
            while (true) {
                val n = inp.read(buf); if (n < 0) break
                total += n
                if (total > entry.size) throw IOException("update rejected: larger than the signed manifest says")
                o.write(buf, 0, n); progress(total, entry.size)
            }
        } }
        // The status line the shared UpdateProgressModel reads (the Android updater's own wording).
        onStatus("Checking SHA-256")
        when (val v = UpdateManifest.checkFile(out, entry)) {
            UpdateManifest.FileVerdict.Ok -> return Verified(out, manifestBytes, signature, offer.tag)
            else -> { out.delete(); throw IOException("update rejected: $v") }
        }
    }

    fun installRequest(v: Verified): com.drfxai.maximus.core.ipc.UpdateInstallRequest =
        com.drfxai.maximus.core.ipc.UpdateInstallRequest(v.file.absolutePath, java.util.Base64.getEncoder().encodeToString(v.manifestBytes),
            v.signature, v.tag, v.file.name)
}

/**
 * The only addresses the Windows app downloads release files from (engine ZIPs, installers, the signed update
 * manifest): https://github.com/drfxai/MAXIMUS-VPN/releases/download/<release>/<asset>, where <release> is an app
 * release V<x.y.z> or its companion engines-V<x.y.z> and <asset> is exactly the expected file name. GitHub then
 * redirects to its HTTPS asset hosts (objects.githubusercontent.com / release-assets.githubusercontent.com); Java
 * does not follow a redirect to plain HTTP, and the pinned size and SHA-256 (or the signed manifest) decide the rest.
 */
object ProjectDownloads {
    const val PREFIX = "https://github.com/drfxai/MAXIMUS-VPN/releases/download/"
    private val RELEASE = Regex("(engines-)?V[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}")
    private val ASSET = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,199}")

    fun allowed(url: String, asset: String): Boolean {
        if (!url.startsWith(PREFIX)) return false
        if (url.any { it.isWhitespace() || it == '?' || it == '#' || it == '\\' || it == '%' || it == '@' }) return false
        val parts = url.removePrefix(PREFIX).split('/')
        if (parts.size != 2) return false
        return parts[0].matches(RELEASE) && parts[1] == asset && asset.matches(ASSET) && ".." !in asset
    }
}

/**
 * Downloads a lower-use engine's ZIP from the project's GitHub releases (the exact asset name the pinned manifest
 * gives), checks its size and SHA-256 against that manifest, and hands it to the helper, which checks it again on its
 * own copy and unpacks it into the administrators-only engine folder.
 *
 * Since the release after V1.0.6 the ZIPs are on the companion release engines-<tag> (a prerelease, never Latest);
 * earlier ones are on the app release itself. The ZIP is found by its exact (hash-named) asset name on any of the
 * project's releases, companion releases first; trust comes only from the pinned size and SHA-256.
 */
object EngineDownloads {
    /** Companion releases double the release count, so read a full page. */
    private const val RELEASES = "https://api.github.com/repos/drfxai/MAXIMUS-VPN/releases?per_page=100"
    const val COMPANION_PREFIX = "engines-"

    /** The download URL of [asset] on the project's releases, or null. Pure over the releases JSON. */
    fun urlOf(releasesJson: String, asset: String): String? {
        val arr = runCatching { Json.parseToJsonElement(releasesJson) as kotlinx.serialization.json.JsonArray }.getOrNull() ?: return null
        fun tag(r: kotlinx.serialization.json.JsonElement) = ((r as? JsonObject)?.get("tag_name") as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        for (r in arr.sortedByDescending { tag(it).startsWith(COMPANION_PREFIX) }) {
            val assets = (r as? JsonObject)?.get("assets") as? kotlinx.serialization.json.JsonArray ?: continue
            for (a in assets) {
                val o = a as? JsonObject ?: continue
                val name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                val url = (o["browser_download_url"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (name == asset && url != null && ProjectDownloads.allowed(url, asset)) return url
            }
        }
        return null
    }

    fun download(e: com.drfxai.maximus.core.engine.EngineManifest.Engine, progress: (Long, Long) -> Unit): File {
        val c = URI(RELEASES).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "MAXIMUS-VPN-desktop/${BuildInfo.VERSION}")
        val json = c.inputStream.use { it.readNBytes(8_000_000) }.toString(Charsets.UTF_8)
        val url = urlOf(json, e.asset) ?: throw IOException("${e.asset} is not on the project's releases yet")
        val dir = File(AppPaths.userDir, "downloads").apply { mkdirs() }
        val out = File(dir, e.asset)
        if (!ProjectDownloads.allowed(url, e.asset)) throw IOException("${e.asset}: refused download address")
        val d = URI(url).toURL().openConnection() as HttpURLConnection
        d.connectTimeout = 15_000; d.readTimeout = 30_000
        d.setRequestProperty("User-Agent", "MAXIMUS-VPN-desktop/${BuildInfo.VERSION}")
        d.inputStream.use { inp -> out.outputStream().use { o ->
            if (d.url.protocol != "https") throw IOException("${e.asset}: insecure redirect")
            val buf = ByteArray(1 shl 16); var total = 0L
            while (true) {
                val n = inp.read(buf); if (n < 0) break
                total += n
                if (total > e.size) throw IOException("${e.id}: larger than pinned")
                o.write(buf, 0, n); progress(total, e.size)
            }
        } }
        runCatching { com.drfxai.maximus.core.engine.EngineManifest.checkZip(out, e) }.onFailure { out.delete(); throw it }
        return out
    }
}
