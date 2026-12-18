package com.example.vpn

import com.example.data.model.ConnectionStatus
import com.example.data.model.VlessProfile
import com.example.vpn.connections.BuiltinConnections

/**
 * How long one connect attempt may go without verified traffic, and what happens then.
 *
 * 2026-11-25 engine test (V1.0.4 build 175, filtered LTE, manual picks from Advanced options): Aether / WARP held the
 * tunnel with zero internet for 7+ minutes, Psiphon, Shir o Khorshid, Lantern and MASQUE HTTP/2 for the whole 3-minute
 * window, with no timeout, no error and no fallback, while Psiphon over Lantern worked in 11 s and Tor in ~127 s.
 *
 *  - Each attempt (its own attemptId) gets [budgetMs] from the moment it is seen: 45 s for Serverless, 60 s for one
 *    engine or a saved config, 90 s for a chain of engines, 180 s for anything that runs Tor.
 *  - A saved config (no engine program) is only timed once its tunnel is up without traffic: its Smart Connect race
 *    and failover have their own limits.
 *  - When the budget runs out: the user's Stop always wins ([Decision.Stopped]); a locked exit (Trade mode) stops with
 *    a clear error; the user's own pick of one connection ([ManualEnginePick]) stops with a clear error and is never
 *    replaced by another engine or chain; otherwise (Smart Connect and other automatic sessions) the path verified on
 *    this network goes next, then the next built-in candidate that was not tried in this Connect, at most
 *    [MAX_FALLBACKS] times. Serverless Direct (the ISP's own exit) is never picked
 *    as a fallback: it does not hide the address, and the test showed it passing plain sites while filtered ones failed.
 *
 * Pure, so the rules are unit-tested.
 */
object ConnectDeadline {
    const val SERVERLESS_MS = 45_000L
    const val ENGINE_MS = 60_000L
    const val CHAIN_MS = 90_000L
    const val TOR_MS = 180_000L
    /**
     * The user's own pick of direct Psiphon: its own region rotation ([com.example.vpn.sidecar.PsiphonRegionPlan.TOTAL_AUTO_MS])
     * plus the traffic check, so the same engine can finish retrying itself before the pick counts as failed.
     */
    const val PSIPHON_MANUAL_MS = com.example.vpn.sidecar.PsiphonRegionPlan.TOTAL_AUTO_MS + 20_000L
    /** The user's own pick of direct Shir o Khorshid: the same window as direct Psiphon ([PSIPHON_MANUAL_MS]). */
    const val SHIROKHORSHID_MANUAL_MS = PSIPHON_MANUAL_MS
    /** The user's own Aether pick: [com.example.vpn.connections.ConnectionEngineRunner.RACE_DEFAULT_DEADLINE_MS]. */
    const val AETHER_MANUAL_MS = 200_000L
    /** Shir o Khorshid as a chain's entry hop: its own 120 s scan window plus the traffic check. */
    const val SHIROKHORSHID_CHAIN_MS = 140_000L
    const val MAX_FALLBACKS = 3

    /**
     * Statuses in which the attempt has not carried verified traffic yet. The deadline watch only runs until the first
     * verified traffic, so a rebuild in that window (a network handoff sets RECONNECTING, a re-check NETWORK_CHANGED) is
     * still the same unverified Connect. Build 196 Iran retest: a manual Psiphon over Lantern sat in RECONNECTING after a
     * spurious handoff and its 90 s deadline only fired at 128 s, when the blocked Psiphon hop gave up on its own.
     */
    val WAITING: Set<ConnectionStatus> = setOf(
        ConnectionStatus.PREPARING, ConnectionStatus.CONNECTING, ConnectionStatus.VPN_INTERFACE_ESTABLISHED,
        ConnectionStatus.ENGINE_STARTED, ConnectionStatus.PROXY_CONNECTING, ConnectionStatus.VERIFYING,
        ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED, ConnectionStatus.RECONNECTING,
        ConnectionStatus.NETWORK_CHANGED
    )

    /** Built-ins tried after a deadline, best first (from the engine test: the chain in 11 s, Tor in ~2 min). */
    val CANDIDATES: List<String> = listOf(
        BuiltinConnections.ConfigFreeMethod.PSIPHON_RADIANCE.id,
        BuiltinConnections.ConfigFreeMethod.TOR_SNOWFLAKE.id,
        BuiltinConnections.ConfigFreeMethod.PSIPHON.id,
        BuiltinConnections.ConfigFreeMethod.SHIROKHORSHID.id,
        BuiltinConnections.ConfigFreeMethod.RADIANCE.id,
        BuiltinConnections.ConfigFreeMethod.AETHER_WARP.id
    )

