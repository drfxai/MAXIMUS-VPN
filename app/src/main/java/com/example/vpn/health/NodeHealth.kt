package com.example.vpn.health

import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile

/** Pure rules for "Ping all": how to batch the real-delay probes and which nodes may be cleaned up. */
object NodeHealth {
    /** RealDelayProbe runs up to five configs at a time; one batch per round keeps the phone responsive. */
    const val BATCH = 5

    fun batches(profiles: List<VlessProfile>, size: Int = BATCH): List<List<VlessProfile>> =
        profiles.chunked(size.coerceIn(1, 10))

    /**
     * Nodes the last "Ping all" proved dead here: a real request was tried and carried nothing (or the config
     * is invalid). Only nodes that came from a subscription or the free list, never a favourite, the selected
     * node, or a config the user added by hand; a node that was not measured (VPN on) is never counted.
     */
    fun unreachable(profiles: List<VlessProfile>, results: Map<String, ServerTestStatus>, selectedId: String?,
                    testedInLastRun: Set<String>? = null): List<VlessProfile> =
        profiles.filter { p ->
            // After a "Ping all" (finished or stopped) only the nodes it actually tested can be offered for removal: a
            // stopped run must not count nodes it never reached through an older result (2026-12-07, V1.0.7 offered
            // "Remove 40 unreachable" after a Real-delay run stopped at 22/48).
            if (testedInLastRun != null && p.id !in testedInLastRun) return@filter false
            val status = results[p.id]
            ((status is ServerTestStatus.Unavailable && !notProven(status)) || status is ServerTestStatus.InvalidConfig) &&
                !p.isFavorite && p.id != selectedId &&
                (!p.subscriptionUrl.isNullOrBlank() || !p.sourceSubscription.isNullOrBlank())
        }

    /** A failure of the test itself (libXray refused or failed to load), not proof that the server is dead. */
    fun notProven(status: ServerTestStatus.Unavailable): Boolean =
        status.reason.startsWith(com.example.vpn.ServerTester.REAL_TEST_FAILED)

    /** What a "Ping all" result writes as the server's stored latency. */
    data class LatencyUpdate(val write: Boolean, val latencyMs: Long? = null)

    /**
     * Only a real request's time is stored; a failure clears the stored latency. A TCP handshake time and a result
     * that measured nothing (VPN on, stopped) leave the stored value as it is. Pure.
     */
    fun latencyUpdate(status: ServerTestStatus): LatencyUpdate = when (status) {
        is ServerTestStatus.Available -> if (status.viaTcp) LatencyUpdate(false) else LatencyUpdate(true, status.latencyMs)
        is ServerTestStatus.Slow -> if (status.viaTcp) LatencyUpdate(false) else LatencyUpdate(true, status.latencyMs)
        is ServerTestStatus.Unavailable, is ServerTestStatus.InvalidConfig -> LatencyUpdate(true, null)
        ServerTestStatus.Testing, ServerTestStatus.Idle -> LatencyUpdate(false)
    }

    /**
     * Whether [current] (the saved server now) is still the config [tested] measured. The user may edit a server while
     * "Ping all" runs; a result for the old address, credentials or transport is dropped instead of written onto the
     * edited one. A rename or a favourite does not change the config. Pure.
     */
    fun sameConfig(tested: VlessProfile, current: VlessProfile?): Boolean =
        current != null && current.id == tested.id && current.rawConfig == tested.rawConfig &&
            com.example.data.model.CanonicalFingerprint.computeFromProfile(current) ==
            com.example.data.model.CanonicalFingerprint.computeFromProfile(tested)

    /**
     * The latency sort: nodes with a stored real latency first (fastest first), then nodes that only answered a TCP
     * ping this session ([tcpMs], fastest first), then the rest in their order. A TCP time never outranks a real one. Pure.
     */
    fun byLatency(profiles: List<VlessProfile>, tcpMs: Map<String, Long>): List<VlessProfile> =
        profiles.sortedWith(compareBy<VlessProfile>(
            { if (it.lastLatencyMs != null) 0 else if (tcpMs[it.id] != null) 1 else 2 },
            { it.lastLatencyMs ?: tcpMs[it.id] ?: Long.MAX_VALUE }
        ))

    /** A failure that ran out of time ("Timeout" rather than "Unavailable" on the row). Pure. */
    fun timedOut(status: ServerTestStatus.Unavailable): Boolean =
        listOf("timeout", "timed out", "deadline exceeded").any { status.reason.contains(it, ignoreCase = true) }
}
