package com.drfxai.maximus.core.verify

import kotlinx.serialization.Serializable
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** What a verified connection reports: the exit address and country as Cloudflare's trace saw them. */
@Serializable
data class ExitInfo(val ip: String, val country: String?, val colo: String?, val latencyMs: Long, val via: String)

/** Parses https://<cloudflare host>/cdn-cgi/trace ("key=value" lines). */
object TraceParser {
    fun parse(body: String): ExitInfo? {
        val map = body.lineSequence().mapNotNull { l -> l.indexOf('=').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() } }.toMap()
        val ip = map["ip"]?.takeIf { it.isNotEmpty() && it.length <= 45 && it.all { c -> c.isLetterOrDigit() || c == '.' || c == ':' } } ?: return null
        return ExitInfo(ip, map["loc"]?.takeIf { it.matches(Regex("^[A-Z]{2}$")) }, map["colo"]?.takeIf { it.length <= 8 }, 0, "")
    }
}

/** A minimal SOCKS5 client (RFC 1928, username/password RFC 1929); the remote name is resolved by the proxy. */
object Socks5 {
    fun connect(proxyPort: Int, host: String, port: Int, username: String?, password: String?, timeoutMs: Int, proxyHost: String = "127.0.0.1"): Socket {
        val s = Socket()
        try {
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
            val out = s.getOutputStream(); val inp = s.getInputStream()
            val auth = username != null && password != null
            out.write(if (auth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0)); out.flush()
            val greet = readN(inp, 2)
            if (greet[0].toInt() != 5) throw IOException("SOCKS: not a SOCKS5 proxy")
            when (greet[1].toInt() and 0xff) {
                0 -> Unit
                2 -> {
                    if (!auth) throw IOException("SOCKS: proxy wants a password")
                    val u = username.toByteArray(); val p = password.toByteArray()
                    require(u.size in 1..255 && p.size in 1..255)
                    out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p); out.flush()
                    val r = readN(inp, 2)
                    if (r[1].toInt() != 0) throw IOException("SOCKS: authentication refused")
                }
                else -> throw IOException("SOCKS: no acceptable authentication method")
            }
            val h = host.toByteArray()
            require(h.size in 1..255)
            out.write(byteArrayOf(5, 1, 0, 3, h.size.toByte()) + h + byteArrayOf((port shr 8).toByte(), port.toByte())); out.flush()
            val head = readN(inp, 4)
            if (head[1].toInt() != 0) throw IOException("SOCKS: connect failed (reply ${head[1].toInt() and 0xff})")
            when (head[3].toInt()) {
                1 -> readN(inp, 4 + 2)
                4 -> readN(inp, 16 + 2)
                3 -> readN(inp, (readN(inp, 1)[0].toInt() and 0xff) + 2)
                else -> throw IOException("SOCKS: bad reply")
            }
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    internal fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = inp.read(b, off, n - off); if (r < 0) throw IOException("SOCKS: connection closed"); off += r }
        return b
    }
}

/** HTTPS GET over an already-connected socket (through SOCKS) or directly; HTTP/1.1, small bodies only. */
object MiniHttps {
    const val MAX_BODY = 64 * 1024

    fun get(raw: Socket?, host: String, path: String, timeoutMs: Int, port: Int = 443): String =
        request(raw, host, host, path, timeoutMs, port, MAX_BODY)

    /**
     * GET [path] over TLS to [sniHost] (certificate checked for it) with HTTP Host [hostHeader] — the same name for a
     * normal request, a different one for a fronted request (LML's Google route: SNI www.google.com, Host
     * t-me.translate.goog). Reads at most [maxBody] bytes; 2xx only.
     */
    fun request(raw: Socket?, sniHost: String, hostHeader: String, path: String, timeoutMs: Int, port: Int = 443, maxBody: Int = MAX_BODY): String {
        val host = sniHost
        val tls: SSLSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory).let { f ->
            if (raw != null) f.createSocket(raw, host, port, true) as SSLSocket
            else (f.createSocket() as SSLSocket).also { it.connect(InetSocketAddress(host, port), timeoutMs) }
        }
        tls.use { s ->
            s.soTimeout = timeoutMs
            s.sslParameters = s.sslParameters.apply {
                if (!host.first().isDigit() && ':' !in host) serverNames = listOf(SNIHostName(host))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            s.startHandshake()
            val req = "GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUser-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) MAXIMUS-VPN-desktop\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
            s.outputStream.write(req.toByteArray()); s.outputStream.flush()
            val inp = BufferedInputStream(s.inputStream)
            val all = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (true) { val r = inp.read(buf); if (r < 0) break; all.write(buf, 0, r); if (all.size() > maxBody) break }
            val text = all.toString(Charsets.UTF_8)
            val status = text.substringBefore("\r\n")
            if (!status.matches(Regex("^HTTP/1\\.[01] 2\\d\\d.*"))) throw IOException("HTTP: ${status.take(60)}")
            val headers = text.substringBefore("\r\n\r\n").lowercase()
            val body = text.substringAfter("\r\n\r\n", "")
            return if (headers.contains("transfer-encoding: chunked")) dechunk(body) else body
        }
    }

