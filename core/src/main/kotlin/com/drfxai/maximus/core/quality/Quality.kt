package com.drfxai.maximus.core.quality

import kotlinx.serialization.Serializable

/**
 * Real-path checks and connection quality. A path counts as working only when real HTTPS pages load through it
 * (not a ping, not a TCP connect): YouTube's generate_204 (the service users most often need, and one that many
 * filtered paths silently break) plus a second, independent host. Quality ranks candidates by page-load time and
 * measured throughput, with latency only as a tie-breaker.
 */
object RealPath {
    data class Probe(val host: String, val path: String, val expect: Set<Int>)

    /** Both must answer before the app says Connected. */
    val PREFLIGHT = listOf(
        Probe("www.youtube.com", "/generate_204", setOf(204)),
        Probe("www.gstatic.com", "/generate_204", setOf(204)),
    )

    /** A page of real size for the load-time part of the quality score. */
    val PAGE = Probe("www.google.com", "/", setOf(200, 301, 302))

    /** Throughput sample: Cloudflare's speed test endpoint, a fixed number of bytes. */
    const val SPEED_HOST = "speed.cloudflare.com"
    fun speedPath(bytes: Int) = "/__down?bytes=$bytes"
    const val SPEED_BYTES = 1_000_000
}

@Serializable
data class QualitySample(
    val ok: Boolean,
    /** generate_204 + page fetch, ms (null when it failed). */
    val pageLoadMs: Long? = null,
    /** Bytes per second over the speed sample (null when not measured or failed). */
    val bytesPerSecond: Long? = null,
    val latencyMs: Long? = null,
    val failedProbe: String? = null,
)

object QualityScore {
    /**
     * 0..100, higher is better; 0 for a path that failed the real-path check. Throughput weighs most (what users
     * feel on video), page load next; a path at >= 2 MB/s and <= 600 ms page load scores close to 100.
     */
    fun score(s: QualitySample): Int {
        if (!s.ok) return 0
        val load = s.pageLoadMs ?: return 1
        val loadPart = when {
            load <= 600 -> 40.0
            load >= 8000 -> 2.0
            else -> 40.0 * (1.0 - (load - 600).toDouble() / (8000 - 600)) + 2.0
        }
        val bps = s.bytesPerSecond
        val speedPart = if (bps == null) 15.0 else (55.0 * kotlin.math.min(1.0, kotlin.math.log10(1.0 + bps / 10_000.0) / kotlin.math.log10(1.0 + 2_000_000 / 10_000.0)))
        val lat = s.latencyMs
        val latPart = if (lat == null) 2.5 else (5.0 * (1.0 - kotlin.math.min(1.0, lat / 1500.0)))
        return (loadPart + speedPart + latPart).toInt().coerceIn(1, 100)
    }

    /** Candidates by score (best first), then by latency; failed ones last. */
    fun <T> rank(items: List<Pair<T, QualitySample>>): List<Pair<T, QualitySample>> =
        items.sortedWith(compareByDescending<Pair<T, QualitySample>> { score(it.second) }.thenBy { it.second.latencyMs ?: Long.MAX_VALUE })

    /** The best working candidate, or null when none passed the real-path check. */
    fun <T> best(items: List<Pair<T, QualitySample>>): T? = rank(items).firstOrNull { it.second.ok }?.first
}
