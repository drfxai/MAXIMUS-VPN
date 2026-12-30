package com.example.vpn.autopilot

/**
 * The real rescue ladder (MAXIMUS Autopilot, P0 item 4; design section 8). Pure.
 *
 * Build 221 ended twice with "Escalation summary: no engine was tried → stopped": WARP, Psiphon and Tor were deferred
 * to the recovery engine tests, an early step (the WARP attempt) used most of the 25 s rescue box, and the engine rounds
 * that should have run them found less than the 4 s an engine needs, so none ran. Here every rung that is available
 * gets a reserved slot ([schedule]): an earlier step may only use the time the later rungs do not need, so a deferred
 * engine always runs (or is reported as unavailable, with the reason), never silently dropped.
 *
 * Order (each with a hard timeout):
 * 1. [Rung.SAVED_TCP] saved TCP paths with the DNS cache (the saved phase, before the box);
 * 2. [Rung.REVERSE_TUNNEL] the reverse tunnel through an Iran edge, next carrier (seam: no such engine in this build);
 * 3. [Rung.MASQUE_H2] MASQUE over HTTP/2 with a white SNI, IPv6 first (Aether / WARP);
 * 4. [Rung.MASQUE_H3] MASQUE over HTTP/3 with a STUN opener (seam: the opener is not in the bundled engine);
 * 5. [Rung.CLEAN_IP] paired clean IP / fragment / ECH per profile (only an IP paired with its own SNI / Host);
 * 6. [Rung.DNSTT] DNS tunnels;
 * 7. [Rung.PSIPHON]; 8. [Rung.TOR]; 9. [Rung.CHAIN] Aether → Psiphon / Tor chains.
 *
 * Rungs 3, 5 and 6 race together in the light round; 7-9 in the heavy round (the existing parallel rounds).
 */
object RescueLadder {
    enum class Rung(val title: String, val round: Round) {
        SAVED_TCP("saved TCP paths (DNS cache)", Round.SAVED),
        REVERSE_TUNNEL("reverse tunnel (next carrier)", Round.LIGHT),
        MASQUE_H2("MASQUE HTTP/2, white SNI, IPv6 first", Round.EARLY),
        MASQUE_H3("MASQUE HTTP/3 with STUN opener", Round.LIGHT),
        CLEAN_IP("paired clean IP / fragment / ECH", Round.LIGHT),
        DNSTT("DNS tunnel", Round.LIGHT),
        PSIPHON("Psiphon", Round.HEAVY),
        TOR("Tor", Round.HEAVY),
        CHAIN("chain (Aether to Psiphon / Tor)", Round.HEAVY)
    }

    enum class Round { SAVED, EARLY, LIGHT, HEAVY, DEFERRED }

    val ORDER: List<Rung> = Rung.entries.toList()

    /** Rungs whose engine is not in this build: the ladder keeps their place and reports them, it never waits on them. */
    val SEAMS: Map<Rung, String> = mapOf(
        Rung.REVERSE_TUNNEL to "no reverse-tunnel carrier is configured in this build",
        Rung.MASQUE_H3 to "the STUN opener for MASQUE HTTP/3 is not in the bundled engine"
    )

    /** The rung an engine program id belongs to (null: a saved Xray config, i.e. the saved phase). */
    fun rungOf(engineIds: Collection<String>): Rung? {
        val ids = engineIds.map { it.lowercase() }
        return when {
            ids.size > 1 && ids.any { "psiphon" in it || "tor" in it } -> Rung.CHAIN
            ids.any { "psiphon" in it || "shirokhorshid" in it } -> Rung.PSIPHON
            ids.any { it == "tor" || "snowflake" in it || "webtunnel" in it } -> Rung.TOR
            ids.any { "dnstt" in it || "slipstream" in it || "dns" in it } -> Rung.DNSTT
            ids.any { "aether" in it || "masque" in it || "warp" in it } -> Rung.MASQUE_H2
            ids.any { "byedpi" in it || "serverless" in it || "fragment" in it } -> Rung.CLEAN_IP
            ids.any { "radiance" in it || "lantern" in it } -> Rung.PSIPHON
            ids.isEmpty() -> null
            else -> Rung.CLEAN_IP
        }
    }

