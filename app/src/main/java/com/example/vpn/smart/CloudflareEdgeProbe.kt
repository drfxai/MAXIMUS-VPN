package com.example.vpn.smart

import android.net.Network
import com.example.vpn.smart.NetworkCapabilityDetector.TlsOutcome
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Cloudflare reachability over several edges, not one fixed address (2026-12-03 tests on two filtered networks: the
 * single 1.1.1.1 handshake failed, so Aether got its short cf=0 check, while Cloudflare by host name answered 3/3 and
 * one of three fixed edges answered). Cloudflare serves every proxied name on its anycast edges, so a verified handshake
 * to any one of them shows Cloudflare is reachable from this link.
 *
 * Edges tried at the same time:
 * - fixed IP literals with a name their certificate covers ([FIXED]): no DNS needed;
 * - the addresses the network's own DNS gives for [RESOLVED_NAMES] (at most [MAX_RESOLVED], block-page answers and
 *   addresses already in [FIXED] dropped): these are the edges a browser on this network would really use.
 *
 * Nothing is stored: only the counts reach the profile ([NetworkCapabilityProfile.cloudflareEdgesOk]/[NetworkCapabilityProfile.cloudflareEdgesTried]).
 */
object CloudflareEdgeProbe {
    /** (IPv4 literal, a name its certificate covers). */
    internal val FIXED: List<Pair<ByteArray, String>> = listOf(
        byteArrayOf(1, 1, 1, 1) to "one.one.one.one",
        byteArrayOf(1, 0, 0, 1) to "one.one.one.one",
        byteArrayOf(104, 16, 132.toByte(), 229.toByte()) to "www.cloudflare.com",
        byteArrayOf(104, 16, 123, 96) to "www.cloudflare.com"
    )

    /** Cloudflare-hosted names whose DNS answers on this network give more edges to try. */
    internal val RESOLVED_NAMES = listOf("www.cloudflare.com", "speed.cloudflare.com")
    const val MAX_RESOLVED = 3

    data class Result(
        /** Edges whose verified TLS handshake completed. */
        val ok: Int,
        /** Edges that were really tried (a handshake started or a connection was attempted). */
        val tried: Int,
        /** true: at least one edge answered; false: every tried edge failed; null: nothing could be tried. */
        val reachable: Boolean?
    )

    /**
     * The verdict over every tried edge. Any verified handshake means reachable; edges that never ran (no DNS answer, the
     * socket was not allowed) do not count. A wrong certificate counts as a failure (a middlebox answering for Cloudflare).
     * Pure.
     */
    internal fun verdict(outcomes: List<TlsOutcome>): Result {
        val tried = outcomes.filter { it != TlsOutcome.NOT_RUN }
        val ok = tried.count { it == TlsOutcome.COMPLETED }
        return Result(ok, tried.size, when {
            ok > 0 -> true
            tried.isEmpty() -> null
            else -> false
        })
    }

    /** The resolved addresses worth a handshake: IPv4, not a block-page answer, not already a fixed edge, at most [MAX_RESOLVED]. Pure. */
    fun resolvedEdges(answers: List<InetAddress>, fixed: List<ByteArray> = FIXED.map { it.first }): List<InetAddress> =
        answers.asSequence()
            .filter { it is Inet4Address && !com.example.vpn.EndpointResolver.isBlockedAnswer(it) }
            .filter { a -> fixed.none { it.contentEquals(a.address) } }
            .distinctBy { it.hostAddress }
            .take(MAX_RESOLVED)
            .toList()

    /**
     * Measures on [network] (the phone's own link). Blocking, at most about 2 × [timeoutMs] + 1 s: the fixed edges and
     * the DNS lookups start together; it returns as soon as one edge answers. An edge still running at the deadline
     * counts as failed (silence is what a filter looks like).
     */
    internal fun probe(network: Network, timeoutMs: Int): Result = probeWith(timeoutMs,
        tls = { a, sni, t -> NetworkCapabilityDetector.literalTls(network, a, sni, timeoutMs = t) },
        resolve = { host -> network.getAllByName(host).toList() })

    /** [probe] with the handshake and the lookup supplied (tests). */
    internal fun probeWith(timeoutMs: Int, tls: (InetAddress, String, Int) -> TlsOutcome,
                           resolve: (String) -> List<InetAddress>): Result {
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "cf-edge-probe").apply { isDaemon = true } }
        val service = ExecutorCompletionService<List<TlsOutcome>>(pool)
        var tasks = 0
        val fixedTasks = mutableListOf<java.util.concurrent.Future<List<TlsOutcome>>>()
        try {
            FIXED.forEach { (ip, sni) ->
                fixedTasks += service.submit { listOf(tls(InetAddress.getByAddress(ip), sni, timeoutMs)) }
                tasks++
            }
            // One task per name: resolve on the physical network, then shake hands with what it answered.
            RESOLVED_NAMES.forEach { host ->
                service.submit {
                    val answers = runCatching { resolve(host) }.getOrDefault(emptyList())
                    resolvedEdges(answers).take(MAX_RESOLVED / RESOLVED_NAMES.size + 1).map { tls(it, host, timeoutMs) }
                }
                tasks++
            }
            val outcomes = mutableListOf<TlsOutcome>()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2L * timeoutMs + 1_000L)
            var received = 0
            while (received < tasks) {
                val left = deadline - System.nanoTime()
                val done = (if (left > 0) service.poll(left, TimeUnit.NANOSECONDS) else null) ?: break
                received++
                outcomes += runCatching { done.get() }.getOrDefault(emptyList())
                if (TlsOutcome.COMPLETED in outcomes) return verdict(outcomes)
            }
            val silent = fixedTasks.count { !it.isDone }
            // Only fixed-edge tasks are known to be real attempts when they hang; a hanging name lookup tried nothing.
            return verdict(outcomes + List(silent) { TlsOutcome.INTERFERED })
        } finally {
            pool.shutdownNow()
        }
    }
}
