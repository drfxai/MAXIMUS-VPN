package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineBudgets
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.NodeSummary
import com.drfxai.maximus.core.engine.PsiphonConfig
import com.drfxai.maximus.core.engine.PsiphonNotices
import com.drfxai.maximus.core.engine.PsiphonRegionRun
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.engine.SmartRace
import com.drfxai.maximus.core.engine.ThroughputGate
import com.drfxai.maximus.core.net.NetworkClassifier
import com.drfxai.maximus.core.net.NetworkProfile
import com.drfxai.maximus.core.failure.Failure
import com.drfxai.maximus.core.failure.FailureClassifier
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.Attempt
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.NodeSpec
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import com.drfxai.maximus.core.verify.ExitInfo
import com.drfxai.maximus.core.verify.ThroughputProbe
import com.drfxai.maximus.core.verify.TrafficVerifier
import com.example.vpn.smart.BlockAwareOrder
import com.example.vpn.smart.BlockSignature
import com.example.vpn.smart.StallWatch
import com.example.vpn.smart.ThroughputVerdict
import com.drfxai.maximus.desktop.BuildInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * The engine files the helper runs: the bundled ones in [dir], and the downloaded ones in [store] (null: none, e.g.
 * when the administrators-only folder is not available or for the UI's own System Proxy runs before the store exists).
 */
class EngineFiles(private val dir: File, val store: EngineStore? = null) {
    val radiance get() = File(dir, EngineId.RADIANCE)
    val psiphon get() = File(dir, EngineId.PSIPHON_EXE)
    val singbox get() = File(dir, EngineId.SINGBOX)
    val wintun get() = File(dir, "wintun.dll")
    val psiphonSettings get() = File(dir, "psiphon/public-config.json")
    val shirokhorshid get() = File(dir, EngineId.SHIROKHORSHID_EXE)
    /** Bundled rule-sets for "Iranian sites and IPs direct" (scripts/windows/fetch-rulesets.sh). */
    val rulesDir get() = File(dir, "rules")
    fun rulesAvailable(): Boolean = com.drfxai.maximus.core.routing.RoutingRules.RULE_SET_FILES.values.all { File(rulesDir, it).isFile }

    /**
     * Radiance (Lantern) gets remote rule-sets (geoip-ir and others) in its server config, downloaded "direct"; on a
     * filtered network that download fails (DNS EOF) and Lantern's routing breaks. Its Windows build swaps a remote
     * rule-set for the bundled `<tag>.srs` in this folder when that file exists, and keeps it remote otherwise.
     */
    fun radianceRuleSetEnv(): Map<String, String> =
        if (rulesDir.isDirectory) mapOf(RULESET_DIR_ENV to rulesDir.absolutePath) else emptyMap()

    companion object {
        /** Read by scripts/radiance/maximus_rulesets.go in the Windows Radiance build. */
        const val RULESET_DIR_ENV = "MAXIMUS_RULESET_DIR"
    }

    /** The connections whose programs are all present. NODE needs only sing-box. */
    fun available(): Set<EngineId> = buildSet {
        if (!singbox.isFile) return@buildSet
        add(EngineId.NODE)
        if (radiance.isFile) { add(EngineId.LANTERN); add(EngineId.CHAIN_LANTERN_NODE) }
        if (psiphon.isFile && psiphonSettings.isFile) { add(EngineId.PSIPHON); add(EngineId.CHAIN_PSIPHON_NODE); add(EngineId.CHAIN_NODE_PSIPHON) }
        if (radiance.isFile && psiphon.isFile && psiphonSettings.isFile) add(EngineId.PSIPHON_OVER_LANTERN)
        if (shirokhorshid.isFile && psiphonSettings.isFile) add(EngineId.SHIROKHORSHID)
        if (radiance.isFile && shirokhorshid.isFile && psiphonSettings.isFile) add(EngineId.SHIROKHORSHID_OVER_LANTERN)
        if (tor != null) add(EngineId.TOR)
        if (usque != null) add(EngineId.MASQUE)
        if (aether != null) add(EngineId.AETHER)
    }

    fun missing(): List<String> = listOf(singbox, wintun, radiance, psiphon, psiphonSettings).filter { !it.isFile }.map { it.name }

    /** Downloaded Tor (Expert Bundle layout: tor/tor.exe, tor/pluggable_transports/lyrebird.exe, data/geoip*). */
    val tor: File? get() = store?.program("tor")
    val torFolder: File? get() = store?.takeIf { it.installedVersion("tor") != null }?.folder("tor")
    /** Downloaded usque (MASQUE). */
    val usque: File? get() = store?.program("masque")
    /** Downloaded Aether (its HTTP/3 handshake through Psiphon also uses the bundled psiphon.exe). */
    val aether: File? get() = store?.program("aether")
}

/**
 * The privileged side of a connection: runs the engine sidecars, verifies traffic through them, brings up the
 * sing-box TUN (wintun) that carries all system traffic and DNS, and watches the session. Kill switch: when the
 * session dies unexpectedly, a sing-box "block" tunnel replaces it so nothing leaves until the user disconnects.
 */
class ConnectionManager(
    private val files: EngineFiles,
    private val runDir: File,
    private val log: LogBook,
    /** Tests only: a fixed Cloudflare reading instead of the network classifier. */
    private val probeCloudflare: (() -> CloudflareState)? = null,
    /** What the network lets through (UDP, Cloudflare via DNS-resolved edges, SNI/DNS hints), measured before planning. */
    private val probeNetwork: () -> NetworkProfile = { NetworkClassifier().classify() },
    private val verifier: TrafficVerifier = TrafficVerifier(),
    /** Clears Windows' DNS cache once the TUN is up, so no answer from before the tunnel (a filtered network's
     *  block-page address) is reused by the helper's checks or by the browser. */
    private val flushDns: () -> Unit = WindowsDns::flush,
    private val prober: com.drfxai.maximus.core.quality.RealPathProber = com.drfxai.maximus.core.quality.RealPathProber(onStaleDns = flushDns),
    /** TUN mode adds a Windows Firewall rule for the LAN gateway (elevated helper); System Proxy mode cannot. */
    private val firewall: GatewayFirewall? = null,
    /**
     * Where Radiance and Psiphon keep their state. The helper (TUN) and the UI's System Proxy manager must not share
     * one: a second Radiance or Psiphon on the same data directory fails to start its tunnel (real-PC test,
     * 2026-12-01: the self-test's Lantern failed with LANTERN_NO_ROUTE while the app's own Lantern ran).
     */
    private val engineData: File = File(runDir.parentFile, "engines"),
    /** Per-network memory (Psiphon regions; hashed network keys only), next to the run folder. */
    private val memory: NetworkMemoryFile = NetworkMemoryFile(File(runDir.parentFile, "network-memory.json")),
    private val clock: () -> Long = System::currentTimeMillis,
    /** The ISP of this PC's public address (BlockSignature); replaced in tests. */
    private val lookupOperator: () -> BlockSignature.Operator = { ThroughputProbe.operator() },
    /** Smart Connect's data check through an engine's SOCKS port ([ThroughputVerdict]); replaced in tests. */
    private val dataCheck: (Upstream.Socks) -> Pair<ThroughputVerdict.Verdict, ThroughputVerdict.Read?> = { u ->
        ThroughputProbe.check(ThroughputProbe.socks(u.port, u.username, u.password))
    },
) {
    private companion object {
        /** How long Lantern may take after its ready line to carry the first verified request. */
        const val LANTERN_VERIFY_SECONDS = 30L
        /**
         * A chain's first hop: Lantern must carry one verified request before the second engine dials through it.
         * Real-PC tests (2026-12-03): Psiphon / Shir o Khorshid over Lantern failed their first try with NO_TRAFFIC
         * (SOCKS reply 1, Lantern's ready line came before its route) and passed on the retry.
         */
        const val LANTERN_WARMUP_SECONDS = 25L
        /** Psiphon-family tunnels: the first request right after the Tunnels notice can still fail; retry this long. */
        const val PSIPHON_VERIFY_SECONDS = 15L
        const val VERIFY_RETRY_MS = 2_000L
    }

    /** The network this session started on (hashed), for per-network memory; null when unknown. */
    @Volatile private var networkKey: String? = null

    @Volatile private var stats: com.drfxai.maximus.core.singbox.StatsApi? = null
    @Volatile private var status = HelperStatus(helperVersion = BuildInfo.VERSION)
    private val generation = AtomicInteger(0)
    private val running = ArrayList<Sidecar>()
    private var tunnel: Sidecar? = null
    private var request: ConnectRequest? = null
    private val json = Json { ignoreUnknownKeys = true }

    /** The key exchange each running usque (MASQUE) or Aether program's latest handshake negotiated (post-quantum badge). */
    private val keyExchange = java.util.concurrent.ConcurrentHashMap<Sidecar, Int>()

    /** The status, with the key exchange of the MASQUE programs still running (only while connected). */
    fun status(): HelperStatus = status.let { s ->
        val group = if (s.state != TunnelState.CONNECTED) null
            else com.drfxai.maximus.core.ipc.PostQuantum.aggregate(keyExchange.filterKeys { it.alive() }.values)
        if (group == s.keyExchangeGroup) s else s.copy(keyExchangeGroup = group)
    }

    @Synchronized fun connect(req: ConnectRequest): HelperStatus {
        stopAll()
        val gen = generation.incrementAndGet()
        request = req
        status = HelperStatus(state = TunnelState.CONNECTING, helperVersion = BuildInfo.VERSION, message = "starting", smart = req.smart)
        val work = if (req.mode == com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK) ({ runUnlock(gen, req) }) else ({ runSession(gen, req) })
        Thread(work, "connect-$gen").apply { isDaemon = true }.start()
        return status
    }

    @Synchronized fun disconnect(): HelperStatus {
        generation.incrementAndGet()
        status = status.copy(state = TunnelState.DISCONNECTING)
        stopAll()
        deleteRunFiles()
        status = HelperStatus(helperVersion = BuildInfo.VERSION, cloudflare = status.cloudflare, attempts = status.attempts)
        firewall?.close()
        log.add("helper", "disconnected")
        return status
    }

    fun verify(): HelperStatus {
        if (status.state != TunnelState.CONNECTED) return status
        val port = status.localProxyPort
        val r = if (port != null) verifier.viaSocks(port, null, null) else verifier.direct()
        status = r.fold({ status.copy(exit = it, message = "verified") }, { status.copy(message = "verification failed: " + (it.message ?: "").take(120)) })
        return status
    }

    /** Set on a racing attempt's own thread: the race was won by another candidate, so this one stops starting things. */
    private val raceAbort = ThreadLocal<java.util.concurrent.atomic.AtomicBoolean?>()
    /** Set on a racing attempt's own thread: every sidecar it starts, so the loser's engines can be stopped alone. */
    private val raceScope = ThreadLocal<MutableList<Sidecar>?>()

    private fun cancelled(gen: Int) = generation.get() != gen || raceAbort.get()?.get() == true

    @Volatile private var unlock: UnlockSession? = null

    /** Unlock mode: DNS only, no engine and no tunnel (the Android Unlock mode). */
    private fun runUnlock(gen: Int, req: ConnectRequest) {
        val r = req.unlock
        if (r == null || r.servers.isEmpty()) {
            update(gen) { it.copy(state = TunnelState.FAILED, failure = Failure(FailureCode.CANCELLED, "no usable Unlock DNS server"), message = "failed", mode = req.mode) }
            return
        }
        val session = UnlockSession(r, runDir, log)
        val ok = synchronized(this) { if (cancelled(gen)) false else { unlock = session; true } } && session.start()
        if (!ok) {
            synchronized(this) { if (unlock === session) unlock = null }
            update(gen) { it.copy(state = TunnelState.FAILED, failure = Failure(FailureCode.CANCELLED, "the adapters' DNS could not be changed"), message = "failed", mode = req.mode) }
            return
        }
        val since = System.currentTimeMillis()
        update(gen) { it.copy(state = TunnelState.CONNECTED, current = "unlock", currentLabel = "Unlock DNS", connectedSinceMs = since, mode = req.mode,
            unlockServer = session.active, unlockServices = com.drfxai.maximus.core.unlock.UnlockDnsHealth.Service.entries.associate { s -> s.name to null }, message = "connected") }
        Thread({
            session.verifyServices { s, okay -> update(gen) { st -> st.copy(unlockServices = st.unlockServices + (s.name to okay)) } }
            while (!cancelled(gen)) {
                Thread.sleep(2000)
                update(gen) { st -> st.copy(unlockServer = session.active, unlockMs = session.lastMs) }
            }
        }, "unlock-watch-$gen").apply { isDaemon = true }.start()
    }

    private fun runSession(gen: Int, req: ConnectRequest) {
        networkKey = runCatching { memory.currentKey() }.getOrNull()
        val net = runCatching { probeCloudflare?.let { p -> p().let { NetworkProfile(cloudflareReached = it.reached, cloudflareProbed = it.probed) } } ?: probeNetwork() }
            .getOrElse { NetworkProfile() }
        val cf = net.cloudflare
        log.add("helper", "network: ${net.summary()}")
        val available = files.available()
        val nodes = req.nodes.associateBy { it.id }
        // Smart Connect starts from what won on THIS network (hashed key, local memory), else the UI's last winner.
        val remembered = if (req.smart) runCatching { memory.load().winner(networkKey, clock()) }.getOrNull() else null
        val verifiedHere = remembered ?: req.verifiedHere
        if (remembered != null) log.add("helper", "Smart Connect: $remembered won here last time; trying it first")
        val udpSkipped = if (req.smart && net.udpBlocked) req.nodes.count { it.needsUdp } else 0
        if (udpSkipped > 0) log.add("helper", "Smart Connect: UDP looks blocked on this network; skipping $udpSkipped UDP config(s)")
        val planned = SmartConnectPlanner.plan(
            smart = req.smart, pick = req.pick, available = available,
            nodes = req.nodes.map { NodeSummary(it.id, it.lastTestOk, it.lastLatencyMs,
                needsCloudflare = if (it.personal) it.personalNeedsCloudflare else it.cdnTransport, needsUdp = it.needsUdp, personal = it.personal) },
            includeNodes = req.includeNodesInSmart || !req.smart, verifiedHere = verifiedHere, cloudflare = cf,
            udpBlocked = net.udpBlocked,
        )
        if (planned.isEmpty()) {
            finishFailed(gen, Failure(FailureCode.ENGINE_MISSING, files.missing().joinToString()), emptyList(), cf); return
        }
        // How this network blocks (MahsaNet net4people #692 patterns, the ISP of this PC's address) orders the plan:
        // ECH and (with UDP cut) UDP-heavy candidates left out, fragment presets last; a candidate that stalled mid-session
        // ([ConnectRequest.avoid]) goes last. The classification goes to the log.
        val operator = if (req.smart) runCatching(lookupOperator).getOrDefault(BlockSignature.Operator.OTHER) else BlockSignature.Operator.OTHER
        val findings = SessionFindings()
        fun classification() = BlockSignature.classify(BlockSignature.Evidence(
            operator = operator, operatorSource = if (operator != BlockSignature.Operator.OTHER) BlockSignature.OperatorSource.ADDRESS else BlockSignature.OperatorSource.NONE,
            udpBlocked = net.udpBlocked, udpFlowCutoffs = findings.udpCutoffs, earlyCutoffs = findings.earlyCutoffs, silentTunnels = findings.silent))
        var classLine = classification().line().also { if (req.smart) log.add("helper", it) }
        val plan = if (!req.smart) planned else {
            val r = BlockAwareOrder.order(planned, classification()) { traitsOf(it, nodes) }
            if (r.dropped.isNotEmpty() || r.moved > 0) log.add("helper", "block-aware order: left out ${r.dropped.size}, reordered ${r.moved}" +
                r.dropped.map { it.second }.distinct().joinToString("; ", prefix = " (", postfix = ")").takeIf { r.dropped.isNotEmpty() }.orEmpty())
            r.items.filter { it.key !in req.avoid } + r.items.filter { it.key in req.avoid }
        }
        // The planned order, for the Smart Connect sheet (stages that have not been reached yet show as waiting).
        update(gen) { it.copy(smart = req.smart, network = net.summary(), plan = plan.map { c -> com.drfxai.maximus.core.ipc.PlanStep(c.key, label(c, nodes)) }) }
        val queue = ArrayDeque(plan)
        val tried = HashSet<String>()
        val attempts = ArrayList<Attempt>()
        var lastFailure: Failure? = null
        var slowSkips = 0
        var slowBest: Pair<Candidate, Long>? = null
        var acceptSlow = false
        while (queue.isNotEmpty() && !cancelled(gen)) {
            // Only Smart Connect races and rotates; a manual pick is exactly one candidate (ManualEnginePick).
            val group = SmartRace.group(queue.toList().filter { it.key !in tried }, req.smart && !acceptSlow)
            if (group.isEmpty()) break
            group.forEach { g -> queue.remove(g); tried += g.key }
            val labels = group.map { label(it, nodes) }
            val label = labels.joinToString(" + ")
            update(gen) { it.copy(state = TunnelState.CONNECTING, current = group.first().key, currentLabel = label, cloudflare = cf, attempts = attempts.toList(),
                message = if (group.size > 1) "trying $label in parallel" else "trying $label") }
            log.add("helper", if (group.size > 1) "trying $label in parallel (first verified wins)" else "trying $label")
            val started = clock()
            val race = if (group.size == 1) RaceResult(group[0], prepare(gen, group[0], nodes, req), emptyList(), emptyMap())
                else race(gen, group, nodes, req)
            val c = race.winner
            // Candidates the race stopped before they finished go back to the front of the plan, in order.
            race.unfinished.asReversed().forEach { u -> tried.remove(u.key); queue.addFirst(u) }
            race.failed.forEach { (fc, f) ->
                attempts += Attempt(fc.key, label(fc, nodes), false, (clock() - started) / 1000, f.failure)
                log.add("helper", "${label(fc, nodes)} failed: ${f.failure?.code} ${f.failure?.detail.orEmpty()}")
                lastFailure = f.failure
                SmartConnectPlanner.fallbackAfter(fc, req.smart, tried, available, chainVerifiedHere = false)?.let { queue.addFirst(it) }
            }
            val cLabel = label(c, nodes)
            val upstream = race.outcome.upstream
            if (upstream != null && req.smart && upstream is Upstream.Socks) {
                // Data check: one answer is not data. Nothing at all, or a stop within the first ~10 packets: the next
                // candidate ("connected but no data", the most common failure in Iran).
                val (verdict, read) = runCatching { dataCheck(upstream) }.getOrDefault(ThroughputVerdict.Verdict.NOT_TESTED to null)
                log.add("helper", "$cLabel: data check ${verdict.key} · ${ThroughputVerdict.describe(verdict, read)}")
                findings.record(verdict, udp = traitsOf(c, nodes).udpHeavy)
                classification().line().takeIf { it != classLine }?.let { classLine = it; log.add("helper", it) }
                if (ThroughputVerdict.fails(verdict, slowEngine = c.engine == EngineId.TOR) && queue.any { it.key !in tried }) {
                    attempts += Attempt(c.key, cLabel, false, (clock() - started) / 1000,
                        Failure(FailureCode.NO_TRAFFIC, "connected but no data: ${verdict.title}"))
                    if (req.smart && c.key == remembered) networkKey?.let { k -> runCatching { memory.update { it.withoutWinner(k, c.key) } } }
                    synchronized(this) { if (!cancelled(gen)) stopAll() }
                    continue
                }
            }
            if (upstream != null && req.smart && !acceptSlow && upstream is Upstream.Socks) {
                val rate = measure(upstream)
                log.add("helper", "$cLabel: download through it ${rate?.let { "${it / 1024} KB/s" } ?: "not measured"}")
                if (ThroughputGate.rotate(true, rate, slowSkips, othersLeft = queue.any { it.key !in tried })) {
                    slowSkips++
                    if (rate != null && (slowBest == null || rate > slowBest!!.second)) slowBest = c to rate
                    log.add("helper", "Smart Connect: $cLabel is under ${ThroughputGate.MIN_BYTES_PER_SECOND / 1024} KB/s; trying the next candidate")
                    attempts += Attempt(c.key, cLabel, false, (clock() - started) / 1000, Failure(FailureCode.NO_TRAFFIC, "slow: ${(rate ?: 0) / 1024} KB/s"))
                    synchronized(this) { if (!cancelled(gen)) stopAll() }
                    continue
                }
            }
            val outcome = if (upstream != null) finish(gen, req, upstream) else race.outcome
            val seconds = (clock() - started) / 1000
            if (outcome.exit != null) {
                attempts += Attempt(c.key, cLabel, true, seconds)
                val via = race.outcome.via ?: outcome.via
                val claimed = ConnectedViaText.claimedCountry(c.engine, nodes[c.nodeId]?.name, req.psiphonRegion)
                update(gen) { it.copy(state = TunnelState.CONNECTED, current = c.key, currentLabel = cLabel, exit = outcome.exit, failure = null, attempts = attempts.toList(),
                    connectedSinceMs = clock(), message = "connected", mode = req.mode, localProxyPort = outcome.localProxyPort, gatewayAddress = outcome.gatewayAddress,
                    via = via, claimedCountry = claimed) }
                log.add("helper", "connected via $cLabel in ${seconds}s, exit ${outcome.exit.country ?: "?"}; variant: ${via ?: ConnectedViaText.AS_SAVED}; " +
                    com.example.vpn.verify.ExitTruth.describe(com.example.vpn.verify.ExitTruth.compare(claimed, outcome.exit.country)))
                if (req.smart) networkKey?.let { k -> runCatching { memory.update { it.withWinner(k, c.key, clock()) } } }
                watchedUpstream = upstream as? Upstream.Socks
                watchedCandidate = c.key
                watch(gen, req)
                return
            }
            lastFailure = outcome.failure
            attempts += Attempt(c.key, cLabel, false, seconds, outcome.failure)
            log.add("helper", "$cLabel failed after ${seconds}s: ${outcome.failure?.code} ${outcome.failure?.detail.orEmpty()}")
            if (req.smart && c.key == remembered) networkKey?.let { k -> runCatching { memory.update { it.withoutWinner(k, c.key) } } }
            synchronized(this) { if (!cancelled(gen)) stopAll() }
            SmartConnectPlanner.fallbackAfter(c, req.smart, tried, available, chainVerifiedHere = false)?.let { queue.addFirst(it) }
            // Nothing faster connected: the fastest slow candidate is used after all (once).
            if (queue.none { it.key !in tried } && !acceptSlow) slowBest?.let { (sc, r) ->
                acceptSlow = true
                log.add("helper", "Smart Connect: nothing faster connected; using ${label(sc, nodes)} (${r / 1024} KB/s)")
                tried.remove(sc.key); queue.addFirst(sc)
            }
        }
        if (!cancelled(gen)) {
            slowBest?.takeIf { !acceptSlow }?.let { (sc, r) ->
                // The plan ran out right after a slow skip: connect the fastest slow one.
                tried.remove(sc.key); log.add("helper", "Smart Connect: using ${label(sc, nodes)} (${r / 1024} KB/s); nothing faster connected")
                val o = tryCandidate(gen, sc, nodes, req)
                if (o.exit != null) {
                    attempts += Attempt(sc.key, label(sc, nodes), true, 0)
                    update(gen) { it.copy(state = TunnelState.CONNECTED, current = sc.key, currentLabel = label(sc, nodes), exit = o.exit, failure = null, attempts = attempts.toList(),
                        connectedSinceMs = clock(), message = "connected", mode = req.mode, localProxyPort = o.localProxyPort, gatewayAddress = o.gatewayAddress,
                        via = o.via, claimedCountry = ConnectedViaText.claimedCountry(sc.engine, nodes[sc.nodeId]?.name, req.psiphonRegion)) }
                    networkKey?.let { k -> runCatching { memory.update { it.withWinner(k, sc.key, clock()) } } }
                    watch(gen, req); return
                }
                lastFailure = o.failure
            }
            finishFailed(gen, lastFailure ?: Failure(FailureCode.CANCELLED), attempts, cf)
        }
    }

    /** [winner]'s prepared outcome; [failed] candidates that ended on their own; [unfinished] ones the race stopped. */
    private class RaceResult(val winner: Candidate, val outcome: Outcome, val unfinished: List<Candidate>, val failed: Map<Candidate, Outcome>)

    /**
     * Starts every candidate of [group] at once (each on its own thread with its own sidecar scope) and keeps the first
     * that carries verified traffic; the others are told to stop and their engines are stopped. When none succeeds,
     * the last to fail is the result and the rest are [RaceResult.failed].
     */
    private fun race(gen: Int, group: List<Candidate>, nodes: Map<String, NodeSpec>, req: ConnectRequest): RaceResult {
        class Racer(val c: Candidate) { val abort = java.util.concurrent.atomic.AtomicBoolean(false); val scope = ArrayList<Sidecar>(); @Volatile var result: Outcome? = null; lateinit var thread: Thread }
        val racers = group.map { Racer(it) }
        val done = java.util.concurrent.LinkedBlockingQueue<Racer>()
        racers.forEach { r ->
            r.thread = Thread({
                raceAbort.set(r.abort); raceScope.set(r.scope)
                try { r.result = runCatching { prepare(gen, r.c, nodes, req) }.getOrElse { Outcome(null, Failure(FailureCode.UNKNOWN, (it.message ?: "").take(160))) } }
                finally { raceAbort.remove(); raceScope.remove(); done.put(r) }
            }, "race-${r.c.key}").apply { isDaemon = true; start() }
        }
        var winner: Racer? = null
        val finished = ArrayList<Racer>()
        while (finished.size < racers.size) {
            val r = done.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: run { if (cancelled(gen)) racers.forEach { it.abort.set(true) }; null } ?: continue
            finished += r
            if (r.result?.upstream != null && !r.abort.get()) { winner = r; break }
        }
        val losers = racers.filter { it !== winner }
        losers.forEach { it.abort.set(true) }
        fun stopScope(r: Racer) = synchronized(r.scope) { r.scope.toList() }.forEach { sc -> sc.stop(); synchronized(this) { running.remove(sc) } }
        losers.forEach(::stopScope)
        losers.forEach { it.thread.join(8_000) }
        losers.forEach(::stopScope)
        if (winner != null) {
            log.add("helper", "race: ${label(winner.c, nodes)} carried verified traffic first")
            val unfinished = losers.filter { it !in finished }.map { it.c }
            val failed = losers.filter { it in finished }.associate { it.c to it.result!! }
            return RaceResult(winner.c, winner.result!!, unfinished, failed)
        }
        val last = finished.last()
        return RaceResult(last.c, last.result ?: Outcome(null, Failure(FailureCode.CANCELLED)), emptyList(),
            finished.dropLast(1).associate { it.c to (it.result ?: Outcome(null, Failure(FailureCode.CANCELLED))) })
    }

    /** What this session's data checks found (BlockSignature evidence). */
    private class SessionFindings {
        var silent = 0; var earlyCutoffs = 0; var udpCutoffs = 0
        fun record(v: ThroughputVerdict.Verdict, udp: Boolean) {
            if (udp && v.dead) udpCutoffs++
            else if (v == ThroughputVerdict.Verdict.SILENT) silent++
            else if (v == ThroughputVerdict.Verdict.EARLY_CUTOFF) earlyCutoffs++
        }
    }

    /** What a candidate is for [BlockAwareOrder]: UDP-heavy (MASQUE's QUIC, UDP configs), many exits, fragment, ECH. */
    private fun traitsOf(c: Candidate, nodes: Map<String, NodeSpec>): BlockAwareOrder.Traits {
        val node = c.nodeId?.let { nodes[it] }
        val outbound = node?.outbound.orEmpty()
        val multi = c.engine in setOf(EngineId.LANTERN, EngineId.PSIPHON, EngineId.PSIPHON_OVER_LANTERN, EngineId.SHIROKHORSHID,
            EngineId.SHIROKHORSHID_OVER_LANTERN, EngineId.TOR)
        return BlockAwareOrder.Traits(
            udpHeavy = c.engine == EngineId.MASQUE || node?.needsUdp == true,
            fragment = outbound.contains("\"tls_fragment\"") || outbound.contains("\"fragment\":true") || outbound.contains("\"fragment\": true"),
            ech = Regex("\"ech\"\\s*:\\s*\\{[^}]*\"enabled\"\\s*:\\s*true").containsMatchIn(outbound),
            multiExit = multi,
        )
    }

    /** The engine port of the connected session, for the stall watchdog's data check; null for a direct node. */
    @Volatile private var watchedUpstream: Upstream.Socks? = null
    @Volatile private var watchedCandidate: String? = null

    /** Bytes per second of a short download through the engine's local SOCKS port; null when it could not be measured. */
    private fun measure(u: Upstream.Socks): Long? = runCatching {
        val t0 = clock()
        val host = "speed.cloudflare.com"
        val n = com.drfxai.maximus.core.verify.MiniHttps.download(
            com.drfxai.maximus.core.verify.Socks5.connect(u.port, host, 443, u.username, u.password, ThroughputGate.PROBE_TIMEOUT_MS),
            host, "/__down?bytes=${ThroughputGate.PROBE_BYTES}", ThroughputGate.PROBE_TIMEOUT_MS, ThroughputGate.PROBE_BYTES)
        ThroughputGate.rate(n, clock() - t0)
    }.getOrNull()

    private fun finishFailed(gen: Int, failure: Failure, attempts: List<Attempt>, cf: CloudflareState) {
        synchronized(this) { if (!cancelled(gen)) stopAll() }
        update(gen) { it.copy(state = TunnelState.FAILED, failure = failure, attempts = attempts, cloudflare = cf, current = null, message = "failed") }
    }

    private class Outcome(val exit: ExitInfo?, val failure: Failure?, val localProxyPort: Int? = null, val gatewayAddress: String? = null,
                          /** Set by [prepare] when the engine is up and verified through its own port. */
                          val upstream: Upstream? = null,
                          /** Set by [prepare]: the variant that carried the verified traffic ("Connected via"), null = as saved. */
                          val via: String? = null) {
        fun withVia(v: String?): Outcome = Outcome(exit, failure, localProxyPort, gatewayAddress, upstream, v)
    }

    private fun tryCandidate(gen: Int, c: Candidate, nodes: Map<String, NodeSpec>, req: ConnectRequest): Outcome {
        val p = prepare(gen, c, nodes, req)
        val upstream = p.upstream ?: return p
        return finish(gen, req, upstream).withVia(p.via)
    }

    /** Starts [c]'s engines and verifies traffic through their local port (no system tunnel yet). */
    private fun prepare(gen: Int, c: Candidate, nodes: Map<String, NodeSpec>, req: ConnectRequest): Outcome {
        val budget = EngineBudgets.seconds(c.engine).toLong()
        val deadline = System.currentTimeMillis() + budget * 1000
        fun left() = ((deadline - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
        fun nodeOutbound(): Pair<JsonObject, Boolean>? {
            val n = nodes[c.nodeId] ?: return null
            val o = runCatching { json.parseToJsonElement(n.outbound) as JsonObject }.getOrNull() ?: return null
            return o to n.endpoint
        }
        var via: String? = null
        val upstream: Upstream = when (c.engine) {
            EngineId.LANTERN -> {
                val l = startLantern(gen) ?: return fail(null, timedOut = false)
                if (!l.sidecar.awaitReady(left()) { cancelled(gen) }) return fail(l.sidecar, timedOut = l.sidecar.alive())
                verifySocksUntil(gen, l.sidecar, l.port, l.user, l.pass, minOf(left(), LANTERN_VERIFY_SECONDS))?.let { return Outcome(null, it) }
                Upstream.Socks(l.port, l.user, l.pass)
            }
            EngineId.PSIPHON, EngineId.PSIPHON_OVER_LANTERN, EngineId.SHIROKHORSHID, EngineId.SHIROKHORSHID_OVER_LANTERN -> {
                var hop: PsiphonConfig.Upstream? = null
                if (c.engine == EngineId.PSIPHON_OVER_LANTERN || c.engine == EngineId.SHIROKHORSHID_OVER_LANTERN) {
                    val l = startLantern(gen) ?: return fail(null, timedOut = false)
                    if (!l.sidecar.awaitReady(minOf(left(), EngineBudgets.LANTERN_SECONDS.toLong())) { cancelled(gen) }) return fail(l.sidecar, timedOut = l.sidecar.alive())
                    lanternWarmup(gen, l, left())?.let { return Outcome(null, it) }
                    hop = PsiphonConfig.Upstream(l.port, l.user, l.pass)
                }
                val r = startPsiphon(gen, req, hop, shirokhorshid = c.engine == EngineId.SHIROKHORSHID || c.engine == EngineId.SHIROKHORSHID_OVER_LANTERN, seconds = left())
                val (port, sidecar) = when (r) {
                    is PsiphonStart.Up -> { via = ConnectedViaText.psiphon(r.variant, overLantern = hop != null); r.port to r.sidecar }
                    is PsiphonStart.Failed -> return r.outcome
                }
                verifySocksUntil(gen, sidecar, port, null, null, minOf(left(), PSIPHON_VERIFY_SECONDS))?.let { return Outcome(null, it) }
                Upstream.Socks(port)
            }
            EngineId.NODE -> {
                val (o, endpoint) = nodeOutbound() ?: return Outcome(null, Failure(FailureCode.NODE_INVALID, "node not found or outbound is not JSON"))
                Upstream.Node(o, endpoint)
            }
            EngineId.CHAIN_PSIPHON_NODE, EngineId.CHAIN_LANTERN_NODE -> {
                val (o, endpoint) = nodeOutbound() ?: return Outcome(null, Failure(FailureCode.NODE_INVALID, "node not found or outbound is not JSON"))
                if (endpoint) return Outcome(null, Failure(FailureCode.NODE_INVALID, "WireGuard configs cannot be chained"))
                val viaHop = if (c.engine == EngineId.CHAIN_LANTERN_NODE) {
                    val l = startLantern(gen) ?: return fail(null, timedOut = false)
                    if (!l.sidecar.awaitReady(minOf(left(), EngineBudgets.LANTERN_SECONDS.toLong())) { cancelled(gen) }) return fail(l.sidecar, timedOut = l.sidecar.alive())
                    lanternWarmup(gen, l, left())?.let { return Outcome(null, it) }
                    Upstream.Socks(l.port, l.user, l.pass)
                } else {
                    when (val r = startPsiphon(gen, req, null, shirokhorshid = false, seconds = minOf(left(), EngineBudgets.PSIPHON_SECONDS.toLong()))) {
                        is PsiphonStart.Up -> Upstream.Socks(r.port)
                        is PsiphonStart.Failed -> return r.outcome
                    }
                }
                log.add("helper", "chain: personal config through ${if (c.engine == EngineId.CHAIN_LANTERN_NODE) "Lantern" else "Psiphon"}")
                via = ConnectedViaText.chain(listOf(if (c.engine == EngineId.CHAIN_LANTERN_NODE) "Lantern" else "Psiphon", "personal config"))
                Upstream.Chain(o, viaHop)
            }
            EngineId.CHAIN_NODE_PSIPHON -> {
                val (o, endpoint) = nodeOutbound() ?: return Outcome(null, Failure(FailureCode.NODE_INVALID, "node not found or outbound is not JSON"))
                // The personal config as a local authenticated proxy, then Psiphon dials its servers through it.
                val port = Ports.free(); val user = secret(12); val pass = secret(24)
                val work = File(runDir, "chain-node").apply { mkdirs() }
                val cfg = File(runDir, "chain-node.json").apply { writeText(SingBoxConfig.render(SingBoxConfig.proxy(Upstream.Node(o, endpoint), port, user, pass))) }
                val s = start(gen, Sidecar("chain-node", listOf(files.singbox.absolutePath, "run", "-c", cfg.absolutePath, "-D", work.absolutePath, "--disable-color"),
                    emptyMap(), work, log, Regex("sing-box started"))) ?: return Outcome(null, Failure(FailureCode.CANCELLED))
                if (!s.awaitReady(minOf(left(), 20)) { cancelled(gen) }) return fail(s, timedOut = s.alive())
                verifySocks(port, user, pass)?.let { return Outcome(null, it) }
                log.add("helper", "chain: Psiphon through the personal config")
                when (val r = startPsiphon(gen, req, PsiphonConfig.Upstream(port, user, pass), shirokhorshid = false, seconds = left())) {
                    is PsiphonStart.Up -> { verifySocksUntil(gen, r.sidecar, r.port, null, null, minOf(left(), PSIPHON_VERIFY_SECONDS))?.let { return Outcome(null, it) }
                        via = ConnectedViaText.chain(listOf("personal config", "Psiphon"), ConnectedViaText.psiphon(r.variant, overLantern = false)); Upstream.Socks(r.port) }
                    is PsiphonStart.Failed -> return r.outcome
                }
            }
            EngineId.TOR -> {
                val s = startTor(gen) ?: return Outcome(null, Failure(FailureCode.ENGINE_MISSING, "Tor is not downloaded or does not match its pinned hash"))
                if (!s.second.awaitReady(left()) { cancelled(gen) }) return fail(s.second, timedOut = s.second.alive())
                verifySocksUntil(gen, s.second, s.first, null, null, minOf(left(), 30))?.let { return Outcome(null, it) }
                Upstream.Socks(s.first)
            }
            EngineId.AETHER -> {
                val ladder = com.drfxai.maximus.core.engine.AetherLaunch.ladder(req.aetherMode)
                var last: Failure? = null
                var up: Pair<Upstream.Socks, String>? = null
                for ((i, carrier) in ladder.withIndex()) {
                    if (cancelled(gen)) return Outcome(null, Failure(FailureCode.CANCELLED))
                    // Each carrier has its own window; the last one may use whatever is left of the connection's budget.
                    val window = if (i == ladder.lastIndex) left() else minOf(left(), carrier.seconds.toLong())
                    if (left() <= 1) break
                    val r = startAether(gen, carrier, window)
                    if (r.failure != null && r.sidecar == null) {
                        last = r.failure; log.add("helper", "aether ${carrier.key}: ${r.failure.code} ${r.failure.detail}")
                        if (r.failure.code == FailureCode.ENGINE_MISSING || r.failure.code == FailureCode.CANCELLED) return Outcome(null, r.failure)
                        continue
                    }
                    val sc = r.sidecar!!
                    val ready = sc.awaitReady(window) { cancelled(gen) || r.exhausted.get() }
                    val f = if (!ready) fail(sc, timedOut = sc.alive()).failure
                        else verifySocksUntil(gen, sc, r.port, r.user, r.pass, minOf(left(), 20))
                    if (f == null) { up = Upstream.Socks(r.port, r.user, r.pass) to carrier.label; break }
                    last = f
                    log.add("helper", "aether ${carrier.key} failed: ${f.code} ${f.detail}" +
                        if (i < ladder.lastIndex) "; next: ${ladder[i + 1].key}" else "")
                    // Stop this carrier (and any Psiphon it started) before the next one binds a new port.
                    sc.stop(); keyExchange.remove(sc); synchronized(this) { running.remove(sc) }
                    if (f.code == FailureCode.CANCELLED) return Outcome(null, f)
                }
                val (socks, carrierLabel) = up ?: return Outcome(null, last ?: Failure(FailureCode.CANCELLED))
                via = "Aether · $carrierLabel"
                socks
            }
            EngineId.MASQUE -> {
                val m = startMasque(gen, left()) ?: return Outcome(null, Failure(FailureCode.ENGINE_MISSING, "MASQUE (usque) is not downloaded or does not match its pinned hash"))
                if (m.failure != null) return Outcome(null, m.failure)
                val sc = m.sidecar!!
                // usque prints no stable ready line: ready is its SOCKS port accepting a connection.
                if (!awaitPort(gen, sc, m.port, left())) return fail(sc, timedOut = sc.alive())
                verifySocksUntil(gen, sc, m.port, m.user, m.pass, minOf(left(), 20))?.let { return Outcome(null, it) }
                Upstream.Socks(m.port, m.user, m.pass)
            }
        }
        if (cancelled(gen)) return Outcome(null, Failure(FailureCode.CANCELLED))
        return Outcome(null, null, upstream = upstream, via = via)
    }

    /**
     * The system tunnel (TUN or System Proxy) on a prepared upstream, verified, with the real-path check. With the TLS
     * spoof on and a personal config that did not come up through it, the tunnel is tried once more without it, so the
     * option never leaves a config that works without it unusable.
     */
    private fun finish(gen: Int, req: ConnectRequest, upstream: Upstream): Outcome {
        val first = finishOnce(gen, req, upstream)
        val spoofed = req.tlsSpoof != null && req.mode == com.drfxai.maximus.core.ipc.ConnectionMode.TUN && upstream is Upstream.Node
        if (first.failure == null || !spoofed || req.engineCheckOnly || cancelled(gen)) return first
        log.add("helper", "TLS spoof (${req.tlsSpoof}): the tunnel did not verify (${first.failure.code}); trying it without the spoof")
        return finishOnce(gen, req.copy(tlsSpoof = null), upstream)
    }

    private fun finishOnce(gen: Int, req: ConnectRequest, upstream: Upstream): Outcome {
        if (cancelled(gen)) return Outcome(null, Failure(FailureCode.CANCELLED))
        if (req.engineCheckOnly) {
            // Self-test: the engine carried verified traffic through its local proxy; no system tunnel.
            log.add("helper", "engine check only: system tunnel not started")
            return when (upstream) {
                is Upstream.Socks -> verifier.viaSocks(upstream.port, upstream.username, upstream.password)
                    .fold({ Outcome(it, null) }, { Outcome(null, FailureClassifier.fromVerification(it)) })
                else -> Outcome(null, Failure(FailureCode.NODE_INVALID, "engine check covers Lantern and Psiphon only"))
            }
        }
        val routing = com.drfxai.maximus.core.singbox.RoutingInput(req.routing, files.rulesDir.absolutePath.takeIf { files.rulesAvailable() })
        val gateway = req.gatewayPort?.let { com.drfxai.maximus.core.singbox.Gateway(it, username = req.gatewayUser, password = req.gatewayPass) }
        val statsApi = com.drfxai.maximus.core.singbox.StatsApi(Ports.free(), secret(24)).also { stats = it }
        val bypass = listOf(EngineId.RADIANCE, EngineId.PSIPHON_EXE, EngineId.SHIROKHORSHID_EXE, EngineId.SINGBOX, EngineId.TOR_EXE, "lyrebird.exe", EngineId.USQUE_EXE,
            EngineId.AETHER_EXE)
        val proxyMode = req.mode == com.drfxai.maximus.core.ipc.ConnectionMode.SYSTEM_PROXY
        // A user-set System Proxy port (e.g. 10808) is used as is; a taken one fails clearly instead of a random port.
        val localPort = if (!proxyMode) null else req.localProxyPort?.takeIf { it != com.drfxai.maximus.core.net.LocalProxyPort.AUTO }?.let { p ->
            if (!com.drfxai.maximus.core.net.LocalProxyPort.bindable(p)) {
                log.add("helper", "local proxy port $p is in use")
                return Outcome(null, Failure(FailureCode.PORT_IN_USE, "local proxy port $p"))
            }
            p
        } ?: Ports.free()
        // The tunnel: all system traffic and DNS through the upstream; the engines' own traffic goes direct.
        val cfg = if (localPort != null) SingBoxConfig.systemProxy(upstream, localPort, routing, gateway, statsApi)
            else SingBoxConfig.tun(upstream, bypassProcesses = bypass, routing = routing, gateway = gateway, stats = statsApi,
                tlsSpoof = req.tlsSpoof?.let { sni -> runCatching { com.drfxai.maximus.core.singbox.TlsSpoof(sni) }.getOrNull() })
        val tun = startTunnel(gen, cfg) ?: return Outcome(null, Failure(FailureCode.CANCELLED))
        if (!tun.awaitReady(20) { cancelled(gen) }) return fail(tun, timedOut = tun.alive())
        if (localPort == null) {
            // Routes and DNS settle; answers cached before the tunnel (often a filtered network's block-page address,
            // which the tunnel would send direct as a LAN address) are dropped.
            runCatching(flushDns)
            Thread.sleep(1500)
        }
        val via = if (localPort != null) com.drfxai.maximus.core.quality.Via.Socks(localPort) else com.drfxai.maximus.core.quality.Via.System
        val exit = if (localPort != null) verifier.viaSocks(localPort, null, null, timeoutMs = 12_000) else verifier.direct(timeoutMs = 12_000)
        val info = exit.getOrElse { return Outcome(null, FailureClassifier.fromVerification(it)) }
        if (req.preflight) {
            // Real path before "Connected": real pages must load (YouTube generate_204 and one more), not just a trace.
            prober.preflightDetailed(via)?.let { f ->
                log.add("helper", "real-path check failed at $f")
                return Outcome(null, Failure(FailureCode.PREFLIGHT_FAILED, f.toString()))
            }
            log.add("helper", "real-path check passed (YouTube and gstatic generate_204)")
        }
        val lan = gateway?.let { g ->
            if (!proxyMode) firewall?.open(g.port)
            LanGateway.address()?.let { "$it:${g.port}" }
        }
        return Outcome(info, null, localPort, lan)
    }

    private sealed class PsiphonStart {
        /** [variant]: the ladder rung that came up ("DE (TCP only)", "any (CDN-fronted meek)") and its connected region. */
        class Up(val port: Int, val sidecar: Sidecar, val variant: String? = null) : PsiphonStart()
        class Failed(val outcome: Outcome) : PsiphonStart()
    }

    /**
     * Psiphon (or Shir o Khorshid) with its local SOCKS port, optionally dialing through [hop]. Direct Psiphon runs the
     * Android ladder ([PsiphonRegionRun]: remembered regions, any region, CDN-fronted meek, available regions over TCP);
     * a chain hop and Shir o Khorshid keep one start for the whole window.
     */
    private fun startPsiphon(gen: Int, req: ConnectRequest, hop: PsiphonConfig.Upstream?, shirokhorshid: Boolean, seconds: Long): PsiphonStart {
        val settings = json.parseToJsonElement(files.psiphonSettings.readText()).jsonObject
        PsiphonConfig.incompleteReason(settings)?.let { return PsiphonStart.Failed(Outcome(null, Failure(FailureCode.ENGINE_MISSING, it))) }
        val name = if (shirokhorshid) "shirokhorshid" else "psiphon"
        val data = File(engineData, name).apply { mkdirs() }
        val edge = if (shirokhorshid) PsiphonConfig.parseCdnEdge(req.cdnEdgeIps, req.cdnEdgeSni).getOrNull() else null
        val exe = if (shirokhorshid) files.shirokhorshid else files.psiphon
        fun launch(region: String, tcpOnly: Boolean, fronted: Boolean): PsiphonProcess? {
            val port = Ports.free()
            val cfg = PsiphonConfig.build(settings, port, data.absolutePath, region = region, upstream = hop, cdnEdge = edge,
                shirokhorshid = shirokhorshid, tcpOnly = tcpOnly, fronted = fronted)
            val cfgFile = File(runDir, "$name.json").apply { parentFile.mkdirs(); writeText(PsiphonConfig.render(cfg)) }
            val notices = PsiphonNotices()
            val p = start(gen, Sidecar(name, listOf(exe.absolutePath, "-config", cfgFile.absolutePath), emptyMap(), data, log, PsiphonConfig.TUNNEL_UP,
                onLine = notices::observe)) ?: return null
            return PsiphonProcess(gen, p, port, notices)
        }
        if (hop != null || shirokhorshid) {
            val p = launch(req.psiphonRegion, tcpOnly = false, fronted = false) ?: return PsiphonStart.Failed(Outcome(null, Failure(FailureCode.CANCELLED)))
            if (!p.sidecar.awaitReady(seconds) { cancelled(gen) }) return PsiphonStart.Failed(psiphonFail(p.sidecar, p.sidecar.alive(), p.notices, listOf(p.notices)))
            return PsiphonStart.Up(p.port, p.sidecar, ConnectedViaText.psiphonRung(req.psiphonRegion.ifBlank { "any" }, p.notices.connectedRegion))
        }
        // Direct Psiphon: the ladder inside this attempt's own window (a manual pick is still only Psiphon).
        val net = networkKey
        val now = clock()
        val book = runCatching { memory.load().psiphon }.getOrDefault(com.drfxai.maximus.core.engine.PsiphonRegionBook())
        val remembered = net?.let { book.ranked(it, now) }.orEmpty()
        val frontedFirst = net != null && book.directFailedRecently(net, now)
        // The attempt's window (95 s for direct Psiphon = Android's TOTAL_AUTO_MS), shared by every step.
        val total = seconds * 1000
        val all = ArrayList<PsiphonNotices>()
        val outcome = PsiphonRegionRun(clock).run(req.psiphonRegion, remembered, total, frontedFirst = frontedFirst, cancelled = { cancelled(gen) }, launch = { step ->
            log.add("helper", "Psiphon: region ${step.label} for up to ${step.budgetMs / 1000}s (${step.why})")
            synchronized(this) { if (!cancelled(gen)) running.removeAll { !it.alive() } }
            launch(step.region, step.tcpOnly, step.fronted)?.also { all += it.notices }
        })
        if (outcome.cancelled || cancelled(gen)) return PsiphonStart.Failed(Outcome(null, Failure(FailureCode.CANCELLED)))
        val dials = all.sumOf { it.dials }
        log.add("helper", "Psiphon ladder: ${outcome.attempts.size} start(s), $dials server(s) dialed in total")
        val winner = outcome.ready
        if (net != null) runCatching {
            memory.update { m ->
                var b = m.psiphon
                outcome.attempts.filter { !it.ready && it.step.region.isNotEmpty() }.forEach { b = b.recordRegionFailure(net, it.step.region, clock()) }
                val w = outcome.winner
                b = if (w != null) b.recordReady(net, w.connectedRegion ?: w.step.region, w.elapsedMs, clock()) else b.recordDirectFailure(net, clock())
                m.copy(psiphon = b)
            }
        }
        if (winner != null) return PsiphonStart.Up(winner.port, winner.sidecar,
            outcome.winner?.let { ConnectedViaText.psiphonRung(it.step.label, it.connectedRegion) })
        outcome.failure?.let { return PsiphonStart.Failed(Outcome(null, Failure(FailureCode.PSIPHON_NO_TUNNEL, it))) }
        val last = outcome.last ?: return PsiphonStart.Failed(Outcome(null, Failure(FailureCode.PSIPHON_NO_TUNNEL)))
        return PsiphonStart.Failed(psiphonFail(last.sidecar, timedOut = true, last.notices, all, starts = outcome.attempts.size))
    }

    /** One Psiphon start as the ladder sees it. */
    private inner class PsiphonProcess(private val gen: Int, val sidecar: Sidecar, val port: Int, val notices: PsiphonNotices) : PsiphonRegionRun.Start {
        override fun await(timeoutMs: Long, giveUp: () -> Boolean): Boolean = sidecar.awaitReadyMs(timeoutMs) { giveUp() || cancelled(gen) }
        override fun available(): List<String>? = notices.available
        override fun stage(): Int = notices.stage
        override fun connectedRegion(): String? = notices.connectedRegion
        override fun stop() { sidecar.stop(); synchronized(this@ConnectionManager) { running.remove(sidecar) } }
    }

    /** A Psiphon-family failure whose detail counts every dial of every start (not only the last lines). */
    private fun psiphonFail(s: Sidecar, timedOut: Boolean, last: PsiphonNotices, all: List<PsiphonNotices>, starts: Int = 1): Outcome {
        val base = FailureClassifier.classify(s.name, s.exitCode, s.lastLines(), timedOut)
        if (base.code != FailureCode.PSIPHON_NO_TUNNEL) return Outcome(null, base)
        val byProtocol = HashMap<String, Int>()
        all.forEach { n -> n.dialsByProtocol().forEach { (k, v) -> byProtocol.merge(k, v, Int::plus) } }
        val summary = PsiphonNotices.summarize(byProtocol, last.lastNotice).ifEmpty { base.detail }
        val detail = (if (starts > 1) "$starts starts; " else "") + summary
        return Outcome(null, Failure(FailureCode.PSIPHON_NO_TUNNEL, detail.take(240)))
    }

    /** A chain's first hop carries one verified request (retried) before the second engine starts through it. */
    private fun lanternWarmup(gen: Int, l: Lantern, left: Long): Failure? {
        val f = verifySocksUntil(gen, l.sidecar, l.port, l.user, l.pass, minOf(left, LANTERN_WARMUP_SECONDS)) ?: run {
            log.add("helper", "Lantern hop ready (verified) before the chained engine starts"); return null
        }
        if (f.code == FailureCode.CANCELLED) return f
        log.add("helper", "Lantern hop did not carry a verified request in ${minOf(left, LANTERN_WARMUP_SECONDS)}s; chained engine not started")
        return Failure(f.code, ("Lantern hop not ready: " + f.detail).take(240))
    }

    private class Lantern(val sidecar: Sidecar, val port: Int, val user: String, val pass: String)

    private fun startLantern(gen: Int): Lantern? {
        val port = Ports.free(); val user = secret(12); val pass = secret(24)
        val data = File(engineData, "radiance").apply { mkdirs() }
        val s = start(gen, Sidecar("radiance", listOf(files.radiance.absolutePath), mapOf(
            "RADIANCE_SOCKS_ADDRESS" to "127.0.0.1:$port", "MAXIMUS_SOCKS_USER" to user, "MAXIMUS_SOCKS_PASS" to pass,
            "RADIANCE_DATA_PATH" to data.absolutePath,
        ) + files.radianceRuleSetEnv(), data, log, Regex("MAXIMUS_RADIANCE_READY"))) ?: return null
        return Lantern(s, port, user, pass)
    }

    /** Tor through its built-in Snowflake bridges, on a fresh loopback port; (port, sidecar) or null when not installed. */
    private fun startTor(gen: Int): Pair<Int, Sidecar>? {
        val folder = files.torFolder ?: return null
        val exe = files.tor ?: return null
        // The downloaded files are checked against the pinned SHA-256 right before every start.
        if (files.store?.intact("tor") != true) { log.add("helper", "tor: files do not match the pinned manifest"); return null }
        val port = Ports.free()
        val data = File(engineData, "tor").apply { mkdirs() }
        val geoip = File(folder, "data/geoip").takeIf { it.isFile }?.absolutePath
        val geoip6 = File(folder, "data/geoip6").takeIf { it.isFile }?.absolutePath
        val torrc = File(runDir, "torrc").apply {
            parentFile.mkdirs()
            writeText(com.drfxai.maximus.core.engine.TorConfig.torrc(port, "pluggable_transports\\lyrebird.exe", data.absolutePath, geoip, geoip6))
        }
        val s = start(gen, Sidecar("tor", listOf(exe.absolutePath, "-f", torrc.absolutePath), emptyMap(), exe.parentFile, log,
            com.drfxai.maximus.core.engine.TorConfig.READY)) ?: return null
        return port to s
    }

    private class Masque(val sidecar: Sidecar?, val port: Int, val user: String, val pass: String, val failure: Failure? = null)

    /**
     * usque (Cloudflare WARP over MASQUE) as a local SOCKS with a per-session user and password. The first start
     * registers a WARP device (usque register --accept-tos, as on Android) into the helper's own data folder.
     */
    private fun startMasque(gen: Int, seconds: Long): Masque? {
        val exe = files.usque ?: return null
        if (files.store?.intact("masque") != true) { log.add("helper", "masque: files do not match the pinned manifest"); return null }
        val data = File(engineData, "masque").apply { mkdirs() }
        val config = File(data, "config.json")
        if (!config.isFile || config.length() == 0L) {
            log.add("helper", "masque: registering a WARP device")
            val reg = Sidecar("masque-register", listOf(exe.absolutePath, "--config", config.absolutePath, "register", "--accept-tos", "--model", "PC"),
                emptyMap(), data, log, Regex("(?!)"))
            start(gen, reg) ?: return null
            val deadline = System.currentTimeMillis() + minOf(seconds, 40) * 1000
            while (reg.alive() && System.currentTimeMillis() < deadline && !cancelled(gen)) Thread.sleep(200)
            reg.stop()
            synchronized(this) { running.remove(reg) }
            if (!config.isFile || config.length() == 0L) {
                return Masque(null, 0, "", "", Failure(FailureCode.ENGINE_CRASHED, "MASQUE registration failed: " + reg.lastLines().lastOrNull().orEmpty().take(200)))
            }
        }
        val port = Ports.free(); val user = secret(12); val pass = secret(24)
        // The patched usque prints the key exchange each MASQUE handshake negotiated (X25519MLKEM768 offered first,
        // X25519 fallback); the latest one per program drives the post-quantum badge.
        lateinit var program: Sidecar
        program = Sidecar("masque", listOf(exe.absolutePath, "--config", config.absolutePath, "socks",
            "--bind", "127.0.0.1", "--port", port.toString(), "--username", user, "--password", pass),
            emptyMap(), data, log, Regex("(?!)"), onLine = { line ->
                com.example.vpn.sidecar.TlsKeyExchange.parseUsque(line)?.let { r ->
                    keyExchange[program] = r.group
                    log.add("helper", "masque: ${com.example.vpn.sidecar.TlsKeyExchange.describe(r)}")
                }
            })
        val s = start(gen, program) ?: return null
        return Masque(s, port, user, pass)
    }

    private class AetherStart(val sidecar: Sidecar?, val port: Int, val user: String, val pass: String, val failure: Failure? = null,
                              /** Set when Aether reports its gateway scan found nothing (no need to wait out the window). */
                              val exhausted: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false))

    /**
     * Aether on one [carrier] as a local SOCKS with a per-session user and password ([com.drfxai.maximus.core.engine.AetherLaunch]).
     * Its WARP identity lives in the helper's administrators-only data folder; Aether registers one itself on the first
     * start. The HTTP/3 handshake through Psiphon runs the bundled psiphon.exe as Aether's own child (stopped with it).
     */
    private fun startAether(gen: Int, carrier: com.drfxai.maximus.core.engine.AetherLaunch.Carrier, seconds: Long): AetherStart {
        val exe = files.aether ?: return AetherStart(null, 0, "", "", Failure(FailureCode.ENGINE_MISSING, "Aether is not downloaded or does not match its pinned hash"))
        if (files.store?.intact("aether") != true) {
            log.add("helper", "aether: files do not match the pinned manifest")
            return AetherStart(null, 0, "", "", Failure(FailureCode.ENGINE_MISSING, "Aether does not match its pinned hash"))
        }
        val data = File(engineData, "aether").apply { mkdirs() }
        val identity = com.drfxai.maximus.core.engine.AetherLaunch.Identity(File(data, "identity.toml").absolutePath, File(data, "wireguard.toml").absolutePath)
        var psiphonConfig: String? = null
        if (carrier.needsPsiphon) {
            if (!files.psiphon.isFile || !files.psiphonSettings.isFile)
                return AetherStart(null, 0, "", "", Failure(FailureCode.ENGINE_MISSING, "the handshake through Psiphon needs the bundled psiphon.exe"))
            psiphonConfig = File(runDir, "aether-psiphon-base.json").apply { parentFile.mkdirs(); writeText(files.psiphonSettings.readText()) }.absolutePath
        }
        val port = Ports.free(); val user = secret(12); val pass = secret(24)
        val exhausted = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var program: Sidecar
        program = Sidecar("aether", com.drfxai.maximus.core.engine.AetherLaunch.command(exe.absolutePath, carrier, port, identity,
                psiphonExe = files.psiphon.absolutePath.takeIf { carrier.needsPsiphon }),
            com.drfxai.maximus.core.engine.AetherLaunch.environment(carrier, user, pass, psiphonConfig), data, log,
            com.drfxai.maximus.core.engine.AetherLaunch.readyLine(port), onLine = { line ->
                com.drfxai.maximus.core.engine.AetherLaunch.parseGroup(line)?.let { r ->
                    val before = keyExchange.put(program, r.group)
                    if (before != r.group) log.add("helper", "aether: ${com.example.vpn.sidecar.TlsKeyExchange.describe(r)}")
                }
                if (com.drfxai.maximus.core.engine.AetherLaunch.scanExhausted(line)) exhausted.set(true)
            })
        log.add("helper", "aether: ${carrier.label} (scan ${com.drfxai.maximus.core.engine.AetherLaunch.SCAN}) for up to ${seconds}s")
        val s = start(gen, program) ?: return AetherStart(null, 0, "", "", Failure(FailureCode.CANCELLED))
        return AetherStart(s, port, user, pass, exhausted = exhausted)
    }

    /** True once [port] on loopback accepts a connection while [s] runs, within [seconds]. */
    private fun awaitPort(gen: Int, s: Sidecar, port: Int, seconds: Long): Boolean {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < deadline && !cancelled(gen) && s.alive()) {
            val open = runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), port), 500) }; true }.getOrDefault(false)
            if (open) return true
            Thread.sleep(300)
        }
        return false
    }

    private fun startTunnel(gen: Int, config: JsonObject): Sidecar? {
        val cfgFile = File(runDir, "sing-box.json").apply { parentFile.mkdirs(); writeText(SingBoxConfig.render(config)) }
        val work = File(runDir, "sing-box").apply { mkdirs() }
        val s = Sidecar("sing-box", listOf(files.singbox.absolutePath, "run", "-c", cfgFile.absolutePath, "-D", work.absolutePath, "--disable-color"),
            emptyMap(), files.singbox.parentFile ?: work, log, Regex("sing-box started"))
        synchronized(this) {
            if (cancelled(gen)) return null
            tunnel?.stop()
            tunnel = s.start()
        }
        return s
    }

    @Synchronized private fun start(gen: Int, s: Sidecar): Sidecar? {
        if (cancelled(gen)) return null
        running += s.start()
        raceScope.get()?.let { scope -> synchronized(scope) { scope += s } }
        return s
    }

    private fun verifySocks(port: Int, user: String?, pass: String?): Failure? =
        verifier.viaSocks(port, user, pass).exceptionOrNull()?.let { FailureClassifier.fromVerification(it) }

    /**
     * Radiance prints its ready line when its local SOCKS listens, before it has fetched its config and picked a
     * server, so the first request through it often fails (real-PC test, 2026-12-01: TLS_FAILED 3 s after ready,
     * while the same network carried Lantern in the app). Retry until traffic passes, the engine exits, the
     * connection is cancelled, or [seconds] run out; the last failure is the reason.
     */
    private fun verifySocksUntil(gen: Int, s: Sidecar, port: Int, user: String?, pass: String?, seconds: Long): Failure? {
        val deadline = System.currentTimeMillis() + seconds * 1000
        var last: Failure?
        var tries = 0
        while (true) {
            tries++
            last = verifySocks(port, user, pass) ?: run {
                if (tries > 1) log.add("helper", "${s.name}: traffic verified on try $tries")
                return null
            }
            if (cancelled(gen)) return Failure(FailureCode.CANCELLED)
            if (!s.alive() || System.currentTimeMillis() + VERIFY_RETRY_MS >= deadline) break
            Thread.sleep(VERIFY_RETRY_MS)
        }
        log.add("helper", "${s.name}: traffic check failed after $tries tries: ${last?.code}")
        return last
    }

    private fun fail(s: Sidecar?, timedOut: Boolean): Outcome {
        if (s == null) return Outcome(null, Failure(FailureCode.CANCELLED))
        return Outcome(null, FailureClassifier.classify(s.name, s.exitCode, s.lastLines(), timedOut))
    }

    /** Watches the session; on an unexpected exit, kill switch or a clean failure. */
    private fun watch(gen: Int, req: ConnectRequest) {
        // Stall watchdog: received bytes that stop moving while apps keep sending trigger a data check through the
        // engine's port; a dead verdict moves a Smart Connect session to the next candidate (this one goes last).
        val stall = StallWatch()
        Thread({
            while (!cancelled(gen)) {
                Thread.sleep(2000)
                stats?.let { api -> StatsReader.totals(api)?.let { (up, down) ->
                    update(gen) { st -> st.copy(uploadBytes = up, downloadBytes = down) }
                    val socks = watchedUpstream
                    if (socks != null && stall.observe(clock(), down, up) == StallWatch.Signal.CHECK) {
                        val (v, r) = runCatching { dataCheck(socks) }.getOrDefault(ThroughputVerdict.Verdict.NOT_TESTED to null)
                        val moveOn = stall.checked(clock(), v)
                        log.add("helper", "stall watchdog: nothing received for ${stall.quietMs / 1000}s while apps sent; data check ${v.key} · " +
                            ThroughputVerdict.describe(v, r))
                        if (moveOn && !cancelled(gen)) {
                            val current = watchedCandidate
                            if (req.smart && current != null) {
                                log.add("helper", "stall watchdog: ${v.title} mid-session; Smart Connect tries the next candidate")
                                networkKey?.let { k -> runCatching { memory.update { it.withoutWinner(k, current) } } }
                                Thread({ connect(req.copy(verifiedHere = null, avoid = (req.avoid + current).distinct())) }, "stall-reconnect").apply { isDaemon = true }.start()
                                return@Thread
                            }
                            update(gen) { st -> st.copy(message = "connected, but no data is passing (${v.title})") }
                        }
                    }
                } }
                val dead = synchronized(this) { (running + listOfNotNull(tunnel)).firstOrNull { !it.alive() } } ?: continue
                if (cancelled(gen)) return@Thread
                val failure = FailureClassifier.classify(dead.name, dead.exitCode, dead.lastLines(), timedOut = false)
                log.add("helper", "${dead.name} stopped while connected: ${failure.code}")
                synchronized(this) {
                    if (cancelled(gen)) return@Thread
                    stopAll()
                    if (req.killSwitch) {
                        val blocked = runCatching { startTunnel(gen, SingBoxConfig.tun(Upstream.Block)) }.getOrNull()
                        status = status.copy(state = TunnelState.KILL_SWITCH, failure = failure, exit = null,
                            message = if (blocked != null) "kill switch: traffic blocked until you disconnect" else "kill switch could not start")
                    } else {
                        status = status.copy(state = TunnelState.FAILED, failure = failure, exit = null, message = "connection stopped")
                    }
                }
                return@Thread
            }
        }, "watch-$gen").apply { isDaemon = true }.start()
    }

    private inline fun update(gen: Int, change: (HelperStatus) -> HelperStatus) {
        synchronized(this) { if (!cancelled(gen)) status = change(status) }
    }

    @Synchronized fun stopAll() {
        keyExchange.clear()
        unlock?.stop(); unlock = null
        tunnel?.stop(); tunnel = null
        running.asReversed().forEach { it.stop() }
        running.clear()
    }

    private fun deleteRunFiles() {
        listOf("sing-box.json", "psiphon.json", "shirokhorshid.json", "chain-node.json", "torrc", "aether-psiphon-base.json").forEach { File(runDir, it).delete() }
    }

    private fun label(c: Candidate, nodes: Map<String, NodeSpec>): String {
        val node = nodes[c.nodeId]?.let { if (it.personal) "Personal server · ${it.name}" else it.name } ?: "personal config"
        return when (c.engine) {
            EngineId.LANTERN -> "Lantern / Radiance"
            EngineId.PSIPHON_OVER_LANTERN -> "Psiphon over Lantern"
            EngineId.PSIPHON -> "Psiphon"
            EngineId.SHIROKHORSHID -> "Shir o Khorshid"
            EngineId.SHIROKHORSHID_OVER_LANTERN -> "Shir o Khorshid over Lantern"
            EngineId.NODE -> node
            EngineId.CHAIN_PSIPHON_NODE -> "Psiphon → $node"
            EngineId.CHAIN_NODE_PSIPHON -> "$node → Psiphon"
            EngineId.CHAIN_LANTERN_NODE -> "Lantern → $node"
            EngineId.TOR -> "Tor (Snowflake)"
            EngineId.MASQUE -> "Cloudflare WARP (MASQUE)"
            EngineId.AETHER -> "Aether (WARP)"
        }
    }

    private fun secret(n: Int): String {
        val alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = SecureRandom()
        return String(CharArray(n) { alphabet[r.nextInt(alphabet.length)] })
    }
}