    /**
     * Time reserved inside the rescue box for each later round, so an early step never starves them. Totals stay under
     * [com.example.vpn.netaware.ConnectBudget.RESCUE_MS] (25 s): prep 2 s + early ≤ 9 s + light ≥ 6 s + heavy ≥ 8 s.
     */
    const val LIGHT_RESERVE_MS = 6_000L
    const val HEAVY_RESERVE_MS = 8_000L
    const val DEFERRED_RESERVE_MS = 4_000L
    const val PREP_MS = 2_000L
    /** No engine starts and carries a request in less; matches [com.example.vpn.netaware.RescueBox.MIN_ENGINE_MS]. */
    const val MIN_SLOT_MS = 4_000L

    /** What still has to run after the current step: each later round that has something available. */
    data class Pending(val light: Boolean, val heavy: Boolean, val deferred: Boolean) {
        val reserveMs: Long get() = (if (light) LIGHT_RESERVE_MS else 0L) + (if (heavy) HEAVY_RESERVE_MS else 0L) +
            (if (deferred) DEFERRED_RESERVE_MS else 0L)
    }

    /**
     * The window a step may take now: [wantedMs], cut to what is left of the box ([remainingMs]) after the
     * [pending] rounds' reserves; null when it would get less than [MIN_SLOT_MS] (the step is skipped and reported,
     * and its time stays with the later rungs).
     */
    fun window(wantedMs: Long, remainingMs: Long, pending: Pending): Long? =
        minOf(wantedMs, remainingMs - pending.reserveMs).takeIf { it >= MIN_SLOT_MS }

    /** A full schedule of a box of [totalMs] for the given availability (for the report and the tests). */
    data class Slot(val round: Round, val startMs: Long, val endMs: Long)

    fun schedule(totalMs: Long, early: Boolean, light: Boolean, heavy: Boolean, deferred: Boolean,
                 earlyWantMs: Long = 10_000L, roundWantMs: Long = 10_000L): List<Slot> {
        val out = mutableListOf<Slot>()
        var t = PREP_MS
        fun left() = totalMs - t
        if (early) window(earlyWantMs, left(), Pending(light, heavy, deferred))?.let { out += Slot(Round.EARLY, t, t + it); t += it }
        if (light) window(roundWantMs, left(), Pending(false, heavy, deferred))?.let { out += Slot(Round.LIGHT, t, t + it); t += it }
        if (heavy) window(roundWantMs, left(), Pending(false, false, deferred))?.let { out += Slot(Round.HEAVY, t, t + it); t += it }
        if (deferred) window(roundWantMs, left(), Pending(false, false, false))?.let { out += Slot(Round.DEFERRED, t, t + it); t += it }
        return out
    }

    /**
     * The final line of an escalation, never the bare "no engine was tried": [attempted] engines (in order, with what
     * came of each) or, when none ran, why ([unavailable]: rung → reason).
     */
    fun summary(attempted: List<Pair<String, String>>, unavailable: Map<Rung, String>, outcome: String): String =
        if (attempted.isNotEmpty()) "Rescue ladder: " + attempted.joinToString(" · ") { "${it.first} ${it.second}" } + " → $outcome"
        else "Rescue ladder: no engine ran (" + (unavailable.entries.joinToString("; ") { "${it.key.title}: ${it.value}" }
            .ifBlank { "nothing available on this network" }) + ") → $outcome"
    /** Carried in the connect's exclude set once a DNS tunnel failed in this Connect, so the ladder never loops on it. */
    const val DNSTT_FAILED_MARKER = "__dnstt-failed__"

    /**
     * Issue #463 (build 222): a DNS tunnel that failed ("recvLoop doh ... operation on closed connection", an unanswered
     * handshake) ended the whole Connect as "Fatal error establishing VPN connection". A DNS tunnel is one rescue rung
     * among others: its failure moves the ladder on ([Rung.PSIPHON], [Rung.TOR], [Rung.CHAIN] and the rest), never ends
     * it. Not for the user's own exact pick ([exact]: that behaviour is unchanged), not when failover is off
     * ([autoFailover]), and once per Connect ([alreadyContinued]). [engineIds]: the failed connection's engine programs.
     * Pure.
     */
    fun continuesAfterFailure(engineIds: Collection<String>, exact: Boolean, autoFailover: Boolean, alreadyContinued: Boolean): Boolean =
        rungOf(engineIds) == Rung.DNSTT && !exact && autoFailover && !alreadyContinued
}
