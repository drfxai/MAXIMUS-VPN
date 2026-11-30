package com.drfxai.maximus.core.quality

import com.drfxai.maximus.core.verify.MiniHttps
import com.drfxai.maximus.core.verify.Socks5
import java.net.Socket

/** Where a probe's connections go: a local SOCKS5/mixed port, or the system route (through the TUN when it is up). */
sealed class Via {
    data class Socks(val port: Int, val username: String? = null, val password: String? = null) : Via()
    data object System : Via()
}

/** Runs [RealPath] checks for real: HTTPS through [via], timed. Network I/O; the scoring is in [QualityScore]. */
class RealPathProber(private val clock: () -> Long = System::currentTimeMillis) {
    private fun socket(via: Via, host: String, timeoutMs: Int): Socket? = when (via) {
        is Via.Socks -> Socks5.connect(via.port, host, 443, via.username, via.password, timeoutMs)
        Via.System -> null
    }

    /** Every preflight probe must load; returns null on success or the failing host. */
    fun preflight(via: Via, timeoutMs: Int = 12_000): String? {
        for (p in RealPath.PREFLIGHT) {
            val ok = runCatching { MiniHttps.get(socket(via, p.host, timeoutMs), p.host, p.path, timeoutMs) }.isSuccess
            if (!ok) return p.host
        }
        return null
    }

    /** Preflight + page load + a throughput sample. */
    fun quality(via: Via, timeoutMs: Int = 12_000, speedBytes: Int = RealPath.SPEED_BYTES): QualitySample {
        val t0 = clock()
        preflight(via, timeoutMs)?.let { return QualitySample(false, failedProbe = it) }
        val latency = clock() - t0
        val p0 = clock()
        val pageOk = runCatching { MiniHttps.get(socket(via, RealPath.PAGE.host, timeoutMs), RealPath.PAGE.host, RealPath.PAGE.path, timeoutMs) }.isSuccess
        val load = if (pageOk) (clock() - p0) + latency else null
        val s0 = clock()
        val bytes = runCatching { MiniHttps.download(socket(via, RealPath.SPEED_HOST, timeoutMs), RealPath.SPEED_HOST, RealPath.speedPath(speedBytes), timeoutMs, speedBytes.toLong()) }.getOrNull()
        val dt = (clock() - s0).coerceAtLeast(1)
        val bps = bytes?.takeIf { it > 0 }?.let { it * 1000 / dt }
        return QualitySample(ok = true, pageLoadMs = load, bytesPerSecond = bps, latencyMs = latency / RealPath.PREFLIGHT.size)
    }
}
