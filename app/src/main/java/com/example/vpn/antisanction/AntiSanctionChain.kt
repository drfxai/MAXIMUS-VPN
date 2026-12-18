package com.example.vpn.antisanction

import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

/**
 * "رفع تحریم سریع" (internal name AntiSanctionChain): one tap so that only AI apps and sites (ChatGPT, Claude, Gemini,
 * Copilot, Perplexity, ...) leave through a clean exit that is not in Iran and is not WARP, the user's own FreeSocks
 * key, while everything else keeps going the way it would without the VPN.
 *
 * Home starts it like a built-in connection ([PROFILE_ID]); RayVpnService runs [AntiSanctionSession] for it. It is an
 * exact pick: no deadline fallback moves it to another engine, and a failed connect keeps the traffic block (the AI
 * kill switch), because the alternative would be AI apps reaching the services from an Iranian address.
 */
object AntiSanctionChain {
    const val PROFILE_ID = "anti-sanction-chain"
    const val ENGINE = "antisanction"
    const val NAME = "رفع تحریم سریع"

    /**
     * Time a connect may take before it fails: the race ([AntiSanctionRace.Plan.totalMs]) plus the AI check. A repeat
     * connect on a known network is much faster (cached node, MASQUE gateway and name).
     */
    const val BUDGET_MS = 160_000L

    /** The profile Home hands the service; it never runs as a server itself. */
    fun profile(): VlessProfile = VlessProfile(
        id = PROFILE_ID, name = NAME, address = ENGINE, port = 0, uuid = "",
        protocolType = ProtocolType.MIXED, extraSettings = JSONObject().put("engine", ENGINE).toString()
    )

    fun handles(profile: VlessProfile?): Boolean =
        profile != null && (profile.id == PROFILE_ID || ProfileExtras.read(profile).optString("engine") == ENGINE)

    /** What the Home card shows about the current or last session. */
    data class Status(
        val phase: Phase = Phase.IDLE,
        val path: AntiSanctionRace.Path? = null,
        val country: String? = null,
        val chatgpt: AiTrace.Verdict? = null,
        val claude: AiTrace.Verdict? = null,
        val nodeName: String? = null,
        val reason: String? = null,
        val at: Long = 0L,
        /** Gemini reached through the exit (a plain HTTPS answer); null when it was not checked. */
        val gemini: AiTrace.Verdict? = null,
        /**
         * The app's own upload/download check through the exit after connect: true passed, false "answered small
         * requests but carried no data", null not run yet. Build 200 Iran rig: Home showed ChatGPT ✓ Claude ✓ while that
         * check said no data (chatgpt.com stalled, Gemini timed out).
         */
        val dataOk: Boolean? = null
    )

    enum class Phase { IDLE, CONNECTING, CONNECTED, FAILED }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    fun update(transform: (Status) -> Status) { _status.value = transform(_status.value) }

    /** The data check after connect finished ([Status.dataOk]); only a connected session takes it. */
    fun dataChecked(passed: Boolean) = update { afterDataCheck(it, passed) }

    /** Pure form of [dataChecked]. */
    fun afterDataCheck(s: Status, passed: Boolean): Status = if (s.phase == Phase.CONNECTED) s.copy(dataOk = passed) else s

    /**
     * The per-service marks Home shows: ✓ only when that service's check passed and the data check did not say "no
     * data" (then every mark is ⚠); Gemini "?" when it was not checked. Pure.
     */
    fun marks(s: Status): String {
        fun mark(v: AiTrace.Verdict?, unchecked: String = "✗") = when {
            s.dataOk == false -> "⚠"
            v == null -> unchecked
            v == AiTrace.Verdict.OK -> "✓"
            else -> "✗"
        }
        return "ChatGPT ${mark(s.chatgpt)} · Claude ${mark(s.claude)} · Gemini ${mark(s.gemini, unchecked = "?")}"
    }

    private val lanes: MutableSet<AntiSanctionRace.Path> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The user pressed Stop on this session: a lane that ends now was stopped, not beaten by another path. */
    @Volatile var stopRequested: Boolean = false

    /** A new connect: no lane under way, no Stop yet. */
    fun beginSession() {
        lanes.clear()
        stopRequested = false
    }

    fun laneState(path: AntiSanctionRace.Path, running: Boolean) { if (running) lanes.add(path) else lanes.remove(path) }

    /** Why a lane ended before it was ready, for its log line. */
    fun abortCause(): String = if (stopRequested) "Stop" else "another path won"

    /**
     * What the stop log calls this session (Iran rig, PR #385: it said only "engine antisanction"): the mode, and the
     * path it was connected through, or the lanes still under way while it was finding one. Pure on its inputs.
     */
    fun stopLabel(status: Status = this.status.value, running: Set<AntiSanctionRace.Path> = lanes.toSet()): String {
        val step = when {
            status.phase == Phase.CONNECTED && status.path != null -> "connected via ${laneName(status.path)}"
            status.phase == Phase.CONNECTING && running.isNotEmpty() ->
                "finding a path: " + running.sortedBy { it.ordinal }.joinToString(", ") { laneName(it) } + " under way"
            status.phase == Phase.CONNECTING -> "finding a path"
            else -> status.phase.name.lowercase()
        }
        return "$ENGINE (Fast anti-sanction, $step)"
    }

    fun laneName(path: AntiSanctionRace.Path): String = when (path) {
        AntiSanctionRace.Path.DIRECT -> "FreeSocks direct"
        AntiSanctionRace.Path.CHAIN -> "MASQUE → FreeSocks"
        AntiSanctionRace.Path.PSIPHON -> "Psiphon over Lantern → FreeSocks"
        AntiSanctionRace.Path.PSIPHON_EXIT -> "Psiphon exit"
    }
}
