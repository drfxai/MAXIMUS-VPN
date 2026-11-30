package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineBudgets
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.NodeSummary
import com.drfxai.maximus.core.engine.PsiphonConfig
import com.drfxai.maximus.core.engine.SmartConnectPlanner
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
import com.drfxai.maximus.core.verify.CloudflareProbe
import com.drfxai.maximus.core.verify.ExitInfo
import com.drfxai.maximus.core.verify.TrafficVerifier
import com.drfxai.maximus.desktop.BuildInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/** The bundled engine files the helper runs. */
class EngineFiles(private val dir: File) {
    val radiance get() = File(dir, EngineId.RADIANCE)
    val psiphon get() = File(dir, EngineId.PSIPHON_EXE)
    val singbox get() = File(dir, EngineId.SINGBOX)
    val wintun get() = File(dir, "wintun.dll")
    val psiphonSettings get() = File(dir, "psiphon/public-config.json")

    /** The connections whose programs are all present. NODE needs only sing-box. */
    fun available(): Set<EngineId> = buildSet {
        if (!singbox.isFile) return@buildSet
        add(EngineId.NODE)
        if (radiance.isFile) add(EngineId.LANTERN)
        if (psiphon.isFile && psiphonSettings.isFile) add(EngineId.PSIPHON)
        if (radiance.isFile && psiphon.isFile && psiphonSettings.isFile) add(EngineId.PSIPHON_OVER_LANTERN)
    }

