package com.example.vpn

import com.example.data.model.ServerTestResult
import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.vless.VlessValidator
import com.example.xray.RealDelayProbe
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket

object ServerTester {

    /** A real request through a proxy takes several round trips; below this it is rated fast. */
    const val REAL_DELAY_FAST_MS = 1000L

    /**
     * Tests the server. When the VPN's Xray core is idle this is a real request through the proxy
     * ([RealDelayProbe]), so a dead config is reported as unavailable even if its server answers.
     * Otherwise it falls back to the transport probe below, which only shows the server is reachable.
     */
    suspend fun testServer(
        profile: VlessProfile,
        timeoutMs: Int = 4000,
        protectSocket: ((Socket) -> Boolean)? = null
    ): ServerTestResult = testServers(listOf(profile), timeoutMs, protectSocket).first()

    /**
     * What a test does when the real request was not run for a config ([RealDelayProbe.Outcome.NotRun], or no outcome
     * because the config never reaches the Xray core). Pure.
     */
    internal enum class NotRunAction {
        /** The VPN's own core runs: the server in use reports its tunnel ping, the rest are not measured. */
        TUNNEL_RUNS,
        /** Nothing is reported (the run was stopped). */
        NOT_MEASURED,
        /** The reachability handshake, shown as a "TCP" time ([ServerTestStatus.Available.viaTcp]), never as latency. */
        TCP_LABELED,
        /** The real test itself broke (libXray refused the batch, gave no result, failed to load): a failure. */
        FAILED,
    }

    internal fun notRunAction(reason: String?, realOnly: Boolean, protectedSocket: Boolean): NotRunAction = when {
        reason == RealDelayProbe.CORE_RUNNING && !protectedSocket -> NotRunAction.TUNNEL_RUNS
        reason == RealDelayProbe.STOPPED -> if (realOnly) NotRunAction.NOT_MEASURED else NotRunAction.TCP_LABELED
        // Configs Xray cannot carry (another engine's program, the Kotlin tunnel): only a handshake can be checked here.
        reason == null || reason == RealDelayProbe.ENGINE_CARRIED -> NotRunAction.TCP_LABELED
        realOnly -> NotRunAction.FAILED
        else -> NotRunAction.TCP_LABELED
    }

    /** Whether a not-run outcome may be retried on its own (a whole batch refused by libXray for one bad config). */
    internal fun retryAlone(outcome: RealDelayProbe.Outcome?): Boolean =
        outcome is RealDelayProbe.Outcome.NotRun && outcome.reason != RealDelayProbe.CORE_RUNNING &&
            outcome.reason != RealDelayProbe.STOPPED && outcome.reason != RealDelayProbe.ENGINE_CARRIED

    /**
     * Batch form of [testServer]; real-delay probes run up to five configs at a time.
     *
     * [realOnly] ("Ping all"): every latency shown is a real request through the config. When libXray refuses a
     * batch, each config is retried alone once, and a config whose real test still did not run is reported as failed,
     * never replaced by a TCP handshake to its (often CDN) address, which answered in a few ms for dead configs.
     */
    suspend fun testServers(
        profiles: List<VlessProfile>,
        timeoutMs: Int = 4000,
        protectSocket: ((Socket) -> Boolean)? = null,
        realOnly: Boolean = false
    ): List<ServerTestResult> = withContext(Dispatchers.IO) { testServersBlocking(profiles, timeoutMs, protectSocket, realOnly) }

