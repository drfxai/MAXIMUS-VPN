package com.example.vpn.cleanip

import com.example.data.model.VlessProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.CertificateException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * The CDNs a fronted config (WebSocket, HTTPUpgrade, XHTTP, gRPC or H2 over TLS) can sit behind, with the
 * edge addresses this phone may dial instead of the config's own address. The CDN routes by the TLS name and
 * Host, which stay the config's own, so any reachable edge of the same CDN reaches the same origin.
 *
 * Lists are bundled snapshots taken 2026-11-22: Cloudflare www.cloudflare.com/ips-v4, Fastly
 * api.fastly.com/public-ip-list, CloudFront's viewer-facing CLOUDFRONT_GLOBAL_IP_LIST (origin-facing and
 * China-only blocks left out), and one listed edge from each of 42 of the busiest Gcore-operated /24s of
 * api.gcore.com/cdn/public-ip-list (Gcore publishes single edge addresses, so those stay /32; partner PoPs
 * inside other operators' networks are left out).
 *
 * Build 184: Akamai and Bunny, for Shir o Khorshid's multi-CDN scan ([com.example.vpn.connections.ShirokhorshidCdnRoutes]).
 * Neither publishes one list of ranges whose every address serves a shared certificate, so both are single edge
 * addresses (/32), snapshot 2026-11-29: Akamai edges from the Shir o Khorshid core's own curated corpus that completed a
 * verified TLS handshake for a248.e.akamai.net; Bunny edges from bunnycdn.com/api/system/edgeserverlist that completed
 * one for bunny.net, one per /16 where possible. Listed after the others, so an address on two lists keeps its old CDN.
 *
 * Scanner v2 (2026-12-28): Cloudflare's IPv6 ranges (www.cloudflare.com/ips-v6, snapshot 2026-12-28) for an opt-in
 * IPv6 scan; Cloudflare serves any proxied name on any address of these prefixes, as on its IPv4 ones.
 */
enum class Cdn(
    val label: String,
    val ranges: List<String>,
    val speedHost: String?,
    /** IPv6 ranges, scanned only when the user opts in (scanner v2). Empty for CDNs without a published v6 list here. */
    val ranges6: List<String> = emptyList()
) {
    CLOUDFLARE("Cloudflare", com.example.panels.CleanIpOptimizer.CLOUDFLARE_V4_RANGES, "speed.cloudflare.com", CLOUDFLARE_V6_RANGES),
    FASTLY("Fastly", listOf(
        "23.235.32.0/20", "43.249.72.0/22", "103.244.50.0/24", "103.245.222.0/23", "103.245.224.0/24",
        "104.156.80.0/20", "140.248.64.0/18", "140.248.128.0/17", "146.75.0.0/17", "151.101.0.0/16",
        "157.52.64.0/18", "167.82.0.0/17", "167.82.128.0/20", "167.82.160.0/20", "167.82.224.0/20",
        "172.111.64.0/18", "185.31.16.0/22", "199.27.72.0/21", "199.232.0.0/16"
    ), null),
    GCORE("Gcore", listOf(
        "5.101.222.10/32", "5.188.126.10/32", "5.188.133.10/32", "31.184.207.10/32", "37.9.33.122/32", "45.82.101.10/32",
        "79.133.108.13/32", "80.93.215.10/32", "80.240.113.4/32", "80.240.124.10/32", "82.97.205.10/32", "82.158.113.10/32",
        "85.234.68.10/32", "85.234.75.10/32", "85.234.77.10/32", "85.234.95.4/32", "87.120.252.166/32", "92.38.159.10/32",
        "92.223.12.10/32", "92.223.40.10/32", "92.223.63.10/32", "92.223.76.132/32", "92.223.78.22/32", "92.223.107.132/32",
        "92.223.116.200/32", "92.223.118.10/32", "92.223.120.132/32", "92.223.124.10/32", "93.114.56.123/32", "93.123.11.10/32",
        "93.123.17.132/32", "93.174.165.10/32", "94.176.183.10/32", "95.85.93.155/32", "128.75.231.2/32", "185.101.136.10/32",
        "185.244.209.10/32", "193.36.180.13/32", "193.169.251.13/32", "194.158.198.1/32", "202.78.171.10/32", "217.195.193.10/32"
    ), null),
    CLOUDFRONT("CloudFront", listOf(
        "3.160.0.0/14", "3.164.0.0/18", "3.164.64.0/18", "3.164.128.0/17", "3.165.0.0/16", "3.166.0.0/15",
        "3.168.0.0/14", "3.172.0.0/18", "3.172.64.0/18", "3.173.0.0/17", "3.173.128.0/18", "3.173.192.0/18",
        "3.174.0.0/15", "13.32.0.0/15", "13.35.0.0/16", "13.224.0.0/14", "13.249.0.0/16", "18.64.0.0/14",
        "18.68.0.0/16", "18.154.0.0/15", "18.160.0.0/15", "18.164.0.0/15", "18.172.0.0/15", "18.238.0.0/15",
        "18.244.0.0/15", "52.84.0.0/15", "52.222.128.0/17", "54.182.0.0/16", "54.192.0.0/16", "54.230.0.0/17",
        "54.230.128.0/18", "65.8.0.0/16", "65.9.0.0/17", "65.9.128.0/18", "99.84.0.0/16", "99.86.0.0/16",
        "108.138.0.0/15", "108.156.0.0/14", "143.204.0.0/16"
    ), null),
    AKAMAI("Akamai", listOf(
        "2.16.20.51/32", "2.16.53.11/32", "2.16.53.57/32", "2.17.106.118/32", "2.17.106.137/32", "2.19.126.81/32",
        "2.21.2.9/32", "2.21.2.10/32", "2.21.2.32/32", "2.21.2.34/32", "2.21.2.91/32", "2.21.2.104/32",
        "23.2.13.136/32", "23.44.201.149/32", "23.48.23.133/32", "23.48.23.151/32", "23.48.23.178/32", "23.48.23.186/32",
        "23.48.23.195/32", "23.58.95.138/32", "23.207.210.83/32", "23.215.60.41/32", "23.216.77.35/32", "92.122.166.237/32",
        "95.101.35.106/32", "95.101.35.112/32", "184.24.77.5/32", "184.24.77.7/32", "184.24.77.11/32", "184.24.77.16/32",
        "184.24.77.21/32", "184.24.77.29/32", "184.24.77.32/32", "184.24.77.36/32", "184.24.77.42/32", "184.84.221.34/32",
        "185.200.232.41/32", "185.200.232.42/32", "185.200.232.43/32", "185.200.232.49/32", "185.200.232.50/32"
    ), null),
    BUNNY("Bunny", listOf(
        "37.19.216.130/32", "37.236.234.2/32", "38.32.110.58/32", "38.92.173.1/32", "38.104.169.186/32", "38.142.94.218/32",
        "41.242.2.18/32", "45.125.247.57/32", "79.127.216.111/32", "84.17.46.53/32", "89.187.188.227/32", "94.46.27.186/32",
        "102.67.138.155/32", "102.219.126.20/32", "103.108.231.41/32", "103.180.114.1/32", "103.214.20.95/32", "103.216.220.9/32",
        "103.235.199.170/32", "107.150.176.1/32", "109.61.83.242/32", "128.1.35.170/32", "138.199.24.209/32", "143.244.49.177/32",
        "152.233.60.225/32", "156.59.95.218/32", "156.146.40.49/32", "169.150.221.147/32", "172.255.253.140/32", "178.175.134.51/32",
        "185.24.11.22/32", "185.40.106.117/32", "185.59.220.199/32", "185.93.1.243/32", "185.102.217.65/32", "185.131.64.125/32",
        "185.152.64.17/32", "192.169.120.162/32", "192.189.65.146/32", "193.162.131.1/32", "193.201.190.174/32", "194.242.11.186/32",
        "195.181.166.158/32", "195.238.127.98/32", "200.25.45.4/32", "204.157.181.38/32", "207.211.214.145/32", "212.102.40.114/32"
    ), null);
}

/** Cloudflare's published IPv6 ranges (www.cloudflare.com/ips-v6, snapshot 2026-12-28). */
val CLOUDFLARE_V6_RANGES = listOf(
    "2400:cb00::/32", "2606:4700::/32", "2803:f800::/32", "2405:b500::/32", "2405:8100::/32", "2a06:98c0::/29", "2c0f:f248::/32"
)

/**
 * Finds clean CDN edges for one config on one network: samples addresses across its CDN's ranges, then gives
 * each a TCP connect and a TLS handshake carrying the config's own server name (bounded concurrency, short
 * timeouts), ranks them by handshake success and latency, and optionally downloads a small sample from the
 * best few. A handshake whose certificate does not match the name never counts as clean: that is an
 * interception, not an edge.
 *
 * The result is a hint, not a verdict: config revival still sends a real request through the config with the
 * address swapped (SNI, Host, path and credentials unchanged) before anything is used.
 */
class CdnEdgeScanner(
    private val handshake: (ip: String, port: Int, sni: String, timeoutMs: Int) -> Handshake =
        { ip, port, sni, timeoutMs -> liveHandshake(ip, port, sni, timeoutMs) },
    /** KB/s of a small download from [ip] with [host] as the TLS name, or null when it failed. */
    private val download: (ip: String, host: String, bytes: Int, timeoutMs: Int) -> Long? =
        { ip, host, bytes, timeoutMs -> liveDownload(ip, host, bytes, timeoutMs) },
    private val random: Random = Random.Default,
    val concurrency: Int = 16,
    val timeoutMs: Int = 1_800,
    /** Scanner v2 stage 3: one HTTP request through the edge ([EdgeTrace]); null when it was not judged. */
    private val trace: (ip: String, port: Int, sni: String, host: String, cdn: Cdn, timeoutMs: Int) -> EdgeTrace.Trace? =
        { ip, port, sni, host, cdn, t -> EdgeTrace.live(ip, port, sni, host, cdn, t) },
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** One TCP + TLS attempt. [tcpMs] null: TCP failed; [tlsMs] null: TLS failed or was not tried. */
    data class Handshake(
        val tcpMs: Long?,
        val tlsMs: Long?,
        /** False when TLS reached a certificate that does not verify for the name; null when unknown. */
        val certMatches: Boolean? = null
    ) {
        val ok: Boolean get() = tcpMs != null && tlsMs != null && certMatches != false
        val certMismatch: Boolean get() = tcpMs != null && certMatches == false
    }

    /** An address's measurements, best first by [score]. */
    data class Edge(
        val ip: String,
        val cdn: Cdn,
        val attempts: List<Handshake>,
        val downloadKbps: Long? = null,
        /** Stage 3 ([EdgeTrace]): whether a request carried data and which colo answered; null when not tried. */
        val trace: EdgeTrace.Trace? = null
    ) {
        val successes: Int get() = attempts.count { it.ok }
        val certMismatch: Boolean get() = attempts.any { it.certMismatch }
        private val okTimes: List<Long> get() = attempts.filter { it.ok }.map { it.tcpMs!! + it.tlsMs!! }.sorted()
        /** Median TCP connect + TLS handshake time over the successful attempts. */
        val medianMs: Long? get() = okTimes.let { if (it.isEmpty()) null else it[it.size / 2] }
        /** Spread of the successful handshake times (max − min); null with fewer than two. */
        val jitterMs: Long? get() = okTimes.takeIf { it.size >= 2 }?.let { it.last() - it.first() }
        /** Share of attempts that failed, 0..100. */
        val lossPercent: Int get() = if (attempts.isEmpty()) 100 else (attempts.size - successes) * 100 / attempts.size
        /** The data centre that answered the stage-3 request, or null. */
        val colo: String? get() = trace?.colo
        /** True/false once stage 3 ran; null when it did not. */
        val dataOk: Boolean? get() = trace?.dataOk
        val isIpv6: Boolean get() = ip.contains(':')

        /**
         * Lower is better: latency, plus a heavy cost per failed attempt, plus half the jitter, plus a throughput cost
         * once measured, plus [NO_DATA_COST] when TLS finished but the request carried nothing (a post-handshake reset).
         */
        val score: Double get() {
            val ms = medianMs ?: return Double.MAX_VALUE
            val failures = attempts.size - successes
            val speedCost = when {
                downloadKbps == null -> 0.0
                downloadKbps <= 0L -> SPEED_FAILED_COST
                else -> SPEED_COST_FACTOR / downloadKbps
            }
            val noData = if (trace != null && !trace.dataOk) NO_DATA_COST else 0.0
            return ms + failures * FAILED_ATTEMPT_COST + (jitterMs ?: 0L) * JITTER_WEIGHT + speedCost + noData
        }
    }

    /** Live progress for the scanner UI. [tested] of [total] in the current [stage]; [passed]: clean edges so far. */
    data class Progress(val stage: Stage, val tested: Int, val total: Int, val passed: Int)

    enum class Stage { HANDSHAKE, NARROW, TRACE, SPEED }

    /**
     * Scans [cdn] for edges that complete TLS for [sni] on [port]. [preferred] (addresses that worked here
     * before) are tested first; [samples] fresh addresses follow. Stops sampling once [enough] edges passed.
     * The top [speedTop] get a small download when [cdn] has a speed host.
     *
     * Scanner v2 (all off by default, so existing callers behave as before):
     * - [ipv6Samples]: IPv6 addresses from [Cdn.ranges6], interleaved with the IPv4 sample;
     * - [narrow]: adaptive narrowing, extra addresses drawn from the /24 (IPv6: /112) of the best few edges, since a
     *   block that answers cleanly on this network usually has more clean neighbours (CFScanner/XIU2 scan per /24);
     * - [traceTop]: the best few get one HTTP request ([EdgeTrace]) for data flow and colo, with [host] as Host;
     * - [preferColos]: edges answered from these colos rank first (XIU2's `-cfcolo`, as a preference);
     * - [deadlineMs]: no new address is started after this long (0: no limit);
     * - [onProgress]: live counts per stage.
     */
    suspend fun scan(
        cdn: Cdn,
        sni: String,
        port: Int = 443,
        preferred: List<String> = emptyList(),
        samples: Int = 48,
        tries: Int = 2,
        enough: Int = 8,
        speedTop: Int = 0,
        speedBytes: Int = 64_000,
        host: String = sni,
        narrow: Int = 0,
        traceTop: Int = 0,
        ipv6Samples: Int = 0,
        preferColos: Set<String> = emptySet(),
        deadlineMs: Long = 0L,
        onProgress: (Progress) -> Unit = {}
    ): List<Edge> = withContext(Dispatchers.IO) {
        val endAt = if (deadlineMs > 0) clock() + deadlineMs else Long.MAX_VALUE
        val v6 = if (ipv6Samples > 0) CdnRanges.sample6(cdn, ipv6Samples, random) else emptyList()
        val candidates = (preferred.map { it.trim() }.filter { CdnRanges.isIp(it) } +
            CdnRanges.interleave(CdnRanges.sample(cdn, samples, random), v6)).distinct()
        val first = probe(candidates, cdn, sni, port, tries, enough, endAt, Stage.HANDSHAKE, onProgress)
        var all = first
        if (narrow > 0 && clock() < endAt) {
            val winners = rank(first).take(NARROW_WINNERS).map { it.ip }
            val extra = CdnRanges.neighbours(cdn, winners, narrow, random, exclude = candidates.toSet())
            if (extra.isNotEmpty()) all = first + probe(extra, cdn, sni, port, tries, Int.MAX_VALUE, endAt, Stage.NARROW, onProgress)
        }
        var ranked = rank(all, preferColos)
        if (traceTop > 0 && ranked.isNotEmpty() && clock() < endAt) {
            val top = ranked.take(traceTop)
            val done = java.util.concurrent.atomic.AtomicInteger()
            val traced = coroutineScope {
                top.chunked(TRACE_PARALLEL).flatMap { batch ->
                    batch.map { e ->
                        async {
                            val t = runCatching { trace(e.ip, port, sni, host, cdn, timeoutMs * 2) }.getOrNull()
                            onProgress(Progress(Stage.TRACE, done.incrementAndGet(), top.size, ranked.size))
                            e.copy(trace = t)
                        }
                    }.awaitAll()
                }
            }
            ranked = rank(traced + ranked.drop(traceTop), preferColos)
        }
        val speedHost = cdn.speedHost
        if (speedTop <= 0 || speedHost == null) return@withContext ranked
        // The speed host is the CDN's own (speed.cloudflare.com); IPv6 edges are measured the same way.
        val top = ranked.take(speedTop)
        val tested = top.mapIndexed { i, e ->
            onProgress(Progress(Stage.SPEED, i + 1, top.size, ranked.size))
            e.copy(downloadKbps = runCatching { download(e.ip, speedHost, speedBytes, timeoutMs * 3) }.getOrNull() ?: 0L)
        }
        rank(tested + ranked.drop(speedTop), preferColos)
    }

    /** Handshakes [candidates] in list order with bounded concurrency until [enough] pass or [endAt]. */
    private suspend fun probe(
        candidates: List<String>, cdn: Cdn, sni: String, port: Int, tries: Int, enough: Int, endAt: Long,
        stage: Stage, onProgress: (Progress) -> Unit
    ): List<Edge> {
        val passed = java.util.concurrent.atomic.AtomicInteger()
        val tested = java.util.concurrent.atomic.AtomicInteger()
        // Workers take candidates strictly in list order, so [preferred] addresses are always tried before
        // fresh samples (a coroutine per address on the IO pool would start them in whatever order threads pick).
        val next = java.util.concurrent.atomic.AtomicInteger()
        val results = arrayOfNulls<Edge>(candidates.size)
        coroutineScope {
            repeat(concurrency.coerceIn(1, 64).coerceAtMost(candidates.size.coerceAtLeast(1))) {
                launch {
                    while (passed.get() < enough && clock() < endAt) {
                        val index = next.getAndIncrement()
                        if (index >= candidates.size) break
                        val ip = candidates[index]
                        val attempts = mutableListOf<Handshake>()
                        for (i in 0 until tries.coerceAtLeast(1)) {
                            val h = runCatching { handshake(ip, port, sni, timeoutMs) }.getOrElse { Handshake(null, null) }
                            attempts += h
                            // A dead or intercepted address needs no second try.
                            if (!h.ok) break
                        }
                        results[index] = Edge(ip, cdn, attempts).also { if (it.successes > 0 && !it.certMismatch) passed.incrementAndGet() }
                        onProgress(Progress(stage, tested.incrementAndGet(), candidates.size, passed.get()))
                    }
                }
            }
        }
        return results.filterNotNull()
    }

    companion object {
        const val FAILED_ATTEMPT_COST = 600.0
        const val SPEED_COST_FACTOR = 30_000.0
        const val SPEED_FAILED_COST = 1_000.0
        /** Scanner v2: cost per ms of handshake jitter. */
        const val JITTER_WEIGHT = 0.5
        /** Scanner v2: TLS finished but the request carried nothing (reset or black hole after the handshake). */
        const val NO_DATA_COST = 1_500.0
        /** Scanner v2: how many of the best edges seed adaptive narrowing. */
        const val NARROW_WINNERS = 4
        const val TRACE_PARALLEL = 4

        /**
         * Edges that completed at least one clean handshake, best first; ties keep the address order stable.
         * [preferColos]: edges answered from one of these colos come first (empty: score only).
         */
        fun rank(edges: List<Edge>, preferColos: Set<String> = emptySet()): List<Edge> {
            val prefer = preferColos.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
            return edges
                .filter { it.successes > 0 && !it.certMismatch }
                .distinctBy { it.ip }
                .sortedWith(compareBy<Edge>({ if (prefer.isEmpty() || it.colo in prefer) 0 else 1 }, { it.score }, { it.ip }))
        }

        /**
         * The CDN behind a fronted config: its address (a literal IP, or the [resolve]d addresses of its name) first;
         * when no bundled list holds those (an unlisted edge, a "clean IP" the user already put in, a poisoned
         * answer), the addresses of the TLS name and then the Host header, which are what the CDN routes by.
         * Null when none of them is on a bundled list.
         */
        fun cdnFor(profile: VlessProfile, resolve: (String) -> List<String> = { emptyList() }): Cdn? {
            val address = profile.address.trim().removePrefix("[").removeSuffix("]")
            val ips = if (CdnRanges.isIp(address)) listOf(address) else lookup(address, resolve)
            ips.firstNotNullOfOrNull { CdnRanges.cdnOf(it) }?.let { return it }
            return listOf(profile.sni, profile.host).map { it.trim().trimEnd('.').lowercase() }
                .filter { it.isNotEmpty() && it.contains('.') && CdnRanges.ipv4(it) == null && !it.contains(':') && !it.contains('*') }
                .distinct().filter { !it.equals(address, ignoreCase = true) }
                .firstNotNullOfOrNull { name -> lookup(name, resolve).firstNotNullOfOrNull { CdnRanges.cdnOf(it) } }
        }

        private fun lookup(name: String, resolve: (String) -> List<String>): List<String> =
            if (name.isBlank()) emptyList() else runCatching { resolve(name) }.getOrDefault(emptyList())

        /** The TLS name the config sends (its SNI, else its Host, else its domain address). */
        fun tlsName(profile: VlessProfile): String? = profile.sni.ifBlank { profile.host }
            .ifBlank { profile.address.takeUnless { CdnRanges.ipv4(it) != null || it.contains(':') }.orEmpty() }
            .trim().ifBlank { null }

        /** Whether a scanned edge can stand in for this config's address: TLS kept, certificate checked, a CDN transport. */
        fun fronted(profile: VlessProfile): Boolean =
            profile.security.equals("tls", true) && !profile.allowInsecure && profile.rawConfig.isBlank() &&
                profile.transport.lowercase() in setOf("ws", "httpupgrade", "xhttp", "splithttp", "grpc", "h2") &&
                tlsName(profile) != null

        /** One TCP connect and TLS handshake to [ip] with [sni], timed separately, on the phone's network. */
        fun liveHandshake(ip: String, port: Int, sni: String, timeoutMs: Int): Handshake {
            val raw: Socket = runCatching { com.example.panels.CleanIpOptimizer.directSocket() }.getOrElse { return Handshake(null, null) }
            raw.use { socket ->
                val t0 = System.nanoTime()
                try {
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(ip, port), timeoutMs)
                } catch (_: Exception) { return Handshake(null, null) }
                val tcp = ((System.nanoTime() - t0) / 1_000_000).coerceAtLeast(1)
                val t1 = System.nanoTime()
                return try {
                    val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, sni, port, true) as SSLSocket
                    ssl.soTimeout = timeoutMs
                    ssl.sslParameters = ssl.sslParameters.apply { serverNames = listOf(SNIHostName(sni)) }
                    ssl.startHandshake()
                    val tls = ((System.nanoTime() - t1) / 1_000_000).coerceAtLeast(1)
                    val matches = HttpsURLConnection.getDefaultHostnameVerifier().verify(sni, ssl.session)
                    runCatching { ssl.close() }
                    Handshake(tcp, tls, matches)
                } catch (e: SSLHandshakeException) {
                    // A chain the phone does not trust for this name is an interception, not a dead edge.
                    val cert = generateSequence<Throwable>(e) { it.cause }.any { it is CertificateException } ||
                        e.message.orEmpty().contains("certificate", ignoreCase = true)
                    Handshake(tcp, null, if (cert) false else null)
                } catch (_: Exception) {
                    Handshake(tcp, null)
                }
            }
        }

        /** KB/s of a [bytes] download from [host]'s `/__down` (Cloudflare's speed test) through edge [ip]. */
        fun liveDownload(ip: String, host: String, bytes: Int, timeoutMs: Int): Long? = runCatching {
            com.example.panels.CleanIpOptimizer.directSocket().use { socket ->
                socket.connect(InetSocketAddress(ip, 443), timeoutMs)
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, 443, true) as SSLSocket
                ssl.soTimeout = timeoutMs
                ssl.sslParameters = ssl.sslParameters.apply {
                    serverNames = listOf(SNIHostName(host)); endpointIdentificationAlgorithm = "HTTPS"
                }
                ssl.startHandshake()
                val start = System.nanoTime()
                ssl.outputStream.apply {
                    write("GET /__down?bytes=$bytes HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
                    flush()
                }
                val input = ssl.inputStream
                if (!com.example.panels.CleanIpOptimizer.skipHeaders(input)) return@use null
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (total < bytes) { val n = input.read(buf); if (n < 0) break; total += n }
                val ms = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
                if (total < bytes / 2) null else total * 1000 / 1024 / ms
            }
        }.getOrNull()
    }
}

