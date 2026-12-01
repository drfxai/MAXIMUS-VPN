package com.drfxai.maximus.core.quality

import com.drfxai.maximus.core.verify.MiniHttps
import com.drfxai.maximus.core.verify.Socks5
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/** Where a probe's connections go: a local SOCKS5/mixed port, or the system route (through the TUN when it is up). */
sealed class Via {
    data class Socks(val port: Int, val username: String? = null, val password: String? = null) : Via()
    data object System : Via()
}

/** Why a real-path probe failed: the host, and a short reason for the log (no addresses, no personal data). */
data class PreflightFailure(val host: String, val reason: String) {
    override fun toString() = "$host ($reason)"
}

/**
 * Runs [RealPath] checks for real: HTTPS through [via], timed. Network I/O; the scoring is in [QualityScore].
 *
 * Through the system route (TUN mode) a probe behaves like a freshly started app: it resolves the name again (no
 * cached answer), refuses a private answer (a filtered network's DNS poisoning, e.g. a block-page address cached from
 * before the tunnel came up, which the tunnel sends direct as a LAN address), and when the name has IPv6 addresses it
 * loads the page over IPv6 too, because browsers try IPv6 first. Each probe gets a few attempts within its budget, so a
 * tunnel whose routes and DNS are still settling is not reported as broken after 3 seconds.
 */
class RealPathProber(
    private val clock: () -> Long = System::currentTimeMillis,
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    /** One HTTPS GET; [address] is null through SOCKS (the proxy resolves the name). */
    private val fetch: (via: Via, host: String, path: String, address: InetAddress?, timeoutMs: Int) -> Unit = ::realFetch,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** Called once when a private answer is seen, before the retry (TUN mode: flush the Windows DNS cache). */
    private val onStaleDns: () -> Unit = {},
) {
    companion object {
        const val ATTEMPTS = 3
        const val BACKOFF_MS = 1500L
        /** Reason for a private DNS answer (a filtered network's DNS, or an answer cached from before the tunnel). */
        const val STALE = "private DNS answer (stale or filtered DNS)"

        fun realFetch(via: Via, host: String, path: String, address: InetAddress?, timeoutMs: Int) {
            val raw: Socket? = when (via) {
                is Via.Socks -> Socks5.connect(via.port, host, 443, via.username, via.password, timeoutMs)
                Via.System -> Socket().also { s ->
                    try { s.connect(InetSocketAddress(requireNotNull(address), 443), timeoutMs) } catch (e: Exception) { runCatching { s.close() }; throw e }
                }
            }
            MiniHttps.get(raw, host, path, timeoutMs)
        }

        /** True for answers no public web host has: private, loopback, link-local, CGNAT, unspecified, ULA. */
        fun isBogus(a: InetAddress): Boolean {
            if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress) return true
            val b = a.address
            if (a is Inet4Address) {
                val o0 = b[0].toInt() and 0xff; val o1 = b[1].toInt() and 0xff
                return o0 == 0 || (o0 == 100 && o1 in 64..127) || o0 >= 224
            }
            if (a is Inet6Address) return (b[0].toInt() and 0xfe) == 0xfc
            return false
        }

        fun reason(t: Throwable): String {
            val m = (t.message ?: "").lowercase()
            return when {
                t is java.net.SocketTimeoutException || "timed out" in m -> "timeout"
                t is java.net.UnknownHostException -> "name not resolved"
                "reset" in m || "refused" in m -> "connection reset"
                t is javax.net.ssl.SSLException -> "TLS failed"
                m.startsWith("http:") -> "HTTP " + (t.message ?: "").substringAfter("HTTP/").substringAfter(' ').take(3)
                else -> t.javaClass.simpleName.ifEmpty { "error" }
            }
        }
    }

    /** Every preflight probe must load; returns null on success or the failing host (see [preflightDetailed]). */
    fun preflight(via: Via, timeoutMs: Int = 12_000): String? = preflightDetailed(via, timeoutMs)?.host

    /** Every preflight probe must load; returns null on success or the first failure with its reason. */
    fun preflightDetailed(via: Via, timeoutMs: Int = 12_000, attempts: Int = ATTEMPTS): PreflightFailure? {
        for (p in RealPath.PREFLIGHT) probe(via, p.host, p.path, timeoutMs, attempts)?.let { return it }
        return null
    }

    private fun probe(via: Via, host: String, path: String, timeoutMs: Int, attempts: Int): PreflightFailure? {
        var last: PreflightFailure? = null
        var flushed = false
        for (i in 0 until attempts.coerceAtLeast(1)) {
            if (i > 0) sleep(BACKOFF_MS)
            last = once(via, host, path, timeoutMs) ?: return null
            if (last.reason == STALE && !flushed) { flushed = true; runCatching(onStaleDns) }
        }
        return last
    }

    private fun once(via: Via, host: String, path: String, timeoutMs: Int): PreflightFailure? {
        if (via is Via.Socks) return runCatching { fetch(via, host, path, null, timeoutMs) }.exceptionOrNull()?.let { PreflightFailure(host, reason(it)) }
        val all = runCatching { resolve(host) }.getOrElse { return PreflightFailure(host, reason(it)) }
        if (all.isEmpty()) return PreflightFailure(host, "name not resolved")
        if (all.any(::isBogus)) return PreflightFailure(host, STALE)
        // The address family a browser picks first must work: IPv6 when the name has one, then IPv4.
        val v6 = all.firstOrNull { it is Inet6Address }
        val v4 = all.firstOrNull { it is Inet4Address }
        for (a in listOfNotNull(v6, v4)) {
            runCatching { fetch(via, host, path, a, timeoutMs) }.exceptionOrNull()?.let {
                return PreflightFailure(host, (if (a is Inet6Address) "IPv6 " else "") + reason(it))
            }
        }
        return null
    }

    /** Preflight + page load + a throughput sample. */
    fun quality(via: Via, timeoutMs: Int = 12_000, speedBytes: Int = RealPath.SPEED_BYTES): QualitySample {
        val t0 = clock()
        preflightDetailed(via, timeoutMs, attempts = 1)?.let { return QualitySample(false, failedProbe = it.host) }
        val latency = clock() - t0
        val p0 = clock()
        val pageOk = runCatching { MiniHttps.get(socket(via, RealPath.PAGE.host, timeoutMs), RealPath.PAGE.host, RealPath.PAGE.path, timeoutMs) }.isSuccess
        val load = if (pageOk) (clock() - p0) + latency else null
        // No throughput sample was asked for (the Benchmark's Quick mode).
        if (speedBytes <= 0) return QualitySample(ok = true, pageLoadMs = load, bytesPerSecond = null, latencyMs = latency / RealPath.PREFLIGHT.size)
        val s0 = clock()
        val bytes = runCatching { MiniHttps.download(socket(via, RealPath.SPEED_HOST, timeoutMs), RealPath.SPEED_HOST, RealPath.speedPath(speedBytes), timeoutMs, speedBytes.toLong()) }.getOrNull()
        val dt = (clock() - s0).coerceAtLeast(1)
        val bps = bytes?.takeIf { it > 0 }?.let { it * 1000 / dt }
        return QualitySample(ok = true, pageLoadMs = load, bytesPerSecond = bps, latencyMs = latency / RealPath.PREFLIGHT.size)
    }

    private fun socket(via: Via, host: String, timeoutMs: Int): Socket? = when (via) {
        is Via.Socks -> Socks5.connect(via.port, host, 443, via.username, via.password, timeoutMs)
        Via.System -> null
    }
}
