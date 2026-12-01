package com.drfxai.maximus.core.modes

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.ConnectionMode
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.TunnelState
import kotlinx.serialization.Serializable

/**
 * The Android Home mode switch (OperationalMode): Daily / Unlock / GOD / Trade / Ghost. Each mode is a policy over the
 * connect request, so the same engines and configs run; what changes is what the mode forces.
 */
@Serializable
enum class OperatingMode { DAILY, UNLOCK, GOD, TRADE, GHOST }

object ModePolicy {
    /**
     * The request [base] as [mode] runs it.
     * - DAILY: unchanged (the user's routing choices, Smart Connect when asked).
     * - UNLOCK: DNS only, no tunnel ([ConnectionMode.DNS_UNLOCK]).
     * - GOD: everything through the proxy (no direct Iranian sites, no App Bypass, no direct ping), fails closed (kill
     *   switch), Smart Connect over every engine and every saved config.
     * - TRADE: one fixed exit: the pinned config only, no Smart Connect, no switching.
     * - GHOST: fails closed, leak-blocked, everything through the proxy, multi-hop: a Psiphon → config chain when a
     *   config is pinned, else Psiphon over Lantern (two independent networks).
     */
    fun apply(mode: OperatingMode, base: ConnectRequest, tradePin: String?, ghostHop: String?): ConnectRequest = when (mode) {
        OperatingMode.DAILY -> base
        OperatingMode.UNLOCK -> base.copy(mode = ConnectionMode.DNS_UNLOCK, smart = false, pick = null, nodes = emptyList(), killSwitch = false)
        OperatingMode.GOD -> base.copy(smart = true, pick = null, includeNodesInSmart = true, killSwitch = base.mode == ConnectionMode.TUN,
            routing = base.routing.copy(iranDirect = false, appBypass = emptyList(), pingDirect = false, rules = emptyList()), preflight = true)
        OperatingMode.TRADE -> {
            val pick = tradePin?.let { Candidate(EngineId.NODE, it) }
            base.copy(smart = false, pick = pick, nodes = base.nodes.filter { it.id == tradePin }, includeNodesInSmart = false, verifiedHere = null)
        }
        OperatingMode.GHOST -> {
            val hop = ghostHop?.takeIf { id -> base.nodes.any { it.id == id } }
            val pick = if (hop != null) Candidate(EngineId.CHAIN_PSIPHON_NODE, hop) else Candidate(EngineId.PSIPHON_OVER_LANTERN)
            base.copy(smart = false, pick = pick, nodes = base.nodes.filter { it.id == hop }, includeNodesInSmart = false,
                killSwitch = base.mode == ConnectionMode.TUN, preflight = true,
                routing = base.routing.copy(iranDirect = false, appBypass = emptyList(), pingDirect = false, rules = emptyList()))
        }
    }

    /** What stops a mode before it starts (null = it can connect). */
    fun blocker(mode: OperatingMode, hasTradePin: Boolean): Blocker? = when {
        mode == OperatingMode.TRADE && !hasTradePin -> Blocker.TRADE_NEEDS_PIN
        else -> null
    }

    enum class Blocker { TRADE_NEEDS_PIN }
}

/**
 * The Ghost Rider dashboard model from real connection state (Android GhostRiderView): it never claims a hop that is
 * not carrying traffic. The protections are what the GHOST policy enforces while the mode is active.
 */
object GhostRiderView {
    enum class Role { DEVICE, ENTRY, MIDDLE, EXIT }
    data class Hop(val label: String, val detail: String, val role: Role)
    data class Model(val connected: Boolean, val multiHop: Boolean, val heroTitle: String, val exitLine: String, val hops: List<Hop>,
                     val killSwitch: Boolean, val failsClosed: Boolean = true, val leakBlocked: Boolean = true)