/** IPv4 range arithmetic and sampling over the bundled [Cdn] lists. */
object CdnRanges {
    /** The address as an unsigned 32-bit number, or null when it is not a dotted IPv4 address. */
    fun ipv4(value: String): Long? {
        val parts = value.trim().split('.')
        if (parts.size != 4) return null
        var n = 0L
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all(Char::isDigit)) return null
            val v = p.toInt()
            if (v > 255) return null
            n = (n shl 8) or v.toLong()
        }
        return n
    }

    fun format(n: Long): String = "${(n shr 24) and 0xff}.${(n shr 16) and 0xff}.${(n shr 8) and 0xff}.${n and 0xff}"

    /** Network number and prefix length of [cidr], or null when malformed. */
    fun parse(cidr: String): Pair<Long, Int>? {
        val (base, bits) = cidr.split('/').takeIf { it.size == 2 }?.let { it[0] to it[1].toIntOrNull() } ?: return null
        if (bits == null || bits !in 1..32) return null
        val n = ipv4(base) ?: return null
        val mask = (0xffffffffL shl (32 - bits)) and 0xffffffffL
        return (n and mask) to bits
    }

    fun contains(cidr: String, ip: String): Boolean {
        val (net, bits) = parse(cidr) ?: return false
        val n = ipv4(ip) ?: return false
        val mask = (0xffffffffL shl (32 - bits)) and 0xffffffffL
        return (n and mask) == net
    }

    /** The /48 an IPv6 address sits in ("v6:2606:4700:3030"), or null when it is not an IPv6 literal. */
    fun prefix48(ip: String): String? = ipv6(ip)?.let { n ->
        "v6:" + (0 until 3).joinToString(":") { i -> Integer.toHexString(n.shiftRight(16 * (7 - i)).and(java.math.BigInteger.valueOf(0xffff)).toInt()) }
    }

    /** The /24 an IPv4 address sits in ("104.16.1"), or null when it is not a dotted IPv4 address. */
    fun prefix24(ip: String): String? = ipv4(ip)?.let { format(it and 0xffffff00L).substringBeforeLast('.') }

    /**
     * Best-first [ips] reordered so neighbours sit in different /24s: the best address of each /24 in rank order,
     * then the second best of each, and so on. Filters in Iran often drop a whole /24 at once; spread this way,
     * one such block costs one slot of a race batch (or of the cached list) instead of all of it. Order inside a
     * /24, and between the /24s' leaders, is kept. IPv6 addresses group by /48; anything else keeps a group of its own.
     */
    fun diverse(ips: List<String>): List<String> {
        val groups = LinkedHashMap<String, MutableList<String>>()
        ips.distinct().forEach { ip -> groups.getOrPut(prefix24(ip) ?: prefix48(ip) ?: "=$ip") { mutableListOf() } += ip }
        val total = groups.values.sumOf { it.size }
        val out = ArrayList<String>(total)
        var round = 0
        while (out.size < total) {
            groups.values.forEach { g -> g.getOrNull(round)?.let(out::add) }
            round++
        }
        return out
    }

    /** The CDN whose bundled list holds [ip] (IPv4, or IPv6 in [Cdn.ranges6]), or null. */
    fun cdnOf(ip: String): Cdn? {
        val v6 = ipv6(ip)
        if (v6 != null) return Cdn.entries.firstOrNull { cdn -> cdn.ranges6.any { contains6(it, v6) } }
        return Cdn.entries.firstOrNull { cdn -> cdn.ranges.any { contains(it, ip) } }
    }

    // ---- scanner v2: IPv6, interleaving and adaptive narrowing ------------------------------------------------------

    private val MASK128: java.math.BigInteger = java.math.BigInteger.ONE.shiftLeft(128).subtract(java.math.BigInteger.ONE)

    /** Whether [value] is a literal IPv4 or IPv6 address (brackets allowed for IPv6). */
    fun isIp(value: String): Boolean = ipv4(value) != null || ipv6(value) != null

    /** The address as an unsigned 128-bit number, or null when it is not an IPv6 literal (embedded IPv4 not accepted). */
    fun ipv6(value: String): java.math.BigInteger? {
        val v = value.trim().removePrefix("[").removeSuffix("]")
        if (!v.contains(':') || v.count { it == ':' } > 7 || !v.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' }) return null
        val halves = v.split("::")
        if (halves.size > 2) return null
        fun groups(s: String): List<String>? = if (s.isEmpty()) emptyList() else s.split(':').takeIf { g -> g.all { it.length in 1..4 } }
        val head = groups(halves[0]) ?: return null
        val tail = if (halves.size == 2) groups(halves[1]) ?: return null else emptyList()
        val all = if (halves.size == 2) {
            val fill = 8 - head.size - tail.size
            if (fill < 1) return null
            head + List(fill) { "0" } + tail
        } else head
        if (all.size != 8) return null
        var n = java.math.BigInteger.ZERO
        for (g in all) n = n.shiftLeft(16).or(java.math.BigInteger.valueOf(g.toLong(16)))
        return n
    }

    /** RFC 5952 text of a 128-bit address (lower case, longest run of zero groups compressed). */
    fun format6(n: java.math.BigInteger): String {
        val g = (0 until 8).map { i -> n.shiftRight(16 * (7 - i)).and(java.math.BigInteger.valueOf(0xffff)).toInt() }
        var bestStart = -1; var bestLen = 0; var i = 0
        while (i < 8) {
            if (g[i] == 0) {
                var j = i
                while (j < 8 && g[j] == 0) j++
                if (j - i > bestLen && j - i >= 2) { bestStart = i; bestLen = j - i }
                i = j
            } else i++
        }
        val hex = g.map { Integer.toHexString(it) }
        if (bestStart < 0) return hex.joinToString(":")
        val left = hex.subList(0, bestStart).joinToString(":")
        val right = hex.subList(bestStart + bestLen, 8).joinToString(":")
        return "$left::$right"
    }

    /** Network number and prefix length of an IPv6 [cidr], or null when malformed. */
    fun parse6(cidr: String): Pair<java.math.BigInteger, Int>? {
        val parts = cidr.split('/')
        if (parts.size != 2) return null
        val bits = parts[1].toIntOrNull()?.takeIf { it in 1..128 } ?: return null
        val n = ipv6(parts[0]) ?: return null
        return n.and(mask6(bits)) to bits
    }

    private fun mask6(bits: Int): java.math.BigInteger = MASK128.shiftLeft(128 - bits).and(MASK128)

    fun contains6(cidr: String, ip: java.math.BigInteger): Boolean {
        val (net, bits) = parse6(cidr) ?: return false
        return ip.and(mask6(bits)) == net
    }

    /** A random address inside an IPv6 [cidr]: host bits drawn at random (the all-zero host avoided). */
    fun hostIn6(cidr: String, random: Random): String? {
        val (net, bits) = parse6(cidr) ?: return null
        val hostBits = 128 - bits
        if (hostBits == 0) return format6(net)
        var host = java.math.BigInteger.ZERO
        var left = hostBits
        while (left > 0) {
            val take = minOf(left, 30)
            host = host.shiftLeft(take).or(java.math.BigInteger.valueOf(random.nextInt(1 shl take).toLong()))
            left -= take
        }
        if (host.signum() == 0) host = java.math.BigInteger.ONE
        return format6(net.or(host))
    }

    /** [count] distinct IPv6 addresses spread over [cdn]'s [Cdn.ranges6], one per range in turn. */
    fun sample6(cdn: Cdn, count: Int, random: Random = Random.Default): List<String> {
        if (count <= 0 || cdn.ranges6.isEmpty()) return emptyList()
        val ranges = cdn.ranges6.shuffled(random)
        val out = LinkedHashSet<String>()
        var rounds = 0
        while (out.size < count && rounds < count * 2) {
            for (r in ranges) { if (out.size >= count) break; hostIn6(r, random)?.let(out::add) }
            rounds++
        }
        return out.toList()
    }

    /** [a] with [b] spread evenly through it (so a sample cut short by `enough` still tries some of [b]). Pure. */
    fun interleave(a: List<String>, b: List<String>): List<String> {
        if (b.isEmpty()) return a
        if (a.isEmpty()) return b
        val step = (a.size + b.size).toDouble() / b.size
        val out = ArrayList<String>(a.size + b.size)
        var ai = 0; var bi = 0
        for (i in 0 until a.size + b.size) {
            val wantB = bi < b.size && (ai >= a.size || i >= ((bi + 0.5) * step).toInt())
            if (wantB) out += b[bi++] else out += a[ai++]
        }
        return out
    }

    /**
     * The block adaptive narrowing samples around a clean edge [ip] of [cdn]: its /24 inside the CDN range (the range
     * itself when that is narrower than /24); for IPv6 its /112. Null for single-address entries (/31, /32), whose
     * neighbours are not known edges, and for an address outside [cdn]'s lists.
     */
    fun neighbourBlock(cdn: Cdn, ip: String): String? {
        ipv6(ip)?.let { n ->
            if (cdn.ranges6.none { contains6(it, n) }) return null
            return "${format6(n.and(mask6(112)))}/112"
        }
        val range = rangeOf(cdn, ip) ?: return null
        val bits = parse(range)?.second ?: return null
        if (bits >= 31) return null
        return if (bits >= 24) range else "${prefix24(ip)}.0/24"
    }

    /**
     * Up to [count] fresh addresses near [winners] (best first), taken round-robin from each winner's
     * [neighbourBlock]; nothing in [exclude] or [winners] is returned. Pure given [random].
     */
    fun neighbours(cdn: Cdn, winners: List<String>, count: Int, random: Random = Random.Default, exclude: Set<String> = emptySet()): List<String> {
        if (count <= 0) return emptyList()
        val blocks = winners.mapNotNull { neighbourBlock(cdn, it) }.distinct()
        if (blocks.isEmpty()) return emptyList()
        val out = LinkedHashSet<String>()
        var guard = 0
        while (out.size < count && guard < count * 8) {
            for (b in blocks) {
                if (out.size >= count) break
                val h = if (b.contains(':')) hostIn6(b, random) else hostIn(b, random)
                if (h != null && h !in exclude && h !in winners) out += h
            }
            guard++
        }
        return out.toList()
    }

    /** The range of [cdn] that holds [ip] (used to tell ranges apart), or null. */
    fun rangeOf(cdn: Cdn, ip: String): String? = cdn.ranges.firstOrNull { contains(it, ip) }

    /** A usable host inside [cidr]: network and broadcast addresses skipped, a /32 is itself. */
    fun hostIn(cidr: String, random: Random): String? {
        val (net, bits) = parse(cidr) ?: return null
        val size = 1L shl (32 - bits)
        val offset = if (size <= 2) 0L else random.nextLong(1, size - 1)
        return format(net or offset)
    }

    /**
     * [count] distinct addresses spread over [cdn]'s ranges: one per range in a shuffled order, round after
     * round, so a small sample still touches many ranges (and many /32 edges for Gcore).
     */
    fun sample(cdn: Cdn, count: Int, random: Random = Random.Default): List<String> {
        if (count <= 0) return emptyList()
        val ranges = cdn.ranges.shuffled(random)
        val out = LinkedHashSet<String>()
        var rounds = 0
        while (out.size < count && rounds < 8) {
            val before = out.size
            for (r in ranges) {
                if (out.size >= count) break
                hostIn(r, random)?.let(out::add)
            }
            rounds++
            if (out.size == before) break
        }
        return out.toList()
    }
}

