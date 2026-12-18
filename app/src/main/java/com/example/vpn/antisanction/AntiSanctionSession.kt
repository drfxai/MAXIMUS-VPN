package com.example.vpn.antisanction

import com.example.data.model.AppSettings
import com.example.data.model.EngineType
import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.connections.AetherSniProbe
import com.example.vpn.connections.CleanH2PeerMemory
import com.example.vpn.connections.FirstVerifiedRace
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.sidecar.ChainRunner
import com.example.vpn.sidecar.EngineChain
import com.example.vpn.sidecar.EngineReaper
import com.example.vpn.sidecar.PsiphonSidecar
import com.example.vpn.sidecar.RadianceSidecar
import com.example.vpn.sidecar.RunningEngine
import com.example.vpn.sidecar.SidecarContext
import com.example.vpn.sidecar.SidecarEngine
import com.example.vpn.sidecar.SidecarLaunch
import com.example.vpn.sidecar.SidecarProcess
import com.example.vpn.sidecar.Sidecars
import com.example.vpn.verify.Socks5
import com.example.xray.RealDelayProbe
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Starts one "رفع تحریم سریع" session for RayVpnService: runs [AntiSanctionRace] over the user's FreeSocks nodes and
 * hands back the profile Xray runs (the winning node with the [AntiSanctionXray] overlay) and the entry engine, if any,
 * which the service then owns like any sidecar (EngineReaper, Stop, network-change handling). Blocking; the service
 * calls it inside runInterruptible so Stop interrupts it, and every engine it starts is tracked by EngineReaper.
 *
 * Kept apart from the service on purpose: RayVpnService's connect was split into small steps after it hit the JVM's
 * 64 KB method limit, and this mode must not grow them again.
 */