    /** Profile ids whose exit is the phone's own ISP address. */
    private val ISP_EXIT_IDS = setOf(BuiltinConnections.ConfigFreeMethod.SERVERLESS.id, BuiltinConnections.DIRECT,
        BuiltinConnections.ConfigFreeMethod.SERVERLESS_LANTERN.id)

    fun ispExit(profileId: String?): Boolean = profileId != null && profileId in ISP_EXIT_IDS

    /** The engine programs [profile] runs ("psiphon", "radiance", ...); empty for a saved config on Xray alone. */
    fun engines(profile: VlessProfile): List<String> {
        val chain = runCatching { com.example.vpn.sidecar.ChainRunner.readChain(profile) }.getOrNull()
        if (chain != null) return chain.hops.map { it.engineId }
        val id = com.example.vpn.sidecar.EngineUdp.engineId(profile)
        if (id.isBlank()) return emptyList()
        if (id == com.example.vpn.sidecar.AetherSidecar.ID) {
            val options = runCatching {
                com.example.vpn.sidecar.AetherSettings.read(com.example.vpn.engine.ProfileExtras.read(profile))
            }.getOrNull()
            return listOfNotNull(id,
                com.example.vpn.sidecar.PsiphonSidecar.ID.takeIf { options != null && options.psiphon != "off" },
                com.example.vpn.sidecar.TorSidecar.ID.takeIf { options != null && options.tor != "off" })
        }
        return listOf(id)
    }

    /** The time an attempt on these engines gets before it counts as failed. */
    fun budgetMs(engines: List<String>): Long = when {
        com.example.vpn.sidecar.TorSidecar.ID in engines -> TOR_MS
        // "رفع تحریم سریع": its own race (MASQUE HTTP/2 needed 34-110 s on the Iran rig) plus the AI check.
        engines == listOf(com.example.vpn.antisanction.AntiSanctionChain.ENGINE) -> com.example.vpn.antisanction.AntiSanctionChain.BUDGET_MS
        engines.size > 1 -> CHAIN_MS
        engines == listOf(com.example.vpn.sidecar.ServerlessSidecar.ID) -> SERVERLESS_MS
        else -> ENGINE_MS
    }

    fun budgetMs(profile: VlessProfile): Long = budgetMs(engines(profile))

    /**
     * [budgetMs] for [profile]; a [manual] pick of direct Psiphon also gets the time its own region rotation needs
     * ([budgetFor]).
     */
    fun budgetMs(profile: VlessProfile, manual: Boolean, smart: Boolean = false): Long =
        budgetFor(engines(profile), manual,
            runCatching { com.example.vpn.connections.PsiphonChainMemory.isDirect(profile) }.getOrDefault(false), smart)

    /**
     * The budget of an attempt on [engines]; a [manual] pick of [directPsiphon] waits out its region rotation. Build 184:
     * under Smart Connect ([smart]) direct Psiphon and Shir o Khorshid get [com.example.vpn.smart.SmartLongSearch.ATTEMPT_MS].
     * Pure.
     */
    fun budgetFor(engines: List<String>, manual: Boolean, directPsiphon: Boolean, smart: Boolean = false): Long {
        val base = com.example.vpn.smart.SmartLongSearch.budgetMs(budgetMs(engines), engines, smart, manual)
        return when {
            manual && directPsiphon -> maxOf(base, PSIPHON_MANUAL_MS)
            // Build 200 Iran rig: a manual Shir o Khorshid pick ended at 42 s (60 s budget, 18 s left after the check) while
            // direct Psiphon got its ~95 s window; the fork runs the same tunnel core and now gets the same time.
            manual && engines == listOf(com.example.vpn.sidecar.ShirokhorshidSidecar.ID) -> maxOf(base, SHIROKHORSHID_MANUAL_MS)
            // Aether's own carrier ladder (scan, then the next carrier) before it reports anything: the engine's default
            // readiness window plus the check. An Irancell ladder announces its exact budget (EngineBudgetHint).
            manual && engines.firstOrNull() == com.example.vpn.sidecar.AetherSidecar.ID -> maxOf(base, AETHER_MANUAL_MS)
            // Shir o Khorshid over Lantern: its CDN scan needs up to 120 s before the chain carries anything (build 178).
            engines.size > 1 && engines.firstOrNull() == com.example.vpn.sidecar.ShirokhorshidSidecar.ID -> maxOf(base, SHIROKHORSHID_CHAIN_MS)
            else -> base
        }
    }

    /** The traffic check after an engine reports ready: what a deadline adds on top of the engine's own window. */
    const val VERIFY_MARGIN_MS = 20_000L

