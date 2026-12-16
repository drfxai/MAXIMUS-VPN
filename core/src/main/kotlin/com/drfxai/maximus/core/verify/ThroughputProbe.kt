package com.drfxai.maximus.core.verify

import com.example.vpn.smart.BlockSignature
import com.example.vpn.smart.ThroughputVerdict
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Windows (and the JVM harness) side of Smart Connect's data check ([ThroughputVerdict]): a ~96-128 KB HTTPS download
 * through a route (an engine's local SOCKS5 port, or direct), counted byte by byte with the time of the last byte, so
 * "connected but no data" and the ~10 packet cutoff are told from a slow path. Certificates and names are verified;
 * the payload is discarded.
 */
object ThroughputProbe {
    data class Target(val host: String, val path: String, val bytes: Long, val port: Int = 443)

    /** Off Cloudflare first (Iran throttles Cloudflare; a WARP exit cannot condemn it), then Cloudflare's speed test. */
    val TARGETS = listOf(
        Target("httpbingo.org", "/bytes/98304", 98_304),
        Target("speed.cloudflare.com", "/__down?bytes=${ThroughputVerdict.PAYLOAD_BYTES}", ThroughputVerdict.PAYLOAD_BYTES.toLong()),
    )

    private val DEADLINES = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "throughput-deadline").apply { isDaemon = true } }

    /**
     * One download of [t] within [stepMs]. [dial] opens the TCP stream to host:port along the route (it throws when the
     * route refuses, which is "not reached"). A request that got nothing back and ended on a reset rather than the
     * deadline is also not reached: the reference, not the route, may be what failed.
     */
    fun read(dial: (String, Int, Int) -> Socket, t: Target, stepMs: Int, clock: () -> Long = System::currentTimeMillis): ThroughputVerdict.Read {
        val started = clock()
        val raw = try { dial(t.host, t.port, stepMs) } catch (e: Exception) {
            return ThroughputVerdict.Read.notReached("${t.host}: ${e.javaClass.simpleName}")
        }
        val expired = AtomicBoolean(false)
        val timer = DEADLINES.schedule({ expired.set(true); runCatching { raw.close() } }, stepMs.toLong(), TimeUnit.MILLISECONDS)
        var total = 0L
        var last = started
        var timedOut = false
        var status = 0
        try {
            raw.soTimeout = stepMs
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, t.host, t.port, true) as SSLSocket
            tls.sslParameters = tls.sslParameters.apply { serverNames = listOf(SNIHostName(t.host)); endpointIdentificationAlgorithm = "HTTPS" }
            tls.startHandshake()
            tls.outputStream.write(("GET ${t.path} HTTP/1.1\r\nHost: ${t.host}\r\nUser-Agent: Mozilla/5.0\r\nAccept-Encoding: identity\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            tls.outputStream.flush()
            val inp = BufferedInputStream(tls.inputStream)
            val statusLine = StringBuilder()
            var state = 0
            while (state < 4) {
                val b = inp.read()
                if (b < 0) throw IOException("closed in headers")
                if (status == 0 && b != '\r'.code && b != '\n'.code) statusLine.append(b.toChar())
                if (status == 0 && b == '\r'.code) status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: -1
                state = when {
                    b == '\r'.code && (state == 0 || state == 2) -> state + 1
                    b == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
            }
            if (status !in 200..299) return ThroughputVerdict.Read.notReached("${t.host} answered HTTP $status")
            val buf = ByteArray(16 * 1024)
            while (total < t.bytes) {
                val r = inp.read(buf)
                if (r < 0) break
                total += r
                last = clock()
            }
        } catch (e: Exception) {
            timedOut = expired.get() || e is SocketTimeoutException
        } finally {
            timer.cancel(false)
            runCatching { raw.close() }
        }
        val end = clock()
        if (total == 0L && !timedOut && status == 0) return ThroughputVerdict.Read.notReached("${t.host}: reset before any answer")
        return ThroughputVerdict.Read(reached = true, bytes = total, elapsedMs = end - started,
            quietMs = if (total >= t.bytes) 0 else end - last, complete = total >= t.bytes, note = t.host)
    }

    /** The references in turn within [budgetMs] until one passes; then [ThroughputVerdict.combine]. */
    fun check(dial: (String, Int, Int) -> Socket, budgetMs: Long = ThroughputVerdict.BUDGET_MS, targets: List<Target> = TARGETS,
              clock: () -> Long = System::currentTimeMillis): Pair<ThroughputVerdict.Verdict, ThroughputVerdict.Read?> {
        val started = clock()
        val reads = mutableListOf<ThroughputVerdict.Read>()
        for (t in targets) {
            val left = budgetMs - (clock() - started)
            if (reads.isNotEmpty() && left < 3_000) break
            val r = read(dial, t, minOf(ThroughputVerdict.STEP_MS.toLong(), left).toInt().coerceAtLeast(1_000), clock)
            reads += r
            if (ThroughputVerdict.judge(r) == ThroughputVerdict.Verdict.PASSED) break
        }
        return ThroughputVerdict.combine(reads)
    }

    /** Through a local SOCKS5 port (the engine resolves the name). */
    fun socks(port: Int, user: String?, pass: String?): (String, Int, Int) -> Socket = { host, p, timeout ->
        Socks5.connect(port, host, p, user, pass, timeout)
    }

    /** Straight out (no proxy), for the harness and the direct comparison. */
    val direct: (String, Int, Int) -> Socket = { host, p, timeout -> Socket().apply { connect(InetSocketAddress(host, p), timeout) } }

    /** The bundled Iranian ISP ranges (core resources iran/operators.txt, the Android asset's one copy). */
    val operatorTable: BlockSignature.OperatorTable by lazy {
        ThroughputProbe::class.java.classLoader?.getResourceAsStream("iran/operators.txt")?.bufferedReader()?.use {
            BlockSignature.OperatorTable.parse(it.readText())
        } ?: BlockSignature.OperatorTable.EMPTY
    }

    /** The ISP of this machine's public address (Cloudflare's trace, straight out), or [BlockSignature.Operator.OTHER]. */
    fun operator(timeoutMs: Int = 4_000): BlockSignature.Operator = runCatching {
        val c = java.net.URI("https://www.cloudflare.com/cdn-cgi/trace").toURL().openConnection() as javax.net.ssl.HttpsURLConnection
        c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs; c.instanceFollowRedirects = false
        try {
            if (c.responseCode != 200) BlockSignature.Operator.OTHER
            else BlockSignature.traceAddress(c.inputStream.use { String(it.readNBytes(4096)) })
                ?.let { operatorTable.lookup(it) } ?: BlockSignature.Operator.OTHER
        } finally { c.disconnect() }
    }.getOrDefault(BlockSignature.Operator.OTHER)

    /** CLI harness: `java -cp maximus-core.jar com.drfxai.maximus.core.verify.ThroughputProbe [socksPort]`. */
    @JvmStatic
    fun main(args: Array<String>) {
        val port = args.getOrNull(0)?.toIntOrNull()
        val dial = if (port != null) socks(port, args.getOrNull(1), args.getOrNull(2)) else direct
        val began = System.currentTimeMillis()
        val (v, r) = check(dial)
        println("route=${if (port != null) "socks:$port" else "direct"} verdict=${v.key} bytes=${r?.bytes ?: 0} " +
            "elapsedMs=${r?.elapsedMs ?: 0} quietMs=${r?.quietMs ?: 0} ref=${r?.note ?: "-"} totalMs=${System.currentTimeMillis() - began}")
        println("detail=" + ThroughputVerdict.describe(v, r))
        if (args.contains("--operator") || port == null) println("operator=" + operator().key)
    }
}
