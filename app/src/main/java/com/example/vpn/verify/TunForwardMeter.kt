package com.example.vpn.verify

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * TUN-side evidence for a session whose app is excluded from its own VPN (every separate engine program).
 *
 * The TUN is read by the in-process Xray core, whose only outbound for such a session is a SOCKS connection to the
 * engine program's loopback port. This meter is a transparent byte relay placed on that hop: Xray dials
 * 127.0.0.1:[port], the meter dials the engine's port and copies bytes both ways, counting them. The app's own checks
 * go straight to the engine's port and never pass through here, so everything counted is traffic the TUN forwarded
 * for other apps. Only TCP is relayed (SOCKS UDP datagrams go to the engine's own UDP port and are not counted).
 *
 * The relay adds no protocol of its own and holds no state beyond the counters: if it cannot start, the session
 * runs without it (`tun.forwarded` is then "unavailable").
 */
class TunForwardMeter private constructor(
    private val server: ServerSocket,
    private val upstream: InetSocketAddress,
    private val connectTimeoutMs: Int,
    private val clock: () -> Long
) : Closeable {

    /** Cumulative counters since the meter started. down = engine → TUN, up = TUN → engine. */
    data class Snapshot(
        val at: Long,
        val startedAt: Long,
        val downBytes: Long,
        val upBytes: Long,
        /** TCP connections the TUN opened to the engine. */
        val flows: Int,
        val activeFlows: Int,
        /** Flows that brought back more than a SOCKS handshake (> [DATA_FLOW_BYTES] down). */
        val dataFlows: Int,
        /** The engine's port refused or did not answer: the TUN → engine hop is broken. */
        val engineUnreachable: Int,
        /** A relayed flow ended with an I/O error (resets happen in normal browsing; informational). */
        val resets: Int,
        /**
         * Flows that ended, newest last (at most [MAX_ENDED] kept), with what kind of traffic they were for (from the SOCKS
         * request's port) and whether they brought an answer back: lets the verdict judge the HTTPS / DNS failure rate
         * instead of only "no data at all" ([TunForwarded.State.TLS_FAILING]).
         */
        val ended: List<FlowEnd> = emptyList()
    ) {
        val tlsEnded: Int get() = ended.count { it.kind == FlowKind.TLS }
        val tlsOk: Int get() = ended.count { it.kind == FlowKind.TLS && it.ok }
        /** Distinct destinations among the HTTPS flows that failed (keys only, never addresses). */
        val tlsFailedDestinations: Int get() = ended.filter { it.kind == FlowKind.TLS && !it.ok }.map { it.destination }.distinct().size
        val dnsEnded: Int get() = ended.count { it.kind == FlowKind.DNS }
        val dnsOk: Int get() = ended.count { it.kind == FlowKind.DNS && it.ok }

        /** What happened between [earlier] and this snapshot. */
        operator fun minus(earlier: Snapshot): Snapshot = copy(
            startedAt = earlier.at,
            downBytes = (downBytes - earlier.downBytes).coerceAtLeast(0),
            upBytes = (upBytes - earlier.upBytes).coerceAtLeast(0),
            flows = (flows - earlier.flows).coerceAtLeast(0),
            dataFlows = (dataFlows - earlier.dataFlows).coerceAtLeast(0),
            engineUnreachable = (engineUnreachable - earlier.engineUnreachable).coerceAtLeast(0),
            resets = (resets - earlier.resets).coerceAtLeast(0),
            ended = ended.filter { it.seq > (earlier.ended.lastOrNull()?.seq ?: -1L) }
        )

        val windowMs: Long get() = (at - startedAt).coerceAtLeast(0)
    }

    /** What a flow was for, from its SOCKS CONNECT port. */
    enum class FlowKind { TLS, DNS, OTHER }

    /** One ended flow: [destination] is a hash of the requested address bytes, never the address. */
    data class FlowEnd(val seq: Long, val kind: FlowKind, val ok: Boolean, val destination: Int)

    val port: Int get() = server.localPort
    private val endedFlows = java.util.ArrayDeque<FlowEnd>()
    private val endedSeq = AtomicLong()

    private val startedAt = clock()
    private val down = AtomicLong()
    private val up = AtomicLong()
    private val flows = AtomicInteger()
    private val active = AtomicInteger()
    private val dataFlows = AtomicInteger()
    private val unreachable = AtomicInteger()
    private val resets = AtomicInteger()
    private val closed = AtomicBoolean(false)
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "tun-forward-meter").apply { isDaemon = true }
    }

    fun snapshot(): Snapshot = Snapshot(clock(), startedAt, down.get(), up.get(), flows.get(), active.get(),
        dataFlows.get(), unreachable.get(), resets.get(), synchronized(endedFlows) { endedFlows.toList() })

    private fun recordEnd(kind: FlowKind, ok: Boolean, destination: Int) {
        synchronized(endedFlows) {
            endedFlows.addLast(FlowEnd(endedSeq.incrementAndGet(), kind, ok, destination))
            while (endedFlows.size > MAX_ENDED) endedFlows.pollFirst()
        }
    }

    val isClosed: Boolean get() = closed.get()

    private fun acceptLoop() {
        while (!closed.get()) {
            val client = try { server.accept() } catch (_: IOException) { break }
            open += client
            try {
                pool.execute { relay(client) }
            } catch (_: Exception) {
                open -= client
                runCatching { client.close() }
            }
        }
    }

    private fun relay(client: Socket) {
        flows.incrementAndGet()
        active.incrementAndGet()
        val engine = Socket()
        open += engine
        try {
            try {
                engine.tcpNoDelay = true
                engine.connect(upstream, connectTimeoutMs)
            } catch (e: IOException) {
                if (!closed.get()) unreachable.incrementAndGet()
                return
            }
            client.tcpNoDelay = true
            val flowDown = AtomicLong()
            val flowUp = AtomicLong()
            val sniffer = SocksRequestSniffer()
            val failed = AtomicBoolean(false)
            // An I/O error on either side ends the whole flow, as a direct connection would.
            val abort = {
                failed.set(true)
                runCatching { client.close() }
                runCatching { engine.close() }
                Unit
            }
            // TUN → engine on a second thread; engine → TUN on this one.
            val upTask = try {
                pool.submit(Runnable { pump(client.getInputStream(), engine.getOutputStream(), up, flowUp, abort, sniffer) { runCatching { engine.shutdownOutput() } } })
            } catch (_: Exception) { null } ?: return
            pump(engine.getInputStream(), client.getOutputStream(), down, flowDown, abort) { runCatching { client.shutdownOutput() } }
            if (flowDown.get() > DATA_FLOW_BYTES) dataFlows.incrementAndGet()
            // The engine closed its side: give the upload a moment to finish, then end the flow.
            runCatching { upTask.get(FLOW_LINGER_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
            if (failed.get() && !closed.get()) resets.incrementAndGet()
            if (!closed.get()) classify(sniffer.result, flowUp.get(), flowDown.get())?.let { (kind, ok, key) -> recordEnd(kind, ok, key) }
        } catch (_: Exception) {
            if (!closed.get()) resets.incrementAndGet()
        } finally {
            active.decrementAndGet()
            runCatching { client.close() }
            runCatching { engine.close() }
            open -= client
            open -= engine
        }
    }

    private fun pump(from: InputStream, to: OutputStream, total: AtomicLong, flow: AtomicLong?, abort: () -> Unit,
                     sniffer: SocksRequestSniffer? = null, onEof: () -> Unit) {
        val buffer = ByteArray(BUFFER)
        try {
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                if (n == 0) continue
                if (sniffer != null && !sniffer.done) sniffer.feed(buffer, 0, n)
                to.write(buffer, 0, n)
                total.addAndGet(n.toLong())
                flow?.addAndGet(n.toLong())
            }
            onEof()
        } catch (_: IOException) {
            abort()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        open.toList().forEach { runCatching { it.close() } }
        open.clear()
        pool.shutdownNow()
    }

    companion object {
        const val BUFFER = 32 * 1024
        /** More than the SOCKS replies (greeting, auth, CONNECT reply: well under 64 B) came back. */
        const val DATA_FLOW_BYTES = 256L
        const val FLOW_LINGER_MS = 15_000L
        const val MAX_ENDED = 256
        /** An HTTPS flow that brought back more than this answered (a ServerHello with certificates is larger). */
        const val TLS_OK_DOWN_BYTES = 1024L
        /** A DNS-over-TCP flow that brought back more than this (SOCKS replies included) answered. */
        const val DNS_OK_DOWN_BYTES = 64L
        val TLS_PORTS = setOf(443, 853, 8443, 2053, 2083, 2087, 2096)

        /**
         * What one ended flow says, or null when it cannot be judged (no parsed request, or the client never sent anything
         * past the request: an idle or speculative connection). Pure.
         */
        fun classify(destination: SocksRequestSniffer.Destination?, upBytes: Long, downBytes: Long): Triple<FlowKind, Boolean, Int>? {
            val d = destination ?: return null
            if (upBytes <= d.requestEnd) return null
            return when (d.port) {
                in TLS_PORTS -> Triple(FlowKind.TLS, downBytes > TLS_OK_DOWN_BYTES, d.key)
                53 -> Triple(FlowKind.DNS, downBytes > DNS_OK_DOWN_BYTES, d.key)
                else -> Triple(FlowKind.OTHER, downBytes > DATA_FLOW_BYTES, d.key)
            }
        }

        /**
         * Starts a meter in front of the engine's loopback [enginePort]; null when it cannot listen (the session
         * then runs without it).
         */
        fun start(enginePort: Int, connectTimeoutMs: Int = 3_000, clock: () -> Long = System::currentTimeMillis): TunForwardMeter? {
            if (enginePort !in 1..65535) return null
            val loopback = InetAddress.getByName("127.0.0.1")
            val server = runCatching { ServerSocket(0, 128, loopback) }.getOrNull() ?: return null
            val meter = TunForwardMeter(server, InetSocketAddress(loopback, enginePort), connectTimeoutMs, clock)
            Thread({ meter.acceptLoop() }, "tun-forward-accept").apply { isDaemon = true }.start()
            return meter
        }

        /**
         * The engine profile Xray runs with its SOCKS outbound moved to the meter's [meterPort]; null when the
         * profile is not a plain loopback SOCKS forward to an engine (it then runs unchanged, without a meter).
         */
        fun rewire(profile: com.example.data.model.VlessProfile, meterPort: Int): com.example.data.model.VlessProfile? {
            if (Socks5.endpointOf(profile) == null) return null
            val config = runCatching { org.json.JSONObject(profile.rawConfig) }.getOrNull() ?: return null
            val outbounds = config.optJSONArray("outbounds") ?: return null
            if (outbounds.length() != 1) return null
            val server = outbounds.optJSONObject(0)?.optJSONObject("settings")?.optJSONArray("servers")?.optJSONObject(0) ?: return null
            server.put("address", "127.0.0.1").put("port", meterPort)
            return profile.copy(rawConfig = config.toString())
        }
    }
}

/**
 * The verdict on the Android TUN (device) path from what the TUN forwarded for other apps ([TunForwardMeter]).
 * VERIFIED confirms the device path. FAILED and NO_DATA ([deviceRouteDead]) mean the TUN handed the engine flows that
 * never carried data: the session is then not shown as verified on an engine-port pass alone (2026-12-03).
 */
object TunForwarded {
    enum class State(val word: String) {
        /** Other apps' traffic flowed both ways through the TUN to the engine, with no engine errors. */
        VERIFIED("verified"),
        /** Not enough traffic from other apps yet to say anything. Not a failure. */
        WAITING("waiting for traffic from other apps"),
        /** Flows reached the TUN but the engine's port refused them (or errors with nothing carried). */
        FAILED("failed"),
        /** No meter for this session (in-process engine, or the meter could not start). */
        UNAVAILABLE("not measured"),
        /**
         * Other apps kept opening flows through the TUN to the engine ([NO_DATA_MIN_FLOWS] or more over at least
         * [NO_DATA_MIN_WINDOW_MS]) and none of them brought data back: the device path carries nothing even though the
         * engine's own port may answer the app's check.
         */
        NO_DATA("no data through the TUN"),
        /**
         * Other apps' HTTPS (or DNS over TCP) through the TUN keeps failing: [TLS_FAILING_MIN_FLOWS] or more HTTPS flows to
         * [TLS_FAILING_MIN_DESTINATIONS] or more destinations ended without a server answer and none answered, over at least
         * [TLS_FAILING_MIN_WINDOW_MS]. 2026-12-03 Build 188: Serverless Direct "verified" while DNS names and HTTPS through
         * the VPN failed and plain HTTP to an address worked, so [NO_DATA] (no data at all) never fired.
         */
        TLS_FAILING("HTTPS through the TUN fails")
    }

    const val TLS_FAILING_MIN_FLOWS = 4
    const val TLS_FAILING_MIN_DESTINATIONS = 3
    const val TLS_FAILING_MIN_WINDOW_MS = 30_000L
    const val DNS_FAILING_MIN_FLOWS = 3

    /**
     * A VERIFIED [window] is final: an HTTPS flow answered, or the window is long enough for [State.TLS_FAILING] to have
     * shown. Before that, the watch keeps measuring (plain HTTP alone can reach [MIN_DOWN_BYTES]). Pure.
     */
    fun verifiedSettled(window: TunForwardMeter.Snapshot): Boolean =
        window.tlsOk > 0 || window.windowMs >= TLS_FAILING_MIN_WINDOW_MS

    /** HTTPS through the TUN is failing in [window] (see [State.TLS_FAILING]). Pure. */
    fun tlsFailing(window: TunForwardMeter.Snapshot): Boolean = window.engineUnreachable == 0 &&
        window.windowMs >= TLS_FAILING_MIN_WINDOW_MS && (
            (window.tlsEnded >= TLS_FAILING_MIN_FLOWS && window.tlsOk == 0 &&
                window.tlsFailedDestinations >= TLS_FAILING_MIN_DESTINATIONS) ||
            (window.dnsEnded >= DNS_FAILING_MIN_FLOWS && window.dnsOk == 0 && window.tlsOk == 0))

    const val NO_DATA_MIN_FLOWS = 6
    const val NO_DATA_MIN_WINDOW_MS = 45_000L
    /** Below this, what came back is SOCKS replies and error pages at most. */
    const val NO_DATA_MAX_DOWN_BYTES = 4L * 1024

    /**
     * After the first window ended in [verdict]: whether to keep reading the meter for device traffic. Only a window that
     * saw too little to decide (not VERIFIED, not dead) is watched further, and only while nothing was seen yet. Pure.
     */
    fun keepWatching(verdict: State, deviceTrafficSeen: Boolean): Boolean =
        !deviceTrafficSeen && verdict != State.VERIFIED && !deviceRouteDead(verdict) && verdict != State.UNAVAILABLE

    /**
     * After the first window: other apps' traffic is seen through the VPN once a flow the TUN handed the engine brought
     * an answer back (an HTTPS flow that answered, or more than the SOCKS replies: [TunForwardMeter.DATA_FLOW_BYTES]).
     * Build 196 Iran retest: SoK over Lantern and Lantern carried real requests (small HTTP GETs: "down 2 KB / up 0 KB in
     * 6 flow(s) (3 with data)"), under [MIN_DOWN_BYTES] and under the per-flow SOCKS upload allowance, so the late watch
     * never said VERIFIED and Home kept "Android VPN traffic not seen yet" while traffic flowed. Pure.
     */
    fun lateSeen(window: TunForwardMeter.Snapshot): Boolean = verdict(window) == State.VERIFIED ||
        window.tlsOk > 0 || window.dataFlows > 0

    /**
     * Inside the first window: an HTTPS flow answered and something went up beyond the SOCKS handshakes, with no flow the
     * engine refused. Strong enough to say other apps' traffic is seen before the window's verdict. Pure.
     */
    fun httpsSeen(window: TunForwardMeter.Snapshot): Boolean =
        window.tlsOk > 0 && window.engineUnreachable == 0 && upPayload(window) > 0

    /**
     * Inside the first window: a flow the TUN handed the engine brought a real answer back (more than the SOCKS replies,
     * [TunForwardMeter.DATA_FLOW_BYTES]), no flow was refused by the engine and no HTTPS flow has failed so far.
     * Build 197 Iran test: Lantern, Psiphon over Lantern and Aether over Lantern carried traced requests (small plain
     * HTTP) yet Home said "Android VPN traffic not seen yet" for the whole first window, because only an answered HTTPS
     * flow counted before the window's verdict. The caller undoes this early mark if the window's verdict then says the
     * device path is dead, so a failing HTTPS path is still reported. Pure.
     */
    fun answeredSeen(window: TunForwardMeter.Snapshot): Boolean =
        window.engineUnreachable == 0 && window.dataFlows > 0 && window.tlsEnded == window.tlsOk

    /** The TUN → engine hop is dead for other apps' traffic (FAILED, NO_DATA or TLS_FAILING). */
    fun deviceRouteDead(state: State): Boolean = state == State.FAILED || state == State.NO_DATA || state == State.TLS_FAILING

    const val MIN_DOWN_BYTES = 32L * 1024
    /** Upstream payload beyond the SOCKS handshakes: [SOCKS_UP_ALLOWANCE] per flow is subtracted first. */
    const val MIN_UP_BYTES = 1024L
    const val SOCKS_UP_ALLOWANCE = 300L
    const val EVENT = "tun.forwarded"

    fun upPayload(s: TunForwardMeter.Snapshot): Long = (s.upBytes - s.flows * SOCKS_UP_ALLOWANCE).coerceAtLeast(0)

    fun verdict(window: TunForwardMeter.Snapshot?): State = when {
        window == null -> State.UNAVAILABLE
        window.engineUnreachable > 0 && (window.downBytes < MIN_DOWN_BYTES || window.dataFlows == 0) -> State.FAILED
        // Before VERIFIED: plain HTTP may bring 32 KB back while every HTTPS request fails.
        tlsFailing(window) -> State.TLS_FAILING
        window.engineUnreachable == 0 && window.downBytes >= MIN_DOWN_BYTES && upPayload(window) >= MIN_UP_BYTES &&
            window.dataFlows > 0 -> State.VERIFIED
        window.engineUnreachable == 0 && window.flows >= NO_DATA_MIN_FLOWS && window.dataFlows == 0 &&
            window.downBytes < NO_DATA_MAX_DOWN_BYTES && window.windowMs >= NO_DATA_MIN_WINDOW_MS -> State.NO_DATA
        else -> State.WAITING
    }

    fun describe(window: TunForwardMeter.Snapshot?): String {
        if (window == null) return "not measured"
        return "down ${kb(window.downBytes)} / up ${kb(window.upBytes)} in ${window.flows} flow(s)" +
            " (${window.dataFlows} with data)" +
            (if (window.engineUnreachable > 0) ", engine refused ${window.engineUnreachable}" else "") +
            (if (window.resets > 0) ", ${window.resets} reset" else "") +
            (if (window.tlsEnded > 0) ", HTTPS ${window.tlsOk}/${window.tlsEnded} answered" else "") +
            (if (window.dnsEnded > 0) ", DNS ${window.dnsOk}/${window.dnsEnded} answered" else "") +
            " over ${window.windowMs / 1000} s"
    }

    fun attributes(window: TunForwardMeter.Snapshot?, state: State = verdict(window)): Map<String, String> = buildMap {
        put("result", state.name.lowercase())
        if (window != null) {
            put("rx.bytes", window.downBytes.toString())
            put("tx.bytes", window.upBytes.toString())
            put("flows", window.flows.toString())
            put("flows.data", window.dataFlows.toString())
            put("engine.unreachable", window.engineUnreachable.toString())
            put("resets", window.resets.toString())
            put("tls.ended", window.tlsEnded.toString())
            put("tls.ok", window.tlsOk.toString())
            put("dns.ended", window.dnsEnded.toString())
            put("dns.ok", window.dnsOk.toString())
            put("window.ms", window.windowMs.toString())
        }
        put("detail", describe(window))
    }

    private fun kb(b: Long) = if (b >= 1024 * 1024) "%.1f MB".format(java.util.Locale.US, b / 1048576.0) else "${b / 1024} KB"
}

/**
 * The live device-path facts of the current session, for the diagnostic report: whether the app is excluded from
 * its own VPN and the meter in front of the engine, if any.
 */
object TunPathStatus {
    @Volatile var selfExcluded: Boolean = false
    /**
     * The engine program's local SOCKS port while the app is left out of its own VPN ([selfExcluded]): the way this
     * app's own downloads reach the tunnel then (binding to the VPN network is refused). Null otherwise.
     */
    @Volatile var engineProxy: Socks5.Endpoint? = null
    @Volatile var meter: TunForwardMeter? = null
    /** The latest verdict window (set by the session's tun.forwarded watch); null before it ran. */
    @Volatile var lastWindow: TunForwardMeter.Snapshot? = null

    data class View(val selfExcluded: Boolean, val cumulative: TunForwardMeter.Snapshot?, val state: TunForwarded.State)

    fun view(): View {
        val m = meter?.takeUnless { it.isClosed }
        val cumulative = m?.snapshot()
        return View(selfExcluded, cumulative, TunForwarded.verdict(cumulative))
    }

    fun reset() {
        meter?.close()
        meter = null
        selfExcluded = false
        engineProxy = null
        lastWindow = null
    }
}
