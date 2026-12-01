package com.drfxai.maximus.core.lab

import com.drfxai.maximus.core.hub.NodeTraits
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol

/**
 * The Android protocol test (app/.../vpn/lab/ProtocolLab), on the user's saved configs: which protocol families work on
 * this network, ranked by success, median latency and jitter. Android's "create test configs on your 3X-UI server"
 * mode belongs to the Panels section, which the Windows app does not include.
 */
enum class LabFamily(val displayName: String, val transportLabel: String, val network: String = "TCP") {
    REALITY("REALITY", "TCP · looks like a real website"),
    XHTTP("XHTTP + REALITY", "TCP · split HTTP"),
    HYSTERIA2("Hysteria2", "UDP · QUIC", "UDP"),
    WIREGUARD("WireGuard", "UDP · VPN tunnel", "UDP"),
    HTTPUPGRADE("HTTPUpgrade", "TCP · CDN ready"),
    WEBSOCKET("WebSocket", "TCP · CDN ready"),
    CDN("TLS Web / CDN", "TLS · WebSocket, HTTP or gRPC"),
    VLESS_TCP("VLESS TCP", "TCP · direct transport"),
    VMESS("VMess", "TCP · VMess"),
    TROJAN("Trojan", "TCP · TLS"),
    SHADOWSOCKS("Shadowsocks", "TCP · encrypted proxy"),
    OTHER("Other", "Saved proxy config");

    companion object {
        private val CDN_TRANSPORTS = setOf("ws", "grpc", "xhttp", "splithttp", "httpupgrade", "http", "h2")

        fun of(n: Node): LabFamily {
            val security = NodeTraits.security(n)
            val transport = NodeTraits.transport(n)
            return when {
                n.protocol == NodeProtocol.HYSTERIA2 || n.protocol == NodeProtocol.TUIC -> HYSTERIA2
                n.protocol == NodeProtocol.WIREGUARD -> WIREGUARD
                security == "reality" && transport in setOf("xhttp", "splithttp") -> XHTTP
                security == "reality" -> REALITY
                n.protocol == NodeProtocol.TROJAN -> TROJAN
                n.protocol == NodeProtocol.VMESS -> VMESS
                n.protocol == NodeProtocol.SHADOWSOCKS -> SHADOWSOCKS
                security == "tls" && transport in CDN_TRANSPORTS -> CDN
                transport == "httpupgrade" -> HTTPUPGRADE
                transport == "ws" -> WEBSOCKET
                n.protocol == NodeProtocol.VLESS && transport in setOf("", "tcp") -> VLESS_TCP
                else -> OTHER
            }
        }
    }
}

enum class LabPriority { BALANCED, FASTEST, MOST_STABLE }

/** The outcome for one family. [latenciesMs] holds one entry per round; null means that round failed. */
data class LabResult(val family: LabFamily, val node: Node?, val latenciesMs: List<Long?>, val score: Int, val note: String = "", val skippedRounds: Int = 0) {
    val successes: Int get() = latenciesMs.count { it != null }
    val works: Boolean get() = successes > 0
    val measuredRounds: Int get() = latenciesMs.size - skippedRounds
    val wasMeasured: Boolean get() = measuredRounds > 0
    val medianMs: Long? get() = latenciesMs.filterNotNull().sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
    val jitterMs: Long? get() = latenciesMs.filterNotNull().let { if (it.size < 2) null else it.max() - it.min() }
}

class ProtocolLab(
    /** One round: a real request through each config; null = failed, NOT_RUN = the test could not run for it. */
    private val measure: (List<Node>) -> List<Long?>,
) {
    data class Progress(val done: Int, val total: Int)

    fun runOnSaved(nodes: List<Node>, rounds: Int = DEFAULT_ROUNDS, priority: LabPriority = LabPriority.BALANCED, perFamily: Int = 3,
                   now: Long = System.currentTimeMillis(), cancelled: () -> Boolean = { false }, onProgress: (Progress) -> Unit = {}): List<LabResult> {
        val candidates = nodes.groupBy { LabFamily.of(it) }.mapValues { (_, list) ->
            list.sortedWith(compareBy<Node> { recent(it, now) ?: Long.MAX_VALUE }).take(perFamily)
        }
        val flat = candidates.values.flatten()
        // One entry per round for every config (Android parity): a round that did not run for a config (cancelled, or
        // [NOT_RUN] from [measure]) is a null entry counted in skippedRounds, so it is never read as "no answer".
        val samples = List(flat.size) { mutableListOf<Long?>() }
        val skipped = IntArray(flat.size)
        if (flat.isNotEmpty()) for (round in 0 until rounds) {
            if (cancelled()) { flat.indices.forEach { samples[it] += null; skipped[it]++ }; continue }
            onProgress(Progress(round, rounds))
            val r = measure(flat)
            flat.indices.forEach { i ->
                val v = if (i < r.size) r[i] else NOT_RUN
                if (v == NOT_RUN) { samples[i] += null; skipped[i]++ } else samples[i] += v
            }
        }
        onProgress(Progress(rounds, rounds))
        val measured = flat.mapIndexed { i, n ->
            val res = LabResult(LabFamily.of(n), n, samples[i], 0, skippedRounds = skipped[i])
            res.copy(score = score(res, priority), note = if (res.works) "" else if (res.wasMeasured) "No answer from this config" else "Test did not run")
        }
        val best = flat.indices.groupBy { LabFamily.of(flat[it]) }.map { (family, idx) -> rank(idx.map { measured[it] }).first().copy(family = family) }
        return rank(best)
    }

    private fun recent(n: Node, now: Long): Long? = n.lastLatencyMs?.takeIf { n.lastTestOk == true && (n.lastTestAt ?: 0L) > now - RECENT_MS }

    companion object {
        const val DEFAULT_ROUNDS = 3
        /** What [measure] returns for a config the round did not test (stopped, engine missing): not a failure. */
        const val NOT_RUN = -1L
        private const val RECENT_MS = 24 * 60 * 60 * 1000L

        fun rank(results: List<LabResult>): List<LabResult> = results.sortedWith(
            compareByDescending<LabResult> { it.works }.thenByDescending { it.score }.thenByDescending { it.wasMeasured }.thenBy { it.medianMs ?: Long.MAX_VALUE })

        fun score(result: LabResult, priority: LabPriority): Int {
            val median = result.medianMs ?: return 0
            val rounds = result.measuredRounds.coerceAtLeast(1)
            val success = result.successes * 100.0 / rounds
            val latency = when { median <= 80 -> 100.0; median >= 1500 -> 0.0; else -> 100.0 * (1500 - median) / (1500 - 80) }
            val jitter = (100.0 - (result.jitterMs ?: 0L) / 4.0).coerceIn(0.0, 100.0)
            val (ws, wl, wj) = when (priority) {
                LabPriority.BALANCED -> Triple(0.45, 0.4, 0.15)
                LabPriority.FASTEST -> Triple(0.3, 0.6, 0.1)
                LabPriority.MOST_STABLE -> Triple(0.6, 0.15, 0.25)
            }
            return (success * ws + latency * wl + jitter * wj).toInt().coerceIn(1, 100)
        }

        fun rescore(results: List<LabResult>, priority: LabPriority): List<LabResult> =
            rank(results.map { it.copy(score = if (it.works) score(it, priority) else 0) })
    }
}