    /**
     * One source of truth for a manual pick's deadline (build 176 device test: Psiphon cut at 40 s, Shir o Khorshid at
     * 60 s while its stage said "ready within 120s", Aether at 60 s inside its own 220 s ladder). The attempt started
     * at [since] gets [baseMs]; when the engine announced its own readiness window ending at [engineReadyBy]
     * ([EngineBudgetHint]), a [manual] pick waits until then plus [VERIFY_MARGIN_MS]. Smart Connect keeps [baseMs]:
     * its search moves on instead. Pure.
     */
    fun effectiveBudget(baseMs: Long, since: Long, engineReadyBy: Long?, manual: Boolean): Long {
        if (!manual || engineReadyBy == null) return baseMs
        return maxOf(baseMs, engineReadyBy + VERIFY_MARGIN_MS - since)
    }

    /**
     * V1.0.5: an engine whose carrier test (Serverless, Aether) handed it over ready at [readyAt]: the readiness it
     * announces, so [effectiveBudget] keeps [VERIFY_MARGIN_MS] for the traffic check after it instead of firing between
     * the carrier test and the check. Pure.
     */
    fun readyAfterCarrierTest(readyAt: Long): Long = readyAt

    /**
     * V1.0.5: the readiness a manual pick waits for: the later of the first attempt's announcement ([anchor], kept across
     * a restart of the same pick) and the current attempt's ([current]); a later announcement is never ignored. Pure.
     */
    fun latestReadyBy(anchor: Long?, current: Long?): Long? = when {
        anchor == null -> current
        current == null -> anchor
        else -> maxOf(anchor, current)
    }

    /**
     * The readiness a manual pick waits for across restarts of the same pick: the first attempt's window ([anchor]) is
     * a floor, and the current attempt's later announcement ([current]) still extends it. Before this, a restart (new
     * attempt id, e.g. after "Physical network changed") ignored the restarted attempt's announcements, so a manual Tor
     * pick whose bootstrap was still advancing ("ready within 213s") was cut at the first attempt's 180 s. Pure.
     */
    fun manualReadyBy(anchor: Long?, current: Long?): Long? = latestReadyBy(anchor, current)

    /**
     * The readiness window shown in "engine starting · ready within Ns": the engine's own [readyMs] for a manual pick;
     * for Smart Connect never longer than its deadline for this engine ([smartBudgetMs]). Pure.
     */
    fun shownReadyMs(readyMs: Long, manual: Boolean, smartBudgetMs: Long): Long =
        if (manual) readyMs else minOf(readyMs, smartBudgetMs)

    /** Tor's own start deadline at most ([com.example.vpn.sidecar.TorStartDeadline.CAP_MS]) plus the traffic check. */
    const val TOR_MANUAL_CAP_MS = com.example.vpn.sidecar.TorStartDeadline.CAP_MS + VERIFY_MARGIN_MS

    /**
     * The "engine starting" stage text, with the number the deadline really applies. A manual Tor pick is limited by
     * the connect deadline ([manualBudgetMs], 180 s), not by Tor's 120 s readiness window, and both move out while
     * Tor's bootstrap advances (build 177: "ready within 120s", cut at 180 s at 30 %). Pure.
     */
    fun startingText(engineId: String, readyMs: Long, manual: Boolean, smartBudgetMs: Long, manualBudgetMs: Long): String {
        if (manual && engineId == com.example.vpn.sidecar.TorSidecar.ID) {
            return "ready within ${maxOf(readyMs, manualBudgetMs) / 1000}s (longer while Tor's bootstrap keeps advancing, " +
                "at most ${TOR_MANUAL_CAP_MS / 1000}s)"
        }
        val shown = shownReadyMs(readyMs, manual, smartBudgetMs)
        return "ready within ${shown / 1000}s" + if (shown < readyMs) " (Smart Connect's limit; the engine allows ${readyMs / 1000}s)" else ""
    }

    /** Aether / Serverless: their carrier test runs before the engine is handed over. Pure. */
    fun carrierTestText(engineId: String, budgetMs: Long): String =
        "testing carriers" + (if (engineId == com.example.vpn.sidecar.AetherSidecar.ID) " (gateway scan)" else "") +
            " · ready within ${budgetMs / 1000}s"

    /** The carrier test of a cf=0 short check: its limit is stated once, by the check's own stage line. Pure. */
    fun carrierTestShortCheckText(engineId: String): String =
        "testing carriers" + (if (engineId == com.example.vpn.sidecar.AetherSidecar.ID) " (gateway scan)" else "") +
            " · one short check (Cloudflare is filtered here; its limit follows)"

    /** The engine came from its carrier test after [elapsedMs]. Pure. */
    fun carrierChosenText(elapsedMs: Long): String = "carrier chosen by its test after ${elapsedMs / 1000}s"

