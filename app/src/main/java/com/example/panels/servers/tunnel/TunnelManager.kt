package com.example.panels.servers.tunnel

import com.example.data.model.VlessProfile
import com.example.panels.servers.ActionProgress
import com.example.panels.servers.CheckItem
import com.example.panels.servers.InstalledTool
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.RemoteShell
import com.example.panels.servers.ScriptProgress
import com.example.panels.servers.ServerBinaries
import com.example.panels.servers.ServerFacts
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerRandom
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.SshShell
import com.example.panels.servers.ToolScript
import com.example.panels.servers.ToolScripts
import java.security.MessageDigest
import java.util.Base64
import kotlin.math.abs

/** What the read-only check of both servers found. */
data class TunnelChecks(
    val iran: ManagedServer,
    val abroad: ManagedServer,
    val items: List<CheckItem>,
    val iranSites: List<String>,
    val abroadSites: List<String>,
    val iranReachesGithub: Boolean,
    /** Difference between the two servers' clocks in seconds. */
    val clockSkewSec: Long,
    /** Whether each server could open a TCP connection to the other; null when it could not be tested. */
    val iranReachesAbroad: Boolean? = null,
    val abroadReachesIran: Boolean? = null
) {
    /** The ways across that can work between these two servers. */
    val recommended: Set<TunnelTransport> get() = TunnelTransport.recommended(iranReachesAbroad, abroadReachesIran)
    val blocked: Boolean get() = items.any { !it.ok && it.blocking }
}

/**
 * What happened to one path when a real request was sent over it from the Iran server. A path
 * counts as working only in [ROUTE_VERIFIED]: an HTTPS request answered through it and the
 * address the internet saw was not one of the Iran server's own.
 */
enum class PathState {
    /** Two HTTPS targets answered through the path and the exit address is abroad. */
    ROUTE_VERIFIED,
    /** The request went through, but the exit address could not be read or was the Iran server's own. */
    NO_EXIT_PROOF,
    /** Reverse only: the server abroad holds a connection open, but no request was carried over it. */
    LINK_ONLY,
    FAILED
}

/** Evidence for one path: [latencyMs] is the request time, [exitIp] the address the internet saw. */
data class PathEvidence(val state: PathState, val latencyMs: Long? = null, val exitIp: String? = null) {
    val verified: Boolean get() = state == PathState.ROUTE_VERIFIED

    companion object {
        private val IP = Regex("^[0-9A-Fa-f:.]{2,45}$")

        /**
         * Reads one PATH_ value of the status script: `ok:<ms>[:<exit ip>]`, `link:<rtt ms>` or
         * `fail`. An exit that is one of [ownIps] (the Iran server's addresses) is not proof that
         * the request left abroad.
         */
        fun parse(value: String, ownIps: Set<String>): PathEvidence {
            val parts = value.split(':', limit = 3)
            val ms = parts.getOrNull(1)?.toLongOrNull()
            return when (parts[0]) {
                "ok" -> {
                    val ip = parts.getOrNull(2)?.trim()?.takeIf { IP.matches(it) }
                    val abroad = ip != null && ip !in ownIps
                    PathEvidence(if (abroad && ms != null) PathState.ROUTE_VERIFIED else PathState.NO_EXIT_PROOF, ms, ip)
                }
                "link" -> PathEvidence(PathState.LINK_ONLY, ms)
                else -> PathEvidence(PathState.FAILED)
            }
        }
    }
}

/**
 * The tunnel's state as a whole, from the last status check. Only [ROUTE_VERIFIED] and
 * [DEGRADED] mean real traffic crossed it; a running service or an open connection alone never does.
 */
enum class TunnelHealth {
    /** Every tested path carried a request to the internet abroad. */
    ROUTE_VERIFIED,
    /** At least one path carried traffic abroad, others failed. */
    DEGRADED,
    /** The services run, but no path carried a request with a foreign exit. */
    NO_EXTERNAL_ROUTE_OBSERVED,
    /** The tunnel service on the Iran server is not running. */
    FAILED,
    /** The check itself could not run (SSH failed, timed out). */
    UNKNOWN
}

/** A finished setup. [status] is null when the check after the setup could not run. */
data class TunnelOutcome(
    val iran: ManagedServer,
    val abroad: ManagedServer,
    val spec: TunnelSpec,
    val profile: VlessProfile,
    val link: String,
    val status: TunnelStatus?
) {
    val health: TunnelHealth get() = status?.health ?: TunnelHealth.UNKNOWN
}

