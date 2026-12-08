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
        val at: Long = 0L
    )

    enum class Phase { IDLE, CONNECTING, CONNECTED, FAILED }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    fun update(transform: (Status) -> Status) { _status.value = transform(_status.value) }
}
