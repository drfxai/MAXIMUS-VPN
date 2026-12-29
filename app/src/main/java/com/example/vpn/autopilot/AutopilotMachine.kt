package com.example.vpn.autopilot

import com.example.vpn.netaware.ConnectBudget
import com.example.vpn.netaware.MakeBeforeBreak

/**
 * The MAXIMUS Autopilot state machine (design section 4). Pure and thread-safe; [clock] is virtual time in tests.
 *
 * ```
 * IDLE → FINGERPRINT → RACE → WATCH ⇄ PREPARE_NEXT → SWITCH → WATCH
 *                        │      └→ FAILOVER → WATCH | RESCUE
 *                        └→ RESCUE → WATCH | FAILED → (backoff) RACE
 * ```
 *
 * Hard rules it enforces:
 * - every state but IDLE has a deadline ([limitMs]); [tick] moves an expired state on ([onExpiry]), so nothing can sit
 *   in "preparing" for ever;
 * - [stop] (the user's Stop) wins in every state at once and lands in IDLE;
 * - only the transitions in [ALLOWED] are taken; anything else is refused and logged by the caller;
 * - every transition carries a reason, kept in [history] (bounded) for the diagnostic report, never an address.
 */
class AutopilotMachine(
    private val clock: () -> Long = System::currentTimeMillis,
    private val learned: () -> Boolean = { false }
) {
    enum class State { IDLE, FINGERPRINT, RACE, WATCH, PREPARE_NEXT, SWITCH, FAILOVER, RESCUE, FAILED }

    data class Transition(val from: State, val to: State, val atMs: Long, val reason: String)

    @Volatile var state: State = State.IDLE
        private set
    @Volatile var enteredAt: Long = clock()
        private set
    private var failedRetries = 0
    private val log = ArrayDeque<Transition>()

    /** The deadline of [s] (ms after entering it); null only for IDLE. */
    fun limitMs(s: State): Long? = when (s) {
        State.IDLE -> null
        State.FINGERPRINT -> FINGERPRINT_MS
        State.RACE -> ConnectBudget.savedPhaseMs(learned())
        State.WATCH -> WATCH_CHECK_MS
        State.PREPARE_NEXT -> MakeBeforeBreak.PREPARE_MS
        State.SWITCH -> SWITCH_MS
        State.FAILOVER -> FAILOVER_MS
        State.RESCUE -> ConnectBudget.RESCUE_MS
        State.FAILED -> retryBackoffMs(failedRetries)
    }

    /** Where an expired [s] goes: the next rung, never a dead end (IDLE only by [stop]). */
    fun onExpiry(s: State): State? = when (s) {
        State.IDLE -> null
        State.FINGERPRINT -> State.RACE
        State.RACE -> State.RESCUE
        // A watch period ending is the next real probe, not a failure.
        State.WATCH -> State.WATCH
        // No verified next path in time: the running path is kept (make-before-break never tears it down).
        State.PREPARE_NEXT -> State.WATCH
        // The switch check did not pass in time: the old path is already stopped, so a failover runs.
        State.SWITCH -> State.FAILOVER
        State.FAILOVER -> State.RESCUE
        State.RESCUE -> State.FAILED
        State.FAILED -> State.RACE
    }

    @Synchronized
    fun enter(to: State, reason: String): Boolean {
        val from = state
        if (to != State.IDLE && from != to && to !in ALLOWED.getValue(from)) return false
        if (to == State.FAILED && from != State.FAILED) failedRetries++
        if (to == State.WATCH) failedRetries = 0
        state = to
        enteredAt = clock()
        log.addLast(Transition(from, to, enteredAt, reason))
        while (log.size > MAX_HISTORY) log.removeFirst()
        return true
    }

    /** The user's Stop: IDLE at once, from any state. */
    fun stop(reason: String = "manual stop") { enter(State.IDLE, reason) }

    /** How long the current state may still last (0 when expired; null in IDLE). */
    fun remainingMs(): Long? = limitMs(state)?.let { (enteredAt + it - clock()).coerceAtLeast(0L) }

    /** Moves an expired state on; returns the new state when it moved, null otherwise. */
    @Synchronized
    fun tick(): State? {
        val limit = limitMs(state) ?: return null
        if (clock() - enteredAt < limit) return null
        val next = onExpiry(state) ?: return null
        enter(next, "${state.name.lowercase()} timed out after ${limit / 1000} s")
        return next
    }

    @Synchronized
    fun history(): List<Transition> = log.toList()

    companion object {
        const val FINGERPRINT_MS = 3_000L
        /** The real-probe period while watching (design: 10-20 s); the watchdog itself probes faster after a strike. */
        const val WATCH_CHECK_MS = 20_000L
        /** A hot swap or a TUN rebuild onto a verified replacement, with its traffic check. */
        const val SWITCH_MS = 15_000L
        /** Sudden death to traffic on a replacement (the design's under-15 s failover). */
        const val FAILOVER_MS = 15_000L
        const val RETRY_BASE_MS = 30_000L
        const val RETRY_MAX_MS = 5L * 60 * 1000
        private const val MAX_HISTORY = 64

        /** Automatic retry after a clear failure: 30 s, doubling, at most 5 minutes. */
        fun retryBackoffMs(retries: Int): Long = (RETRY_BASE_MS shl (retries - 1).coerceIn(0, 4)).coerceAtMost(RETRY_MAX_MS)

        val ALLOWED: Map<State, Set<State>> = mapOf(
            State.IDLE to setOf(State.FINGERPRINT, State.RACE),
            State.FINGERPRINT to setOf(State.RACE),
            State.RACE to setOf(State.WATCH, State.RESCUE, State.FAILED),
            State.WATCH to setOf(State.PREPARE_NEXT, State.FAILOVER, State.WATCH),
            State.PREPARE_NEXT to setOf(State.SWITCH, State.WATCH, State.FAILOVER, State.RESCUE),
            State.SWITCH to setOf(State.WATCH, State.FAILOVER),
            State.FAILOVER to setOf(State.WATCH, State.RESCUE, State.SWITCH),
            State.RESCUE to setOf(State.WATCH, State.FAILED),
            State.FAILED to setOf(State.RACE, State.FINGERPRINT)
        )
    }
}