/** The live state of a tunnel, read on the Iran server. */
data class TunnelStatus(
    /** Outbound tag ("t-reality-31001", "t-hy2"...) -> what a real request over that path found. */
    val evidence: Map<String, PathEvidence>,
    val ports: List<Int>,
    val running: Boolean,
    val serverTime: Long,
    val checkedAt: Long = System.currentTimeMillis(),
    /** Tag (a path "t-…" or a forwarded port "fw-…") -> bytes sent and received since Xray started; empty without link tuning. */
    val traffic: Map<String, Traffic> = emptyMap(),
    /** The watchdog's last check; null when the tunnel has no watchdog. */
    val watch: WatchState? = null,
    /** Xray version on the Iran server ("26.11.9"); null when the status script did not report it. */
    val xrayVersion: String? = null,
    /** The path the balancer picks for new connections now (hardened link); null when unknown. */
    val balancerPick: String? = null
) {
    /** Tag -> latency in ms for paths whose route abroad was verified; null for every other path. */
    val paths: Map<String, Long?> get() = evidence.mapValues { (_, e) -> e.latencyMs.takeIf { e.verified } }
    val working: Int get() = evidence.values.count { it.verified }
    val best: String? get() = evidence.filterValues { it.verified && it.latencyMs != null }.minByOrNull { it.value.latencyMs!! }?.key
    val health: TunnelHealth get() = when {
        !running -> TunnelHealth.FAILED
        working == 0 -> TunnelHealth.NO_EXTERNAL_ROUTE_OBSERVED
        working < evidence.size -> TunnelHealth.DEGRADED
        else -> TunnelHealth.ROUTE_VERIFIED
    }

    /** Bytes through one tag. */
    data class Traffic(val up: Long, val down: Long) { val total: Long get() = up + down }

    /** The watchdog's last check on the Iran server: [ok] or a run of [fails] misses, and how many restarts it made. */
    data class WatchState(val ok: Boolean?, val at: Long?, val fails: Int, val restarts: Int) {
        companion object {
            /** Reads `ok <time>`, `fail <time> <n>` or `waiting`. */
            fun parse(last: String?, restarts: String?): WatchState {
                val p = last.orEmpty().trim().split(' ')
                return WatchState(
                    ok = when (p.getOrNull(0)) { "ok" -> true; "fail" -> false; else -> null },
                    at = p.getOrNull(1)?.toLongOrNull(),
                    fails = p.getOrNull(2)?.toIntOrNull() ?: 0,
                    restarts = restarts?.trim()?.toIntOrNull() ?: 0
                )
            }
        }
    }

    companion object {
        /** Builds the status from the results of [TunnelScripts.iranStatus]; [host] is the Iran server's address in the app. */
        fun fromResults(r: Map<String, String>, host: String): TunnelStatus {
            val own = (r["LOCAL_IPS"].orEmpty().split(' ') + r["DIRECT_IP"].orEmpty() + host)
                .map { it.trim().removePrefix("[").removeSuffix("]") }.filter { it.isNotEmpty() }.toSet()
            return TunnelStatus(
                evidence = r.filterKeys { it.startsWith("PATH_") }.map { (k, v) -> k.removePrefix("PATH_") to PathEvidence.parse(v, own) }.toMap(),
                ports = r["PORTS"].orEmpty().split(' ').mapNotNull { it.toIntOrNull() },
                // Both units must run; Hysteria2's reports "off" when the tunnel does not use it.
                running = r["SVC_maximus-tunnel"] == "active" && r["SVC_maximus-tunnel-hy"].let { it == null || it == "active" || it == "off" } &&
                    r["SVC_maximus-spoof"].let { it == null || it == "active" },
                serverTime = r["TIME"]?.toLongOrNull() ?: 0L,
                traffic = r.filterKeys { it.startsWith("TRAFFIC_") }.mapNotNull { (k, v) ->
                    val (up, down) = v.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
                    val u = up.toLongOrNull() ?: return@mapNotNull null
                    val d = down.toLongOrNull() ?: return@mapNotNull null
                    k.removePrefix("TRAFFIC_") to Traffic(u, d)
                }.toMap(),
                watch = r["WATCH"]?.let { WatchState.parse(it, r["WATCH_RESTARTS"]) },
                xrayVersion = r["XRAY"]?.trim()?.takeIf { it.matches(Regex("[0-9][0-9.]{0,15}")) },
                balancerPick = r["BALANCER"]?.trim()?.takeIf { it.matches(Regex("t-[a-z0-9-]{1,40}")) }
            )
        }
    }
}

/**
 * Sets up and manages Maximus Tunnel over pinned SSH: the phone connects to the Iran server, which
 * forwards to the server abroad over every chosen transport and lets Xray pick the fastest one that
 * works. Blocking: call it off the main thread. [fetchProgram] downloads a server program on the
 * phone (for an Iran server that cannot reach GitHub); its hash is checked before it is sent.
 */
