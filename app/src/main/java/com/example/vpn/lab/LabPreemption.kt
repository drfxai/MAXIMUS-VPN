package com.example.vpn.lab

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Connect mode's recovery never waits behind a LAB analysis (Build 190 diagnostic: on a heavily filtered Wi-Fi the
 * recovery engines were skipped with "the LAB is running an analysis" and the connect failed). When the LAB holds the
 * test core, the analysis is cancelled and recovery takes the core as soon as the analysis lets go of it; the LAB can
 * be started again afterwards. Only if the analysis does not stop within [timeoutMs] does recovery give up, and it says
 * so instead of claiming nothing works.
 */
object LabPreemption {
    const val TIMEOUT_MS = 8_000L

    enum class Result { FREE, PREEMPTED, TIMED_OUT }

    /**
     * Takes [lock]. Free: at once. Held: [stopHolder] cancels whatever holds it (the analysis job), then waits up to
     * [timeoutMs] for it. On [Result.FREE] and [Result.PREEMPTED] the caller owns [lock] and must unlock it.
     */
    suspend fun acquire(lock: Mutex, stopHolder: () -> Unit, timeoutMs: Long = TIMEOUT_MS): Result {
        if (lock.tryLock()) return Result.FREE
        stopHolder()
        val got = withTimeoutOrNull(timeoutMs) { lock.lock(); true } ?: false
        return if (got) Result.PREEMPTED else Result.TIMED_OUT
    }

    const val PREEMPTED_MESSAGE = "The LAB analysis was stopped so the connection could look for a working path. Start it again any time."
    const val TIMED_OUT_WHY = "the LAB analysis did not stop in time to free the test core"
}
