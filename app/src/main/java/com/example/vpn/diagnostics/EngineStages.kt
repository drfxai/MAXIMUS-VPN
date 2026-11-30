package com.example.vpn.diagnostics

import com.example.core.SecretRedactor
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.data.model.VlessProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The stages a connect went through, engine by engine, with the errors on the way: shown on the Connection analytics
 * screen while connecting, and written to the app log (which also goes to logcat).
 *
 * 2026-11-25 engine test (V1.0.4 build 175, filtered LTE): Aether, Psiphon, Shir o Khorshid, Lantern and MASQUE HTTP/2
 * each held the tunnel for minutes with no internet, the analytics screen said only "CONNECTING", and logcat had no line
 * from the app. Every published state change now leaves an entry here ([onStateChange]); the service adds the steps
 * a state does not show (engine start, deadline, fallback, filtered-site check) with [record].
 *
 * Entries carry the engine id ("psiphon", "aether/h2", "psiphon→radiance", "xray" for a saved config) and a redacted
 * detail: never a server address, a key or a profile link. Pure apart from the [sink], so it is unit-tested.
 */
object EngineStages {
    data class Entry(
        val at: Long,
        val engine: String,
        val stage: String,
        val detail: String?,
        val error: Boolean
    ) {
        /** One line for the log and logcat. */
        fun line(): String = "$engine · $stage" + (detail?.let { " · $it" } ?: "")
    }

    const val MAX_ENTRIES = 40
    const val MAX_DETAIL = 200

    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()

    /** Where each new entry is also written (the app log, which mirrors to logcat). Set by the VPN service. */
    @Volatile var sink: ((Entry) -> Unit)? = null

    /** A new Connect from the user: the timeline starts again. */
    fun begin(engine: String, now: Long = System.currentTimeMillis()) {
        _entries.value = emptyList()
        record(engine, "connect requested", now = now)
    }

    fun record(engine: String, stage: String, detail: String? = null, error: Boolean = false,
               now: Long = System.currentTimeMillis()) {
        val safe = detail?.takeIf { it.isNotBlank() }?.let { SecretRedactor.redact(it).replace('\n', ' ').take(MAX_DETAIL) }
        val entry = Entry(now, engine, stage, safe, error)
        while (true) {
            val current = _entries.value
            val last = current.lastOrNull()
            // The same stage twice in a row with the same detail says nothing new.
            if (last != null && last.engine == entry.engine && last.stage == entry.stage && last.detail == entry.detail) return
            if (_entries.compareAndSet(current, (current + entry).takeLast(MAX_ENTRIES))) break
        }
        runCatching { sink?.invoke(entry) }
    }

    /** Statuses that are an error or a connection without traffic. */
    private val ERROR_STATUSES = setOf(ConnectionStatus.FAILED, ConnectionStatus.DEGRADED,
        ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED)

    /**
     * Called with every published state: a new status (or a new error, or a new recovery step) becomes an entry.
     * Speed and counter updates change nothing here.
     */
    fun onStateChange(previous: ConnectionState, next: ConnectionState, now: Long = System.currentTimeMillis()) {
        // A new Connect ("preparing") names only the engine it starts: build 177 logged "shirokhorshid · preparing"
        // for an Aether connect because the previous session's profile was still the fallback.
        val engine = engineOf(if (next.status == ConnectionStatus.PREPARING) next.activeProfile else next.activeProfile ?: previous.activeProfile)
        // Build 180 (A5): the Connect tap publishes "preparing" on a copy of the last state, so it still names the previous
        // session's engine ("aether/h2→tor · preparing" before an Aether over Lantern pick). That line is left out;
        // begin() names the engine this Connect starts a moment later.
        if (staleConnectTap(previous, next)) return
        if (next.status != previous.status) {
            val detail = when (next.status) {
                in ERROR_STATUSES -> next.errorMessage ?: next.failureStage?.name
                ConnectionStatus.CONNECTED -> next.pingMs?.let { "verified, $it ms" } ?: "verified"
                else -> null
            }
            record(engine, stageName(next.status), detail, error = next.status in ERROR_STATUSES, now = now)
        } else if (next.status in ERROR_STATUSES && next.errorMessage != null && next.errorMessage != previous.errorMessage) {
            record(engine, stageName(next.status), next.errorMessage, error = true, now = now)
        }
        if (next.recoveryStage != null && next.recoveryStage != previous.recoveryStage) {
            record(engine, "recovery", next.recoveryStage, now = now)
        }
    }