    /** [testServers] on the calling thread (a blocking call), so [Abandonable] can leave it behind on Stop. */
    internal fun testServersBlocking(
        profiles: List<VlessProfile>,
        timeoutMs: Int = 4000,
        protectSocket: ((Socket) -> Boolean)? = null,
        realOnly: Boolean = false
    ): List<ServerTestResult> {
        val invalid = profiles.associate { it.id to validationError(it) }
        // Xray refuses plain VLESS to a public address; those servers run on the Kotlin tunnel, so
        // they get the reachability probe.
        val valid = profiles.filter {
            invalid[it.id] == null && !com.example.vpn.engine.EngineSelectionPolicy.usesKotlinPacketTunnel(it) &&
                !com.example.vpn.health.LatencyExempt.exempt(it)
        }
        val outcomes = if (valid.isEmpty()) emptyList()
        else RealDelayProbe.measure(valid, realDelayTimeoutSec(timeoutMs)).let { first ->
            if (!realOnly || valid.size < 2 || first.none(::retryAlone)) first
            else first.mapIndexed { i, o -> if (retryAlone(o)) RealDelayProbe.measure(valid[i], realDelayTimeoutSec(timeoutMs)) else o }
        }
        val real = valid.zip(outcomes).toMap()
        return profiles.map { profile ->
            invalid[profile.id]?.let { msg ->
                XrayLogManager.w("SERVER", "Validation check failed for '${profile.name}': $msg")
                return@map ServerTestResult(serverId = profile.id, status = ServerTestStatus.InvalidConfig(msg))
            }
            if (com.example.vpn.health.LatencyExempt.exempt(profile)) {
                XrayLogManager.d("SERVER", "'${profile.name}' is not latency-tested: ${com.example.vpn.health.LatencyExempt.REASON}.")
                return@map ServerTestResult(serverId = profile.id, status = ServerTestStatus.Idle)
            }
            when (val outcome = real[profile]) {
                is RealDelayProbe.Outcome.Delay -> {
                    val fast = outcome.latencyMs < REAL_DELAY_FAST_MS
                    XrayLogManager.i("SERVER", "Server '${profile.name}' carried a real request in ${outcome.latencyMs}ms (Status: ${if (fast) "EXCELLENT" else "SLOW"})")
                    ServerTestResult(profile.id, if (fast) ServerTestStatus.Available(outcome.latencyMs) else ServerTestStatus.Slow(outcome.latencyMs))
                }
                is RealDelayProbe.Outcome.Failed -> {
                    XrayLogManager.w("SERVER", "Server '${profile.name}' did not carry a request through the proxy: ${outcome.reason}")
                    ServerTestResult(profile.id, ServerTestStatus.Unavailable("No traffic through the proxy: ${outcome.reason}"))
                }
                is RealDelayProbe.Outcome.NotRun, null -> {
                    val reason = (outcome as? RealDelayProbe.Outcome.NotRun)?.reason
                    when (notRunAction(reason, realOnly, protectSocket != null)) {
                        // An unprotected check while the VPN runs goes through the tunnel: it measures the
                        // current server's exit, which cannot reach many servers (a Cloudflare Worker exit
                        // cannot open Cloudflare addresses), so a working server would be reported as down.
                        NotRunAction.TUNNEL_RUNS -> whileTunnelRuns(profile, com.example.vpn.VpnController.connectionState.value)
                        NotRunAction.NOT_MEASURED -> ServerTestResult(profile.id, ServerTestStatus.Idle)
                        NotRunAction.FAILED -> {
                            XrayLogManager.w("SERVER", "Real-delay test for '${profile.name}' did not run ($reason); reported as failed, not as a handshake time.")
                            ServerTestResult(profile.id, ServerTestStatus.Unavailable("$REAL_TEST_FAILED: $reason"))
                        }
                        NotRunAction.TCP_LABELED -> {
                            XrayLogManager.d("SERVER", "Real-delay test not run for '${profile.name}' (${reason ?: "not an Xray config"}); checking reachability only (TCP).")
                            testTransport(profile, timeoutMs, protectSocket)
                        }
                    }
                }
            }
        }
    }

    /** The two tests a node offers, on its own (long-press menu) and for "Ping all" (same code path). */
    enum class PingMethod {
        /** A TCP (and TLS / WebSocket) handshake to the server, outside the VPN. Shown labelled "TCP", never stored. */
        TCP,
        /** A real HTTP request through the config (libXray), as the per-node "Real delay". */
        REAL_DELAY,
    }

    /** Longest a TCP ping of one node may take before it reads "Timeout" (DNS + TCP + TLS + WebSocket). */
    const val TCP_PING_TIMEOUT_MS = 5000
    /** Per-node budget of the TCP ping, counted from when that node starts. */
    const val TCP_PING_BUDGET_MS = 8_000L
    /**
     * Per-node budget of a real-delay test, counted from when that node holds the probe (libXray runs one test
     * at a time): two targets of [realDelayTimeoutSec] each plus resolving the name and building the config.
     */
    const val REAL_DELAY_BUDGET_MS = 25_000L

    /**
     * Sockets the TCP ping opens; the VPN service installs one that keeps them outside the tunnel, so a TCP ping
     * measures the phone's own path to the server even while the VPN is on.
     */
    @Volatile var tcpSocketProtector: ((Socket) -> Boolean)? = null

    /** libXray holds one lock for every real-delay test, so they are taken one at a time and each timed from its start. */
    private val realDelayGate = kotlinx.coroutines.sync.Mutex()

