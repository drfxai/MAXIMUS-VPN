package com.example.vpn.smart

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The local "network profile" taken in the first seconds of a Connect (Smart Connect, and before the user's own engine
 * pick starts): UDP reachability, Cloudflare over several edges, an SNI-filter hint and a DNS-tampering hint, from one
 * quick [NetworkCapabilityDetector] measurement on the phone's own link.
 *
 * - A reading measured on this network in the last [SmartConnectPlan.READING_MAX_AGE_MS] is reused (no new probes).
 * - Otherwise the probes start and Connect waits at most [WAIT_MS] for them; a slower measurement still lands in
 *   [NetworkCapabilityDetector.last] for the steps that read it later, it just does not hold the Connect up.
 * - Nothing leaves the phone and nothing names the network: the profile holds capabilities, and the network key it is
 *   filed under is the salted local fingerprint of [NetworkIdentity].
 */
object NetworkClassifier {
    /** Longest a Connect waits for the classifier (the brief: "the first ~5 s"). */
    const val WAIT_MS = 5_000L

    enum class Udp(val word: String) { OPEN("UDP answers"), BLOCKED("UDP blocked"), UNKNOWN("UDP not measured") }
    enum class Cloudflare(val word: String) {
        REACHABLE("Cloudflare reachable"), PARTIAL("Cloudflare partly reachable"),
        FILTERED("Cloudflare filtered"), UNKNOWN("Cloudflare not measured")
    }

    data class Summary(
        val udp: Udp,
        val cloudflare: Cloudflare,
        val edgesOk: Int?,
        val edgesTried: Int?,
        /** TLS was cut for filtered names while neutral names on the same addresses passed. */
        val sniFilterHint: Boolean?,
        /** The network's resolver answered a foreign name with a block-page or private address. */
        val dnsPoisoningHint: Boolean?
    ) {
        /** UDP-only engines (WireGuard, MASQUE HTTP/3, WARP-in-WARP) cannot work here. */
        val udpBlocked: Boolean get() = udp == Udp.BLOCKED

        /** One log line, capabilities only: "UDP blocked · Cloudflare partly reachable (1/6 edges) · SNI filter suspected". */
        fun line(): String = listOfNotNull(
            udp.word,
            cloudflare.word + (if (edgesTried != null && edgesTried > 0) " (${edgesOk ?: 0}/$edgesTried edges)" else ""),
            when (sniFilterHint) { true -> "SNI filter suspected"; false -> "no SNI filter seen"; null -> null },
            when (dnsPoisoningHint) { true -> "DNS answers tampered"; false -> "DNS answers clean"; null -> null }
        ).joinToString(" · ")
    }

    /**
     * Pure. UDP is "blocked" only when every direct UDP DNS resolver stayed silent and no QUIC endpoint answered
     * ([com.example.vpn.lab.ExperimentPlanner.udpDead]); Cloudflare is "partial" when some edges answered and others
     * did not (a single fixed edge failing no longer reads as filtered).
     */
    fun summarize(p: NetworkCapabilityProfile?): Summary {
        if (p == null) return Summary(Udp.UNKNOWN, Cloudflare.UNKNOWN, null, null, null, null)
        val udp = when {
            com.example.vpn.lab.ExperimentPlanner.udpDead(p) -> Udp.BLOCKED
            p.udpAvailable == true || p.quicStatus == "QUIC_AVAILABLE" || p.quicStatus == "QUIC_DEGRADED" -> Udp.OPEN
            else -> Udp.UNKNOWN
        }
        val ok = p.cloudflareEdgesOk
        val tried = p.cloudflareEdgesTried
        val cf = when {
            p.cloudflareReachable == true && ok != null && tried != null && ok < tried -> Cloudflare.PARTIAL
            p.cloudflareReachable == true -> Cloudflare.REACHABLE
            p.cloudflareReachable == false -> Cloudflare.FILTERED
            else -> Cloudflare.UNKNOWN
        }
        return Summary(udp, cf, ok, tried, p.sniFiltered, p.dnsManipulated)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var running: Pair<String, Deferred<NetworkCapabilityProfile?>>? = null

    /**
     * The profile for [networkKey] before a Connect: the fresh one already measured here, else a quick measurement,
     * waited for at most [waitMs]. Null when nothing is known in time (the Connect then goes on as before). Never throws.
     */
    suspend fun beforeConnect(context: Context, networkKey: String, waitMs: Long = WAIT_MS,
                              now: Long = System.currentTimeMillis()): NetworkCapabilityProfile? {
        NetworkCapabilityDetector.last?.takeIf { SmartConnectPlan.freshReading(it, networkKey, now) != null }?.let { return it }
        val app = context.applicationContext
        // One measurement per network at a time: a second Connect while one runs waits for the same probes.
        val job = synchronized(this) {
            running?.takeIf { it.first == networkKey && it.second.isActive }?.second
                ?: scope.async {
                    runCatching { NetworkCapabilityDetector.detect(app, NetworkCapabilityDetector.QUICK_TIMEOUT_MS) }.getOrNull()
                }.also { running = networkKey to it }
        }
        return runCatching { withTimeoutOrNull(waitMs) { job.await() } }.getOrNull()
            ?.takeIf { SmartConnectPlan.freshReading(it, networkKey, System.currentTimeMillis()) != null }
    }
}
