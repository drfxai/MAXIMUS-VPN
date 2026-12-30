package com.example.vpn.smart

import com.example.vpn.verify.LegResult

/**
 * Smart Connect's quality monitor (2026-12-03 roadmap, phase 2): a session that carries verified traffic but stays below
 * [MIN_BYTES_PER_SECOND] is not kept as it is. Build 188 tests: Lantern verified at about 1 KB/s on one network (a 300 KB
 * download failed) while the chains through it ran at 69-112 KB/s, and a fresh Lantern start landed on another exit.
 *
 * - Only a Smart Connect session moves. The user's own pick, the power button's exact config and a locked exit (Trade
 *   mode) are never touched: [decide] answers [Action.STAY] for them.
 * - "Sustained" means two readings below the floor: the transfer check after connect, then one re-check
 *   [RECHECK_DELAY_MS] later. One slow reading only schedules the re-check.
 * - First action on Lantern: restart it once, which picks a new exit ([Action.ROTATE_LANTERN_EXIT]). Otherwise, or when
 *   the new exit is slow too: the next Smart candidate ([Action.NEXT_CANDIDATE]). At most [MAX_ACTIONS] per Connect.
 * - Hysteresis: a second move waits [MIN_MS_BETWEEN_ACTIONS] after the first and needs both readings under
 *   [SECOND_MOVE_FACTOR] of the floor, so paths near the floor do not flap.
 *
 * Pure.
 */
object QualityMonitor {
    const val MIN_BYTES_PER_SECOND = 50L * 1024
    /**
     * Issue #463 (build 222): the re-check waited 60 s, so a 6-7 KB/s session stayed "healthy" for minutes. The quality
     * floor's rule is a replacement search under way within 15 s of the first confirmed degradation
     * ([com.example.vpn.autopilot.QualityFloor.REPLACE_START_MS]): a 3 s pause and a 10 s step fit inside it.
     */
    const val RECHECK_DELAY_MS = 3_000L
    const val MAX_ACTIONS = 2
    /** After a quality move, the next one waits at least this long (hysteresis). */
    const val MIN_MS_BETWEEN_ACTIONS = 2 * 60_000L
    /** After a quality move, the next one needs both readings under this share of the floor (hysteresis). */
    const val SECOND_MOVE_FACTOR = 0.75
    /**
     * Each re-check download may take at least this long. Issue #463: the re-check decides on what arrived within the
     * step (a cut-off download counts as a lower-bound rate, [rate]), so it never has to wait for a 1 MiB body at 6 KB/s.
     */
    const val RECHECK_STEP_MS = 10_000

    /** The re-check's references: the speed pick's 1 MiB downloads off Cloudflare (reachable on cf-filtered networks). */
    fun recheckTargets(): List<com.example.vpn.verify.TrafficCheck.Target> =
        com.example.vpn.verify.TrafficCheck.SPEED_PICK_DOWNLOADS.filterNot { it.cloudflare }

    /** A reading that measured the path: a finished download, or one cut off after some bytes arrived. Pure. */
    fun measured(download: LegResult?): Boolean = download is LegResult.Passed ||
        (download is LegResult.Failed && download.bytes > 0)

    enum class Action { STAY, RECHECK, ROTATE_LANTERN_EXIT, NEXT_CANDIDATE }

    data class Input(
        /** The session is Smart Connect's (not the user's own pick, not the power button's exact config). */
        val smart: Boolean,
        /** The exit is pinned (Trade mode, a pinned config). */
        val exitLocked: Boolean,
        /** The running connection is Lantern (Radiance) on its own. */
        val lantern: Boolean,
        /** Readings for this attempt, oldest first; null = could not be measured. */
        val readings: List<Long?>,
        /** Lantern was already restarted for speed in this Connect. */
        val lanternRotated: Boolean,
        /** Quality actions taken so far in this Connect. */
        val actionsSoFar: Int,
        /** Time since the last quality action of this Connect moved the session; null before the first one. */
        val msSinceLastAction: Long? = null,
        /**
         * Issue #463: the 64 KB upload of the transfer check failed (true), went through (false) or was not tried
         * (null). A slow download together with a failed 64 KB upload is two independent signals: no re-check is needed.
         */
        val uploadFailed: Boolean? = null
    )

    fun decide(input: Input): Action {
        if (!input.smart || input.exitLocked) return Action.STAY
        val last = input.readings.lastOrNull() ?: return Action.STAY
        if (last >= MIN_BYTES_PER_SECOND) return Action.STAY
        // Issue #463 (build 222): VIP XHTTP Fast moved 7 KB/s and its 64 KB upload failed, and the session stayed for
        // minutes. Both legs failing on the first reading is conclusive: act at once (the action limits still apply).
        val conclusiveFirst = input.readings.size == 1 && input.uploadFailed == true && input.msSinceLastAction == null
        if (conclusiveFirst) {
            if (input.actionsSoFar >= MAX_ACTIONS) return Action.STAY
            return if (input.lantern && !input.lanternRotated) Action.ROTATE_LANTERN_EXIT else Action.NEXT_CANDIDATE
        }
        val slow = input.readings.takeLast(2)
        if (slow.size < 2 || slow.any { it == null || it >= MIN_BYTES_PER_SECOND }) {
            // One slow reading: measure again before acting (never more than the one re-check per attempt).
            return if (input.readings.size < 2) Action.RECHECK else Action.STAY
        }
        if (input.actionsSoFar >= MAX_ACTIONS) return Action.STAY
        // Hysteresis: once a quality move was made, the session it landed on is given time, and it moves again only when
        // it is clearly below the floor (both readings under SECOND_MOVE_FACTOR of it), so two paths near the floor do not
        // swap back and forth.
        val since = input.msSinceLastAction
        if (since != null) {
            // Too soon after the last move: one more reading later (at most three per attempt), never a move now.
            if (since < MIN_MS_BETWEEN_ACTIONS) return if (input.readings.size < 3) Action.RECHECK else Action.STAY
            if (slow.any { it == null || it >= (MIN_BYTES_PER_SECOND * SECOND_MOVE_FACTOR).toLong() }) return Action.STAY
        }
        return if (input.lantern && !input.lanternRotated) Action.ROTATE_LANTERN_EXIT else Action.NEXT_CANDIDATE
    }

    /**
     * The rate a download reading stands for: a finished download's own rate; a download cut off at its step limit with
     * [LegResult.Failed.bytes] received counts as at most those bytes over [stepMs] (a lower bound, so a 1 KB/s link is
     * not "unmeasured"). Nothing for a reading that could not be taken. Pure.
     */
    fun rate(download: LegResult?, stepMs: Long): Long? = when (download) {
        is LegResult.Passed -> download.bytesPerSecond
        is LegResult.Failed -> if (stepMs > 0) download.bytes * 1000L / stepMs else null
        else -> null
    }

    fun describe(action: Action, readings: List<Long?>, uploadFailed: Boolean? = null): String =
        "quality · ${action.name.lowercase()} · readings " +
            readings.joinToString(", ") { r -> r?.let { "${it / 1024} KB/s" } ?: "not measured" } +
            " (floor ${MIN_BYTES_PER_SECOND / 1024} KB/s)" + if (uploadFailed == true) " · 64 KB upload failed" else ""

    /**
     * Whether the transfer check's upload leg says the 64 KB upload failed: true for a failed upload, false for one that
     * went through, null when it was not tried or could not be tested. Pure.
     */
    fun uploadFailed(upload: LegResult?): Boolean? = when (upload) {
        is LegResult.Passed -> false
        is LegResult.Failed -> true
        else -> null
    }
}
