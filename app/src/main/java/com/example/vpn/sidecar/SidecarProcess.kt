package com.example.vpn.sidecar

import com.example.core.SecretRedactor
import com.example.xray.XrayLogManager
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/** One running engine program. */
class SidecarProcess(
    private val name: String,
    private val process: Process,
    val socksPort: Int,
    private val readyLine: Regex? = null,
    private val logOutput: Boolean = true
) : RunningEngine {
    @Volatile private var sawReadyLine = readyLine == null
    @Volatile override var transportGeneration: Long = 0
        private set
    @Volatile private var stopping = false
    @Volatile private var ready = false
    @Volatile private var failureHint: String? = null
    @Volatile override var startupStage: String? = null
        private set
    @Volatile override var transportStageSinceMs: Long? = null
        private set
    private val psiphonStartup = PsiphonSidecar.StartupProgress()
    @Volatile override var startupFailure: String? = null
        private set
    @Volatile private var sawValidated = false
    @Volatile override var edgeStalled: Boolean = false
        private set
    /** V1.0.5: the first crash line the program printed (a Go panic / fatal error), redacted and bounded. */
    @Volatile private var firstCrash: String? = null
    /**
     * Build 196 Iran retest: Aether prints its negotiated group after every MASQUE handshake, scan probes included (33
     * identical "key exchange P-256" lines in one connect). The log line is written once per engine program and again
     * only when the group changes ([TlsKeyExchange.logOnce]); the badge still follows every report.
     */
    @Volatile private var loggedKeyExchange: String? = null
    /** V1.0.5: the program's last output lines (redacted, bounded), for a failure that names no cause. */
    private val outputTail = ArrayDeque<String>()
    /** When the program last printed a line (monotonic ms), for [ReadyWatch.silentStall]. */
    @Volatile private var lastOutputMs = System.nanoTime() / 1_000_000

    /**
     * Build 200 Iran rig: direct Psiphon and Shir o Khorshid printed their tunnel line (`Tunnels {"count":1}`) and the app
     * called them ready, then every request through the local port failed (PROXY_HANDSHAKE_FAILED): the filter cut the
     * tunnel right after it came up. For the Psiphon family, ready now also needs one real HTTPS request through the
     * local port ([TunnelCheck]); until one passes the engine keeps its own retries running within its window.
     */
    private val tunnelCheck: Boolean = readyLine != null && psiphonFamily(name)
    @Volatile private var lastTunnelCheckMs = 0L
    @Volatile private var tunnelChecksFailed = 0

    /** Psiphon only: the last notices before readiness (type + sanitized fields), for the startup-failure event. */
    fun psiphonNotices(): String? = psiphonStartup.recentNotices()

    /** Psiphon only: what this start dialed (counts and protocol names), for the TCP retry decision and diagnostics. */
    fun psiphonDials(): PsiphonSidecar.StartupDials = psiphonStartup.dials()

    /** Psiphon only: how far the start got (0 nothing, 1 region list, 2 dialing, 3 server connected). */
    fun psiphonStage(): Int = psiphonStartup.progressStage

    /** Psiphon only: the regions its AvailableEgressRegions notice listed; null until one arrives. */
    fun psiphonAvailableRegions(): List<String>? = psiphonStartup.availableRegions()

    /** Psiphon only: the region of the server its tunnel connected to. */
    fun psiphonConnectedRegion(): String? = psiphonStartup.connectedRegion()

    /** Aether: a stall line after a validated tunnel marks the MASQUE edge as stalled ([AetherEdgeStall]). */
    private fun observeEdge(line: String) {
        if (AetherEdgeStall.validated(line)) sawValidated = true
        else if (sawValidated && AetherEdgeStall.stalled(line)) edgeStalled = true
    }

    private val logThread = Thread({
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                // Engines can print server addresses and keys; only redacted, bounded lines reach the log.
                lines.forEachIndexed { index, line ->
                    lastOutputMs = System.nanoTime() / 1_000_000
                    EngineSignals.publish(name, line)
                    reportApiTlsEvent(line)
                    // ConnectedServerRegion can follow the Tunnels notice that makes the start ready.
                    if (psiphonFamily(name) && (!ready || line.contains("ConnectedServerRegion")))
                        psiphonStartup.observe(line)
                    if (name == AetherSidecar.ID) aetherStage(line)?.let { stage ->
                        if (startupStage != stage) {
                            // An account retry warning is no longer the failure once
                            // identity loading completed and gateway work started.
                            startupFailure = null
                            failureHint = null
                        }
                        sawReadyLine = false
                        transportGeneration++
                        startupStage = stage
                        // The first time a gateway was picked: how long the tunnel has had to start serving.
                        if (stage == "transport" && !ready && transportStageSinceMs == null)
                            transportStageSinceMs = System.currentTimeMillis()
                        XrayLogManager.i("BUILTIN", "aether · $stage · pending; traffic unverified")
                    }
                    if (name == AetherSidecar.ID) observeEdge(line)
                    if (name == AetherSidecar.ID) aetherScanLine(line)?.let { XrayLogManager.i("BUILTIN", "aether · scan · $it") }
                    // Aether 2.5 tried several MASQUE names: which one (and which HTTP/3 opener) the chosen gateway answered.
                    if (name == AetherSidecar.ID) com.example.vpn.connections.AetherSniProbe.parseServed(line)?.let { (sni, opener) ->
                        com.example.vpn.connections.AetherSniProbe.noteServed(line)
                        XrayLogManager.i("BUILTIN", "aether · scan · gateway answered with SNI $sni" + if (opener != "none") ", opener $opener" else "")
                    }
                    // The key exchange the MASQUE handshake negotiated (post-quantum badge on Home).
                    if (name == AetherSidecar.ID) PostQuantumStatus.parse(line)?.let { r ->
                        PostQuantumStatus.report(this, r.group)
                        val key = "${r.carrier}:${r.group}"
                        if (TlsKeyExchange.logOnce(loggedKeyExchange, key)) {
                            loggedKeyExchange = key
                            XrayLogManager.i("BUILTIN", "aether · ${r.carrier} · key exchange ${PostQuantumStatus.name(r.group)}" +
                                if (PostQuantumStatus.isHybrid(r.group)) " (post-quantum hybrid)" else "")
                        }
                    }
                    if (name == MasqueSidecar.ID) TlsKeyExchange.parseUsque(line)?.let { r ->
                        PostQuantumStatus.report(this, r.group)
                        val key = "${r.carrier}:${r.group}"
                        if (TlsKeyExchange.logOnce(loggedKeyExchange, key)) {
                            loggedKeyExchange = key
                            XrayLogManager.i("BUILTIN", "masque · ${TlsKeyExchange.describe(r)}")
                        }
                    }
                    if (name == AetherSidecar.ID && !ready && startupStage == "scan" &&
                        line.trim() == "MAXIMUS_AETHER_SCAN_EXHAUSTED") {
                        startupFailure = AETHER_SCAN_EXHAUSTED
                    }
                    if (!sawReadyLine && readyLine?.containsMatchIn(line) == true) sawReadyLine = true
                    if (firstCrash == null) crashLine(line)?.let { firstCrash = SecretRedactor.redact(it).take(MAX_DETAIL) }
                    if (!ready && line.isNotBlank()) synchronized(outputTail) {
                        outputTail.addLast(SecretRedactor.redact(line.trim()).take(MAX_DETAIL))
                        while (outputTail.size > TAIL_LINES) outputTail.removeFirst()
                    }
                    // Categorize first: a summary must not freeze an earlier, less specific cause.
                    if (name == RadianceSidecar.id) {
                        // The Android wrapper emits these fixed messages without route or account data.
                        when (val reason = line.trim()) {
                            "missing authenticated loopback settings",
                            "missing app-private Radiance data directory",
                            "Radiance initialization failed",
                            "Radiance connection was canceled",
                            "Radiance connection timed out",
                            "Radiance could not resolve a connection host",
                            "Radiance loopback port is already in use",
                            "Radiance connection permission denied",
                            "Radiance Android network monitor failed",
                            "Radiance could not build route options",
                            "Radiance could not initialize the tunnel backend",
                            "Radiance tunnel backend could not connect",
                            "Radiance could not start a Lantern route" -> startupFailure = "Radiance startup failed: $reason"
                        }
                    }
                    if (isFailureLine(line)) failureHint = preferFailure(failureHint, line)
                    if (name == AetherSidecar.ID && ((line.contains("registration", true) && isFailureLine(line)) ||
                            startupFailure?.startsWith("WARP API registration failed") == true)) {
                        startupFailure = "WARP API registration failed (${failureHint ?: failureCategory(line)})"
                    }
                    if (logOutput && index < MAX_LOG_LINES) XrayLogManager.d(name, SecretRedactor.redact(line).take(300))
                }
            }
        } catch (_: Exception) {
        }
        // Output ends when the program exits: its key-exchange report no longer counts.
        PostQuantumStatus.clear(this)
        // Record whether the exit was asked for.
        val code = runCatching { process.waitFor() }.getOrNull()
        com.example.vpn.diagnostics.events.RuntimeHealth.engineTerminated(name, code, expected = stopping, startup = !ready)
    }, "sidecar-$name-log").apply { isDaemon = true; start() }

    // Process.isAlive, waitFor(timeout) and destroyForcibly need API 26; the app supports 24.
    override val isAlive: Boolean get() = try {
        process.exitValue()
        false
    } catch (_: IllegalThreadStateException) {
        true
    }

    /** Waits until the SOCKS port accepts connections, the program exits, or [timeoutMs] passes. */
    override fun awaitReady(timeoutMs: Long): Boolean = awaitReadyWhile(timeoutMs) { true }

    override fun awaitReadyUnless(timeoutMs: Long, giveUp: () -> Boolean): Boolean =
        awaitReadyGated(timeoutMs, { true }, giveUp)

    /** A helper exiting invalidates readiness immediately; do not wait for a child that cannot start. */
    internal fun awaitReadyWhile(timeoutMs: Long, prerequisitesAlive: () -> Boolean): Boolean =
        awaitReadyGated(timeoutMs, prerequisitesAlive) { false }

    /**
     * [awaitReadyWhile], and [giveUp] ends the wait early (the caller decided the failure already reported is
     * final); the reported failure is kept.
     */
    internal fun awaitReadyGated(requestedMs: Long, prerequisitesAlive: () -> Boolean, giveUp: () -> Boolean): Boolean {
        // 2027-01-01: no config-free engine waits more than a minute without traffic (ReadyWatch.capFor); the caller's
        // search budget across engines is unchanged, so the time goes to the next transport.
        val timeoutMs = ReadyWatch.capFor(name, requestedMs)
        val started = System.nanoTime()
        val startedMs = started / 1_000_000
        while ((System.nanoTime() - started) / 1_000_000 < timeoutMs) {
            // 2027-01-01: a start that prints nothing for ReadyWatch.SILENT_STALL_MS is hung (a flow the censor silently
            // dropped); end it now so the next transport gets its turn, instead of the full window.
            if (ReadyWatch.silentStall(startedMs, lastOutputMs, System.nanoTime() / 1_000_000)) {
                if (startupFailure == null) startupFailure = ReadyWatch.silentStallReason(name.removePrefix("lab-"))
                return false
            }
            if (!prerequisitesAlive()) {
                startupFailure = "Required account or exit helper stopped before engine readiness; traffic is unverified."
                return false
            }
            if (stopping) {
                // The app stopped this program (deadline, Stop, newer Connect) while it was starting: whatever exit code
                // follows (143 SIGTERM, 141 SIGPIPE once the stop closed its output pipe) is not the engine's failure.
                if (startupFailure == null) startupFailure = STOPPED_BEFORE_READY
                return false
            }
            if (!isAlive) {
                // Let the bounded diagnostic reader reach the end of the output (a Go panic prints its line, then a
                // goroutine dump, then exits): its crash line is the failure reason.
                logThread.join(1_000)
                val tail = synchronized(outputTail) { outputTail.toList() }
                if (startupFailure == null) startupFailure = exitedBeforeReady(
                    runCatching { process.exitValue() }.getOrNull(), if (firstCrash != null) CRASH_CATEGORY else failureHint,
                    stopping, engineSaid(firstCrash, tail))
                return false
            }
            if (sawReadyLine && portOpen(socksPort) && (!tunnelCheck || tunnelCarries())) { ready = true; return true }
            if (giveUp()) {
                if (startupFailure == null) startupFailure = "Engine start abandoned early by the connection plan; traffic is unverified."
                return false
            }
            Thread.sleep(100)
        }
        if (startupFailure == null && tunnelCheck && sawReadyLine && tunnelChecksFailed > 0) startupFailure =
            TunnelCheck.cutAfterReady(if (name.removePrefix("lab-") == ShirokhorshidSidecar.ID) "Shir o Khorshid" else "Psiphon",
                timeoutMs, tunnelChecksFailed)
        if (startupFailure == null) startupFailure = if (name == AetherSidecar.ID && !sawReadyLine)
            aetherTimeout(startupStage, failureHint, timeoutMs)
        else if (psiphonFamily(name) && !sawReadyLine)
            psiphonStartup.failureAfter(timeoutMs, label = if (name.removePrefix("lab-") == ShirokhorshidSidecar.ID) "Shir o Khorshid" else "Psiphon")
        else if (portOpen(socksPort) && !sawReadyLine)
            "Local proxy socket opened, but the required transport readiness marker was not observed within ${timeoutMs / 1000}s; traffic is unverified."
        else if (readyLine != null) "Engine never reported a connected session with its server within ${timeoutMs / 1000}s: " +
            "no reply came back through its transport (for a DNS tunnel: check the NS delegation and the resolvers); inspect engine logs."
        else "Engine did not open a ready local proxy within ${timeoutMs / 1000}s; inspect engine logs."
        return false
    }

    /** One [TunnelCheck] through the local port, at most every [TunnelCheck.INTERVAL_MS]; true when it passed. */
    private fun tunnelCarries(): Boolean {
        val now = System.nanoTime() / 1_000_000
        if (lastTunnelCheckMs != 0L && now - lastTunnelCheckMs < TunnelCheck.INTERVAL_MS) return false
        lastTunnelCheckMs = now
        val ok = TunnelCheck.through(socksPort, TunnelCheck.TIMEOUT_MS)
        if (!ok) {
            tunnelChecksFailed++
            if (tunnelChecksFailed == 1) XrayLogManager.i("VPN", "Engine ${name.removePrefix("lab-")} reported a tunnel, but a request " +
                "through its local port did not pass yet; it is not ready until one does.")
        } else if (tunnelChecksFailed > 0) {
            XrayLogManager.i("VPN", "Engine ${name.removePrefix("lab-")}: a request passed through its tunnel after $tunnelChecksFailed failed check(s).")
        }
        return ok
    }

    override fun stop() {
        stopping = true
        PostQuantumStatus.clear(this)
        EngineProcessStop.stop(process)
    }

    companion object {
        /**
         * Psiphon and its Shir o Khorshid fork print the same notices (the fork's ConsoleClient and notice.go match
         * upstream's, readiness included: `Tunnels {"count":1}`). Build 174: the fork's notices were not read, so its two
         * 120 s failures said only "readiness marker was not observed" with no notice, dial or verdict. Pure.
         */
        internal fun psiphonFamily(name: String): Boolean =
            name.removePrefix("lab-").let { it == PsiphonSidecar.ID || it == ShirokhorshidSidecar.ID }

        /** The app stopped the program before it was ready (not an engine failure). */
        const val STOPPED_BEFORE_READY = "Engine stopped by the app before it was ready (the connection attempt ended); not an engine crash."

        /** Whether a startup failure only says the app stopped the program. Pure. */
        fun stoppedByApp(failure: String?): Boolean = failure == STOPPED_BEFORE_READY

        /**
         * Why a program exited before readiness. Exit 141 is SIGPIPE (128 + 13): the program wrote to an output pipe that
         * was already closed, which happens when the app stops it ([stopping]) since stopping closes the pipe; 143 is
         * SIGTERM. Both are the app's stop when [stopping]. Pure.
         */
        fun exitedBeforeReady(code: Int?, hint: String?, stopping: Boolean, engineSaid: String? = null): String {
            if (stopping && (code == null || code == 141 || code == 143 || code == 137 || code == 0)) return STOPPED_BEFORE_READY
            val signal = when (code) {
                141 -> " SIGPIPE: its output pipe closed"
                143 -> " SIGTERM"
                137 -> " SIGKILL"
                else -> ""
            }
            val said = engineSaid?.trim()?.takeIf { it.isNotEmpty() }?.let { "; the engine said: \"${it.take(MAX_DETAIL)}\"" }.orEmpty()
            return "Engine process exited before local readiness (exit ${code ?: "unknown"}$signal, " +
                "${hint ?: "no diagnostic category"})$said; inspect redacted engine logs."
        }

        /** The category of an exit whose output carried a [crashLine]. */
        const val CRASH_CATEGORY = "the engine crashed at start-up: runtime panic"

        /** Characters of an engine's own line kept in a failure reason. */
        const val MAX_DETAIL = 240
        /** Last output lines kept while a program starts. */
        internal const val TAIL_LINES = 6

        /**
         * V1.0.5 (Build 184 device test): Shir o Khorshid exited with code 2 on every start and the reason said only "no
         * diagnostic category": a Go panic (`panic: …`) or runtime abort (`fatal error: …`) names no failure word. Such a
         * line, or a Rust panic, is returned trimmed; anything else is null. Pure.
         */
        fun crashLine(line: String): String? {
            val t = line.trim()
            if (t.length > 4_096) return null
            return t.takeIf {
                it.startsWith("panic: ") || it.startsWith("fatal error: ") || it.startsWith("SIGSEGV: ") ||
                    RUST_PANIC.containsMatchIn(it)
            }
        }

        private val RUST_PANIC = Regex("^thread '[^']{1,64}' panicked at ")
        /** A Go stack frame's function line (`pkg.Func(...)`) and its file line (`/path/file.go:44 +0xd4`). */
        private val STACK_CALL = Regex("^[\\w./@-]+\\(.*\\)$")
        private val STACK_FILE = Regex("^[\\w./@-]+\\.go:\\d+")

        /**
         * What a failure reason quotes from an engine that exited before readiness: its crash line, else its last output
         * line that is not part of a stack dump; null when it printed nothing usable. Pure.
         */
        fun engineSaid(crash: String?, tail: List<String>): String? {
            crash?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.take(MAX_DETAIL) }
            return tail.asReversed().map { it.trim() }.firstOrNull { l ->
                l.isNotEmpty() && !l.startsWith("goroutine ") && !l.startsWith("/") && !l.startsWith("created by ") &&
                    !STACK_CALL.matches(l) && !STACK_FILE.containsMatchIn(l) && !l.startsWith("exit status")
            }?.take(MAX_DETAIL)
        }

        internal const val AETHER_SCAN_EXHAUSTED =
            "Aether gateway scan completed without a verified endpoint; traffic is unverified."

        /** Fixed native events only: never expose identity IDs, API bodies, endpoints or keys. */
        internal fun aetherStage(line: String): String? = line.trim()
            .removePrefix("MAXIMUS_AETHER_STAGE:")
            .takeIf { line.trim().startsWith("MAXIMUS_AETHER_STAGE:") &&
                it in setOf("account", "identity", "scan", "transport") }

        private val SCAN_FIELD = Regex("^(candidates|family|sni|names|result|failed_tcp|failed_tls|failed_h2|failed_timeout|failed_other)=([A-Za-z0-9.\\-]{1,253})$")

        /**
         * Build 180 (A7): Aether's fixed `MAXIMUS_AETHER_SCAN:` lines (harden-aether.py) as a log line: how many gateways a
         * scan tried, its family and SNI, and where the failed probes stopped. Only whitelisted key=value pairs pass. Pure.
         */
        internal fun aetherScanLine(line: String): String? {
            val body = line.trim().takeIf { it.startsWith("MAXIMUS_AETHER_SCAN:") }?.removePrefix("MAXIMUS_AETHER_SCAN:") ?: return null
            val words = body.split(' ').filter { it.isNotBlank() }
            val start = words.firstOrNull() == "start"
            val fields = words.drop(if (start) 1 else 0).mapNotNull { w -> SCAN_FIELD.matchEntire(w)?.let { it.groupValues[1] to it.groupValues[2] } }
            if (fields.isEmpty()) return null
            val map = fields.toMap()
            return if (start) "trying ${map["candidates"] ?: "?"} gateway(s) over ${map["family"] ?: "?"}, SNI ${map["sni"] ?: "?"}" +
                (map["names"]?.toIntOrNull()?.takeIf { it > 1 }?.let { " (+${it - 1} more name/opener choices)" }.orEmpty())
            else "result ${map["result"] ?: "?"}; failed probes: TCP ${map["failed_tcp"] ?: 0}, TLS/pin ${map["failed_tls"] ?: 0}, " +
                "HTTP/2 ${map["failed_h2"] ?: 0}, timeout ${map["failed_timeout"] ?: 0}, other ${map["failed_other"] ?: 0}"
        }

        internal fun aetherTimeout(stage: String?, hint: String?, timeoutMs: Long): String {
            val detail = hint?.let { "; $it" }.orEmpty()
            return when (stage) {
                "account" -> "WARP API registration failed (account bootstrap or refresh timed out after ${timeoutMs / 1000}s$detail); traffic is unverified."
                "identity" -> "Aether identity setup did not reach gateway scan within ${timeoutMs / 1000}s$detail; traffic is unverified."
                "scan" -> "Aether gateway scan did not reach a serving tunnel within ${timeoutMs / 1000}s$detail; traffic is unverified."
                "transport" -> "Aether transport did not start serving within ${timeoutMs / 1000}s$detail; traffic is unverified."
                else -> "Aether readiness marker missing after ${timeoutMs / 1000}s (native startup stage unavailable$detail); traffic is unverified."
            }
        }

        fun reportApiTlsEvent(line: String) {
            if (line.trim() == "MAXIMUS_AETHER_API_TLS:compatible-retry")
                XrayLogManager.i("BUILTIN", "aether/api · retrying TLS before sending HTTP with compatible API settings; CA, hostname and ECH checks preserved")
            com.example.vpn.connections.WarpApiLane.lane(line)?.let { lane ->
                XrayLogManager.i("BUILTIN", "aether/api · " + com.example.vpn.connections.WarpApiLane.describe(lane))
                com.example.vpn.diagnostics.events.EventLog.event("aether.api_lane", attributes = mapOf("lane" to lane),
                    result = if (lane == "none" || lane == "relay-invalid") "FAIL" else "PASS")
            }
        }

        fun isFailureLine(line: String): Boolean = listOf("error", "failed", "no such file", "unknown argument",
            "timed out", "timeout", "did not answer", "deadline has elapsed", "connection refused", "connection reset",
            "unexpected eof", "caused by:", "HTTP 429", "HTTP 403", "HTTP 401",
            "status 429", "status 403", "status 401").any { line.contains(it, true) }

        fun failureCategory(line: String): String = when {
            (line.contains("HTTP 429", true) || line.contains("status 429", true)) -> "WARP API rate limited (HTTP 429)"
            (line.contains("HTTP 403", true) || line.contains("status 403", true)) -> "WARP API returned HTTP 403"
            (line.contains("HTTP 401", true) || line.contains("status 401", true)) -> "WARP API returned HTTP 401"
            line.contains("timed out", true) || line.contains("timeout", true) || line.contains("did not answer", true) || line.contains("deadline has elapsed", true) -> "network operation timed out"
            line.contains("certificate_verify_failed", true) || line.contains("certificate verify failed", true) || line.contains("hostname mismatch", true) -> "certificate trust or hostname verification failed"
            line.contains("certificate", true) -> "certificate processing failed"
            line.contains("tls", true) || line.contains("handshake", true) -> "TLS handshake failed"
            line.contains("connection refused", true) || line.contains("connection reset", true) || line.contains("unexpected eof", true) -> "account network connection closed or refused"
            line.contains("registration", true) || line.contains("enroll", true) -> "WARP registration failed"
            line.contains("permission denied", true) -> "file permission denied"
            line.contains("no such file", true) || line.contains("not found", true) -> "required file missing"
            line.contains("unknown argument", true) || line.contains("unrecognized option", true) -> "unsupported command-line option"
            line.contains("config", true) || line.contains("toml", true) -> "configuration rejected"
            else -> "engine reported an error"
        }

        fun preferFailure(previous: String?, line: String): String {
            val next = failureCategory(line)
            fun rank(value: String?) = when (value) {
                "certificate trust or hostname verification failed", "unsupported command-line option",
                "required file missing", "file permission denied", "WARP API rate limited (HTTP 429)",
                "WARP API returned HTTP 403", "WARP API returned HTTP 401" -> 4
                "certificate processing failed", "TLS handshake failed", "configuration rejected" -> 3
                "network operation timed out", "account network connection closed or refused" -> 2
                else -> 0
            }
            return if (previous != null && rank(previous) > rank(next)) previous else next
        }

        private const val MAX_LOG_LINES = 2_000

        fun start(name: String, launch: SidecarLaunch, workDir: File, socksPort: Int): SidecarProcess {
            val builder = ProcessBuilder(EngineExec.command(launch.command)).directory(workDir).redirectErrorStream(true)
            builder.environment().putAll(launch.environment)
            val process = builder.start()
            process.outputStream.close() // Never leave a non-interactive engine waiting for terminal input.
            return SidecarProcess(name, process, socksPort, launch.readyLine, launch.logOutput)
        }

        fun portOpen(port: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 200); true }
        } catch (_: Exception) {
            false
        }
    }
}
