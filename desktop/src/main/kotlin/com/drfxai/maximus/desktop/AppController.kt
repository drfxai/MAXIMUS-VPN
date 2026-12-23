package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.IpcOp
import com.drfxai.maximus.core.ipc.NodeSpec
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeSource
import com.drfxai.maximus.core.link.SingBoxJsonImporter
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.link.SubscriptionDecoder
import com.drfxai.maximus.core.link.SubscriptionUrl
import com.drfxai.maximus.core.store.NodeBook
import com.drfxai.maximus.core.store.NodeStore
import com.example.vpn.subscription.PastedSubscription
import com.example.vpn.subscription.SubscriptionLink
import com.drfxai.maximus.core.verify.CloudflareProbe
import com.drfxai.maximus.desktop.helper.EngineFiles
import com.drfxai.maximus.desktop.win.Autostart
import com.drfxai.maximus.desktop.win.DpapiProtector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID

/** The UI's state and actions. All blocking work runs on Dispatchers.IO. */
class AppController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val store = NodeStore(File(AppPaths.userDir, "nodes.dat"), DpapiProtector.forThisOs())
    private val helper by lazy { HelperClient() }
    private val tester = NodeTester()
    private val compact = Json
    private val prettyJson = Json { prettyPrint = true }

    val settings = MutableStateFlow(DesktopSettings.load())
    val book = MutableStateFlow(runCatching { store.load() }.getOrElse { NodeBook() })
    val status = MutableStateFlow<HelperStatus?>(null)
    val message = MutableStateFlow<String?>(null)
    val logs = MutableStateFlow<List<String>>(emptyList())
    val testing = MutableStateFlow<Set<String>>(emptySet())
    val busy = MutableStateFlow(false)
    val autostart = MutableStateFlow(Autostart.isEnabled())

    val lang: StateFlow<String> get() = languageFlow
    private val languageFlow = MutableStateFlow(settings.value.language)

    // --- System Proxy mode runs the engines in this (non-elevated) process ---
    private val proxyLog = com.drfxai.maximus.desktop.helper.LogBook(fileSink = File(AppPaths.userDir, "logs/proxy-mode.log"))
    private val local by lazy { com.drfxai.maximus.desktop.helper.ConnectionManager(EngineFiles(AppPaths.engineDir, com.drfxai.maximus.desktop.helper.EngineStore(com.drfxai.maximus.desktop.helper.SecureDirs.programs)), File(AppPaths.userDir, "run-proxy").apply { mkdirs() }, proxyLog, engineData = File(AppPaths.userDir, "engines-proxy")) }
    @Volatile private var localActive = false
    @Volatile private var proxyApplied: Int? = null

    // --- Features: public IP, config finder, clean IPs, updates, wizard ---
    val publicIp = MutableStateFlow<com.drfxai.maximus.core.net.PublicIp?>(null)
    val finderResults = MutableStateFlow<Map<String, com.drfxai.maximus.core.finder.ConfigFinder.Result>>(emptyMap())
    val finderRunning = MutableStateFlow(false)
    val finderProgress = MutableStateFlow(0 to 0)
    private val finderStop = java.util.concurrent.atomic.AtomicBoolean(false)
    val cleanIps = MutableStateFlow<List<com.drfxai.maximus.core.net.CleanIpFinder.Probe>>(emptyList())
    val cleanRunning = MutableStateFlow(false)
    private val cleanStop = java.util.concurrent.atomic.AtomicBoolean(false)
    val update = MutableStateFlow<com.drfxai.maximus.core.update.UpdateCheck.Offer?>(null)
    val updateState = MutableStateFlow<String?>(null)
    val wizard = MutableStateFlow<com.drfxai.maximus.core.net.NetworkWizard.Advice?>(null)
    val wizardRunning = MutableStateFlow(false)

    /** Android parity stage 3: Unlock mode, Free configs, VIP, Protocols, LAB, analytics, Secret chat, GOD browser. */
    val s3 = Stage3(this, scope, store, tester)

    init {
        // A System Proxy left pointing at us by a crash is put back first.
        runCatching { com.drfxai.maximus.desktop.win.SystemProxy.recoverAfterCrash() }
        com.drfxai.maximus.desktop.win.SystemProxy.installShutdownHook()
        // Poll the helper only while it already runs; never start it (no UAC prompt) just to show status.
        scope.launch {
            var lastState: TunnelState? = null
            while (isActive) {
                val s = if (localActive) local.status() else runCatching { helper.call(IpcOp.STATUS, start = false).status }.getOrNull()
                if (s != null) {
                    onStatus(s)
                    if (localActive) syncSystemProxy(s)
                    if (s.state == TunnelState.CONNECTED && lastState != TunnelState.CONNECTED) refreshPublicIp(s.localProxyPort)
                    if (s.state != TunnelState.CONNECTED && lastState == TunnelState.CONNECTED) publicIp.value = null
                    lastState = s.state
                }
                delay(1000)
            }
        }
        if (settings.value.checkUpdates) scope.launch { delay(8000); checkUpdate(silent = true) }
    }

    /** System Proxy mode: Windows points at the local port only while connected; anything else puts it back. */
    private fun syncSystemProxy(s: HelperStatus) {
        val port = s.localProxyPort
        if (s.state == TunnelState.CONNECTED && port != null) {
            if (proxyApplied != port && com.drfxai.maximus.desktop.win.SystemProxy.apply(port, settings.value.routing.iranDirect)) proxyApplied = port
        } else if (proxyApplied != null && s.state != TunnelState.CONNECTING) {
            com.drfxai.maximus.desktop.win.SystemProxy.restore(); proxyApplied = null
        }
    }

    fun refreshPublicIp(port: Int? = status.value?.localProxyPort) = scope.launch { publicIp.value = PublicIpService.lookup(port) }

    /** Called on Exit: disconnect a System Proxy session and restore the settings. */
    fun shutdown() {
        runCatching { s3.stopLab(); s3.cancelProtocols(); tester.stopAll() }
        // Smart Connect quality ordering, the config finder and benchmarks run their own test sing-box processes.
        runCatching { TunnelTester.stopAll() }
        if (localActive) runCatching { local.disconnect() }
        runCatching { com.drfxai.maximus.desktop.win.SystemProxy.restore() }
    }

    private fun onStatus(s: HelperStatus) {
        val previous = status.value
        status.value = s
        if (s.state == TunnelState.CONNECTED && previous?.state != TunnelState.CONNECTED && settings.value.selection == "smart") {
            s.current?.let { key -> updateSettings { it.copy(verifiedHere = key) } }
        }
    }

    fun updateSettings(change: (DesktopSettings) -> DesktopSettings) {
        val next = change(settings.value)
        settings.value = next
        languageFlow.value = next.language
        runCatching { DesktopSettings.save(next) }
    }

    private fun spec(n: Node) = NodeSpec(n.id, n.name, n.outbound, n.endpoint, n.cdnTransport, lastTestOk = n.lastTestOk, lastLatencyMs = n.lastLatencyMs,
        personal = n.personal, personalNeedsCloudflare = n.personalNeedsCloudflare,
        needsUdp = com.drfxai.maximus.core.link.NodeTransport.needsUdp(n.protocol, n.outbound))

    /** "chain-psiphon-node:<id>" etc. */
    private fun chainCandidate(sel: String): Candidate? {
        val engine = EngineId.entries.firstOrNull { it.isChain && sel.startsWith(it.key + ":") } ?: return null
        return Candidate(engine, sel.removePrefix(engine.key + ":"))
    }

    fun connect() = scope.launch {
        busy.value = true
        try {
            val st = settings.value
            val sel = st.selection
            var nodes = book.value.nodes
            // Quality-based Smart Connect: test personal configs in parallel through real tunnels (page load + speed)
            // and hand them to the planner best first.
            // Subscription presets: countries Smart Connect must not pick from a subscription (unknown locations stay).
            if (sel == "smart") {
                val excluded = book.value.subscriptions.associate { it.id to it.excludedCountries.toSet() }
                nodes = nodes.filter { n -> com.drfxai.maximus.core.hub.SubscriptionPresets.autoSelectable(n, n.subscriptionId?.let { excluded[it] }.orEmpty()) }
            }
            val opMode = st.operatingMode
            if (opMode == com.drfxai.maximus.core.modes.OperatingMode.TRADE && st.tradePin == null) {
                message.value = com.drfxai.maximus.desktop.ui.S3.TRADE_NEEDS_PIN.t(languageFlow.value); return@launch
            }
            if (opMode == com.drfxai.maximus.core.modes.OperatingMode.GOD && nodes.isNotEmpty() && st.qualitySmart) nodes = qualityOrder(nodes)
            else if (sel == "smart" && st.includeNodesInSmart && st.qualitySmart && nodes.isNotEmpty()) nodes = qualityOrder(nodes)
            val base = when {
                sel == "smart" -> ConnectRequest(true, null, nodes.map(::spec), st.includeNodesInSmart, st.killSwitch, st.verifiedHere)
                sel.startsWith("node:") -> {
                    val id = sel.removePrefix("node:")
                    ConnectRequest(false, Candidate(EngineId.NODE, id), nodes.filter { it.id == id }.map(::spec), false, st.killSwitch)
                }
                chainCandidate(sel) != null -> {
                    val c = chainCandidate(sel)!!
                    ConnectRequest(false, c, nodes.filter { it.id == c.nodeId }.map(::spec), false, st.killSwitch)
                }
                else -> ConnectRequest(false, Candidate(EngineId.fromKey(sel) ?: EngineId.LANTERN), emptyList(), false, st.killSwitch)
            }
            val req = base.copy(routing = st.routing, gatewayPort = st.gatewayPort.takeIf { st.gatewayEnabled }, psiphonRegion = st.psiphonRegion,
                cdnEdgeIps = st.cdnEdgeIps, cdnEdgeSni = st.cdnEdgeSni,
                aetherMode = st.aetherMode.takeIf { it in com.drfxai.maximus.core.engine.AetherLaunch.MODES } ?: com.drfxai.maximus.core.engine.AetherLaunch.AUTO,
                preflight = st.preflight, mode = st.mode,
                // tls.spoof needs administrator rights, which only TUN mode's elevated helper has.
                tlsSpoof = st.tlsSpoofSni.takeIf { st.tlsSpoof && st.mode == com.drfxai.maximus.core.ipc.ConnectionMode.TUN &&
                    it in com.drfxai.maximus.core.singbox.TlsSpoof.SNIS },
                // Kill switch is a TUN feature (it blocks at the adapter); System Proxy mode cannot enforce it.
                killSwitch = st.killSwitch && st.mode == com.drfxai.maximus.core.ipc.ConnectionMode.TUN)
                .let { r -> if (opMode == com.drfxai.maximus.core.modes.OperatingMode.DAILY) r else
                    com.drfxai.maximus.core.modes.ModePolicy.apply(opMode, r.copy(nodes = book.value.nodes.map(::spec).let { all -> if (opMode == com.drfxai.maximus.core.modes.OperatingMode.GOD) nodes.map(::spec) else all }), st.tradePin, st.ghostHop) }
                .let { r -> if (r.mode == com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK) r.copy(unlock = s3.unlockRequest()) else r }
            if (req.mode == com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK && req.unlock?.servers.isNullOrEmpty()) {
                message.value = com.drfxai.maximus.desktop.ui.S3.UNLOCK_NONE.t(languageFlow.value); return@launch
            }
            if (req.mode == com.drfxai.maximus.core.ipc.ConnectionMode.SYSTEM_PROXY) {
                localProxyPortProblem(st)?.let { message.value = it; return@launch }
                localActive = true
                onStatus(local.connect(req.copy(localProxyPort = st.localProxyPort.takeIf { it != com.drfxai.maximus.core.net.LocalProxyPort.AUTO })))
                return@launch
            }
            localActive = false
            val r = helper.call(IpcOp.CONNECT, req)
            r.status?.let(::onStatus)
            if (!r.ok) message.value = r.error
        } catch (e: HelperStartException) {
            message.value = HelperStartException.text(e.reason, e.detail, e.logPath, languageFlow.value)
        } catch (e: Exception) {
            message.value = e.message
        } finally { busy.value = false }
    }

    /**
     * System Proxy mode with a fixed local port: out of range, the LAN Gateway's port (while the gateway is on), or a
     * port another program holds is reported before any engine starts. Null when the port is fine or automatic.
     */
    private fun localProxyPortProblem(st: DesktopSettings): String? {
        val port = st.localProxyPort
        if (port == com.drfxai.maximus.core.net.LocalProxyPort.AUTO) return null
        val lang = languageFlow.value
        return when (com.drfxai.maximus.core.net.LocalProxyPort.problem(port, st.gatewayPort.takeIf { st.gatewayEnabled })) {
            com.drfxai.maximus.core.net.LocalProxyPort.Problem.OUT_OF_RANGE -> com.drfxai.maximus.desktop.ui.S.LOCAL_PORT_RANGE.t(lang)
            com.drfxai.maximus.core.net.LocalProxyPort.Problem.GATEWAY -> String.format(com.drfxai.maximus.desktop.ui.S.LOCAL_PORT_GATEWAY.t(lang), port.toString())
            else -> if (com.drfxai.maximus.core.net.LocalProxyPort.bindable(port)) null
                else String.format(com.drfxai.maximus.desktop.ui.S.LOCAL_PORT_IN_USE.t(lang), port.toString())
        }
    }

    /** The Smart connect button: switch the selection to Smart Connect and connect. */
    fun connectSmart() { updateSettings { it.copy(selection = "smart") }; connect() }

    /** Built-in connections whose engine files are installed (for the one-tap over-Lantern offer on a failed pick). */
    val installedEngines: Set<EngineId> by lazy { runCatching { EngineFiles(AppPaths.engineDir).available() }.getOrDefault(emptySet()) }

    /** The failure card's one-tap offer: select [engine] (the user's own tap) and connect it. */
    fun connectEngine(engine: EngineId) { updateSettings { it.copy(selection = engine.key) }; connect() }

    fun disconnect() = scope.launch {
        if (localActive) { onStatus(local.disconnect()); com.drfxai.maximus.desktop.win.SystemProxy.restore(); proxyApplied = null; localActive = false; return@launch }
        runCatching { helper.call(IpcOp.DISCONNECT, start = false) }.onSuccess { it.status?.let(::onStatus) }.onFailure { message.value = it.message }
    }
    fun verify() = scope.launch {
        if (localActive) { onStatus(local.verify()); return@launch }
        runCatching { helper.call(IpcOp.VERIFY, start = false) }.onSuccess { it.status?.let(::onStatus) }.onFailure { message.value = it.message }
    }
    fun refreshLogs() = scope.launch {
        val lines = liveLines() ?: run { if (logs.value.isEmpty()) logs.value = listOf("helper is not running"); return@launch }
        // The user folder, account and PC name never reach the screen (also for lines from an older helper).
        logs.value = com.drfxai.maximus.core.log.LogPrivacy.redactAll(lines, LogFiles.identity).filter { it !in logsHidden }
    }

    /** The helper's and System Proxy mode's recent lines, or null when neither has any. */
    internal fun liveLines(): List<String>? {
        val proxy = proxyLog.tail(500)
        val helperLines = runCatching { helper.call(IpcOp.LOGS, start = false).logs.orEmpty() }.getOrNull()
        if (helperLines == null && proxy.isEmpty()) return null
        return (helperLines.orEmpty() + proxy).sortedBy { it.take(8) }
    }

    /** Lines the user cleared from the screen (the files keep them for the exported log). */
    @Volatile private var logsHidden: Set<String> = emptySet()
    fun clearLogs() { logsHidden = logsHidden + logs.value; logs.value = emptyList() }

    /** A line the user writes (Report Error), kept with the logs as [REPORT]. */
    fun reportIssue(title: String, description: String) {
        proxyLog.add("REPORT", title + if (description.isNotBlank()) " — " + description.replace('\n', ' ') else "")
        refreshLogs()
    }

    /** Run Audit: the diagnostic summary written into the log as [audit] lines (shown, and kept for the export). */
    fun runAudit() = scope.launch {
        diagnosticLines().forEach { proxyLog.add("audit", it) }
        refreshLogs()
    }

    val tunnelTest = MutableStateFlow<Pair<Boolean, String>?>(null)
    val tunnelTestRunning = MutableStateFlow(false)
    val dnsTest = MutableStateFlow<String?>(null)
    val dnsTestRunning = MutableStateFlow(false)

    /** End-to-end: a real HTTPS fetch through the connection (as Verify), shown on the Logs screen. */
    fun testTunnel() = scope.launch {
        tunnelTestRunning.value = true
        val s = runCatching { if (localActive) local.verify() else helper.call(IpcOp.VERIFY, start = false).status }.getOrNull()
        s?.let(::onStatus)
        val exit = s?.exit
        tunnelTest.value = if (s?.state == TunnelState.CONNECTED && exit != null && s.message == "verified")
            true to "Tunnel traffic verified • exit ${exit.country ?: "?"} • ${exit.latencyMs} ms"
        else false to "Tunnel test failed • " + (s?.message ?: "not connected")
        tunnelTestRunning.value = false
    }

    /** DNS path: names must resolve (through the tunnel when it is up) to public IPv4 addresses, no AAAA, no filtered answer. */
    fun testDnsPath() = scope.launch {
        dnsTestRunning.value = true
        dnsTest.value = LogFiles.dnsPath()
        dnsTestRunning.value = false
    }

    /** The redacted log file (zip, or text when [target] ends in .txt). */
    fun exportLogs(target: File, onDone: (Boolean) -> Unit = {}) = scope.launch {
        val ok = runCatching { LogFiles.export(target, this@AppController.diagnosticLines(), liveLines().orEmpty(), book.value) }.isSuccess
        onDone(ok)
    }

    /** Share: the zip in the user's Documents\MAXIMUS VPN folder, put on the clipboard as a file, folder opened. */
    fun shareLogs(onDone: (Boolean) -> Unit = {}) = scope.launch {
        val ok = runCatching {
            val f = File(LogFiles.shareDir(), com.drfxai.maximus.core.log.LogExport.defaultName(java.time.LocalDateTime.now()))
            LogFiles.export(f, diagnosticLines(), liveLines().orEmpty(), book.value)
            LogFiles.reveal(f)
        }.isSuccess
        onDone(ok)
    }

    /** The full report for the clipboard (Copy full report): summary and live log, redacted for export. */
    fun fullReport(): String = com.drfxai.maximus.core.log.LogExport.text(LogFiles.header(), listOf(
        com.drfxai.maximus.core.log.LogExport.Part("Summary", diagnosticLines()),
        com.drfxai.maximus.core.log.LogExport.Part("Live log", liveLines().orEmpty())), LogFiles.identity(book.value))

    /** Personal configs re-ordered by a parallel quality test (best real page load + throughput first). */
    private fun qualityOrder(nodes: List<Node>): List<Node> {
        val results = java.util.concurrent.ConcurrentHashMap<String, com.drfxai.maximus.core.quality.QualitySample>()
        val tt = TunnelTester()
        parallel(nodes.take(24), 6, java.util.concurrent.atomic.AtomicBoolean(false), { n: Node, o: TunnelTester.Outcome ->
            results[n.id] = o.quality ?: com.drfxai.maximus.core.quality.QualitySample(false, failedProbe = o.error) }) { n -> tt.test(n.outbound, n.endpoint, quality = true, timeoutSeconds = 12) }
        val ranked = com.drfxai.maximus.core.quality.QualityScore.rank(nodes.mapNotNull { n -> results[n.id]?.let { n to it } })
        val now = System.currentTimeMillis()
        val updated = ranked.map { (n, q) -> n.copy(lastTestAt = now, lastTestOk = q.ok, lastLatencyMs = q.latencyMs, lastError = if (q.ok) null else "real-path: ${q.failedProbe}") }
        runCatching { updated.forEach { store.replace(it) } }
        book.value = store.load()
        return updated + nodes.filter { it.id !in results.keys }
    }

    // --- Config finder ---
    fun startFinder(maxSources: Int = 60) = scope.launch {
        if (finderRunning.value) return@launch
        finderStop.set(false); finderRunning.value = true
        try {
            val sources = settings.value.finderSources.map { com.drfxai.maximus.core.finder.ConfigFinder.Source(it) }.filter { it.valid }
                .ifEmpty { com.drfxai.maximus.core.finder.ConfigFinder.defaultSources() }.take(maxSources)
            val found = java.util.concurrent.ConcurrentHashMap<String, com.drfxai.maximus.core.finder.ConfigFinder.Candidate>()
            parallel(sources, 4, finderStop, { _: com.drfxai.maximus.core.finder.ConfigFinder.Source, list: List<com.drfxai.maximus.core.finder.ConfigFinder.Candidate> ->
                list.forEach { found.putIfAbsent(it.key, it) } }) { src ->
                com.drfxai.maximus.core.finder.ConfigFinder.candidates(com.drfxai.maximus.core.finder.ConfigFinder.extractLinks(FinderFetcher.fetch(src)), src.spec)
            }
            val todo = found.values.filter { it.key !in finderResults.value.keys }.take(400)
            finderProgress.value = 0 to todo.size
            val tt = TunnelTester()
            parallel(todo, 8, finderStop, { c: com.drfxai.maximus.core.finder.ConfigFinder.Candidate, o: TunnelTester.Outcome ->
                val r = com.drfxai.maximus.core.finder.ConfigFinder.Result(c.key, c.name, c.link, c.source, o.exit != null, o.exit?.latencyMs, o.exit?.country, System.currentTimeMillis(), o.error)
                synchronized(finderResults) { finderResults.value = finderResults.value + (r.key to r) }
                finderProgress.value = (finderProgress.value.first + 1) to finderProgress.value.second
            }) { c -> tt.test(c.outbound, c.endpoint, quality = false, timeoutSeconds = 10) }
        } catch (e: Exception) { message.value = "config finder: ${e.message}" } finally { finderRunning.value = false }
    }

    /** Stop keeps every result that finished. */
    fun stopFinder() { finderStop.set(true) }

    fun retestFinder() = scope.launch {
        if (finderRunning.value) return@launch
        finderStop.set(false); finderRunning.value = true
        try {
            val list = finderResults.value.values.toList()
            finderProgress.value = 0 to list.size
            val tt = TunnelTester()
            parallel(list, 8, finderStop, { old: com.drfxai.maximus.core.finder.ConfigFinder.Result, o: TunnelTester.Outcome ->
                val r = old.copy(ok = o.exit != null, latencyMs = o.exit?.latencyMs, country = o.exit?.country ?: old.country, testedAtMs = System.currentTimeMillis(), error = o.error)
                synchronized(finderResults) { finderResults.value = finderResults.value + (r.key to r) }
                finderProgress.value = (finderProgress.value.first + 1) to finderProgress.value.second
            }) { r ->
                val cand = com.drfxai.maximus.core.finder.ConfigFinder.candidates(listOf(r.link), r.source).firstOrNull()
                if (cand == null) TunnelTester.Outcome(null, null, "invalid") else tt.test(cand.outbound, cand.endpoint, false, 10)
            }
        } finally { finderRunning.value = false }
    }

    /** Adds a found config to the personal configs (only on the user's request). */
    fun addFound(key: String) { finderResults.value[key]?.let { import(it.link) } }

    // --- Clean Cloudflare IPs ---
    fun startCleanIps(count: Int = 150) = scope.launch {
        if (cleanRunning.value) return@launch
        cleanStop.set(false); cleanRunning.value = true; cleanIps.value = emptyList()
        try {
            CleanIpScanner.scan(count, 16, cleanStop) { p -> synchronized(cleanIps) { cleanIps.value = com.drfxai.maximus.core.net.CleanIpFinder.rank(cleanIps.value + p) } }
        } finally { cleanRunning.value = false }
    }
    fun stopCleanIps() { cleanStop.set(true) }
    /** Puts the best clean IPs into Shir o Khorshid's CDN edge box. */
    fun useCleanIpsForCdnEdge(n: Int = 10) { val ips = cleanIps.value.take(n).joinToString(" ") { it.ip }; if (ips.isNotEmpty()) updateSettings { it.copy(cdnEdgeIps = ips) } }

    // --- Updates ---
    val updateChecking = MutableStateFlow(false)
    fun checkUpdate(silent: Boolean = false) = scope.launch {
        updateChecking.value = true
        try { checkUpdateNow(silent) } finally { updateChecking.value = false }
    }
    private fun checkUpdateNow(silent: Boolean) {
        runCatching { UpdateService.check(preferSetup = !installedByMsi()) }
            .onSuccess { update.value = it; if (!silent) updateState.value = if (it == null) "none" else null }
            .onFailure { if (!silent) updateState.value = "error: ${it.message}" }
    }
    /** Opens the verified update sheet (the Android VerifiedUpdateDialog) for the offered update. */
    fun installUpdate() { if (update.value != null) updateSheet.value = true }

    // --- Verified update sheet: only what the download really reports (the shared UpdateProgressModel reads it) ---
    val updateSheet = MutableStateFlow(false)
    val updDownloading = MutableStateFlow(false)
    val updPercent = MutableStateFlow(0)
    val updStatus = MutableStateFlow<String?>(null)
    val updVerified = MutableStateFlow<File?>(null)
    val updError = MutableStateFlow<String?>(null)
    @Volatile private var updCancel = false
    private var updJob: kotlinx.coroutines.Job? = null

    /** The full verified download (manifest and signature for the helper's own re-check). */
    @Volatile private var updVerifiedFull: UpdateService.Verified? = null
    /** The helper accepted the update and is starting the installer; the app exits. */
    val updInstalling = MutableStateFlow(false)

    /**
     * The sheet's main button: download and verify against the signed manifest, or hand the verified file to the
     * elevated helper, which checks it again (signature, size, SHA-256, Authenticode) and runs the installer. A release
     * without a signed manifest, or a portable copy, opens the release page instead.
     */
    fun updatePrimary() {
        val offer = update.value ?: return
        if (!offer.signed || !installedApp()) {
            com.drfxai.maximus.desktop.ui.Links.open(offer.notesUrl ?: com.drfxai.maximus.desktop.ui.Links.GITHUB + "/releases")
            updError.value = com.drfxai.maximus.desktop.ui.S.UPDATE_MANUAL.t(lang.value)
            return
        }
        val verified = updVerifiedFull?.takeIf { it.file.isFile && updVerified.value != null }
        if (verified != null) {
            if (updInstalling.value) return
            updInstalling.value = true; updError.value = null
            scope.launch {
                runCatching { helper.call(IpcOp.INSTALL_UPDATE, update = UpdateService.installRequest(verified), answerTimeoutMs = 180_000) }
                    .onSuccess { r ->
                        if (r.ok) {
                            updStatus.value = com.drfxai.maximus.desktop.ui.S.UPDATE_INSTALLING.t(lang.value)
                            delay(1200)
                            shutdown()
                            kotlin.system.exitProcess(0)
                        } else { updInstalling.value = false; updError.value = r.error ?: "the helper refused the update" }
                    }
                    .onFailure { updInstalling.value = false; updError.value = it.message ?: "the installer did not start" }
            }
            return
        }
        if (updDownloading.value) return
        updCancel = false; updDownloading.value = true; updPercent.value = 0; updStatus.value = null; updError.value = null
        updJob = scope.launch {
            runCatching {
                UpdateService.download(offer, onStatus = { updStatus.value = it }) { done, total ->
                    if (updCancel) throw java.io.InterruptedIOException("cancelled")
                    updPercent.value = (done * 100 / total.coerceAtLeast(1)).toInt().coerceIn(0, 100)
                    updStatus.value = "Received ${done / 1024} / ${total / 1024} KiB"
                }
            }.onSuccess { updVerifiedFull = it; updVerified.value = it.file; updateState.value = "verified" }
                .onFailure { if (!updCancel) { updError.value = it.message ?: "download failed"; updateState.value = "error: ${it.message}" } }
            updDownloading.value = false
        }
    }

    /** Installed under Program Files (MSI or Setup.exe), so the helper may install over it; a portable copy is not. */
    private fun installedApp(): Boolean = AppPaths.launcher?.let { com.drfxai.maximus.desktop.helper.HelperMain.installedUnderProgramFiles(it) } ?: false

    // --- Downloadable engines (Settings > Engine updates) ---
    private val engineStore by lazy { com.drfxai.maximus.desktop.helper.EngineStore(com.drfxai.maximus.desktop.helper.SecureDirs.programs) }
    /** What the administrators-only engine folder holds (read directly: Users may read it; no helper needed). */
    val engineStates = MutableStateFlow<List<com.drfxai.maximus.core.ipc.EngineState>>(emptyList())
    /** The engine being downloaded or changed, its percent, and the last error per engine. */
    val engineBusy = MutableStateFlow<String?>(null)
    val enginePercent = MutableStateFlow(0)
    val engineError = MutableStateFlow<Pair<String, String>?>(null)

    fun refreshEngines() { engineStates.value = runCatching { engineStore.states() }.getOrDefault(emptyList()) }

    fun downloadEngine(id: String) {
        if (engineBusy.value != null) return
        val e = com.drfxai.maximus.desktop.helper.PinnedEngines.manifest.engine(id) ?: run {
            engineError.value = id to com.drfxai.maximus.desktop.ui.S.ENGINE_NOT_IN_BUILD.t(lang.value); return
        }
        engineBusy.value = id; enginePercent.value = 0; engineError.value = null
        scope.launch {
            runCatching {
                val zip = EngineDownloads.download(e) { done, total -> enginePercent.value = (done * 100 / total.coerceAtLeast(1)).toInt().coerceIn(0, 100) }
                val r = helper.call(IpcOp.INSTALL_ENGINE, engine = com.drfxai.maximus.core.ipc.EngineInstallRequest(id, zip.absolutePath), answerTimeoutMs = 180_000)
                zip.delete()
                if (!r.ok) throw java.io.IOException(r.error ?: "the helper refused the engine")
            }.onFailure { engineError.value = id to (it.message ?: "download failed") }
            refreshEngines()
            engineBusy.value = null
        }
    }

    fun removeEngine(id: String) {
        if (engineBusy.value != null) return
        engineBusy.value = id; engineError.value = null
        scope.launch {
            runCatching {
                val r = helper.call(IpcOp.REMOVE_ENGINE, engine = com.drfxai.maximus.core.ipc.EngineInstallRequest(id))
                if (!r.ok) throw java.io.IOException(r.error ?: "the helper refused")
            }.onFailure { engineError.value = id to (it.message ?: "remove failed") }
            refreshEngines()
            engineBusy.value = null
        }
    }

    /** Later / Cancel download: stops a running download and closes the sheet. */
    fun closeUpdateSheet() {
        if (updDownloading.value) { updCancel = true; updJob?.cancel(); updDownloading.value = false; updStatus.value = null }
        updateSheet.value = false
    }

    /** What this app session already showed (the Android LaunchPopupSession): each launch pop-up at most once. */
    data class LaunchSession(val tourOpen: Boolean = false, val communityHandled: Boolean = false, val updateHandled: Boolean = false)
    val launchSession = MutableStateFlow(LaunchSession())

    /** Settings > About > Architecture & security model opens the landing tour again. */
    fun openTour() { launchSession.value = launchSession.value.copy(tourOpen = true) }
    fun closeTour() {
        launchSession.value = launchSession.value.copy(tourOpen = false)
        if (!settings.value.tourSeen) updateSettings { it.copy(tourSeen = true) }
    }

    /** First launch: the chosen language, then the landing tour. */
    fun chooseLanguage(tag: String) = updateSettings { it.copy(language = tag, languageChosen = true) }

    /** The launch update pop-up's "Later": that version stays hidden for a day. */
    fun snoozeUpdate() {
        val v = update.value?.snoozeKey ?: return
        updateSettings { it.copy(updateSnoozedVersion = v, updateSnoozedUntil = System.currentTimeMillis() + com.drfxai.maximus.core.update.UpdateCheck.SNOOZE_MS) }
    }

    // --- Benchmark and Top 10 (real-path runs through each personal config's own tunnel) ---
    private val benchFile = File(AppPaths.userDir, "benchmark.json")
    val benchResults = MutableStateFlow<Map<String, com.drfxai.maximus.core.bench.Benchmark.Result>>(
        runCatching { com.drfxai.maximus.core.bench.Benchmark.decode(benchFile.readText()) }.getOrDefault(emptyList()).associateBy { it.nodeId })
    val benchRunning = MutableStateFlow(false)
    val benchPaused = MutableStateFlow(false)
    val benchProgress = MutableStateFlow(0 to 0)
    val benchCurrent = MutableStateFlow<List<String>>(emptyList())
    /** This run's results, newest first (the Android live verification feed). */
    val benchFeed = MutableStateFlow<List<com.drfxai.maximus.core.bench.Benchmark.Result>>(emptyList())
    private val benchStop = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Runs the benchmark over the personal configs: all, only untested ([onlyUntested]) or only failed ([failedOnly]). */
    fun startBenchmark(mode: com.drfxai.maximus.core.bench.Benchmark.Mode, onlyUntested: Boolean, failedOnly: Boolean = false) = scope.launch {
        if (benchRunning.value) return@launch
        val known = benchResults.value
        val todo = book.value.nodes.filter { n ->
            when {
                failedOnly -> known[n.id]?.ok == false
                onlyUntested -> n.id !in known
                else -> true
            }
        }
        if (todo.isEmpty()) { message.value = com.drfxai.maximus.desktop.ui.S.BENCH_NOTHING.t(lang.value); return@launch }
        benchStop.set(false); benchPaused.value = false; benchRunning.value = true
        benchProgress.value = 0 to todo.size; benchFeed.value = emptyList(); benchCurrent.value = emptyList()
        val tt = TunnelTester()
        try {
            parallel(todo, mode.threads, benchStop, { n: Node, b: TunnelTester.Bench ->
                val r = com.drfxai.maximus.core.bench.Benchmark.Result(n.id, mode, System.currentTimeMillis(), b.samples, b.error?.take(160))
                synchronized(benchResults) {
                    benchResults.value = benchResults.value + (n.id to r)
                    benchFeed.value = (listOf(r) + benchFeed.value).take(50)
                    benchProgress.value = (benchProgress.value.first + 1) to benchProgress.value.second
                }
            }) { n ->
                // Pause holds a config before it starts; one already running finishes.
                while (benchPaused.value && !benchStop.get()) Thread.sleep(200)
                synchronized(benchCurrent) { benchCurrent.value = benchCurrent.value + n.name }
                try { tt.benchmark(n.outbound, n.endpoint, mode.rounds, mode.speedBytes, timeoutSeconds = 15) }
                finally { synchronized(benchCurrent) { benchCurrent.value = benchCurrent.value - n.name } }
            }
            runCatching { benchFile.writeText(com.drfxai.maximus.core.bench.Benchmark.encode(benchResults.value.values)) }
        } finally { benchRunning.value = false; benchPaused.value = false; benchCurrent.value = emptyList() }
    }
    fun pauseBenchmark() { benchPaused.value = true }
    fun resumeBenchmark() { benchPaused.value = false }
    fun cancelBenchmark() { benchStop.set(true); benchPaused.value = false }

    /** Top 10 "Connect": that personal config as the manual pick, then connect. */
    /** The Home mode switch; a change while connected applies at the next connect (as on Android, a re-tap does nothing). */
    fun setOperatingMode(m: com.drfxai.maximus.core.modes.OperatingMode) {
        if (settings.value.operatingMode == m) return
        updateSettings { it.copy(operatingMode = m) }
        if (m == com.drfxai.maximus.core.modes.OperatingMode.UNLOCK && settings.value.unlock.checks.isEmpty()) s3.recheckUnlock()
    }

    fun connectNode(id: String) { updateSettings { it.copy(selection = "node:$id") }; connect() }

    // --- Import from a QR code image (a screenshot or photo of a share-link QR code) ---
    /** Decodes every QR code in the image and imports what they hold; false when the image has none. */
    fun importQrImage(file: File, personal: Boolean = false): Boolean {
        val texts = runCatching { QrImage.decode(file) }.getOrElse { message.value = it.message; return false }
        if (texts.isEmpty()) { message.value = com.drfxai.maximus.desktop.ui.S.QR_NONE.t(lang.value); return false }
        if (personal) importPersonal(texts.joinToString("\n")) else import(texts.joinToString("\n"))
        return true
    }

    // --- One-tap import links (maximus:// and the other clients' link formats, core DeepLinkImport) ---
    /** The link waiting on the confirm dialog; nothing is added until the user presses Add. */
    val pendingLink = MutableStateFlow<com.example.vpn.engine.DeepLinkImport.Request?>(null)

    /**
     * Reads a link from the command line or another start; an unsupported one only shows a message. A link that waits
     * on the dialog is never replaced: a second one is refused until the first is answered, so it cannot swap what Add adds.
     */
    fun offerLink(link: String) {
        val r = com.example.vpn.engine.DeepLinkImport.parse(link)
        when {
            r == null -> message.value = com.drfxai.maximus.desktop.ui.S.LINK_NOT_SUPPORTED.t(lang.value)
            !pendingLink.compareAndSet(null, r) -> message.value = com.drfxai.maximus.desktop.ui.S.LINK_BUSY.t(lang.value)
        }
    }

    /** Adds [shown], the request the dialog rendered, only if it is still the pending one. */
    fun acceptLink(shown: com.example.vpn.engine.DeepLinkImport.Request) {
        if (!pendingLink.compareAndSet(shown, null)) return
        when (shown) {
            is com.example.vpn.engine.DeepLinkImport.Request.Subscription -> scope.launch {
                // Never fetch from this device or the local network for a link, even through a public name resolving there.
                val local = runCatching {
                    java.net.InetAddress.getAllByName(shown.host).any { com.example.vpn.engine.DeepLinkImport.isLocalAddress(it.address) }
                }.getOrDefault(false)
                if (local) message.value = com.drfxai.maximus.desktop.ui.S.LINK_LOCAL.t(lang.value)
                else addSubscription(shown.name, shown.url)
            }
            is com.example.vpn.engine.DeepLinkImport.Request.Config -> import(shown.text)
        }
    }

    fun dismissLink() { pendingLink.value = null }

    /**
     * Subscriptions: add one by URL with an optional name and User-Agent, then fetch it. Without a name the panel's
     * `profile-title` names it (the host until the first answer). Config links pasted here are imported as nodes.
     */
    fun addSubscription(name: String, url: String, userAgent: String? = null) = scope.launch {
        when (val d = SubscriptionLink.detect(url)) {
            is SubscriptionLink.Detected.Configs -> {
                // An app import link (clash://, sing-box://, hiddify://...) or an address inside a pasted message is
                // still a subscription; anything else is imported as configs.
                val found = PastedSubscription.find(d.text) ?: run { importNow(d.text); return@launch }
                SubscriptionUrl.validate(found.url)?.let { message.value = it; return@launch }
                book.value.subscriptions.firstOrNull { it.url == found.url }?.let { refreshSubscription(it); return@launch }
                refreshSubscription(newSubscription(found.url, name.ifBlank { found.name.orEmpty() }, userAgent))
            }
            is SubscriptionLink.Detected.Refused -> { message.value = d.reason; return@launch }
            SubscriptionLink.Detected.Empty -> return@launch
            is SubscriptionLink.Detected.Subscription -> {
                SubscriptionUrl.validate(d.url)?.let { message.value = it; return@launch }
                book.value.subscriptions.firstOrNull { it.url == d.url }?.let { refreshSubscription(it); return@launch }
                refreshSubscription(newSubscription(d.url, name, userAgent))
            }
        }
    }

    private fun newSubscription(url: String, name: String, userAgent: String?): Subscription {
        val given = name.trim().take(80)
        return Subscription(UUID.randomUUID().toString(), given.ifEmpty { runCatching { java.net.URI(url).host }.getOrNull() ?: "subscription" }, url,
            userAgent = userAgent?.trim()?.ifEmpty { null }?.let(SubscriptionLink::userAgent), autoName = given.isEmpty())
    }

    /** Sets the User-Agent [subId] is fetched with (blank: the default). */
    fun setSubscriptionUserAgent(subId: String, userAgent: String) = scope.launch {
        val ua = userAgent.trim().ifEmpty { null }?.let(SubscriptionLink::userAgent)
        store.update { b -> b.copy(subscriptions = b.subscriptions.map { if (it.id == subId) it.copy(userAgent = ua) else it }) }
        book.value = store.load()
    }

    val syncing = MutableStateFlow<String?>(null)
    private fun installedByMsi(): Boolean = AppPaths.launcher?.let { File(File(it).parentFile, "unins000.exe").isFile.not() } ?: true

    // --- Quick-start wizard ---
    fun runWizard() = scope.launch {
        wizardRunning.value = true
        try { wizard.value = com.drfxai.maximus.core.net.NetworkWizard.advise(WizardProbe.facts(book.value.nodes.isNotEmpty())) } finally { wizardRunning.value = false }
    }
    fun applyWizard() {
        val a = wizard.value ?: return
        updateSettings { it.copy(selection = a.selection, wizardDone = true,
            mode = if (a.mode == com.drfxai.maximus.core.net.NetworkWizard.Mode.TUN) com.drfxai.maximus.core.ipc.ConnectionMode.TUN else com.drfxai.maximus.core.ipc.ConnectionMode.SYSTEM_PROXY) }
        wizard.value = null
    }
    /** Settings > Diagnostics: everything back to defaults except personal configs, language, theme and the current pick. */
    fun resetSettings() { updateSettings { it.reset() }; message.value = com.drfxai.maximus.desktop.ui.S.RESET_DONE.t(lang.value) }
    fun skipWizard() { updateSettings { it.copy(wizardDone = true) }; wizard.value = null }

    fun setHelperTask(enabled: Boolean) = scope.launch {
        runCatching { helper.call(if (enabled) IpcOp.INSTALL_TASK else IpcOp.REMOVE_TASK) }
            .onSuccess { if (!it.ok) message.value = it.error }.onFailure { message.value = it.message }
    }

    fun setAutostart(enabled: Boolean) { if (Autostart.set(enabled)) autostart.value = enabled else message.value = "autostart works in the installed app only" }

    /** Paste box: links, JSON, base64 lists, Clash YAML, SIP008, or a subscription URL (added as a subscription). */
    fun import(text: String) = scope.launch {
        when (val d = SubscriptionLink.detect(text)) {
            is SubscriptionLink.Detected.Subscription -> {
                SubscriptionUrl.validate(d.url)?.let { message.value = it; return@launch }
                val existing = book.value.subscriptions.firstOrNull { it.url == d.url }
                refreshSubscription(existing ?: newSubscription(d.url, "", null))
            }
            is SubscriptionLink.Detected.Refused -> message.value = d.reason
            is SubscriptionLink.Detected.Configs -> importNow(d.text)
            SubscriptionLink.Detected.Empty -> Unit
        }
    }

    private fun importNow(t: String) {
        val result = SubscriptionDecoder.decode(t)
        val links = if (t.startsWith("{") || t.startsWith("[")) emptyList() else t.lines().map { it.trim() }.filter { it.contains("://") }
        val added = runCatching { store.addImported(result, if (links.isEmpty()) NodeSource.JSON else NodeSource.LINK, links.takeIf { it.size == result.nodes.size } ?: emptyList()) }
            .getOrElse { message.value = it.message; 0 }
        book.value = store.load()
        message.value = String.format(com.drfxai.maximus.desktop.ui.S.IMPORTED.t(lang.value), added, result.errors.size + (result.nodes.size - added)) +
            (result.errors.firstOrNull()?.let { "\n$it" } ?: "")
    }

    /**
     * Phase 3: "Add as personal server" — the user's own VLESS REALITY or VLESS/Trojan over WebSocket/gRPC (TLS) server,
     * from pasted text or a QR code's text. Only TCP profiles are accepted ([PersonalServerProfile]); each refusal says
     * why. Stored only in the local encrypted node store; marked personal so Smart Connect may use it.
     */
    fun importPersonal(text: String) = scope.launch { message.value = addPersonal(text) }

    /** Adds the accepted personal servers in [text]; returns the message to show. */
    internal fun addPersonal(text: String): String {
        val verdicts = com.example.vpn.personal.PersonalServerProfile.classifyAll(text.trim())
        val ok = verdicts.filterIsInstance<com.example.vpn.personal.PersonalServerProfile.Verdict.Ok>()
        val refused = verdicts.filterIsInstance<com.example.vpn.personal.PersonalServerProfile.Verdict.Rejected>()
        var added = 0
        if (ok.isNotEmpty()) {
            val parsed = ok.mapNotNull { v -> (com.drfxai.maximus.core.link.ShareLinkParser.parse(v.link) as? com.drfxai.maximus.core.link.ParseResult.Ok)?.let { v to it.node } }
            store.update { book ->
                val existing = book.nodes.associateBy { it.outbound }
                var nodes = book.nodes
                parsed.forEach { (v, p) ->
                    val n = store.toNode(p, NodeSource.LINK, link = v.link).copy(personalKind = v.profile.kind.label,
                        personalNeedsCloudflare = v.profile.needsCloudflare, name = v.profile.name)
                    val prev = existing[n.outbound]
                    nodes = if (prev != null) nodes.map { if (it.id == prev.id) it.copy(personalKind = n.personalKind, personalNeedsCloudflare = n.personalNeedsCloudflare) else it }
                        else { added++; nodes + n }
                }
                book.copy(nodes = nodes)
            }
            book.value = store.load()
        }
        val l = lang.value
        return String.format(com.drfxai.maximus.desktop.ui.S.PERSONAL_ADDED.t(l), added, ok.size - added, refused.size) +
            (refused.firstOrNull()?.let { "\n" + it.reason } ?: "")
    }

    fun importFile(file: File) { if (file.length() <= SubscriptionDecoder.MAX_BYTES) import(file.readText()) else message.value = "file is larger than 4 MiB" }

    private fun refreshSubscription(sub: Subscription) {
        syncing.value = sub.id
        try { refreshSubscriptionNow(sub) } finally { syncing.value = null }
    }

    private fun refreshSubscriptionNow(sub: Subscription) {
        val body = runCatching { SubscriptionFetcher.fetchWithMeta(sub.url, sub.userAgent, extraHeaders = SubscriptionDeviceId::headers) }
        body.onSuccess { f ->
            val r = store.applySubscription(sub, f.body, System.currentTimeMillis(), f.meta)
            val shown = store.load().subscriptions.firstOrNull { it.id == sub.id }?.name ?: sub.name
            message.value = "$shown: ${r.nodes.size}" + (r.errors.firstOrNull()?.let { " — $it" } ?: "")
        }.onFailure { e ->
            store.update { bk -> if (bk.subscriptions.any { it.id == sub.id }) bk.copy(subscriptions = bk.subscriptions.map { if (it.id == sub.id) it.copy(lastError = e.message) else it }) else bk }
            message.value = "${sub.name}: ${e.message}"
        }
        book.value = store.load()
    }

    fun refresh(subId: String) = scope.launch { book.value.subscriptions.firstOrNull { it.id == subId }?.let { refreshSubscription(it) } }
    fun refreshAll() = scope.launch { book.value.subscriptions.forEach { refreshSubscription(it) } }
    fun deleteSubscription(id: String) = scope.launch { store.deleteSubscription(id); book.value = store.load() }
    fun delete(id: String) = scope.launch {
        store.delete(id); book.value = store.load()
        if (settings.value.selection == "node:$id") updateSettings { it.copy(selection = "smart") }
    }

    /** Saves a rename and/or an edited outbound; false when the JSON is not one valid sing-box outbound/endpoint. */
    fun saveEdit(node: Node, name: String, outboundJson: String): Boolean {
        val parsed = SingBoxJsonImporter.import(outboundJson).nodes.singleOrNull() ?: return false
        val edited = node.copy(
            name = name.trim().ifEmpty { node.name }.take(120),
            outbound = compact.encodeToString(JsonObject.serializer(), parsed.outbound),
            endpoint = parsed.endpoint, cdnTransport = parsed.cdnTransport, server = parsed.server, port = parsed.port,
            link = if (compact.encodeToString(JsonObject.serializer(), parsed.outbound) == node.outbound) node.link else null,
            lastTestOk = null, lastLatencyMs = null, lastTestAt = null, lastError = null,
        )
        store.replace(edited); book.value = store.load()
        return true
    }

    fun prettyOutbound(node: Node): String = runCatching {
        prettyJson.encodeToString(JsonObject.serializer(), compact.parseToJsonElement(node.outbound) as JsonObject)
    }.getOrDefault(node.outbound)

    fun test(id: String) = scope.launch { testOne(id) }

    /** True while "Test all" runs; a second press does nothing. */
    val testingAll = MutableStateFlow(false)
    private val testAllStop = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * "Test all": a real request through every config (sing-box, then an HTTPS fetch through it), [PING_ALL_THREADS]
     * at a time with [PING_ALL_TIMEOUT_S] each. A config that carried nothing is failed (or timed out), never a
     * handshake time. Each row updates as it finishes.
     */
    fun testAll() = scope.launch {
        if (!testingAll.compareAndSet(false, true)) return@launch
        testAllStop.set(false)
        try {
            val ids = book.value.nodes.map { it.id }
            parallel(ids, PING_ALL_THREADS, testAllStop, { _: String, _: Unit -> }) { id -> testOne(id, PING_ALL_TIMEOUT_S) }
        } finally { testingAll.value = false }
    }

    fun stopTestAll() { testAllStop.set(true) }

    private fun testOne(id: String, timeoutSeconds: Long = 15) {
        val node = book.value.nodes.firstOrNull { it.id == id } ?: return
        testing.value = testing.value + id
        try {
            val r = tester.test(node, timeoutSeconds)
            val now = System.currentTimeMillis()
            // Written onto the node as it is now: a rename or edit made during the test stays, and a result for an
            // outbound the user changed meanwhile is dropped (see NodeTestResults).
            runCatching {
                store.update { b -> b.copy(nodes = b.nodes.map { cur ->
                    if (cur.id != id) cur
                    else NodeTestResults.apply(cur, node, r.isSuccess, r.getOrNull()?.latencyMs, r.exceptionOrNull()?.let { it.message ?: "failed" }, now) ?: cur
                }) }
            }
            book.value = store.load()
        } finally { testing.value = testing.value - id }
    }

    fun diagnostics() = scope.launch {
        val lines = diagnosticLines()
        logs.value = com.drfxai.maximus.core.log.LogPrivacy.redactAll(lines + listOf("") +
            runCatching { helper.call(IpcOp.LOGS, start = false).logs.orEmpty() }.getOrDefault(emptyList()), LogFiles.identity)
    }

    internal fun diagnosticLines(): List<String> {
        val files = EngineFiles(AppPaths.engineDir)
        val s = status.value
        return buildList {
            add("MAXIMUS VPN desktop ${BuildInfo.VERSION}, ${System.getProperty("os.name")} ${System.getProperty("os.arch")}, Java ${System.getProperty("java.version")}")
            add("engines: ${AppPaths.engineDir}")
            add("available: ${files.available().joinToString { it.key }}")
            add("missing: ${files.missing().ifEmpty { listOf("none") }.joinToString()}")
            add("helper running: ${helper.reachable()}")
            add("Cloudflare direct: ${CloudflareProbe().probe().label}")
            add("node store: ${if (AppPaths.isWindows) "DPAPI (current user)" else "plain (non-Windows dev)"}, ${book.value.nodes.size} nodes")
            add("state: ${s?.state ?: "IDLE"}, mode: ${s?.mode ?: settings.value.mode}, via: ${s?.currentLabel ?: "-"}, exit: ${s?.exit?.country ?: "-"}")
            if (s?.state == TunnelState.CONNECTED) {
                add("connected via: ${s.via ?: "As saved"}")
                add("exit truth: ${com.example.vpn.verify.ExitTruth.describe(com.example.vpn.verify.ExitTruth.compare(s.claimedCountry, s.exit?.country))}")
            }
            s?.failure?.let { add("last failure: ${it.code} ${it.detail}") }
            s?.attempts?.forEach { a -> add("attempt: ${a.label} ${if (a.ok) "ok" else "failed"} in ${a.seconds}s ${a.failure?.code ?: ""}") }
        }
    }
}