/**
 * The clean-IP path for one fronted config on one network, as config revival uses it: fresh cached edges
 * first; on Cloudflare, nothing when the network proxies Cloudflare TLS by name ([SniProxyDetector], checked
 * once per network and remembered); otherwise a handshake scan of the config's CDN, cached for the network.
 */
class CdnCleanIpFinder(
    private val cache: CleanIpCache,
    private val scanner: CdnEdgeScanner = CdnEdgeScanner(),
    private val detect: (expectedCountry: String?) -> SniProxyDetector.Verdict = { SniProxyDetector.judge(SniProxyDetector.probe(it)) },
    /** IPv4 addresses of a config's domain address, looked up on the phone's own network. */
    private val resolve: (String) -> List<String> = { emptyList() }
) {
    data class Found(
        val cdn: Cdn?,
        val ips: List<String>,
        val skipped: String? = null,
        val fromCache: Boolean = false,
        /** Scanner v2: the measured edges behind [ips] (jitter, loss, colo, data flow); empty when served from cache. */
        val edges: List<CdnEdgeScanner.Edge> = emptyList()
    )

    /** The CDN a config is fronted by; an address no bundled list holds is taken as Cloudflare, the usual front. */
    fun cdnOf(profile: VlessProfile): Cdn = frontOf(profile) ?: Cdn.CLOUDFLARE

    /** The CDN a config is fronted by as far as the bundled lists show, or null when none holds it (unknown). */
    fun frontOf(profile: VlessProfile): Cdn? = CdnEdgeScanner.cdnFor(profile, resolve)

    /** Whether [network] proxies Cloudflare TLS by name: the remembered verdict, or a fresh check. */
    fun cloudflareProxied(network: String, expectedCountry: String?): Boolean =
        cache.sniProxied(network) ?: runCatching { detect(expectedCountry) }.getOrNull()
            ?.also { cache.record(network, it) }?.let { it.conclusive && it.proxied } ?: false

    suspend fun find(
        profile: VlessProfile,
        network: String,
        expectedCountry: String?,
        preferred: List<String> = emptyList(),
        speedTop: Int = 2,
        /** False when the caller already ruled on the SNI proxy ([CleanEdgePlan]): no blocking check here. */
        checkProxy: Boolean = true,
        /** The CDN when the caller already looked it up; null looks it up here (a DNS answer for a domain address). */
        knownCdn: Cdn? = null,
        /** Fresh addresses sampled when nothing fresh is cached ([CleanScanBudget]). */
        samples: Int = 48,
        /** Scanner v2 options, passed to [CdnEdgeScanner.scan]; all off by default. */
        narrow: Int = 0,
        traceTop: Int = 0,
        ipv6Samples: Int = 0,
        preferColos: Set<String> = emptySet(),
        deadlineMs: Long = 0L,
        /** Scan even when fresh edges are cached (the user asked for a new scan). */
        fresh: Boolean = false,
        onProgress: (CdnEdgeScanner.Progress) -> Unit = {}
    ): Found {
        if (!CdnEdgeScanner.fronted(profile)) return Found(null, emptyList(), "not a CDN-fronted TLS config")
        val sni = CdnEdgeScanner.tlsName(profile)!!
        val cdn = knownCdn ?: cdnOf(profile)
        if (!fresh) cache.best(network, cdn, sni).takeIf { it.isNotEmpty() }?.let { return Found(cdn, it, fromCache = true) }
        if (checkProxy && cdn == Cdn.CLOUDFLARE && cloudflareProxied(network, expectedCountry)) {
            return Found(cdn, emptyList(), "this network proxies Cloudflare TLS by name; a clean Cloudflare IP cannot help here")
        }
        val port = profile.port.takeIf { it in 1..65535 } ?: 443
        // Ranked best first, then spread over /24s so the few kept do not all fall to one blocked block.
        val host = profile.host.trim().ifBlank { sni }
        val edges = scanner.scan(cdn, sni, port, preferred, samples = samples, speedTop = speedTop, host = host, narrow = narrow,
            traceTop = traceTop, ipv6Samples = ipv6Samples, preferColos = preferColos, deadlineMs = deadlineMs, onProgress = onProgress)
        val ips = CdnRanges.diverse(edges.map { it.ip }).take(CleanIpCache.MAX_IPS)
        cache.put(network, cdn, sni, ips)
        return Found(cdn, ips, edges = edges.filter { it.ip in ips })
    }
}
