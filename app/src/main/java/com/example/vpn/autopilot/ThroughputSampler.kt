package com.example.vpn.autopilot

/**
 * Sampled throughput of the running path (MAXIMUS Autopilot, P0 items 3 and 7). Pure; not thread-safe (one per session).
 *
 * The scorer used to rank paths by a generate_204 round trip alone. This keeps a real throughput reading from the
 * session's own byte counters: every [observe] gives the received byte total at a moment; a window in which at least
 * [BUSY_BYTES] arrived counts as a sample (an idle tunnel says nothing about capacity). The path's baseline is the
 * best of its first busy samples ([BASELINE_SAMPLES]), so a later sample under half of it is the "throughput dropped"
 * early trigger. [best] is what is fed to the per-network profile ([com.example.vpn.netaware.NetworkProfileBook.recordThroughput]).
 */
class ThroughputSampler(private val windowMs: Long = WINDOW_MS) {
    private var windowStartAt = -1L
    private var windowStartBytes = 0L
    private val samples = ArrayList<Long>()
    private var lowStreak = 0

    /** The latest busy sample in kbit/s, or null before one. */
    var latestKbps: Long? = null
        private set

    /** Best sample of the first [BASELINE_SAMPLES] busy windows (the path's baseline), or null before one. */
    val baselineKbps: Long? get() = samples.take(BASELINE_SAMPLES).maxOrNull()

    /** The best sample seen on this path, or null. */
    val best: Long? get() = samples.maxOrNull()

    val sampleCount: Int get() = samples.size

    /**
     * [rxBytesTotal] received in all at [now]. Returns the new sample in kbit/s when a busy window closed, else null.
     */
    fun observe(now: Long, rxBytesTotal: Long): Long? {
        if (windowStartAt < 0 || rxBytesTotal < windowStartBytes) {
            windowStartAt = now
            windowStartBytes = rxBytesTotal
            return null
        }
        val span = now - windowStartAt
        if (span < windowMs) return null
        val bytes = rxBytesTotal - windowStartBytes
        windowStartAt = now
        windowStartBytes = rxBytesTotal
        if (bytes < BUSY_BYTES || span <= 0) return null
        val kbps = bytes * 8 / span // bytes·8 / ms = kbit/s
        samples += kbps
        if (samples.size > MAX_SAMPLES) samples.removeAt(BASELINE_SAMPLES) // keep the baseline window
        latestKbps = kbps
        val base = baselineKbps
        lowStreak = if (base != null && samples.size > BASELINE_SAMPLES && kbps < base * (1 - RotationPolicy.THROUGHPUT_DROP)) lowStreak + 1 else 0
        return kbps
    }

    /**
     * The throughput reading the early trigger should use: the latest sample once [LOW_STREAK] busy windows in a row
     * stayed under half the baseline (one slow window is noise), else null.
     */
    fun droppedKbps(): Long? = latestKbps.takeIf { lowStreak >= LOW_STREAK }

    companion object {
        const val WINDOW_MS = 5_000L
        /** A window carrying less than this says nothing about capacity. */
        const val BUSY_BYTES = 96L * 1024
        const val BASELINE_SAMPLES = 3
        const val MAX_SAMPLES = 60
        const val LOW_STREAK = 2
        /** Baselines under this are too small to judge a drop against. */
        const val MIN_BASELINE_KBPS = 64L
    }
}