    /** [chainLabels] are the active path's hops, entry first, exit last (null when the path is one engine or config). */
    fun of(status: HelperStatus?, chainLabels: List<String>?, killSwitch: Boolean, fa: Boolean): Model {
        val device = Hop(if (fa) "این کامپیوتر" else "This PC", if (fa) "همهٔ برنامه‌ها · v4 + v6 گرفته می‌شود" else "all apps · v4 + v6 captured", Role.DEVICE)
        val up = status?.state == TunnelState.CONNECTED
        if (!up) return Model(false, false, if (fa) "متصل نیست" else "Not connected",
            if (fa) "سخت‌شده و آماده — برای خروج خصوصی، چندمرحله‌ای وصل شوید." else "Hardened and ready — go multi-hop for a private exit.",
            listOf(device), killSwitch)
        val hops = mutableListOf(device)
        val relays = chainLabels?.takeIf { it.size > 1 }
        return if (relays != null) {
            relays.forEachIndexed { i, label ->
                val role = when (i) { relays.lastIndex -> Role.EXIT; 0 -> Role.ENTRY; else -> Role.MIDDLE }
                hops += Hop(label, when (role) { Role.ENTRY -> if (fa) "رلهٔ ورودی" else "entry relay"; Role.EXIT -> if (fa) "رلهٔ خروجی" else "exit relay"; else -> if (fa) "رله" else "relay" }, role)
            }
            Model(true, true, if (fa) "محافظت‌شده · چندمرحله‌ای" else "Protected · multi-hop",
                (if (fa) "هویت پنهان · " else "Identity hidden · ") + relays.joinToString(" → "), hops, killSwitch)
        } else {
            val name = status?.currentLabel?.takeIf { it.isNotBlank() } ?: (if (fa) "سرور امن" else "Secure server")
            hops += Hop(name, if (fa) "سرور خروجی" else "exit server", Role.EXIT)
            val where = status?.exit?.country?.takeIf { it.isNotBlank() }?.let { "$it · " } ?: ""
            Model(true, false, if (fa) "محافظت‌شده" else "Protected", (if (fa) "خروجی " else "Exit ") + where + (status?.exit?.ip ?: ""), hops, killSwitch)
        }
    }
}

/** One sample of the live connection (Android AnalyticsSample), kept for an hour at most. */
data class AnalyticsSample(val atMs: Long, val state: TunnelState, val latencyMs: Long?, val downloadBps: Long?, val uploadBps: Long?,
                           val downloaded: Long, val uploaded: Long, val durationSeconds: Long)

/** The Android ConnectionAnalytics recorder, fed from helper status polls. */
class ConnectionAnalytics {
    var samples: List<AnalyticsSample> = emptyList(); private set
    private var session: Long? = null
    private var last: Pair<Long, Pair<Long, Long>>? = null

    fun record(s: HelperStatus?, latencyMs: Long?, nowMs: Long = System.currentTimeMillis()): Boolean {
        val st = s ?: return false
        val started = st.connectedSinceMs
        if (st.state == TunnelState.IDLE && samples.lastOrNull()?.state == TunnelState.IDLE) return false
        if (started != null && session != started) { session = started; samples = emptyList(); last = null }
        if (started == null && session == null) return false
        val up = st.state == TunnelState.CONNECTED
        val down = st.downloadBytes ?: samples.lastOrNull()?.downloaded ?: 0
        val upl = st.uploadBytes ?: samples.lastOrNull()?.uploaded ?: 0
        val rate = last?.let { (at, b) ->
            val dt = (nowMs - at).coerceAtLeast(1)
            ((down - b.first).coerceAtLeast(0) * 1000 / dt) to ((upl - b.second).coerceAtLeast(0) * 1000 / dt)
        }
        last = nowMs to (down to upl)
        val duration = started?.let { ((nowMs - it) / 1000).coerceAtLeast(0) } ?: samples.lastOrNull()?.durationSeconds ?: 0
        samples = (samples + AnalyticsSample(nowMs, st.state, latencyMs?.takeIf { up && it >= 0 }, rate?.first?.takeIf { up }, rate?.second?.takeIf { up },
            down, upl, if (up) duration else samples.lastOrNull()?.durationSeconds ?: 0)).filter { nowMs - it.atMs <= 3_600_000L }.takeLast(721)
        return true
    }

    data class Summary(val avgLatency: Long?, val bestLatency: Long?, val peakDown: Long?, val peakUp: Long?, val downloaded: Long, val uploaded: Long,
                       val uptimePercent: Int?, val durationSeconds: Long)

    fun summary(): Summary {
        val lat = samples.mapNotNull { it.latencyMs }
        val connected = samples.count { it.state == TunnelState.CONNECTED }
        return Summary(lat.takeIf { it.isNotEmpty() }?.average()?.toLong(), lat.minOrNull(), samples.mapNotNull { it.downloadBps }.maxOrNull(),
            samples.mapNotNull { it.uploadBps }.maxOrNull(), samples.lastOrNull()?.downloaded ?: 0, samples.lastOrNull()?.uploaded ?: 0,
            if (samples.isEmpty()) null else connected * 100 / samples.size, samples.lastOrNull()?.durationSeconds ?: 0)
    }
}
