package com.example.vpn.smart

import com.example.data.model.ConnectionStatus
import com.example.vpn.connections.BuiltinConnections
import com.example.vpn.sidecar.PsiphonSidecar
import com.example.vpn.sidecar.ShirokhorshidSidecar

/**
 * Build 184: a longer Psiphon and Shir o Khorshid search inside Smart Connect only.
 *
 * Both engines often need well over a minute on Iranian mobile networks (a CDN scan found an edge after ~40 s, conduit
 * matching takes longer), while Smart Connect cut them at 60 s (90 s in its recovery search). Under Smart Connect each
 * attempt of direct Psiphon or direct Shir o Khorshid may now take up to [ATTEMPT_MS] (the engine's own window grows to
 * [engineWindowMs], the connect deadline to [budgetMs], the recovery search's window to [ATTEMPT_MS]); it still ends
 * the moment it carries verified traffic. When Smart Connect's whole search then ends without a connection and the
 * service stays up (traffic protection kept), Psiphon is retried every [RETRY_INTERVAL_MS], at most [MAX_RETRIES]
 * times, while the session is still Smart Connect's ([retryAfterGiveUp], [retryDue]); the user's Stop, a new Connect,
 * a mode switch or a verified connection ends the timer.
 *
 * The user's own pick of an engine keeps today's behaviour: its own windows, and never a fallback or a retry
 * ([com.example.vpn.ManualEnginePick]). A chain hop (an upstream SOCKS port) keeps its chain budget. Pure.
 */
object SmartLongSearch {
    /** One Smart Connect attempt of direct Psiphon or Shir o Khorshid, from start to verified traffic. */
    const val ATTEMPT_MS = 180_000L
    /** Between the end of a failed Smart search and the next automatic Psiphon retry. */
    const val RETRY_INTERVAL_MS = 5 * 60_000L
    /** Automatic retries after one Smart search, so a dead network does not keep starting engines all day. */
    const val MAX_RETRIES = 6

    /** Engine ids the longer search covers. */
    val ENGINES: Set<String> = setOf(PsiphonSidecar.ID, ShirokhorshidSidecar.ID)

    /** Built-ins a retry starts, in order: direct Psiphon first (its own ladder goes on to Shir o Khorshid). */
    val RETRY_PROFILES: List<String> = listOf(
        BuiltinConnections.ConfigFreeMethod.PSIPHON.id,
        BuiltinConnections.ConfigFreeMethod.SHIROKHORSHID.id
    )

    /** The attempt on [engines] belongs to Smart Connect ([smart], not the user's own [manual] pick) and is covered. */
    fun applies(engines: List<String>, smart: Boolean, manual: Boolean): Boolean =
        smart && !manual && engines.size == 1 && engines.first() in ENGINES

    /** The connect deadline of an attempt on [engines]: at least [ATTEMPT_MS] when [applies], else [baseMs]. */
    fun budgetMs(baseMs: Long, engines: List<String>, smart: Boolean, manual: Boolean): Long =
        if (applies(engines, smart, manual)) maxOf(baseMs, ATTEMPT_MS) else baseMs

    /**
     * The engine's own readiness window for a direct start of [engineId]: room for the traffic check
     * ([com.example.vpn.ConnectDeadline.VERIFY_MARGIN_MS]) is left inside [ATTEMPT_MS]. Never shorter than [readyMs];
     * unchanged for a chain hop ([chained]) or outside [applies].
     */
    fun engineWindowMs(readyMs: Long, engineId: String, smart: Boolean, manual: Boolean, chained: Boolean = false): Long =
        if (!chained && applies(listOf(engineId), smart, manual))
            maxOf(readyMs, ATTEMPT_MS - com.example.vpn.ConnectDeadline.VERIFY_MARGIN_MS) else readyMs

    /**
     * Whether a Smart search that just ended without a connection schedules a retry: Smart Connect's session, not a
     * manual pick or a locked exit, the service stays up ([serviceStays]: protection kept, so a retry can start), and
     * fewer than [MAX_RETRIES] retries ran since the user's Connect.
     */
    fun retryAfterGiveUp(smart: Boolean, manual: Boolean, exitLocked: Boolean, serviceStays: Boolean, retriesSoFar: Int): Boolean =
        smart && !manual && !exitLocked && serviceStays && retriesSoFar in 0 until MAX_RETRIES

    /**
     * When the timer fires: the retry runs only if the session is still Smart Connect's, nothing newer replaced it
     * ([current]: the same Connect, not stopped), and it is still without a connection.
     */
    fun retryDue(smart: Boolean, manual: Boolean, current: Boolean, status: ConnectionStatus): Boolean =
        smart && !manual && current && status == ConnectionStatus.FAILED

    /** The built-in a retry starts: the first of [RETRY_PROFILES] this build can run here ([runnable]), or null. */
    fun retryProfile(runnable: (String) -> Boolean): String? = RETRY_PROFILES.firstOrNull(runnable)

    /** The log line of a scheduled retry. */
    fun scheduledText(retry: Int): String =
        "Smart Connect found no connection; Psiphon and Shir o Khorshid are tried again in " +
            "${RETRY_INTERVAL_MS / 60_000} min (retry $retry of $MAX_RETRIES)."
}