    /**
     * One node, one method: the single code path of the long-press "TCP ping" / "Real delay" and of "Ping all".
     * Cancelling returns at once (the blocking test is left behind and sends nothing more); a node over its budget
     * reads "Timeout".
     */
    suspend fun ping(profile: VlessProfile, method: PingMethod): ServerTestResult = when (method) {
        PingMethod.TCP -> kotlinx.coroutines.withTimeoutOrNull(TCP_PING_BUDGET_MS) {
            Abandonable.run { tcpPingBlocking(profile, TCP_PING_TIMEOUT_MS) }
        } ?: timedOut(profile, TCP_PING_BUDGET_MS)
        PingMethod.REAL_DELAY -> realDelayGate.withLock {
            kotlinx.coroutines.withTimeoutOrNull(REAL_DELAY_BUDGET_MS) {
                Abandonable.run { testServersBlocking(listOf(profile), 4000).first() }
            } ?: timedOut(profile, REAL_DELAY_BUDGET_MS)
        }
    }

    internal fun timedOut(profile: VlessProfile, budgetMs: Long) =
        ServerTestResult(profile.id, ServerTestStatus.Unavailable("Timed out (${budgetMs / 1000} s)"))

    /** The TCP ping: validation, then the reachability handshake only (never a real request). Blocking. */
    internal fun tcpPingBlocking(profile: VlessProfile, timeoutMs: Int): ServerTestResult {
        validationError(profile)?.let { return ServerTestResult(profile.id, ServerTestStatus.InvalidConfig(it)) }
        if (com.example.vpn.health.LatencyExempt.exempt(profile)) return ServerTestResult(profile.id, ServerTestStatus.Idle)
        return testTransport(profile, timeoutMs, tcpSocketProtector)
    }

    /** The start of the reason a config gets when its real test could not run at all in "Ping all". */
    const val REAL_TEST_FAILED = "Real test failed"

    /**
     * The result for [profile] while the VPN's core runs and no real test is possible: the server in use
     * reports the latency of the last request verified through the tunnel; any other server is not
     * measured ([ServerTestStatus.Idle]) rather than reported as down.
     */
    internal fun whileTunnelRuns(profile: VlessProfile, state: com.example.data.model.ConnectionState): ServerTestResult {
        val active = state.activeProfile
        val ping = state.pingMs
        if (state.isConnected && ping != null && active != null && active.effectiveFingerprint == profile.effectiveFingerprint) {
            return ServerTestResult(profile.id, if (ping < REAL_DELAY_FAST_MS) ServerTestStatus.Available(ping) else ServerTestStatus.Slow(ping))
        }
        com.example.vpn.diagnostics.ConnectionMetrics.notTestedWhileConnected.incrementAndGet()
        XrayLogManager.d("SERVER", "'${profile.name}' not tested while the VPN is on; disconnect to test it on this network.")
        return ServerTestResult(profile.id, ServerTestStatus.Idle)
    }

    /** A request through a Cloudflare Worker on a filtered network often needs several seconds. */
    internal fun realDelayTimeoutSec(timeoutMs: Int): Int = ((timeoutMs + 999) / 1000).coerceAtLeast(8)

    private fun validationError(profile: VlessProfile): String? = try {
        VlessValidator.validate(profile)
        com.example.vpn.engine.RuntimeCapabilities.requireSupported(profile)
        null
    } catch (e: Exception) {
        e.localizedMessage ?: "Invalid configuration"
    }

    private val DNS_TUNNEL_ENGINES = setOf(
        com.example.vpn.sidecar.DnsttSidecar.ID, com.example.vpn.sidecar.CottenDnsSidecar.ID,
        com.example.vpn.sidecar.SoarSidecar.ID, com.example.vpn.sidecar.SlipstreamSidecar.ID,
        com.example.vpn.sidecar.VaydnsSidecar.ID
    )

    internal fun isDnsTunnel(profile: VlessProfile): Boolean =
        com.example.vpn.sidecar.Sidecars.forProfile(profile)?.id in DNS_TUNNEL_ENGINES