    /** A "preparing" state that still carries the previous session's profile unchanged. Pure. */
    fun staleConnectTap(previous: ConnectionState, next: ConnectionState): Boolean =
        next.status == ConnectionStatus.PREPARING && previous.status != ConnectionStatus.PREPARING &&
            next.activeProfile != null && next.activeProfile === previous.activeProfile

    /** The engine name a new Connect's timeline starts with: "smart" for Smart Connect, whose first engine is not known yet. */
    fun connectLabel(smart: Boolean, profile: VlessProfile?): String = if (smart) SMART else engineOf(profile)
    const val SMART = "smart"

    /** Words for a status, as the analytics screen lists it. */
    fun stageName(status: ConnectionStatus): String = when (status) {
        ConnectionStatus.PREPARING -> "preparing"
        ConnectionStatus.CONNECTING -> "connecting"
        ConnectionStatus.VPN_INTERFACE_ESTABLISHED -> "tunnel created"
        ConnectionStatus.ENGINE_STARTED -> "engine started"
        ConnectionStatus.PROXY_CONNECTING -> "starting proxy"
        ConnectionStatus.VERIFYING -> "verifying traffic"
        ConnectionStatus.TUNNEL_STARTED_CONNECTIVITY_UNVERIFIED -> "tunnel up, no traffic"
        ConnectionStatus.CONNECTED -> "connected"
        ConnectionStatus.DEGRADED -> "degraded"
        ConnectionStatus.RECONNECTING -> "reconnecting"
        ConnectionStatus.DISCONNECTING -> "disconnecting"
        ConnectionStatus.DISCONNECTED -> "disconnected"
        ConnectionStatus.FAILED -> "failed"
        ConnectionStatus.SWITCHING -> "switching"
        ConnectionStatus.NETWORK_CHANGED -> "network changed"
    }

    /**
     * Build 183 (Build 182 device test): Unlock DNS runs no engine profile and its stages were logged as "none". Set to
     * "unlock" while an Unlock start runs and back to "none" for any other start.
     */
    @Volatile var noProfileEngine: String = "none"

    /** The engine a profile runs on, without anything that identifies a server. */
    fun engineOf(profile: VlessProfile?): String {
        if (profile == null) return noProfileEngine
        val chain = runCatching { com.example.vpn.sidecar.ChainRunner.readChain(profile) }.getOrNull()
        if (chain != null) return chain.hops.joinToString("→") { it.engineId }
        val id = com.example.vpn.sidecar.EngineUdp.engineId(profile)
        if (id.isBlank()) return "xray"
        if (id == com.example.vpn.sidecar.AetherSidecar.ID) {
            val base = "$id/${com.example.vpn.sidecar.EngineUdp.aetherCarrier(profile)}"
            // Build 179 (N7): "Aether over Lantern" was logged as plain "aether/h2"; a hop after Aether is named as a chain.
            val extras = runCatching { com.example.vpn.engine.ProfileExtras.read(profile) }.getOrNull() ?: return base
            if (com.example.vpn.sidecar.LanternRelayHop.requested(extras)) return "$base→${com.example.vpn.sidecar.RadianceSidecar.id}"
            if (extras.optString("psiphon", "off") != "off") return "$base→${com.example.vpn.sidecar.PsiphonSidecar.ID}"
            if (extras.optString("tor", "off") != "off") return "$base→${com.example.vpn.sidecar.TorSidecar.ID}"
            return base
        }
        // Build 183: Serverless + Lantern was filed under "Serverless Direct" in Diagnostics.
        if (id == com.example.vpn.sidecar.ServerlessSidecar.ID && runCatching {
                com.example.vpn.engine.ProfileExtras.read(profile).optBoolean(com.example.vpn.sidecar.ServerlessSidecar.KEY_LANTERN_FALLBACK)
            }.getOrDefault(false)) return "$id→${com.example.vpn.sidecar.RadianceSidecar.id}"
        return id
    }

    internal fun resetForTest() {
        _entries.value = emptyList()
        sink = null
    }
}
