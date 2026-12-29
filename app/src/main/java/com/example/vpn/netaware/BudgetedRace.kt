package com.example.vpn.netaware

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A parallel race with hard budgets (issue #463, section 3.3): every racer starts at once, the first that returns a
 * verified result wins, and every other racer is cancelled at once.
 *
 * - Each racer has its own timeout ([perRacerMs]); a racer can never sit in "preparing" past it.
 * - The whole race has [totalMs]; when it runs out the race ends without a winner.
 * - [run]'s `stop` is polled every [STOP_POLL_MS]: a manual Stop ends the race at once, winner or not.
 * - Racers run in their own job, not as children of the caller: the race returns as soon as it is decided and never
 *   waits for a racer stuck in blocking I/O (that racer is cancelled and finishes on its own). Blocking racers should
 *   use `runInterruptible` so cancellation interrupts them.
 *
 * [clock] is only used for the lap times in the report (virtual time in tests).
 */
class BudgetedRace<T : Any>(
    val perRacerMs: Long = ConnectBudget.PER_RACER_MS,
    val totalMs: Long = ConnectBudget.LEARNED_NETWORK_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    class Racer<T : Any>(val label: String, val run: suspend () -> T?)

    enum class Outcome { WON, FAILED, TIMED_OUT, CANCELLED }

    data class Lap(val label: String, val outcome: Outcome, val elapsedMs: Long)

    data class Result<T : Any>(
        val winner: T?,
        val winnerLabel: String?,
        val laps: List<Lap>,
        val elapsedMs: Long,
        /** A manual Stop (or the caller's cancellation) ended the race. */
        val stopped: Boolean,
        /** [totalMs] ran out before a winner. */
        val budgetExceeded: Boolean
    ) {
        /** "Tunnel XHTTP won in 812 ms; Tunnel WS failed (7000 ms); gRPC cancelled" without any address. */
        fun describe(): String = laps.joinToString("; ") { lap ->
            "${lap.label} " + when (lap.outcome) {
                Outcome.WON -> "won in ${lap.elapsedMs} ms"
                Outcome.FAILED -> "failed (${lap.elapsedMs} ms)"
                Outcome.TIMED_OUT -> "timed out (${lap.elapsedMs} ms)"
                Outcome.CANCELLED -> "cancelled"
            }
        } + " · race ${elapsedMs} ms" + (if (stopped) " · stopped" else "") + (if (budgetExceeded) " · budget reached" else "")
    }

    private class Done<T>(val index: Int, val value: T?, val outcome: Outcome, val elapsedMs: Long)
    private class Box<T>(val value: T?)

    suspend fun run(racers: List<Racer<T>>, stop: () -> Boolean = { false }): Result<T> {
        val started = clock()
        if (racers.isEmpty() || stop()) {
            return Result(null, null, racers.map { Lap(it.label, Outcome.CANCELLED, 0) }, 0, stopped = racers.isNotEmpty() || stop(),
                budgetExceeded = false)
        }
        val context = currentCoroutineContext()
        val raceJob = SupervisorJob()
        val scope = CoroutineScope(context.minusKey(Job) + raceJob)
        val done = Channel<Done<T>>(Channel.UNLIMITED)
        val laps = arrayOfNulls<Lap>(racers.size)
        var winner: Done<T>? = null
        var stopped = false
        var budgetExceeded = false
        try {
            racers.forEachIndexed { i, racer ->
                scope.launch {
                    val t0 = clock()
                    var timedOut = false
                    val value: T? = try {
                        val boxed = withTimeoutOrNull(perRacerMs) { Box(racer.run()) }
                        if (boxed == null) { timedOut = true; null } else boxed.value
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    val outcome = when { value != null -> Outcome.WON; timedOut -> Outcome.TIMED_OUT; else -> Outcome.FAILED }
                    done.trySend(Done(i, value, outcome, clock() - t0))
                }
            }
            scope.launch {
                while (isActive) {
                    if (stop()) { done.trySend(Done(-1, null, Outcome.CANCELLED, 0)); break }
                    delay(STOP_POLL_MS)
                }
            }
            val finished = withTimeoutOrNull(totalMs) {
                var remaining = racers.size
                while (remaining > 0) {
                    val d = done.receive()
                    if (d.index < 0) { stopped = true; break }
                    remaining--
                    laps[d.index] = Lap(racers[d.index].label, d.outcome, d.elapsedMs)
                    if (d.value != null) { winner = d; break }
                }
                true
            }
            if (finished == null) budgetExceeded = true
        } catch (e: CancellationException) {
            stopped = true
            throw e
        } finally {
            raceJob.cancel()
            done.close()
        }
        val w = winner
        return Result(
            winner = w?.value,
            winnerLabel = w?.let { racers[it.index].label },
            laps = racers.mapIndexed { i, r -> laps[i] ?: Lap(r.label, if (budgetExceeded && !stopped) Outcome.TIMED_OUT else Outcome.CANCELLED, clock() - started) },
            elapsedMs = clock() - started,
            stopped = stopped,
            budgetExceeded = budgetExceeded
        )
    }

    /**
     * Every racer at once, all results kept (not first-wins): each racer still has [perRacerMs], the whole call
     * [totalMs], and a Stop ends it at once. The list holds each racer's result in order (null: failed, timed out or
     * not finished). Used where every answer is needed, such as resolving the first wave's hosts through the DNS ladder.
     */
    suspend fun settle(racers: List<Racer<T>>, stop: () -> Boolean = { false }): List<T?> {
        if (racers.isEmpty() || stop()) return List(racers.size) { null }
        val context = currentCoroutineContext()
        val raceJob = SupervisorJob()
        val scope = CoroutineScope(context.minusKey(Job) + raceJob)
        val done = Channel<Done<T>>(Channel.UNLIMITED)
        val results = arrayOfNulls<Any>(racers.size)
        try {
            racers.forEachIndexed { i, racer ->
                scope.launch {
                    val value: T? = try {
                        withTimeoutOrNull(perRacerMs) { racer.run() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                    done.trySend(Done(i, value, if (value != null) Outcome.WON else Outcome.FAILED, 0))
                }
            }
            scope.launch {
                while (isActive) {
                    if (stop()) { done.trySend(Done(-1, null, Outcome.CANCELLED, 0)); break }
                    delay(STOP_POLL_MS)
                }
            }
            withTimeoutOrNull(totalMs) {
                var remaining = racers.size
                while (remaining > 0) {
                    val d = done.receive()
                    if (d.index < 0) break
                    remaining--
                    results[d.index] = d.value
                }
            }
        } finally {
            raceJob.cancel()
            done.close()
        }
        @Suppress("UNCHECKED_CAST")
        return results.map { it as T? }
    }

    companion object {
        const val STOP_POLL_MS = 50L
    }
}