    /**
     * Reachability probe: DNS, TCP, TLS and WebSocket upgrade. It does not authenticate a proxy
     * request, so a Cloudflare Worker config passes it even when it carries no traffic.
     */
    private fun testTransport(
        profile: VlessProfile,
        timeoutMs: Int,
        protectSocket: ((Socket) -> Boolean)?
    ): ServerTestResult {
        if (profile.protocolType == com.example.data.model.ProtocolType.HYSTERIA2 ||
            profile.protocolType == com.example.data.model.ProtocolType.WIREGUARD
        ) {
            // A UDP server answers no TCP or TLS probe; only a request through the proxy tells.
            XrayLogManager.d("SERVER", "Skipping the reachability check for UDP server '${profile.name}'; it is tested with a real request while the VPN is off.")
            return ServerTestResult(serverId = profile.id, status = ServerTestStatus.Idle)
        }
        if (isDnsTunnel(profile)) {
            // The address is the delegated tunnel name: it has no A record and no TCP listener, so a
            // lookup or connect would report a working tunnel as down. Only a request through it tells.
            XrayLogManager.d("SERVER", "Skipping the reachability check for DNS tunnel '${profile.name}'; it is tested with a real request through its engine.")
            return ServerTestResult(serverId = profile.id, status = ServerTestStatus.Idle)
        }
        XrayLogManager.d("SERVER", "Initiating reachability check for '${profile.name}' (${profile.address}:${profile.port}, transport=${profile.transport}, sec=${profile.security})...")

        val startTime = System.nanoTime()
        var socket: Socket? = null
        var sslSocket: SSLSocket? = null

        return try {
            // Stage 1: DNS Resolution
            val inetAddress = InetAddress.getByName(profile.address)

            // Stage 2: TCP Handshake
            socket = Socket()
            check(protectSocket?.invoke(socket) != false) { "VPN socket protection failed" }
            socket.soTimeout = timeoutMs
            val socketAddress = InetSocketAddress(inetAddress, profile.port)
            socket.connect(socketAddress, timeoutMs)

            val tcpLatency = ((System.nanoTime() - startTime) / 1_000_000).coerceAtLeast(1)

            // Stage 3: TLS / Handshake Test if configured
            val sslLatency = if (profile.security.equals("tls", ignoreCase = true)) {
                val sslContext = SSLContext.getDefault()
                val sslFactory = sslContext.socketFactory
                val sniHost = profile.sni.ifBlank { profile.host.ifBlank { profile.address } }
                sslSocket = sslFactory.createSocket(socket, sniHost, profile.port, true) as SSLSocket
                sslSocket.soTimeout = timeoutMs

                val sslParams = SSLParameters().apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    if (sniHost.isNotBlank() && !sniHost.contains(':') && !sniHost.matches(Regex("[0-9.]+"))) {
                        serverNames = listOf(SNIHostName(sniHost))
                    }
                }
                sslSocket.sslParameters = sslParams
                sslSocket.startHandshake()
                ((System.nanoTime() - startTime) / 1_000_000).coerceAtLeast(1)
            } else {
                tcpLatency
            }

            // Stage 4: WebSocket Handshake Validation if transport is WS
            val finalLatency = if (profile.transport.equals("ws", ignoreCase = true)) {
                com.example.vpn.tunnel.WebSocketHandshake.perform(sslSocket ?: socket, profile, timeoutMs)
                ((System.nanoTime() - startTime) / 1_000_000).coerceAtLeast(1)
            } else {
                sslLatency
            }

            // A handshake time, not a request through the proxy: labelled TCP wherever it is shown.
            val status = if (finalLatency < 350) {
                ServerTestStatus.Available(finalLatency, viaTcp = true)
            } else {
                ServerTestStatus.Slow(finalLatency, viaTcp = true)
            }

            XrayLogManager.i("SERVER", "Server '${profile.name}' is reachable in ${finalLatency}ms (handshake only, not a proxy request; Status: ${if (finalLatency < 350) "EXCELLENT" else "SLOW"})")

            ServerTestResult(serverId = profile.id, status = status)
        } catch (e: java.net.SocketTimeoutException) {
            val err = "Connection timed out (${timeoutMs}ms)"
            XrayLogManager.w("SERVER", "Health check timeout for '${profile.name}' (${profile.address}:${profile.port}) after ${timeoutMs}ms")
            ServerTestResult(
                serverId = profile.id,
                status = ServerTestStatus.Unavailable(err)
            )
        } catch (e: java.net.UnknownHostException) {
            val err = "DNS resolution failed for '${profile.address}'"
            XrayLogManager.w("SERVER", "Health check DNS resolution failure for '${profile.name}': $err")
            ServerTestResult(
                serverId = profile.id,
                status = ServerTestStatus.Unavailable(err)
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            val err = e.localizedMessage ?: "Connection refused"
            XrayLogManager.w("SERVER", "Health check connection failed for '${profile.name}' (${profile.address}:${profile.port}): $err", e)
            ServerTestResult(
                serverId = profile.id,
                status = ServerTestStatus.Unavailable(err)
            )
        } finally {
            try { sslSocket?.close() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
        }
    }

}