class AntiSanctionSession(
    private val settings: AppSettings,
    private val workRoot: File,
    private val network: String?,
    private val linkIpv6: Boolean,
    private val restDirect: Boolean,
    private val lastGood: AntiSanctionStore.LastGood?,
    private val log: (String) -> Unit,
    private val notify: (String) -> Unit = {},
    private val plan: AntiSanctionRace.Plan = AntiSanctionRace.Plan()
) {
    class NoCleanPath(message: String) : IllegalStateException(message)

    /** A started entry engine (MASQUE HTTP/2, or Psiphon over Lantern). */
    class EngineCarrier(val engine: RunningEngine, override val socks: AntiSanctionXray.Socks, val label: String) : AntiSanctionRace.Carrier {
        override fun stop() { runCatching { engine.stop() } }
    }

    data class Started(
        /** What Xray runs. */
        val profile: VlessProfile,
        /** The entry engine the service keeps as its sidecar; null for the direct path. */
        val carrier: EngineCarrier?,
        val path: AntiSanctionRace.Path,
        /** The FreeSocks node (null when Psiphon's own exit is the last resort). */
        val node: VlessProfile?,
        /** The loopback port of the overlay, for the traffic check and the AI check. */
        val verify: Socks5.Endpoint,
        val tried: List<String>
    )

    fun start(nodes: List<VlessProfile>): Started {
        val ordered = FreeSocksNodes.order(nodes, lastGood?.nodeId, limit = MAX_NODES)
        log("anti-sanction · ${ordered.size} usable FreeSocks node(s) of ${nodes.size}; " +
            "last good: ${lastGood?.path?.name?.lowercase() ?: "none"} (network ${network ?: "unknown"})")
        if (ordered.isEmpty() && nodes.isNotEmpty()) log("anti-sanction · no node uses TLS/REALITY outside a refused country")
        val outcome = AntiSanctionRace.run(ordered, plan, lanes(), cancelled = { Thread.currentThread().isInterrupted })
        val winner = outcome.winner ?: throw NoCleanPath(
            if (nodes.isEmpty()) "No FreeSocks servers yet: add your subscription in the anti-sanction card."
            else "No clean path for AI on this network (${outcome.tried.joinToString("; ").take(300)}).")
        log("anti-sanction · ${winner.path.name.lowercase()} won${winner.node?.let { " with node " + com.example.core.SecretRedactor.redact(it.name) } ?: ""}")
        return try {
            session(winner, outcome.tried)
        } catch (t: Throwable) {
            winner.carrier?.stop()
            throw t
        }
    }

    private fun session(winner: AntiSanctionRace.Result, tried: List<String>): Started {
        val verify = AntiSanctionXray.Socks(Sidecars.freeLoopbackPort(), Sidecars.randomToken(9), Sidecars.randomToken())
        val overlay = AntiSanctionXray.Overlay(carrier = winner.carrier?.socks.takeIf { winner.node != null }, verify = verify,
            session = true, restDirect = restDirect)
        val profile = winner.node?.let { node ->
            AntiSanctionXray.with(RealDelayProbe.endpointResolver(xray(node)), overlay)
        } ?: psiphonExitProfile(requireNotNull(winner.carrier) { "no exit" }.socks, overlay)
        return Started(profile, winner.carrier as? EngineCarrier, winner.path, winner.node,
            Socks5.Endpoint("127.0.0.1", verify.port, verify.user, verify.pass), tried)
    }

    /** The node on Xray (REALITY needs Xray's post-quantum hello; XHTTP has no sing-box adapter). */
    private fun xray(node: VlessProfile) = node.copy(engineType = EngineType.XRAY)

    /** Psiphon's own exit (last resort): Xray's only proxy is Psiphon's SOCKS port, with the same AI routing. */
    private fun psiphonExitProfile(socks: AntiSanctionXray.Socks, overlay: AntiSanctionXray.Overlay): VlessProfile {
        val server = JSONObject().put("address", "127.0.0.1").put("port", socks.port)
        if (socks.user != null && socks.pass != null) server.put("users", JSONArray().put(JSONObject().put("user", socks.user).put("pass", socks.pass)))
        val config = JSONObject().put("outbounds", JSONArray().put(JSONObject().put("tag", AntiSanctionXray.PROXY_TAG)
            .put("protocol", "socks").put("settings", JSONObject().put("servers", JSONArray().put(server)))))
        val base = VlessProfile(id = AntiSanctionChain.PROFILE_ID + "-psiphon", name = "Psiphon (AI exit)", address = "127.0.0.1",
            port = socks.port, uuid = "", profileType = ProfileType.XRAY_JSON, protocolType = ProtocolType.SOCKS5,
            rawConfig = config.toString())
        return AntiSanctionXray.with(base, overlay)
    }

    private fun lanes() = object : AntiSanctionRace.Lanes {
        override fun startCarrier(path: AntiSanctionRace.Path, lane: FirstVerifiedRace.Lane, budgetMs: Long): AntiSanctionRace.Carrier? =
            when (path) {
                AntiSanctionRace.Path.CHAIN -> runCatching { masque(lane, budgetMs) }.onFailure { entryFailed("MASQUE", lane, it) }.getOrNull()
                AntiSanctionRace.Path.PSIPHON -> runCatching { psiphon(lane) }.onFailure { entryFailed("Psiphon over Lantern", lane, it) }.getOrNull()
                else -> null
            }

        override fun probe(nodes: List<VlessProfile>, carrier: AntiSanctionRace.Carrier?, lane: FirstVerifiedRace.Lane): VlessProfile? =
            probeNodes(nodes, carrier, lane)

        override fun log(message: String) = this@AntiSanctionSession.log(message)

        override fun laneState(path: AntiSanctionRace.Path, running: Boolean) = AntiSanctionChain.laneState(path, running)
    }

    /** An entry that failed to start; one ended by Stop or by a winning lane says so (it was not an engine failure). */
    private fun entryFailed(entry: String, lane: FirstVerifiedRace.Lane, t: Throwable) = log(
        if (lane.aborted) "anti-sanction · $entry entry stopped before it was ready (${AntiSanctionChain.abortCause()})"
        else "anti-sanction · $entry entry: ${t.javaClass.simpleName}")

    /**
     * A real HTTPS request to ChatGPT's trace page through each node (libXray pingBatch: a verified TLS handshake with
     * chatgpt.com through the node), up to four nodes at once, one request each. The first node that answers wins at
     * once ([FirstAnswer]): a dead node no longer holds a live one for the whole timeout.
     */
    private fun probeNodes(nodes: List<VlessProfile>, carrier: AntiSanctionRace.Carrier?, lane: FirstVerifiedRace.Lane): VlessProfile? {
        val timeoutSec = if (carrier == null) DIRECT_PROBE_SEC else CARRIED_PROBE_SEC
        for (batch in nodes.chunked(PROBE_BATCH)) {
            if (lane.aborted) return null
            val decided = java.util.concurrent.atomic.AtomicBoolean(false)
            val outcome = FirstAnswer.run(batch, aborted = { lane.aborted }, staggerMs = PROBE_STAGGER_MS,
                label = { com.example.core.SecretRedactor.redact(it.name) }) { node ->
                probeOne(node, carrier, timeoutSec, skip = { decided.get() || lane.aborted }, onPass = { decided.set(true) })
            }
            decided.set(true)
            log("anti-sanction · ${lane.label.lowercase()} probe: " + outcome.reports.joinToString().ifEmpty { "stopped" } +
                if (lane.aborted && outcome.winner == null) " (ended by ${AntiSanctionChain.abortCause()})" else "")
            if (outcome.winner != null) return outcome.winner
        }
        return null
    }

    /**
     * One node's request. libXray runs one ping at a time, so the probes queue here, in order ([PING_QUEUE] is fair),
     * instead of inside the library: a probe still queued when its batch already has a winner (or its lane was
     * stopped) is skipped and never holds the library while the session's own Xray core starts (Iran rig: a losing
     * probe kept it 8 s and delayed the core).
     */
    private fun probeOne(node: VlessProfile, carrier: AntiSanctionRace.Carrier?, timeoutSec: Int, skip: () -> Boolean,
                         onPass: () -> Unit): Pair<Boolean, String> {
        val probe = AntiSanctionXray.with(xray(node), AntiSanctionXray.Overlay(carrier = carrier?.socks))
        return ProbeQueue.run(PING_QUEUE, skip, onPass) {
            when (val o = RealDelayProbe.measureAt(listOf(probe), timeoutSec, PROBE_URL).firstOrNull()) {
                is RealDelayProbe.Outcome.Delay -> true to "${o.latencyMs} ms"
                is RealDelayProbe.Outcome.Failed -> false to "failed"
                else -> false to "not run"
            }
        }
    }

    /**
     * Runs [body] holding [lock], unless [skip] says, once the lock is held, that it is no longer needed. A pass calls
     * [onPass] before the lock is released, so the next queued probe already sees the batch decided (Iran rig: it took
     * the lock in the moment before the winner was read and ran its full 8 s anyway). Pure.
     */
    object ProbeQueue {
        /**
         * What a probe that never ran reports. Build 200 Iran rig: the log said "direct probe: skipped, 7263 ms" next to
         * "direct won", which read as a contradiction; the skipped one was the other node, after this one had answered.
         */
        const val SKIPPED = "skipped (another node answered first)"

        fun run(lock: java.util.concurrent.locks.Lock, skip: () -> Boolean, onPass: () -> Unit = {},
                body: () -> Pair<Boolean, String>): Pair<Boolean, String> {
            lock.lock()
            try {
                if (skip()) return false to SKIPPED
                return body().also { if (it.first) onPass() }
            } finally {
                lock.unlock()
            }
        }
    }

    /**
     * The MASQUE HTTP/2 (WARP) entry, the way it worked on the Iran rig: an allowlisted TLS name (chatgpt.com first),
     * the gateway and name that carried traffic on this network before, and IPv6 first when the link has it (any name
     * passes over IPv6 there). A carrier only: WARP never is the AI exit.
     */
    private fun masque(lane: FirstVerifiedRace.Lane, budgetMs: Long): AntiSanctionRace.Carrier? {
        val engine = Sidecars.ENGINES.firstOrNull { it.id == AetherSidecar.ID } ?: return null
        val sni = AetherSniProbe.whiteDefault(network) ?: AetherSniProbe.IRAN_WHITE.first()
        val peer = CleanH2PeerMemory.peers(network, carrier = "h2").firstOrNull()?.address
        val families = MasquePlan.families(peer?.let(CleanH2PeerMemory::familyOf), linkIpv6)
        val started = System.currentTimeMillis()
        families.forEachIndexed { i, family ->
            val left = budgetMs - (System.currentTimeMillis() - started)
            if (left <= 5_000L || lane.aborted) return null
            val window = MasquePlan.window(i, families.size, left)
            val extras = JSONObject(AetherSidecar.profile(transport = "h2", family = family).extraSettings)
                .put(AetherSidecar.MASQUE_SNI, AetherSniProbe.forFamily(sni, family, manual = AetherSniProbe.manualName() != null) ?: sni)
            if (peer != null && CleanH2PeerMemory.familyOf(peer) == family) extras.put(AetherSidecar.CLEAN_H2_PEER, peer)
            val profile = AetherSidecar.profile(transport = "h2", family = family).copy(extraSettings = extras.toString())
            notify("Anti-sanction: MASQUE HTTP/2 entry ($family)…")
            val since = System.currentTimeMillis()
            val carrier = runCatching { launch(engine, profile, lane, window, "masque-$family") }.getOrNull()
            if (carrier != null) {
                runCatching {
                    AetherSniProbe.recordSuccess(network, sni)
                    AetherSidecar.lastMasqueH2Peer(since)?.let { CleanH2PeerMemory.remember(network, it, carrier = "h2") }
                }
                log("anti-sanction · MASQUE HTTP/2 entry ready over $family in ${(System.currentTimeMillis() - since) / 1000} s")
                return carrier
            }
            log(if (lane.aborted) "anti-sanction · MASQUE HTTP/2 entry stopped before it was ready (${AntiSanctionChain.abortCause()})"
                else "anti-sanction · MASQUE HTTP/2 over $family not ready within ${window / 1000} s")
        }
        return null
    }

    /** Psiphon over Lantern (25 s on build 197), or Psiphon alone when Lantern is not on the phone. */
    private fun psiphon(lane: FirstVerifiedRace.Lane): AntiSanctionRace.Carrier? {
        val lantern = Sidecars.isBundled(RadianceSidecar)
        notify(if (lantern) "Anti-sanction: Psiphon over Lantern…" else "Anti-sanction: Psiphon…")
        if (!lantern) {
            val engine = Sidecars.ENGINES.firstOrNull { it.id == PsiphonSidecar.ID } ?: return null
            return launch(engine, PsiphonSidecar.profile(), lane, PSIPHON_READY_MS, "psiphon")
        }
        val started = java.util.concurrent.CopyOnWriteArrayList<RunningEngine>()
        val handed = java.util.concurrent.atomic.AtomicBoolean(false)
        lane.onAbort { if (!handed.get()) started.forEach { runCatching { it.stop() } } }
        val running = ChainRunner.start(
            chain = EngineChain.Chain(listOf(EngineChain.Hop(PsiphonSidecar.ID), EngineChain.Hop(RadianceSidecar.id))),
            engineFor = { id -> Sidecars.ENGINES.firstOrNull { it.id == id } },
            freePort = { Sidecars.freeLoopbackPort() },
            context = ChainRunner.ContextFactory { id, port, upstream -> context(id, port).copy(upstreamSocks = upstream) },
            start = ChainRunner.HopStarter { engine, hopProfile, ctx ->
                val launch = engine.prepare(hopProfile, settings, ctx)
                val process = EngineReaper.track(engine.startPrepared(hopProfile, settings, launch, ctx)
                    ?: SidecarProcess.start(engine.id, launch, ctx.workDir, ctx.socksPort))
                started += process
                if (!process.awaitReadyUnless(minOf(launch.readyTimeoutMs, PSIPHON_READY_MS)) { lane.aborted }) {
                    process.stop()
                    error(process.startupFailure ?: "${engine.id} did not start")
                }
                process to launch
            }
        )
        if (lane.aborted) {
            running.stop()
            return null
        }
        handed.set(true)
        val auth = running.entryLaunch.socksAuth
        return EngineCarrier(running, AntiSanctionXray.Socks(running.entryContext.socksPort,
            running.entryContext.socksUser.takeIf { auth }, running.entryContext.socksPass.takeIf { auth }), "Psiphon over Lantern")
    }

    /** Prepares and starts one engine program; ready within [windowMs] or stopped. */
    private fun launch(engine: SidecarEngine, profile: VlessProfile, lane: FirstVerifiedRace.Lane, windowMs: Long, label: String): EngineCarrier? {
        val ctx = context(engine.id, Sidecars.freeLoopbackPort())
        val launch: SidecarLaunch = engine.prepare(profile, settings, ctx)
        val process = EngineReaper.track(engine.startPrepared(profile, settings, launch, ctx)
            ?: SidecarProcess.start(engine.id, launch, ctx.workDir, ctx.socksPort))
        // Stopped on abort only while it is starting; a ready entry is the race's to keep or stop.
        val handed = java.util.concurrent.atomic.AtomicBoolean(false)
        lane.onAbort { if (!handed.get()) runCatching { process.stop() } }
        val ready = runCatching { process.awaitReadyUnless(windowMs) { lane.aborted } }.getOrDefault(false)
        if (!ready || lane.aborted) {
            process.stop()
            return null
        }
        handed.set(true)
        val auth = launch.socksAuth
        return EngineCarrier(process, AntiSanctionXray.Socks(ctx.socksPort, ctx.socksUser.takeIf { auth }, ctx.socksPass.takeIf { auth }), label)
    }

    private fun context(engineId: String, port: Int): SidecarContext {
        val engine = Sidecars.ENGINES.first { it.id == engineId }
        val executable = Sidecars.executable(engine) ?: error("The $engineId engine is not on this phone")
        return SidecarContext(
            workDir = File(workRoot, engineId).apply { mkdirs() },
            executable = executable,
            socksPort = port,
            socksUser = Sidecars.randomToken(9),
            socksPass = Sidecars.randomToken(),
            mode = settings.operationalMode
        )
    }

    /** Which IP families the MASQUE entry tries, in order, and how its time is split. Pure. */
    object MasquePlan {
        /** A remembered gateway's family alone; else IPv6 first when the link has a global IPv6 address, then both. */
        fun families(rememberedFamily: String?, linkIpv6: Boolean): List<String> = when {
            rememberedFamily != null -> listOf(rememberedFamily, "auto").distinct()
            linkIpv6 -> listOf("ipv6", "auto")
            else -> listOf("auto")
        }

        /** The first of two tries gets [FIRST_TRY_MS] at most; the last gets whatever is left. */
        fun window(index: Int, count: Int, leftMs: Long): Long =
            if (index < count - 1) minOf(FIRST_TRY_MS, leftMs / 2) else leftMs

        const val FIRST_TRY_MS = 40_000L
    }

    companion object {
        /** A light HTTPS request whose handshake proves the node reaches ChatGPT (HEAD; the AI check reads the body). */
        const val PROBE_URL = "https://chatgpt.com/cdn-cgi/trace"
        const val MAX_NODES = 8
        const val PROBE_BATCH = 4
        /** libXray asks one node at a time: start the probes this far apart so they are asked in [FreeSocksNodes.order]. */
        const val PROBE_STAGGER_MS = 300L

        /** Every anti-sanction node probe, in arrival order (libXray pings one at a time anyway). */
        private val PING_QUEUE = java.util.concurrent.locks.ReentrantLock(true)
        const val DIRECT_PROBE_SEC = 8
        const val CARRIED_PROBE_SEC = 12
        const val PSIPHON_READY_MS = 70_000L

        /** The ChatGPT and Claude traces through [endpoint] (the overlay's verify port), both at once. Blocking, ≤ ~20 s. */
        fun aiCheck(endpoint: Socks5.Endpoint, stepTimeoutMs: Int = 6_000): AiTrace.Check =
            AiTrace.checkConcurrently { host, timeoutMs -> fetchTrace(endpoint, host, timeoutMs ?: stepTimeoutMs) }

        /**
         * Gemini through the exit: any HTTP answer from gemini.google.com means it is reached (Build 200 Iran rig: it timed
         * out twice while ChatGPT and Claude passed their trace check, and Home said nothing about it).
         */
        fun geminiCheck(endpoint: Socks5.Endpoint, stepTimeoutMs: Int = 8_000): AiTrace.Verdict = runCatching {
            val status = com.example.vpn.verify.TrafficCheck(com.example.vpn.verify.RouteDialers.engine(endpoint),
                stepTimeoutMs = stepTimeoutMs).status(com.example.vpn.verify.TrafficCheck.Target(GEMINI_HOST, 443, "/"))
            geminiVerdict(status)
        }.getOrDefault(AiTrace.Verdict.NO_ANSWER)

        const val GEMINI_HOST = "gemini.google.com"

        /** A 2xx-4xx answer reached Gemini; anything else did not. Pure. */
        fun geminiVerdict(status: Int?): AiTrace.Verdict =
            if (status != null && status in 200..499) AiTrace.Verdict.OK else AiTrace.Verdict.NO_ANSWER

        private fun fetchTrace(endpoint: Socks5.Endpoint, host: String, stepTimeoutMs: Int): AiTrace.Trace? = runCatching {
            val (status, body) = com.example.vpn.verify.TrafficCheck(com.example.vpn.verify.RouteDialers.engine(endpoint),
                stepTimeoutMs = stepTimeoutMs).fetchText(com.example.vpn.verify.TrafficCheck.Target(host, 443, AiTrace.PATH, cloudflare = true), 4_096)
            if (status == 200) AiTrace.parse(body) else null
        }.getOrNull()
    }
}
