package com.example.vpn.tunnels

import android.content.Context
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.vpn.autopilot.CarrierRanker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Build 229: feeds the session's own measurements into [CarrierRanker.shared] (per network, per config) and the Tunnels
 * tab's throughput sparklines ([samples]), and keeps the ranker's memory across restarts. Verified traffic with a ping
 * and a download rate is a success; a failed attempt, a degraded session or a switch away is a failure of that config.
 * Sampled at most every [SAMPLE_MS] per config; the network key is re-read every [NETWORK_TTL_MS].
 */
object TunnelTelemetry {
    const val SAMPLE_MS = 15_000L
    const val NETWORK_TTL_MS = 30_000L
    private const val SAVE_MS = 60_000L
    private const val PREFS = "carrier_ranker"
    private const val KEY = "book"

    val samples = SampleRing(40)
    @Volatile private var started = false
    private val lastSample = HashMap<String, Long>()
    private var lastFailedAttempt: String? = null
    private var lastDegradedAttempt: String? = null
    private var netKey: Pair<String, Long>? = null
    private var lastSave = 0L

    /** Pure step, for tests: what one state means for [ranker] on [network] at [now]. */
    @Synchronized
    fun observe(state: ConnectionState, network: String, now: Long, ranker: CarrierRanker = CarrierRanker.shared) {
        val profile = state.activeProfile
        when (state.status) {
            ConnectionStatus.CONNECTED -> {
                val id = profile?.id ?: return
                if (now - (lastSample[id] ?: 0L) < SAMPLE_MS) return
                lastSample[id] = now
                val bps = state.downloadSpeedBps.takeIf { it > 0 }?.let { it * 8 }
                ranker.success(network, id, state.pingMs, bps)
                samples.add(id, bps ?: 0L)
            }
            ConnectionStatus.DEGRADED -> {
                val id = profile?.id ?: return
                if (state.attemptId != null && state.attemptId == lastDegradedAttempt) return
                lastDegradedAttempt = state.attemptId
                ranker.failure(network, id)
            }
            ConnectionStatus.FAILED -> {
                val id = state.attemptedProfileId ?: profile?.id ?: return
                if (state.attemptId != null && state.attemptId == lastFailedAttempt) return
                lastFailedAttempt = state.attemptId
                ranker.failure(network, id)
            }
            else -> Unit
        }
    }

    /** Starts the collector once for the app process and loads the ranker's saved memory. */
    fun start(context: Context, states: StateFlow<ConnectionState>) {
        if (started) return
        started = true
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching { prefs.getString(KEY, null)?.let { CarrierRanker.shared.load(JSONObject(it)) } }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            states.collect { s ->
                runCatching {
                    val now = System.currentTimeMillis()
                    val net = netKey?.takeIf { now - it.second < NETWORK_TTL_MS }?.first
                        ?: com.example.vpn.netaware.NetworkAware.key(app).also { netKey = it to now }
                    observe(s, net, now)
                    if (now - lastSave > SAVE_MS) {
                        lastSave = now
                        prefs.edit().putString(KEY, CarrierRanker.shared.toJson().toString()).apply()
                    }
                }
            }
        }
    }

    /** The phone's network key as last read (for the Tunnels tab), or null before the first read. */
    fun network(): String? = netKey?.first
}