    fun missing(): List<String> = listOf(singbox, wintun, radiance, psiphon, psiphonSettings).filter { !it.isFile }.map { it.name }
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
    private val probeCloudflare: () -> CloudflareState = { CloudflareProbe().probe() },
    private val verifier: TrafficVerifier = TrafficVerifier(),
) {
    @Volatile private var status = HelperStatus(helperVersion = BuildInfo.VERSION)
    private val generation = AtomicInteger(0)
    private val running = ArrayList<Sidecar>()
    private var tunnel: Sidecar? = null
    private var request: ConnectRequest? = null
    private val json = Json { ignoreUnknownKeys = true }

    fun status(): HelperStatus = status

    @Synchronized fun connect(req: ConnectRequest): HelperStatus {
        stopAll()
        val gen = generation.incrementAndGet()
        request = req
        status = HelperStatus(state = TunnelState.CONNECTING, helperVersion = BuildInfo.VERSION, message = "starting")
        Thread({ runSession(gen, req) }, "connect-$gen").apply { isDaemon = true }.start()
        return status
    }

    @Synchronized fun disconnect(): HelperStatus {
        generation.incrementAndGet()
        status = status.copy(state = TunnelState.DISCONNECTING)
        stopAll()
        deleteRunFiles()
        status = HelperStatus(helperVersion = BuildInfo.VERSION, cloudflare = status.cloudflare, attempts = status.attempts)
        log.add("helper", "disconnected")
        return status
    }

    fun verify(): HelperStatus {
        if (status.state != TunnelState.CONNECTED) return status
        val r = verifier.direct()
        status = r.fold({ status.copy(exit = it, message = "verified") }, { status.copy(message = "verification failed: " + (it.message ?: "").take(120)) })
        return status
    }

    private fun cancelled(gen: Int) = generation.get() != gen

    private fun runSession(gen: Int, req: ConnectRequest) {
        val cf = runCatching { probeCloudflare() }.getOrElse { CloudflareState(0, 0) }
        log.add("helper", "Cloudflare reachability ${cf.label}")
        val available = files.available()
        val nodes = req.nodes.associateBy { it.id }
        val plan = SmartConnectPlanner.plan(
            smart = req.smart, pick = req.pick, available = available,
            nodes = req.nodes.map { NodeSummary(it.id, it.lastTestOk, it.lastLatencyMs, it.cdnTransport) },
            includeNodes = req.includeNodesInSmart || !req.smart, verifiedHere = req.verifiedHere, cloudflare = cf,
        )
        if (plan.isEmpty()) {
            finishFailed(gen, Failure(FailureCode.ENGINE_MISSING, files.missing().joinToString()), emptyList(), cf); return
        }
        val queue = ArrayDeque(plan)
        val tried = HashSet<String>()
        val attempts = ArrayList<Attempt>()
        var lastFailure: Failure? = null
        while (queue.isNotEmpty() && !cancelled(gen)) {
            val c = queue.removeFirst()
            if (!tried.add(c.key)) continue
            val label = label(c, nodes)
            update(gen) { it.copy(state = TunnelState.CONNECTING, current = c.key, currentLabel = label, cloudflare = cf, attempts = attempts.toList(), message = "trying $label") }
            log.add("helper", "trying $label")
            val started = System.currentTimeMillis()
            val outcome = tryCandidate(gen, c, nodes, req.engineCheckOnly)
            val seconds = (System.currentTimeMillis() - started) / 1000
            if (outcome.exit != null) {
                attempts += Attempt(c.key, label, true, seconds)
                update(gen) { it.copy(state = TunnelState.CONNECTED, exit = outcome.exit, failure = null, attempts = attempts.toList(), connectedSinceMs = System.currentTimeMillis(), message = "connected") }
                log.add("helper", "connected via $label in ${seconds}s, exit ${outcome.exit.country ?: "?"}")
                watch(gen, req)
                return
            }
            lastFailure = outcome.failure
            attempts += Attempt(c.key, label, false, seconds, outcome.failure)
            log.add("helper", "$label failed after ${seconds}s: ${outcome.failure?.code} ${outcome.failure?.detail.orEmpty()}")
            synchronized(this) { if (!cancelled(gen)) stopAll() }
            SmartConnectPlanner.fallbackAfter(c, req.smart, tried, available, chainVerifiedHere = false)?.let { queue.addFirst(it) }
        }
        if (!cancelled(gen)) finishFailed(gen, lastFailure ?: Failure(FailureCode.CANCELLED), attempts, cf)
    }

    private fun finishFailed(gen: Int, failure: Failure, attempts: List<Attempt>, cf: CloudflareState) {
        synchronized(this) { if (!cancelled(gen)) stopAll() }
        update(gen) { it.copy(state = TunnelState.FAILED, failure = failure, attempts = attempts, cloudflare = cf, current = null, message = "failed") }
    }

    private class Outcome(val exit: ExitInfo?, val failure: Failure?)

    private fun tryCandidate(gen: Int, c: Candidate, nodes: Map<String, NodeSpec>, engineCheckOnly: Boolean = false): Outcome {
        val budget = EngineBudgets.seconds(c.engine).toLong()
        val deadline = System.currentTimeMillis() + budget * 1000
        fun left() = ((deadline - System.currentTimeMillis()) / 1000).coerceAtLeast(1)
        val upstream: Upstream = when (c.engine) {
            EngineId.LANTERN -> {
                val l = startLantern(gen) ?: return fail(null, timedOut = false)
                if (!l.sidecar.awaitReady(left()) { cancelled(gen) }) return fail(l.sidecar, timedOut = l.sidecar.alive())
                verifySocks(l.port, l.user, l.pass)?.let { return Outcome(null, it) }
                Upstream.Socks(l.port, l.user, l.pass)
            }
            EngineId.PSIPHON, EngineId.PSIPHON_OVER_LANTERN -> {
                var hop: Lantern? = null
                if (c.engine == EngineId.PSIPHON_OVER_LANTERN) {
                    hop = startLantern(gen) ?: return fail(null, timedOut = false)
                    if (!hop.sidecar.awaitReady(minOf(left(), EngineBudgets.LANTERN_SECONDS.toLong())) { cancelled(gen) }) return fail(hop.sidecar, timedOut = hop.sidecar.alive())
                }
                val port = Ports.free()
                val settings = json.parseToJsonElement(files.psiphonSettings.readText()).jsonObject
                PsiphonConfig.incompleteReason(settings)?.let { return Outcome(null, Failure(FailureCode.ENGINE_MISSING, it)) }
                val data = File(runDir.parentFile, "engines/psiphon").apply { mkdirs() }
                val cfg = PsiphonConfig.build(settings, port, data.absolutePath,
                    upstream = hop?.let { PsiphonConfig.Upstream(it.port, it.user, it.pass) })
                val cfgFile = File(runDir, "psiphon.json").apply { parentFile.mkdirs(); writeText(PsiphonConfig.render(cfg)) }
                val p = start(gen, Sidecar("psiphon", listOf(files.psiphon.absolutePath, "-config", cfgFile.absolutePath), emptyMap(), data, log, PsiphonConfig.TUNNEL_UP))
                    ?: return Outcome(null, Failure(FailureCode.CANCELLED))
                if (!p.awaitReady(left()) { cancelled(gen) }) return fail(p, timedOut = p.alive())
                verifySocks(port, null, null)?.let { return Outcome(null, it) }
                Upstream.Socks(port)
            }
            EngineId.NODE -> {
                val n = nodes[c.nodeId] ?: return Outcome(null, Failure(FailureCode.NODE_INVALID, "node not found"))
                val outbound = runCatching { json.parseToJsonElement(n.outbound) as JsonObject }.getOrNull()
                    ?: return Outcome(null, Failure(FailureCode.NODE_INVALID, "outbound is not JSON"))
                Upstream.Node(outbound, n.endpoint)
            }
        }
        if (cancelled(gen)) return Outcome(null, Failure(FailureCode.CANCELLED))
        if (engineCheckOnly) {
            // Self-test: the engine carried verified traffic through its local proxy; no system tunnel.
            log.add("helper", "engine check only: system tunnel not started")
            return when (upstream) {
                is Upstream.Socks -> verifier.viaSocks(upstream.port, upstream.username, upstream.password)
                    .fold({ Outcome(it, null) }, { Outcome(null, FailureClassifier.fromVerification(it)) })
                else -> Outcome(null, Failure(FailureCode.NODE_INVALID, "engine check covers Lantern and Psiphon only"))
            }
        }
        // The tunnel: all system traffic and DNS through the upstream; the engines' own traffic goes direct.
        val tunCfg = SingBoxConfig.tun(upstream, bypassProcesses = listOf(EngineId.RADIANCE, EngineId.PSIPHON_EXE, EngineId.SINGBOX))
        val tun = startTunnel(gen, tunCfg) ?: return Outcome(null, Failure(FailureCode.CANCELLED))
        if (!tun.awaitReady(20) { cancelled(gen) }) return fail(tun, timedOut = tun.alive())
        Thread.sleep(1500) // routes and DNS settle
        val exit = verifier.direct(timeoutMs = 12_000)
        return exit.fold({ Outcome(it, null) }, { Outcome(null, FailureClassifier.fromVerification(it)) })
    }

    private class Lantern(val sidecar: Sidecar, val port: Int, val user: String, val pass: String)

    private fun startLantern(gen: Int): Lantern? {
        val port = Ports.free(); val user = secret(12); val pass = secret(24)
        val data = File(runDir.parentFile, "engines/radiance").apply { mkdirs() }
        val s = start(gen, Sidecar("radiance", listOf(files.radiance.absolutePath), mapOf(
            "RADIANCE_SOCKS_ADDRESS" to "127.0.0.1:$port", "MAXIMUS_SOCKS_USER" to user, "MAXIMUS_SOCKS_PASS" to pass,
            "RADIANCE_DATA_PATH" to data.absolutePath,
        ), data, log, Regex("MAXIMUS_RADIANCE_READY"))) ?: return null
        return Lantern(s, port, user, pass)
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
        return s
    }

    private fun verifySocks(port: Int, user: String?, pass: String?): Failure? =
        verifier.viaSocks(port, user, pass).exceptionOrNull()?.let { FailureClassifier.fromVerification(it) }

    private fun fail(s: Sidecar?, timedOut: Boolean): Outcome {
        if (s == null) return Outcome(null, Failure(FailureCode.CANCELLED))
        return Outcome(null, FailureClassifier.classify(s.name, s.exitCode, s.lastLines(), timedOut))
    }

    /** Watches the session; on an unexpected exit, kill switch or a clean failure. */
    private fun watch(gen: Int, req: ConnectRequest) {
        Thread({
            while (!cancelled(gen)) {
                Thread.sleep(2000)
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
        tunnel?.stop(); tunnel = null
        running.asReversed().forEach { it.stop() }
        running.clear()
    }

    private fun deleteRunFiles() {
        listOf("sing-box.json", "psiphon.json").forEach { File(runDir, it).delete() }
    }

    private fun label(c: Candidate, nodes: Map<String, NodeSpec>): String = when (c.engine) {
        EngineId.LANTERN -> "Lantern / Radiance"
        EngineId.PSIPHON_OVER_LANTERN -> "Psiphon over Lantern"
        EngineId.PSIPHON -> "Psiphon"
        EngineId.NODE -> nodes[c.nodeId]?.name ?: "personal config"
    }

    private fun secret(n: Int): String {
        val alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val r = SecureRandom()
        return String(CharArray(n) { alphabet[r.nextInt(alphabet.length)] })
    }
}