class TunnelManager(
    private val connect: (ManagedServer) -> RemoteShell = { SshShell.open(it) },
    private val fetchProgram: (String) -> ByteArray? = { null },
    /** The web panel's files (assets/tunnel-web, name -> text); null when they cannot be read. */
    private val webFiles: () -> Map<String, String>? = { null }
) {
    private fun run(shell: RemoteShell, script: ToolScript, progress: ActionProgress?, timeoutMs: Long = 15 * 60_000L): Map<String, String> {
        val reader = ScriptProgress(onStep = {}, onLog = { progress?.log(it) })
        val result = shell.run(script.text, timeoutMs) { reader.line(it) }
        if (result.exitCode != 0) {
            val tail = result.output.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("##") }.toList().takeLast(2).joinToString(" · ")
            throw TunnelScriptException(result.exitCode, tail.ifBlank { "The server reported an error (exit ${result.exitCode})" }.take(220))
        }
        return reader.results
    }

    private fun facts(shell: RemoteShell) = ServerFacts.parse(shell.run(ServerFacts.SCRIPT, 60_000L).output)

    // ------------------------------------------------------------------ check

    fun check(iranServer: ManagedServer, abroadServer: ManagedServer): TunnelChecks {
        require(iranServer.location == ServerLocation.IRAN && abroadServer.location == ServerLocation.ABROAD) { "Pick one server in Iran and one abroad" }
        fun one(s: ManagedServer, sites: List<String>, peer: ManagedServer): Triple<ManagedServer, Map<String, String>, Long> = connect(s).use { shell ->
            val f = facts(shell)
            val before = System.currentTimeMillis() / 1000
            val r = if (f.blocker() == null) runCatching { run(shell, TunnelScripts.check(sites, peer.host, peer.sshPort), null, 3 * 60_000L) }.getOrDefault(emptyMap()) else emptyMap()
            Triple(s.copy(facts = f, checkedAt = System.currentTimeMillis()), r, before)
        }
        val (iran, ir, irPhone) = one(iranServer, TunnelScripts.IRAN_SNI, abroadServer)
        val (abroad, ab, abPhone) = one(abroadServer, TunnelScripts.ABROAD_SNI, iranServer)
        val irFacts = iran.facts!!
        val abFacts = abroad.facts!!
        val irOffset = ir["TIME"]?.toLongOrNull()?.minus(irPhone)
        val abOffset = ab["TIME"]?.toLongOrNull()?.minus(abPhone)
        val skew = if (irOffset != null && abOffset != null) abs(irOffset - abOffset) else 0L
        val iranSites = ir["SNI"].orEmpty().split(',').filter { it.isNotBlank() }
        val abroadSites = ab["SNI"].orEmpty().split(',').filter { it.isNotBlank() }
        val github = ir["GITHUB"] == "ok"
        fun reach(v: String?) = when (v) { "ok" -> true; "no" -> false; else -> null }
        val forward = reach(ir["REACH"])
        val backward = reach(ab["REACH"])
        val items = buildList {
            for ((label, s, f) in listOf(Triple("Iran server", iran, irFacts), Triple("Server abroad", abroad, abFacts))) {
                val blocker = f.blocker()
                add(CheckItem("$label · ${s.displayName}", blocker == null,
                    blocker ?: listOf(f.osName.ifBlank { "Linux" }, f.arch).filter { it.isNotBlank() }.joinToString(" · ")))
            }
            add(CheckItem("Clocks agree", skew <= 90, if (skew <= 90) "within ${skew}s" else "${skew}s apart; turn on NTP (timedatectl set-ntp true)", blocking = false))
            add(CheckItem("Camouflage site abroad", abroadSites.isNotEmpty(),
                abroadSites.firstOrNull() ?: "none answered with TLS 1.3; using ${TunnelScripts.ABROAD_SNI.first()}", blocking = false))
            add(CheckItem("Camouflage site in Iran", iranSites.isNotEmpty(),
                iranSites.firstOrNull() ?: "none answered with TLS 1.3; using ${TunnelScripts.IRAN_SNI.first()}", blocking = false))
            add(CheckItem("Iran server reaches GitHub", github,
                if (github) "downloads programs itself" else "blocked; this phone will send the verified programs", blocking = false))
            add(CheckItem("Iran server reaches the server abroad", forward != false, when (forward) {
                // Only the SSH port is known to listen before setup; each way is tested with real traffic after it.
                true -> "SSH port answers; each way gets a real traffic test after setup"
                false -> "no connection; the reverse way will carry the tunnel"
                null -> "could not be tested; trying every way"
            }, blocking = false))
            add(CheckItem("Server abroad reaches the Iran server", backward != false, when (backward) {
                true -> "SSH port answers; the reverse way gets a real traffic test after setup"
                false -> "no connection; the reverse way stays off"
                null -> "could not be tested; trying every way"
            }, blocking = false))
        }
        return TunnelChecks(iran, abroad, items, iranSites, abroadSites, github, skew, forward, backward)
    }

    // ------------------------------------------------------------------ plan

    /** A new tunnel for the checked servers, or an update of [previous] that keeps its keys and ports. */
    fun plan(
        checks: TunnelChecks,
        transports: Set<TunnelTransport>,
        rotationHours: Int,
        previous: TunnelSpec? = null,
        tuning: Boolean = true,
        watchdog: Boolean = true,
        forwards: List<PortForward> = previous?.forwards.orEmpty(),
        hardened: Boolean = tuning,
        webPanel: Boolean = true,
        webPublic: Boolean = previous?.webPublic ?: false,
        /** BackPack failover: on for new tunnels and for old ones on their first update after it existed. */
        bpFailover: Boolean = previous?.takeIf { it.bpExitPort > 0 }?.bpFailover ?: true,
        /** Iran port of the BACKUP BackPack link that reaches the exit ([BackPackSpec.exitPort]); 0 when none. */
        bpFailoverPort: Int = previous?.bpFailoverPort ?: 0
    ): TunnelSpec {
        val irFacts = checks.iran.facts!!
        val abFacts = checks.abroad.facts!!
        val abroadUsed = abFacts.tcpPorts + abFacts.udpPorts
        val iranUsed = irFacts.tcpPorts + irFacts.udpPorts
        // An update also avoids every TCP port another program on the server abroad (where the rotating
        // ports listen) took since the first setup, e.g. a panel's new inbound, but not the tunnel's own.
        val avoid = previous?.let { it.avoidPorts + (abFacts.tcpPorts - ownPorts(it)) }
            ?: (abroadUsed + iranUsed + setOf(checks.iran.sshPort, checks.abroad.sshPort))
        // The status check borrows 39000-40999 on the Iran server for its short-lived test proxies.
        val entryPort = previous?.entryPort ?: ServerRandom.port(iranUsed, exclude = STATUS_PROBE_PORTS)
        val hyPort = previous?.hyPort ?: ServerRandom.port(abroadUsed, exclude = avoid)
        val fixed = mutableMapOf<TunnelTransport, Int>()
        TunnelTransport.ROTATING.forEach { t ->
            fixed[t] = previous?.fixedPorts?.get(t) ?: ServerRandom.port(abroadUsed, exclude = avoid + hyPort + fixed.values)
        }
        val hyLocal = previous?.hyLocalPort ?: ServerRandom.port(iranUsed, range = 10_000..19_999)
        val rvProbe = previous?.rvProbePort?.takeIf { it > 0 } ?: ServerRandom.port(iranUsed, range = 10_000..19_999, exclude = setOf(hyLocal))
        // Loopback on both servers, so it avoids what either one already uses.
        val api = previous?.apiPort?.takeIf { it > 0 }
            ?: ServerRandom.port(iranUsed + abroadUsed, range = 10_000..19_999, exclude = setOf(hyLocal, rvProbe))
        val forwarded = forwards.flatMap { it.ports }.toSet()
        val busy = iranUsed - previous?.let { ownPorts(it) }.orEmpty()
        forwarded.firstOrNull { it in busy }?.let { error("Port $it is already used on the Iran server; pick another port to forward") }
        val watch = previous?.watchPort?.takeIf { it > 0 }
            ?: ServerRandom.port(iranUsed, range = 10_000..19_999, exclude = setOf(hyLocal, rvProbe, api) + forwarded)
        // The web panel keeps its port and token across updates; it is on for every new tunnel (loopback only).
        val web = previous?.webPort?.takeIf { it > 0 }
            ?: ServerRandom.port(iranUsed, range = 10_000..19_999, exclude = setOf(hyLocal, rvProbe, api, watch) + forwarded)
        // The loopback REALITY exit abroad that BackPack links forward to; it keeps its port across updates.
        val bpExit = previous?.bpExitPort?.takeIf { it > 0 }
            ?: ServerRandom.port(abroadUsed, range = 10_000..19_999, exclude = avoid + setOf(api, hyPort) + fixed.values)
        val exitSni = previous?.exitSni ?: checks.abroadSites.firstOrNull() ?: TunnelScripts.ABROAD_SNI.first()
        // The sites the rotating ways take turns with: the tunnel's own and every other site the server abroad
        // just reached with TLS 1.3 + HTTP/2 (a site that stopped answering drops out on update), leaving out
        // the targets Xray warns about while at least two others answer.
        val candidates = (listOf(exitSni) + checks.abroadSites).distinct()
        val preferred = candidates.filterNot { TunnelScripts.discouragedTarget(it) }.takeIf { it.size >= 2 } ?: candidates
        val exitSnis = if (!hardened) emptyList() else preferred.take(EXIT_SNI_COUNT).takeIf { it.size >= 2 } ?: previous?.exitSnis.orEmpty()
        return TunnelSpec(
            iranId = checks.iran.id, abroadId = checks.abroad.id,
            transports = transports, rotationHours = rotationHours,
            seed = previous?.seed ?: TunnelRandom.hex(16),
            avoidPorts = avoid, fixedPorts = fixed,
            entryPort = entryPort,
            entryUuid = previous?.entryUuid ?: TunnelRandom.uuid(),
            entrySni = previous?.entrySni ?: checks.iranSites.firstOrNull() ?: TunnelScripts.IRAN_SNI.first(),
            entryPublicKey = previous?.entryPublicKey.orEmpty(),
            entryShortId = previous?.entryShortId ?: TunnelRandom.hex(4),
            linkUuid = previous?.linkUuid ?: TunnelRandom.uuid(),
            exitSni = exitSni,
            exitPublicKey = previous?.exitPublicKey.orEmpty(),
            exitShortId = previous?.exitShortId ?: TunnelRandom.hex(4),
            xhttpPath = previous?.xhttpPath ?: TunnelRandom.path(),
            hyPort = hyPort,
            hyAuth = previous?.hyAuth ?: ServerRandom.secret(24),
            hyObfs = previous?.hyObfs ?: ServerRandom.secret(24),
            hyCertPem = previous?.hyCertPem.orEmpty(),
            hyLocalPort = hyLocal,
            reverseUuid = previous?.reverseUuid?.takeIf { it.isNotBlank() } ?: TunnelRandom.uuid(),
            rvProbePort = rvProbe,
            apiPort = api,
            tuning = tuning,
            watchdog = watchdog,
            watchPort = if (watchdog) watch else 0,
            forwards = forwards,
            exitSnis = exitSnis,
            hardened = hardened,
            webPanel = webPanel, webPort = web, webPublic = webPanel && webPublic,
            webToken = previous?.webToken?.takeIf { it.isNotBlank() } ?: TunnelRandom.hex(24),
            webCertSha256 = previous?.webCertSha256.orEmpty(),
            bpFailover = bpFailover, bpExitPort = bpExit, bpFailoverPort = if (bpFailover) bpFailoverPort else 0,
            createdAt = previous?.createdAt ?: System.currentTimeMillis()
        ).also { TunnelScripts.validate(it) }
    }

    // ------------------------------------------------------------------ install

    val steps = listOf(
        "Check both servers", "Set up the server abroad", "Get programs to the Iran server",
        "Set up the Iran server", "Test the paths between them", "Create your config"
    )

    /**
     * Sets up both servers: abroad first (it creates the keys the Iran server needs), then Iran.
     * [renewKeys] replaces the REALITY keys and the Hysteria2 certificate on both.
     */
    fun install(iranServer: ManagedServer, abroadServer: ManagedServer, planned: TunnelSpec, renewKeys: Boolean, progress: ActionProgress): TunnelOutcome {
        progress.step(1)
        TunnelScripts.validate(planned)
        if (planned.spoof != null) {
            SpoofCarrierSpec.ipv4(iranServer.host); SpoofCarrierSpec.ipv4(abroadServer.host)
            require(iranServer.host != abroadServer.host) { "Choose two distinct servers" }
        }
        var spec = planned
        val carrier = SpoofCarrierManager(connect, fetchProgram)
        val (iranFacts, abroadFacts) = connect(iranServer).use { facts(it) } to connect(abroadServer).use { facts(it) }
        iranFacts.blocker()?.let { error("Iran server: $it") }
        abroadFacts.blocker()?.let { error("Server abroad: $it") }
        val iranArch = iranFacts.goArch!!
        val abroadArch = abroadFacts.goArch!!

        val isUpdate = planned.exitPublicKey.isNotEmpty()
        var abroadTouched = false
        var iranTouched = false
        var carrierStaged = false
        var accepted = false
        try {
        progress.step(2)
        progress.log("Server abroad: ${abroadServer.host}")
        connect(abroadServer).use { shell ->
            abroadTouched = true
            val r = run(shell, TunnelScripts.abroadInstall(spec, abroadArch, abroadServer.host, renewKeys), progress)
            val pub = r["PUBKEY"].orEmpty()
            require(pub.matches(Regex("[A-Za-z0-9_-]{43}"))) { "The server abroad did not return its REALITY key" }
            spec = spec.copy(exitPublicKey = pub)
            if (TunnelTransport.HYSTERIA2 in spec.transports) {
                val pem = runCatching { String(Base64.getDecoder().decode(r["CERT"].orEmpty())) }.getOrDefault("")
                require(pem.contains("BEGIN CERTIFICATE")) { "The server abroad did not return its Hysteria2 certificate" }
                spec = spec.copy(hyCertPem = pem.trim())
            }
        }

        if (spec.spoof != null) {
            val selected = carrier.setup(iranServer.copy(facts = iranFacts), abroadServer.copy(facts = abroadFacts),
                spec.spoof!!, spec.hyPort, progress::log)
            carrierStaged = true
            spec = spec.copy(spoof = selected)
        }

        progress.step(3)
        val needed = buildList {
            add("xray-linux-$iranArch" to "${TunnelScripts.BIN}/xray")
            if (TunnelTransport.HYSTERIA2 in spec.transports) add("hysteria-linux-$iranArch" to "${TunnelScripts.BIN}/hysteria")
        }
        val panel = if (spec.webPanel) runCatching { webFiles() }.getOrNull() else null
        val iranScript = { s: TunnelSpec -> TunnelScripts.iranInstall(s, iranArch, abroadServer.host, renewKeys,
            iranServer.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.port, iranServer.host, panel) }
        var installed: Map<String, String>? = null
        // An update changed the server abroad already (maybe a new key); if the Iran server fails,
        // put the server abroad back so the running pair keeps working.
        try { connect(iranServer).use { shell ->
            progress.step(4)
            iranTouched = true
            installed = try {
                run(shell, iranScript(spec), progress)
            } catch (e: TunnelScriptException) {
                if (e.exitCode != ToolScripts.EXIT_DOWNLOAD) throw e
                progress.step(3)
                progress.log("The Iran server cannot download from GitHub; sending the verified programs from this phone")
                needed.forEach { (name, path) -> relay(shell, name, if (iranArch == abroadArch) abroadServer to path else null, progress) }
                progress.step(4)
                run(shell, iranScript(spec), progress)
            }
        } } catch (e: Exception) {
            if (spec.spoof == null && isUpdate) {
                runCatching { connect(abroadServer).use { run(it, TunnelScripts.restorePrevious(), progress) } }
                    .exceptionOrNull()?.let(e::addSuppressed)
            }
            throw e
        }
        val r = installed!!
        val entryPub = r["PUBKEY"].orEmpty()
        require(entryPub.matches(Regex("[A-Za-z0-9_-]{43}"))) { "The Iran server did not return its REALITY key" }
        spec = spec.copy(entryPublicKey = entryPub)
        r["WEB_FP"]?.trim()?.takeIf { it.matches(Regex("^[0-9A-Fa-f:]{64,95}$")) }?.let { spec = spec.copy(webCertSha256 = it) }
        when (r["WEB"]) {
            "failed" -> progress.log("The web panel could not be set up (python3 with ssl is needed); the tunnel works without it")
            "active" -> progress.log("Web panel is on (${if (spec.webPublic) "HTTPS, port ${spec.webPort}" else "this server only, opened from the app"})")
            null -> if (spec.webPanel && panel == null) progress.log("The web panel files are missing in this app; skipped it")
        }

        progress.step(5)
        if (TunnelTransport.REVERSE in spec.transports) {
            progress.log("Linking the server abroad back to the Iran server")
            connect(abroadServer).use { run(it, TunnelScripts.abroadReverse(spec, iranServer.host), progress, 3 * 60_000L) }
            // The server abroad opens its first connections within a few seconds.
            Thread.sleep(REVERSE_SETTLE_MS)
        }
        val status = verify(iranServer, progress)
        if (spec.spoof != null) {
            if (status == null || status.working == 0) {
                error("Spoof carrier did not carry authenticated traffic abroad")
            }
            carrier.commit(iranServer, abroadServer)
        }

        if (spec.spoof == null && planned.exitPublicKey.isNotEmpty() && status?.working?.let { it > 0 } == true &&
            TunnelSpec.fromSettings(iranServer.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.settings.orEmpty())?.spoof != null) {
            carrier.remove(iranServer); carrier.remove(abroadServer)
        }
        accepted = true
        progress.step(6)
        val iranTool = InstalledTool(ServerToolCatalog.MAXIMUS_TUNNEL, port = spec.entryPort,
            profileId = iranServer.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.profileId, settings = spec.toSettings(TunnelSpec.ROLE_IRAN))
        val abroadTool = InstalledTool(ServerToolCatalog.MAXIMUS_TUNNEL, port = null, settings = spec.toSettings(TunnelSpec.ROLE_ABROAD))
        val now = System.currentTimeMillis()
        val iran = iranServer.withTool(iranTool).copy(facts = iranFacts, checkedAt = now)
        val abroad = abroadServer.withTool(abroadTool).copy(facts = abroadFacts, checkedAt = now)
        return TunnelOutcome(iran, abroad, spec, TunnelConfigs.entryProfile(spec, iran, abroad), TunnelConfigs.entryLink(spec, iran, abroad),
            status)
        } catch (failure: Exception) {
            if (planned.spoof != null && !accepted) {
                val actions = mutableListOf<() -> Unit>()
                if (carrierStaged) actions += { carrier.rollback(iranServer, abroadServer, force = true) }
                if (iranTouched) actions += { connect(iranServer).use { run(it, if (isUpdate) TunnelScripts.restorePrevious()
                    else TunnelScripts.uninstall(TunnelSpec.ROLE_IRAN, spec.entryPort, spec.hyPort), progress) }; Unit }
                if (abroadTouched) actions += { connect(abroadServer).use { run(it, if (isUpdate) TunnelScripts.restorePrevious()
                    else TunnelScripts.uninstall(TunnelSpec.ROLE_ABROAD, null, spec.hyPort), progress) }; Unit }
                rollbackAll(failure, actions)
                progress.log(if (failure.suppressed.isEmpty()) "Previous setup restored" else
                    "Rollback incomplete: ${failure.suppressed.size} actions failed; check both servers")
            }
            throw failure
        }
    }

    /**
     * Sends a real request over every path from the Iran server. A fresh Xray probes its paths
     * in the first seconds and the reverse link needs a moment to open, so a check that finds
     * no verified path is repeated once. A check that cannot run is logged and returns null:
     * the setup is then reported as not verified, never as working.
     */
    private fun verify(iranServer: ManagedServer, progress: ActionProgress): TunnelStatus? {
        var status: TunnelStatus? = null
        for (attempt in 1..VERIFY_ATTEMPTS) {
            status = try { status(iranServer, progress) } catch (e: Exception) {
                progress.log("Could not test the paths: ${e.message.orEmpty().take(160)}"); null
            }
            if (status != null && status.working > 0) break
            if (attempt < VERIFY_ATTEMPTS) { progress.log("No path verified yet; testing again in a few seconds"); Thread.sleep(VERIFY_RETRY_MS) }
        }
        status?.evidence?.forEach { (tag, e) -> progress.log("$tag: " + describe(e)) }
        progress.log(when (status?.health ?: TunnelHealth.UNKNOWN) {
            TunnelHealth.ROUTE_VERIFIED -> "Every path carried a real request abroad"
            TunnelHealth.DEGRADED -> "${status!!.working} of ${status.evidence.size} paths carried a real request abroad"
            TunnelHealth.NO_EXTERNAL_ROUTE_OBSERVED -> "The servers are set up, but no path carried a request abroad"
            TunnelHealth.FAILED -> "The tunnel service on the Iran server is not running"
            TunnelHealth.UNKNOWN -> "The paths could not be tested; the tunnel is not verified"
        })
        return status
    }

    /**
     * Sends a pinned program to the Iran server's staging folder: downloaded on this phone, or else
     * copied from the server abroad. Either way its SHA-256 must match before it is sent, and the
     * server checks it again before installing it.
     */
    private fun relay(target: RemoteShell, name: String, fromAbroad: Pair<ManagedServer, String>?, progress: ActionProgress) {
        val expected = requireNotNull(ServerBinaries.SHA256[name]) { "No pinned hash for $name" }
        fun ok(b: ByteArray?) = b != null && sha256(b) == expected
        var data = runCatching { fetchProgram(name) }.getOrNull()
        if (ok(data)) progress.log("Downloaded $name on this phone (${data!!.size / 1_048_576} MB, checksum ok)")
        else if (fromAbroad != null) {
            progress.log("Copying $name from the server abroad")
            data = runCatching { connect(fromAbroad.first).use { it.download(fromAbroad.second) } }.getOrNull()
        }
        check(ok(data)) { "Could not get a verified copy of $name. Turn on a VPN on this phone and try again." }
        progress.log("Sending $name to the Iran server")
        target.upload(data!!, "${ToolScripts.STAGE_DIR}/$name")
    }

    private fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------ manage

    fun status(iran: ManagedServer, progress: ActionProgress? = null): TunnelStatus = connect(iran).use { shell ->
        TunnelStatus.fromResults(run(shell, TunnelScripts.iranStatus(), progress, 3 * 60_000L), iran.host)
    }

    /**
     * Moves every rotating port right now with a new seed: abroad first, then Iran. If the Iran
     * server cannot take the new seed, the server abroad goes back to the old one, so the two
     * never listen and dial on different ports.
     */
    fun reseed(iran: ManagedServer, abroad: ManagedServer, spec: TunnelSpec): Pair<ManagedServer, ManagedServer> {
        require(spec.rotationHours > 0) { "The ports are fixed. Turn on rotation to move them." }
        val next = spec.copy(seed = TunnelRandom.hex(16))
        connect(abroad).use { run(it, TunnelScripts.reseed(next.seed), null) }
        try {
            connect(iran).use { run(it, TunnelScripts.reseed(next.seed), null) }
        } catch (e: Exception) {
            val undone = runCatching { connect(abroad).use { run(it, TunnelScripts.reseed(spec.seed), null) } }.isSuccess
            throw IllegalStateException(
                "The Iran server could not move its ports (${e.message}). " +
                    if (undone) "The server abroad was moved back, so nothing changed." else "The server abroad could not be moved back; try again.", e)
        }
        return iran.withTool(iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!.copy(settings = next.toSettings(TunnelSpec.ROLE_IRAN))) to
            abroad.withTool(abroad.tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!.copy(settings = next.toSettings(TunnelSpec.ROLE_ABROAD)))
    }

    /**
     * Turns the balancer's BackPack fallback on ([port] > 0, the BACKUP link's Iran port) or off (0) on the
     * Iran server without reinstalling; returns the Iran server with the updated spec. Does nothing when the
     * tunnel predates the BackPack exit or has failover turned off.
     */
    fun bpLink(iran: ManagedServer, port: Int): ManagedServer {
        val tool = iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL) ?: return iran
        val spec = TunnelSpec.fromSettings(tool.settings) ?: return iran
        val next = spec.copy(bpFailoverPort = if (spec.bpFailover && spec.bpExitPort > 0) port else 0)
        if (next.bpFailoverPort == spec.bpFailoverPort) return iran
        connect(iran).use { run(it, TunnelScripts.bpLink(next), null, 2 * 60_000L) }
        return iran.withTool(tool.copy(settings = next.toSettings(TunnelSpec.ROLE_IRAN)))
    }

    // ------------------------------------------------------------------ replacing a server

    /** The REALITY key file of one side ("abroad": the exits' key; else the phone's entry key). */
    private fun keyFile(abroadSide: Boolean) = "${TunnelScripts.DIR}/${if (abroadSide) "reality.key" else "entry.key"}"

    /**
     * Reads the REALITY key file of [server] (base64), so a replacement server can keep the same key and the
     * other side (or the phone) needs no new one. Null when the server cannot be reached or has no key.
     */
    fun readKey(server: ManagedServer, abroadSide: Boolean): String? = runCatching {
        connect(server).use { shell ->
            run(shell, ToolScripts.script(
                "if §SUDO test -s ${keyFile(abroadSide)}; then result KEY \"§(§SUDO base64 ${keyFile(abroadSide)} | tr -d '\\n')\"; fi",
                emptyList(), mutating = false), null, 60_000L)["KEY"]
        }
    }.getOrNull()?.trim()?.takeIf { KEY_B64.matches(it) }

    /** Puts a key read by [readKey] on [server] before its first install there. */
    fun writeKey(server: ManagedServer, abroadSide: Boolean, keyB64: String) {
        require(KEY_B64.matches(keyB64)) { "Invalid key" }
        connect(server).use { shell ->
            run(shell, ToolScripts.script(
                """
                §SUDO mkdir -p ${TunnelScripts.DIR}
                printf '%s' '$keyB64' | base64 -d | write_file ${keyFile(abroadSide)} 0600
                §SUDO grep -q PrivateKey ${keyFile(abroadSide)} || { echo 'The key did not copy' >&2; exit 70; }
                """, emptyList()), null, 60_000L)
        }
    }

    fun restart(server: ManagedServer) {
        connect(server).use {
            if (TunnelSpec.fromSettings(server.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.settings.orEmpty())?.spoof != null)
                run(it, ToolScripts.script("§SUDO systemctl restart maximus-spoof\nwait_active maximus-spoof", emptyList()), null, 60_000)
            run(it, TunnelScripts.restart(), null, 2 * 60_000L)
        }
    }

    fun logs(server: ManagedServer): List<String> = connect(server).use { shell ->
        val lines = mutableListOf<String>()
        run(shell, TunnelScripts.logs(), object : ActionProgress {
            override fun step(index: Int) = Unit
            override fun log(line: String) { lines += line }
        }, 60_000L)
        lines
    }

    // ------------------------------------------------------------------ dashboard

    /** A quick read of both servers for the dashboard; the server abroad may be null when it does not answer. */
    fun metrics(iran: ManagedServer, abroad: ManagedServer?): TunnelMetrics {
        val ir = connect(iran).use { run(it, TunnelOps.metrics(TunnelSpec.ROLE_IRAN), null, 60_000L) }
        val ab = abroad?.let { a -> runCatching { connect(a).use { run(it, TunnelOps.metrics(TunnelSpec.ROLE_ABROAD), null, 60_000L) } }.getOrNull() }
        return TunnelMetrics.fromResults(ir, ab)
    }

    fun speedTest(iran: ManagedServer, perPath: Boolean, bytes: Int, progress: ActionProgress? = null): List<SpeedTestResult> =
        connect(iran).use { SpeedTestResult.fromResults(run(it, TunnelOps.speedTest(perPath, bytes), progress, 10 * 60_000L)) }

    fun logs(server: ManagedServer, source: TunnelOps.LogSource): List<String> = connect(server).use { shell ->
        val lines = mutableListOf<String>()
        run(shell, TunnelOps.logs(source), object : ActionProgress {
            override fun step(index: Int) = Unit
            override fun log(line: String) { lines += line }
        }, 60_000L)
        lines
    }

    fun serverBackups(server: ManagedServer): List<ServerBackup> =
        connect(server).use { ServerBackup.fromResults(run(it, TunnelOps.listBackups(), null, 60_000L)) }

    fun createServerBackup(server: ManagedServer): String =
        connect(server).use { run(it, TunnelOps.createBackup(), null, 3 * 60_000L)["BACKUP"].orEmpty() }

    fun deleteServerBackup(server: ManagedServer, name: String) {
        connect(server).use { run(it, TunnelOps.deleteBackup(name), null, 60_000L) }
    }

    fun restoreServerBackup(server: ManagedServer, name: String) {
        connect(server).use { run(it, TunnelOps.restoreBackup(name), null, 5 * 60_000L) }
    }

    /**
     * Turns the web panel on or off, makes it public or loopback-only, or gives it a new token, on the
     * Iran server only. Returns the Iran server with the tunnel's settings updated.
     */
    fun setWeb(iran: ManagedServer, spec: TunnelSpec, on: Boolean, public: Boolean, newToken: Boolean): ManagedServer {
        val busy = (iran.facts?.tcpPorts.orEmpty() + iran.facts?.udpPorts.orEmpty()) - ownPorts(spec)
        var next = spec.copy(
            webPanel = on, webPublic = on && public,
            webPort = spec.webPort.takeIf { it > 0 } ?: ServerRandom.port(busy + ownPorts(spec), range = 10_000..19_999),
            webToken = if (newToken || spec.webToken.isBlank()) TunnelRandom.hex(24) else spec.webToken
        )
        TunnelScripts.validate(next)
        val files = if (on) requireNotNull(runCatching { webFiles() }.getOrNull()) { "The web panel files are missing in this app" } else null
        val r = connect(iran).use { run(it, TunnelWeb.apply(next, iran.host, files), null, 5 * 60_000L) }
        r["WEB_FP"]?.trim()?.takeIf { it.matches(Regex("^[0-9A-Fa-f:]{64,95}$")) }?.let { next = next.copy(webCertSha256 = it) }
        if (!next.webPublic) next = next.copy(webCertSha256 = "")
        val tool = iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!
        return iran.withTool(tool.copy(settings = next.toSettings(TunnelSpec.ROLE_IRAN)))
    }

    /**
     * Opens the loopback web panel on this phone: an SSH session to the Iran server that forwards a
     * free local port to the panel. The caller keeps the returned shell open while the panel is in use.
     */
    fun openWebForward(iran: ManagedServer, spec: TunnelSpec): Pair<RemoteShell, Int> {
        require(spec.webPanel && spec.webPort > 0) { "Turn the web panel on first" }
        val shell = connect(iran)
        return try { shell to shell.forwardLocal(spec.webPort) } catch (e: Exception) { shell.close(); throw e }
    }

    /** Removes the tunnel from [server] (one side); the other side is removed by its own call. */
    fun uninstall(server: ManagedServer, spec: TunnelSpec?): ManagedServer {
        val role = if (server.location == ServerLocation.IRAN) TunnelSpec.ROLE_IRAN else TunnelSpec.ROLE_ABROAD
        connect(server).use {
            run(it, TunnelScripts.uninstall(role, spec?.entryPort, spec?.takeIf { TunnelTransport.HYSTERIA2 in it.transports }?.hyPort), null)
        }
        if (spec?.spoof != null) SpoofCarrierManager(connect).remove(server)
        return server.withoutTool(ServerToolCatalog.MAXIMUS_TUNNEL)
    }
}

