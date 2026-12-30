package com.example.vpn.autopilot

/**
 * The quality floor (issue #463, P0 item 1). Pure.
 *
 * Build 222 on Mokhaberat Wi-Fi: VIP XHTTP Fast and VIP Reality Fast passed their small request, then moved 7 KB/s and
 * 6 KB/s while a 64 KB upload failed both times, and the session stayed "healthy" for minutes. A connection is only
 * healthy when real bulk traffic clears the floor:
 *
 * - a download measured below [FLOOR_BYTES_PER_SECOND] (50 KB/s) is [Verdict.DEGRADED];
 * - a 64 KB upload ([UPLOAD_PROBE_BYTES]) that did not go through is [Verdict.DEGRADED];
 * - nothing measured (the reference did not answer, its name did not resolve) is [Verdict.UNKNOWN], never healthy:
 *   the caller measures again on another reference instead of keeping the path on faith;
 * - only a download at or above the floor with no failed 64 KB upload is [Verdict.HEALTHY].
 *
 * A small probe (generate_204 and the like) never proves quality: [Proof.isBulk] needs at least [MIN_BULK_BYTES] of
 * body moved, and a "verification" that moved nothing is never logged as one ([Proof.describe]).
 */
object QualityFloor {
    /** 50 KB/s, the app's floor (the same value as [com.example.vpn.smart.QualityMonitor.MIN_BYTES_PER_SECOND]). */
    const val FLOOR_BYTES_PER_SECOND = 50L * 1024

    /** The upload size that must go through. */
    const val UPLOAD_PROBE_BYTES = 64 * 1024

    /** Body bytes a check must move before it counts as a bulk transfer (a 204 or a 1 KB page never does). */
    const val MIN_BULK_BYTES = 32L * 1024

    /** From the first confirmed degradation to a replacement search under way. */
    const val REPLACE_START_MS = 15_000L

    enum class Verdict { HEALTHY, DEGRADED, UNKNOWN }

    /** What one real transfer moved: [bytes] of body in [durationMs]. */
    data class Proof(val bytes: Long, val durationMs: Long) {
        /** Average rate in bytes per second; null when nothing was timed. */
        val bytesPerSecond: Long? get() = if (durationMs > 0 && bytes >= 0) bytes * 1000L / durationMs else null

        /** At least [MIN_BULK_BYTES] of body moved: a bulk transfer, not a small probe. */
        val isBulk: Boolean get() = bytes >= MIN_BULK_BYTES

        /** "65536 B in 1300 ms (49 KB/s)": always what was moved and how long it took, never a bare latency. */
        fun describe(): String = "$bytes B in $durationMs ms" + (bytesPerSecond?.let { " (${it / 1024} KB/s)" } ?: "")
    }

    data class Assessment(val verdict: Verdict, val reason: String, val downloadBytesPerSecond: Long?) {
        val degraded: Boolean get() = verdict == Verdict.DEGRADED
        val healthy: Boolean get() = verdict == Verdict.HEALTHY
    }

    /**
     * Classifies one measurement. [download] is the timed download (null: not measured); [upload64kOk] is true when a
     * 64 KB upload went through, false when it failed, null when it was not tried.
     */
    fun classify(download: Proof?, upload64kOk: Boolean?): Assessment {
        val rate = download?.takeIf { it.bytes > 0 }?.bytesPerSecond
        val slow = rate != null && rate < FLOOR_BYTES_PER_SECOND
        val uploadFailed = upload64kOk == false
        return when {
            slow && uploadFailed -> Assessment(Verdict.DEGRADED,
                "download ${download!!.describe()} below the ${FLOOR_BYTES_PER_SECOND / 1024} KB/s floor and the 64 KB upload failed", rate)
            slow -> Assessment(Verdict.DEGRADED,
                "download ${download!!.describe()} below the ${FLOOR_BYTES_PER_SECOND / 1024} KB/s floor", rate)
            uploadFailed -> Assessment(Verdict.DEGRADED, "the 64 KB upload failed", rate)
            rate == null -> Assessment(Verdict.UNKNOWN, "nothing measured: not counted as healthy", null)
            // A fast reading of a tiny body proves little; it must be a bulk transfer.
            !download!!.isBulk -> Assessment(Verdict.UNKNOWN, "only ${download.bytes} B moved: not a bulk transfer", rate)
            else -> Assessment(Verdict.HEALTHY, "download ${download.describe()} at or above the floor", rate)
        }
    }

    /**
     * Whether one degraded assessment is already conclusive (act now) or needs one quick re-measure: both legs failing
     * (slow download and a failed 64 KB upload) are two independent signals and act at once.
     */
    fun conclusive(a: Assessment, upload64kOk: Boolean?): Boolean = a.degraded && upload64kOk == false && a.downloadBytesPerSecond != null
}