    /** Downloads [path] and counts the body bytes (for throughput); returns bytes read, stops at [maxBytes]. */
    fun download(raw: Socket?, host: String, path: String, timeoutMs: Int, maxBytes: Long, port: Int = 443): Long {
        val tls: SSLSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory).let { f ->
            if (raw != null) f.createSocket(raw, host, port, true) as SSLSocket
            else (f.createSocket() as SSLSocket).also { it.connect(InetSocketAddress(host, port), timeoutMs) }
        }
        tls.use { s ->
            s.soTimeout = timeoutMs
            s.sslParameters = s.sslParameters.apply { serverNames = listOf(SNIHostName(host)); endpointIdentificationAlgorithm = "HTTPS" }
            s.startHandshake()
            s.outputStream.write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: MAXIMUS-VPN-desktop\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n".toByteArray())
            s.outputStream.flush()
            val inp = BufferedInputStream(s.inputStream)
            // Skip the header block.
            var state = 0
            while (state < 4) { val b = inp.read(); if (b < 0) throw IOException("closed in headers"); state = when { b == '\r'.code && (state == 0 || state == 2) -> state + 1; b == '\n'.code && (state == 1 || state == 3) -> state + 1; else -> 0 } }
            var total = 0L
            val buf = ByteArray(32 * 1024)
            while (total < maxBytes) { val r = inp.read(buf); if (r < 0) break; total += r }
            return total
        }
    }

    fun dechunk(body: String): String {
        val out = StringBuilder(); var rest = body
        while (true) {
            val line = rest.substringBefore("\r\n"); val size = line.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (size == 0) break
            rest = rest.substringAfter("\r\n")
            if (rest.length < size) { out.append(rest); break }
            out.append(rest, 0, size); rest = rest.substring(size).removePrefix("\r\n")
        }
        return out.toString()
    }
}

/**
 * Verified traffic = a real HTTPS fetch of Cloudflare's trace that returns an exit address. A port that only
 * accepts connections, or a TLS handshake alone, does not count (the V1.0.5 device test lesson).
 */
class TrafficVerifier(
    private val targets: List<Pair<String, String>> = DEFAULT_TARGETS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        val DEFAULT_TARGETS = listOf(
            "www.cloudflare.com" to "/cdn-cgi/trace",
            "one.one.one.one" to "/cdn-cgi/trace",
            "cloudflare-dns.com" to "/cdn-cgi/trace",
        )
    }

    /** Through an engine's local SOCKS5 port. */
    fun viaSocks(port: Int, username: String?, password: String?, timeoutMs: Int = 15_000): Result<ExitInfo> =
        attempt("socks") { host, path -> MiniHttps.get(Socks5.connect(port, host, 443, username, password, timeoutMs), host, path, timeoutMs) }

    /** Through the system route (after the TUN is up, this goes through the tunnel). */
    fun direct(timeoutMs: Int = 15_000): Result<ExitInfo> = attempt("system") { host, path -> MiniHttps.get(null, host, path, timeoutMs) }

    fun attempt(via: String, fetch: (String, String) -> String): Result<ExitInfo> {
        var last: Throwable? = null
        for ((host, path) in targets) {
            val start = clock()
            try {
                val info = TraceParser.parse(fetch(host, path)) ?: throw IOException("trace without an address from $host")
                return Result.success(info.copy(latencyMs = clock() - start, via = via))
            } catch (e: Exception) { last = e }
        }
        return Result.failure(last ?: IOException("no verification target"))
    }
}

/**
 * cf=N detection: TLS handshakes with Cloudflare edges straight from the local network (no tunnel). cf=0 (none
 * reached) is the filtered-network condition under which every direct-Cloudflare engine failed in the device tests.
 */
class CloudflareProbe(
    private val edges: List<Pair<String, String>> = DEFAULT_EDGES,
    private val handshake: (ip: String, sni: String, timeoutMs: Int) -> Boolean = ::tlsHandshake,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 6000
        const val DEFAULT_ATTEMPTS = 2
        val DEFAULT_EDGES = listOf("1.1.1.1" to "one.one.one.one", "104.16.132.229" to "www.cloudflare.com", "162.159.36.1" to "cloudflare-dns.com")

        fun tlsHandshake(ip: String, sni: String, timeoutMs: Int): Boolean = runCatching {
            val f = SSLSocketFactory.getDefault() as SSLSocketFactory
            (f.createSocket() as SSLSocket).use { s ->
                s.connect(InetSocketAddress(ip, 443), timeoutMs)
                s.soTimeout = timeoutMs
                s.sslParameters = s.sslParameters.apply { serverNames = listOf(SNIHostName(sni)) }
                s.startHandshake()
                true
            }
        }.getOrDefault(false)
    }

    /**
     * One edge counts as reached when any of [attempts] handshakes completes within [timeoutMs]. The edges are probed in
     * parallel, so the whole probe takes about attempts × timeout at most. 2026-12-03 test on a lossy mobile Wi-Fi link:
     * the helper reported cf=1/3 on every run while direct curl reached Cloudflare 3/3; one try with 4 s for TCP + TLS
     * leaves about a second after a single lost SYN (Windows retransmits it after ~3 s), so a slow link read as filtered.
     */
    fun probe(timeoutMs: Int = DEFAULT_TIMEOUT_MS, attempts: Int = DEFAULT_ATTEMPTS): com.drfxai.maximus.core.engine.CloudflareState {
        val tries = attempts.coerceAtLeast(1)
        val results = java.util.concurrent.atomic.AtomicIntegerArray(edges.size)
        val workers = edges.mapIndexed { i, (ip, sni) ->
            Thread({
                for (n in 1..tries) {
                    if (runCatching { handshake(ip, sni, timeoutMs) }.getOrDefault(false)) { results.set(i, 1); break }
                }
            }, "cf-probe-$i").apply { isDaemon = true; start() }
        }
        val deadline = System.currentTimeMillis() + tries.toLong() * timeoutMs * 2 + 1_000
        workers.forEach { it.join((deadline - System.currentTimeMillis()).coerceAtLeast(1)) }
        val reached = (0 until edges.size).count { results.get(it) == 1 }
        return com.drfxai.maximus.core.engine.CloudflareState(reached = reached, probed = edges.size)
    }
}