private const val REVERSE_SETTLE_MS = 4_000L
/** Camouflage sites a hardened tunnel's rotating ways take turns with (one per way is enough for three ways and a spare). */
private const val EXIT_SNI_COUNT = 4

/** Every port the tunnel described by [spec] listens on or dials on either server, now and in the previous period. */
private val KEY_B64 = Regex("^[A-Za-z0-9+/=]{40,400}$")

internal fun ownPorts(spec: TunnelSpec, nowMs: Long = System.currentTimeMillis()): Set<Int> = buildSet {
    addAll(listOf(spec.entryPort, spec.hyPort, spec.hyLocalPort, spec.rvProbePort, spec.apiPort, spec.watchPort, spec.webPort, spec.bpExitPort).filter { it > 0 })
    addAll(spec.fixedPorts.values)
    spec.forwards.forEach { addAll(it.ports) }
    if (spec.rotationHours > 0) {
        val e = TunnelPorts.epoch(spec.rotationHours, nowMs)
        addAll(TunnelPorts.portsAt(spec, e).values); addAll(TunnelPorts.portsAt(spec, e - 1).values)
    }
}
private const val VERIFY_ATTEMPTS = 2
private const val VERIFY_RETRY_MS = 8_000L

/** One line for the setup log about a path. */
internal fun describe(e: PathEvidence): String = when (e.state) {
    PathState.ROUTE_VERIFIED -> "${e.latencyMs} ms, exit ${e.exitIp}"
    PathState.NO_EXIT_PROOF -> "answered in ${e.latencyMs} ms, but the exit address " +
        (e.exitIp?.let { "($it) is the Iran server's own" } ?: "could not be read")
    PathState.LINK_ONLY -> "linked (${e.latencyMs} ms), but no request went through"
    PathState.FAILED -> "no answer"
}

class TunnelScriptException(val exitCode: Int, message: String) : IllegalStateException(message)
/** Ports the status check uses on the Iran server for its test proxies (39000 + up to 999 + a few). */
private val STATUS_PROBE_PORTS: Set<Int> = (39_000..40_999).toSet()

/** Never let one unavailable host prevent cleanup of another; preserve the original failure. */
internal fun rollbackAll(failure: Exception, actions: List<() -> Unit>) {
    actions.forEach { action -> runCatching(action).exceptionOrNull()?.let(failure::addSuppressed) }
}
