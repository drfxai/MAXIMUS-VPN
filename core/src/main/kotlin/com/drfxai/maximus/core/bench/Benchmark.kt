package com.drfxai.maximus.core.bench

import com.drfxai.maximus.core.quality.QualitySample
import com.drfxai.maximus.core.quality.QualityScore
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs

/**
 * Benchmark and Top 10 for the desktop (the Android BenchmarkScreen / Top10Screen). Every figure is measured through
 * the personal config's own tunnel with real HTTPS requests (RealPathProber): nothing is estimated, and a figure that
 * was not measured is null and shown as such. Pure, so the aggregation and the rankings are unit tested.
 */
object Benchmark {
    /**
     * The Android precision modes. [rounds] real-path runs per config; [speedBytes] bytes downloaded in each run
     * (0: no throughput sample); [threads] configs tested at the same time.
     */
    enum class Mode(val rounds: Int, val speedBytes: Int, val threads: Int) {
        QUICK(1, 0, 8),
        BALANCED(1, 1_000_000, 6),
        DEEP(3, 2_000_000, 4);

        /** Data one config can use in this mode: the speed samples plus about 60 KB of pages per run. */
        val bytesPerConfig: Long get() = rounds * (speedBytes.toLong() + 60_000L)
    }

    /** One config's benchmark: the [samples] of every run and what they add up to. */
    @Serializable
    data class Result(
        val nodeId: String,
        val mode: Mode,
        val testedAtMs: Long,
        val samples: List<QualitySample>,
        val error: String? = null,
    ) {
        val runs: Int get() = samples.size
        val passed: Int get() = samples.count { it.ok }
        val ok: Boolean get() = passed > 0
        /** Share of runs that passed the real-path check, 0..1. */
        val successRate: Double get() = if (runs == 0) 0.0 else passed.toDouble() / runs
        val latencyMs: Long? get() = median(samples.filter { it.ok }.mapNotNull { it.latencyMs })
        val pageLoadMs: Long? get() = median(samples.filter { it.ok }.mapNotNull { it.pageLoadMs })
        val bytesPerSecond: Long? get() = median(samples.filter { it.ok }.mapNotNull { it.bytesPerSecond })
        /** Mean difference between consecutive latencies (RFC 3550 style); null with fewer than two passing runs. */
        val jitterMs: Long? get() {
            val l = samples.filter { it.ok }.mapNotNull { it.latencyMs }
            if (l.size < 2) return null
            return l.zipWithNext { a, b -> abs(a - b) }.average().toLong()
        }
        /** Stability 0..100: success rate, less a penalty for jitter relative to latency. Null with one run only. */
        val stability: Int? get() {
            if (runs < 2) return null
            val lat = latencyMs
            val j = jitterMs
            val spread = if (lat != null && j != null && lat > 0) (j.toDouble() / lat).coerceIn(0.0, 1.0) else 0.0
            return (successRate * 100 * (1 - 0.5 * spread)).toInt().coerceIn(0, 100)
        }
        /** The quality score of the median run (0 when no run passed). */
        val score: Int get() = if (!ok) 0 else QualityScore.score(QualitySample(true, pageLoadMs, bytesPerSecond, latencyMs)).let {
            if (runs > 1) (it * successRate).toInt().coerceAtLeast(1) else it
        }
    }

    fun <T : Comparable<T>> median(v: List<T>): T? = v.sorted().let { if (it.isEmpty()) null else it[(it.size - 1) / 2] }

    /** The Top 10 categories the desktop can measure (the Android ones without packet loss and gaming, which it cannot). */
    enum class Category { OVERALL, FASTEST, LOWEST_PING, MOST_STABLE }

    /** The best [limit] configs for [category]: passing results only, each config once (its newest result). */
    fun top(results: Collection<Result>, category: Category, limit: Int = 10): List<Result> {
        val newest = results.groupBy { it.nodeId }.mapValues { (_, l) -> l.maxBy { it.testedAtMs } }.values.filter { it.ok }
        val sorted = when (category) {
            Category.OVERALL -> newest.sortedWith(compareByDescending<Result> { it.score }.thenBy { it.latencyMs ?: Long.MAX_VALUE })
            Category.FASTEST -> newest.filter { it.bytesPerSecond != null }.sortedWith(compareByDescending<Result> { it.bytesPerSecond }.thenByDescending { it.score })
            Category.LOWEST_PING -> newest.filter { it.latencyMs != null }.sortedBy { it.latencyMs }
            Category.MOST_STABLE -> newest.filter { it.stability != null }.sortedWith(compareByDescending<Result> { it.stability }.thenBy { it.jitterMs ?: Long.MAX_VALUE })
        }
        return sorted.take(limit)
    }

    /** "1.2 MB/s" / "640 KB/s", locale-independent digits. */
    fun speed(bytesPerSecond: Long): String =
        if (bytesPerSecond >= 1_000_000) String.format(java.util.Locale.US, "%.1f MB/s", bytesPerSecond / 1_000_000.0)
        else String.format(java.util.Locale.US, "%.0f KB/s", bytesPerSecond / 1_000.0)

    /** "~12 MB" for the estimated data of a run (decimal units). */
    fun data(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(java.util.Locale.US, "%.0f MB", bytes / 1e6)
        else -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1e3)
    }

    // --- Storage: the newest result per config (results.json in the user folder; ids and figures only, no links) ---
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class Store(val results: List<Result> = emptyList())

    fun encode(results: Collection<Result>): String = json.encodeToString(Store.serializer(), Store(results.toList()))
    fun decode(text: String): List<Result> = runCatching { json.decodeFromString(Store.serializer(), text).results }.getOrDefault(emptyList())

    /** Keeps the newest result per config that still exists. */
    fun prune(results: Collection<Result>, nodeIds: Set<String>): Map<String, Result> =
        results.filter { it.nodeId in nodeIds }.groupBy { it.nodeId }.mapValues { (_, l) -> l.maxBy { it.testedAtMs } }
}