    /**
     * True when the attempt is still waiting for traffic at [now]. A saved config ([engineProfile] false) is timed only
     * while its tunnel is up without traffic.
     */
    fun expired(status: ConnectionStatus, engineProfile: Boolean, since: Long, now: Long, budgetMs: Long): Boolean {
        if (status !in WAITING) return false
        if (!engineProfile && status != ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED) return false
        return now - since >= budgetMs
    }

    sealed interface Decision {
        /** The user stopped (or a newer Connect came): nothing more is started. */
        data object Stopped : Decision
        data class Fallback(val profileId: String, val why: String) : Decision
        data class GiveUp(val reason: GiveUpReason) : Decision
    }

    enum class GiveUpReason { EXIT_LOCKED, MANUAL_PICK, FALLBACKS_USED, NONE_LEFT }

    /**
     * What follows an attempt that ran out of time. [tried]: profile ids already tried in this Connect (the user's own
     * pick included); [verifiedHere]: the path that carried verified traffic on this network, if one is remembered;
     * [runnable]: whether this build can run a candidate here; [manualPick]: the user picked this one connection
     * themselves (not Smart Connect), so no other engine or chain is ever started ([ManualEnginePick]).
     */
    fun decide(
        stopped: Boolean,
        exitLocked: Boolean,
        fallbacksSoFar: Int,
        tried: Set<String>,
        verifiedHere: String?,
        runnable: (String) -> Boolean,
        candidates: List<String> = CANDIDATES,
        manualPick: Boolean = false
    ): Decision {
        if (stopped) return Decision.Stopped
        if (exitLocked) return Decision.GiveUp(GiveUpReason.EXIT_LOCKED)
        if (!ManualEnginePick.mayLeaveEngine(manualPick)) return Decision.GiveUp(GiveUpReason.MANUAL_PICK)
        if (fallbacksSoFar >= MAX_FALLBACKS) return Decision.GiveUp(GiveUpReason.FALLBACKS_USED)
        if (verifiedHere != null && verifiedHere !in tried && !ispExit(verifiedHere) && runnable(verifiedHere)) {
            return Decision.Fallback(verifiedHere, "verified on this network before")
        }
        val next = candidates.firstOrNull { it !in tried && !ispExit(it) && runnable(it) }
            ?: return Decision.GiveUp(GiveUpReason.NONE_LEFT)
        return Decision.Fallback(next, "next built-in connection")
    }
}

/**
 * The user's own pick of an engine whose first traffic check failed before it ever carried traffic.
 *
 * Build 179 device test (Kill Switch off): Psiphon reported a tunnel at 7 s, the check failed at 28 s
 * (PROXY_HANDSHAKE_FAILED) and the session went to "tunnel up, no traffic" with the failover watchdog: three more
 * checks, a wait, a restart, a second 95 s start. For 2.5 minutes the VPN held every app's traffic while Home said
 * "Not connected", and the pick failed at 168 s against "ready within 95s". Now, at once: one restart of the same engine
 * when enough of the pick's own deadline is left for it ([MIN_RETRY_MS]), otherwise the pick fails and (Daily, Kill
 * Switch off) the traffic block is released. The deadline itself stays anchored at the Connect tap ([anchoredSince]).
 * Pure, so the rules are unit-tested.
 */
object ManualCheckFailure {
    enum class Decision { RETRY_SAME_ENGINE, FAIL_NOW, WATCH }

    /** Less than this left of the pick's deadline: no restart, the pick fails now. */
    const val MIN_RETRY_MS = 40_000L
    const val MAX_RETRIES = 1

    fun decide(manual: Boolean, engineProfile: Boolean, neverVerified: Boolean, retriesSoFar: Int,
               elapsedMs: Long, budgetMs: Long): Decision = when {
        !manual || !engineProfile || !neverVerified -> Decision.WATCH
        retriesSoFar < MAX_RETRIES && budgetMs - elapsedMs >= MIN_RETRY_MS -> Decision.RETRY_SAME_ENGINE
        else -> Decision.FAIL_NOW
    }

    /**
     * When a restarted attempt of the same manual pick is timed from: the first attempt's start, so a restart never
     * resets the deadline (build 179: 168 s). A new pick, or Smart Connect, starts its own clock.
     */
    fun anchoredSince(manual: Boolean, sameProfile: Boolean, anchorSince: Long?, now: Long): Long =
        if (manual && sameProfile && anchorSince != null) anchorSince else now

    fun message(name: String, stage: String, seconds: Long, retried: Boolean): String =
        "$name carried no traffic: the traffic check through it failed ($stage)" +
            (if (retried) " and a restart of the same engine did not help" else "") +
            " within ${seconds}s. You picked this connection yourself, so no other connection was started."
}
