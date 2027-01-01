package com.example.vpn.sidecar

/**
 * Limits on how long a config-free engine may sit without traffic (2027-01-01, UDP disruption and the ~3 min TCP flow
 * cut on Iranian operators). Pure, so the rules are unit-tested.
 *
 * - [silentStall]: a start whose program printed nothing for [SILENT_STALL_MS] (no dial, no notice, no scan line) is hung
 *   on a flow the censor silently dropped; it ends there instead of at the end of its window.
 * - [capReadyMs]: a single readiness window of a config-free engine is at most [NO_TRAFFIC_CEILING_MS]: a start that has
 *   not carried traffic in a minute hands over to the next transport. An engine that reports progress can still use its
 *   own retries inside that minute; a whole Smart Connect search keeps its own (longer) budget across engines.
 * - [udpCarrierReadyMs]: when UDP abroad is disrupted, a UDP carrier (WireGuard, HTTP/3) gets [UDP_DISRUPTED_READY_MS].
 */
object ReadyWatch {
    const val SILENT_STALL_MS = 45_000L
    const val NO_TRAFFIC_CEILING_MS = 60_000L
    const val UDP_DISRUPTED_READY_MS = 25_000L

    fun silentStall(startedMs: Long, lastOutputMs: Long, nowMs: Long): Boolean =
        nowMs - startedMs >= SILENT_STALL_MS && nowMs - maxOf(startedMs, lastOutputMs) >= SILENT_STALL_MS

    fun silentStallReason(engine: String): String =
        "Engine $engine printed nothing for ${SILENT_STALL_MS / 1000}s and carried no traffic (a connection the network " +
            "silently dropped); stopped early so the next transport can try."

    fun capReadyMs(requestedMs: Long): Long = minOf(requestedMs, NO_TRAFFIC_CEILING_MS)

    /**
     * Engine programs that only run config-free methods and whose readiness windows ran past a minute (Psiphon and
     * Shir o Khorshid 120 s, Aether 75–240 s incl. WARP-in-WARP 90 s, Lantern 90 s, MASQUE). Tor is left out: it has its
     * own bootstrap-progress stall ([TorProgress.STALL_MS]) and Snowflake's rendezvous alone can take a minute.
     */
    val CONFIG_FREE_ENGINES: Set<String> = setOf("psiphon", "shirokhorshid", "aether", "radiance", "masque")

    /** The readiness window [engine] (a [SidecarProcess] name, `lab-` prefix allowed) actually gets. Pure. */
    fun capFor(engine: String, requestedMs: Long): Long =
        if (engine.removePrefix("lab-") in CONFIG_FREE_ENGINES) capReadyMs(requestedMs) else requestedMs

    fun udpCarrierReadyMs(requestedMs: Long, udpDisrupted: Boolean): Long =
        if (udpDisrupted) minOf(requestedMs, UDP_DISRUPTED_READY_MS) else requestedMs
}
