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

/** In-app update check (GitHub Releases), download, size + SHA-256 verification, then the installer. */
object UpdateService {
    private fun get(url: String, timeoutMs: Int = 15_000, max: Int = 4_000_000): String {
        val c = URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "MAXIMUS-VPN-desktop/${BuildInfo.VERSION}")
        return c.inputStream.use { it.readNBytes(max).toString(Charsets.UTF_8) }
    }

    fun check(preferSetup: Boolean): UpdateCheck.Offer? = UpdateCheck.pick(get(UpdateCheck.API), BuildInfo.VERSION, preferSetup)

    /** Downloads and verifies; returns the verified file or throws with the reason. */
    fun download(offer: UpdateCheck.Offer, onStatus: (String) -> Unit = {}, progress: (Long, Long) -> Unit = { _, _ -> }): File {
        val sums = get(offer.sums.url, max = 64 * 1024)
        val dir = File(AppPaths.userDir, "updates").apply { mkdirs() }
        val out = File(dir, offer.installer.name)
        val c = URI(offer.installer.url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "MAXIMUS-VPN-desktop/${BuildInfo.VERSION}")
        c.inputStream.use { inp -> out.outputStream().use { o ->
            val buf = ByteArray(1 shl 16); var total = 0L
            while (true) { val n = inp.read(buf); if (n < 0) break; o.write(buf, 0, n); total += n; progress(total, offer.installer.size); if (total > offer.installer.size) break }
        } }
        // The status line the shared UpdateProgressModel reads (the Android updater's own wording).
        onStatus("Checking SHA-256")
        when (val v = UpdateCheck.verify(out, offer.installer, sums)) {
            UpdateCheck.Verdict.Ok -> return out
            else -> { out.delete(); throw IOException("update rejected: $v") }
        }
    }

    /** Starts the verified installer (Setup.exe or msiexec) and returns; the installer closes the app. */
    fun launch(file: File) {
        val cmd = if (file.name.endsWith(".msi", true)) listOf("msiexec.exe", "/i", file.absolutePath) else listOf(file.absolutePath)
        ProcessBuilder(cmd).start()
    }
}
