package com.example.vpn.autopilot

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Autopilot v2: what the Autopilot is doing, for the Settings row and the report. The UI turns [State] into its own
 * localized words (English / Persian / Russian); [State.line] is the English line for logs only. Thread-safe.
 */
object AutopilotStatus {
    enum class Phase {
        /** Autopilot is turned off in Settings. */
        OFF,
        /** On, no session (or a manual pick it stays out of). */
        IDLE,
        /** Measuring the network at Connect. */
        CHECKING,
        /** Testing paths in parallel. */
        TESTING,
        /** Carrying traffic; standby kept warm where possible. */
        PROTECTING,
        /** Moving traffic to a verified replacement (make-before-break). */
        SWITCHING
    }

    data class State(
        val phase: Phase = Phase.IDLE,
        val severity: NetworkConditions.Severity = NetworkConditions.Severity.UNKNOWN,
        val conditionsLine: String? = null,
        /** The kind of path carrying traffic ([PathKind.code]), when known. */
        val kind: String? = null,
        val standbyReady: Boolean = false,
        val updatedAt: Long = 0L
    ) {
        fun line(): String = listOfNotNull("autopilot ${phase.name.lowercase()}", conditionsLine,
            kind?.let { "on ${PathKind.byCode(it)?.label ?: it}" }, "standby ready".takeIf { standbyReady }).joinToString(" · ")
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun update(clock: () -> Long = System::currentTimeMillis, change: (State) -> State) {
        while (true) {
            val old = _state.value
            val next = change(old).copy(updatedAt = clock())
            if (_state.compareAndSet(old, next)) return
        }
    }

    fun phase(phase: Phase) = update { it.copy(phase = phase, standbyReady = if (phase == Phase.PROTECTING) it.standbyReady else false) }

    fun conditions(c: NetworkConditions) = update { it.copy(severity = c.severity, conditionsLine = c.line()) }

    fun reset(enabled: Boolean) = update { State(phase = if (enabled) Phase.IDLE else Phase.OFF) }
}
