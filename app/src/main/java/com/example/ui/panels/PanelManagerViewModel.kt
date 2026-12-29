package com.example.ui.panels

import android.app.Application
import android.net.VpnService
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.RayApplication
import com.example.panels.CleanIpOptimizer
import com.example.panels.CloudflareInstallRequest
import com.example.panels.ManagedPanel
import com.example.panels.PanelDashboardApi
import com.example.panels.PanelProvisioner
import com.example.panels.PanelSnapshot
import com.example.panels.PanelStore
import com.example.panels.PanelType
import com.example.panels.QuickConfigResult
import com.example.panels.XuiInstallRequest
import com.example.vpn.VpnController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ServerProbeResult(
    val reachable: Boolean,
    val latencyMs: Long,
    val message: String,
    val existingPanelDetected: Boolean = false,
    val detectedPort: Int? = null,
    val hostKeySha256: String = ""
)

data class PanelManagerUiState(
    val panels: List<ManagedPanel> = emptyList(),
    val busy: Boolean = false,
    val status: String = "",
    val error: String = "",
    val generatedConfig: QuickConfigResult? = null,
    val snapshots: Map<String, PanelSnapshot> = emptyMap(),
    val generatedToken: String = "",
    val generatedTokenAccount: String = "",
    val edges: List<CleanIpOptimizer.Result> = emptyList(),
    val tested: Int = 0,
    val reachable: Int = 0,
    val scanTotal: Int = 100,
    val scanProfileName: String = "",
    val currentScanIp: String = "",
    val scanPaused: Boolean = false,
    val scanStartedAt: Long = 0L,
    val logs: List<String> = emptyList(),
    val newlyDeployedPanel: ManagedPanel? = null,
    val installingServer: Boolean = false,
    val installServerTarget: String = "",
    val newlyInstalledServerPanel: ManagedPanel? = null,
    val serverProbeStatus: ServerProbeResult? = null,
    val serverProbeBusy: Boolean = false,
    val originHealth: CleanIpOptimizer.OriginHealth = CleanIpOptimizer.OriginHealth.Unknown,
    val originChecking: Boolean = false,
    val selectedTargetProfileId: String? = null,
    val customSubnet: String = "",
    val speedTestEnabled: Boolean = true,
    /** Scanner v2: the stage the scan is in (handshake, narrowing, HTTP check, speed, real request), for the progress line. */
    val scanStage: String = "",
    /** Scanner v2: also sample Cloudflare's IPv6 ranges (the handshake scan, verified through the config). */
    val ipv6Scan: Boolean = false,
    /** Scanner v2: saved configs on the same origin as the scanned one, which "Apply to matching" copies onto the edges. */
    val matchingCount: Int = 0,
    /** Scanner v2 automatic mode: configs that use a verified clean edge on this network right now. */
    val autoOptimized: Int = 0
)

class PanelManagerViewModel(app: Application) : AndroidViewModel(app) {
    private val store = PanelStore(app)
    private val provisioner = PanelProvisioner()
    private val dashboard = PanelDashboardApi()
    private val _state = MutableStateFlow(PanelManagerUiState(panels = store.load()))
    val state: StateFlow<PanelManagerUiState> = _state.asStateFlow()

    val savedProfiles: StateFlow<List<com.example.data.model.VlessProfile>> =
        RayApplication.instance.serverRepository.allProfiles
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private var job: Job? = null
    private var scannedProfile: com.example.data.model.VlessProfile? = null
    private var scannedPort: Int? = null
    private var scannedAt = 0L
    /** Seconds for the real request through a config on each handshake-scanned CDN edge. */
    private val cdnEdgeProbeSec = 8
    private var scannedNetwork: android.net.Network? = null
    private val connectivity =
        requireNotNull(app.getSystemService(android.net.ConnectivityManager::class.java))

    fun clearToken() {
        _state.update { it.copy(generatedToken = "", generatedTokenAccount = "") }
    }

    fun generateToken(parent: String, account: String) = runJob("Creating scoped Cloudflare token…") {
        appendLog("[TOKEN] Requesting least-privilege 30-day deployment token")
        val token = dashboard.createDeploymentToken(parent, account)
        appendLog("[TOKEN] Token created for account ${token.accountId.take(6)}…")
        _state.value.copy(
            generatedToken = token.value,
            generatedTokenAccount = token.accountId,
            status = "Token ready. It is shown only in this session until used or copied."
        )
    }

    fun smartDeployBpb(parent: String, account: String) =
        runJob("Creating token and deploying BPB Worker…") {
            resetLogs("[WIZARD] Starting Cloudflare smart install")
            val token = dashboard.createDeploymentToken(parent, account)
            appendLog("[TOKEN] Scoped deployment token created")
            val panel = provisioner.deployBpbWorker(
                CloudflareInstallRequest(token.value, accountId = token.accountId),
                ::appendLog
            )
            store.save(panel)
            _state.value.copy(
                panels = store.load(),
                generatedToken = token.value,
                generatedTokenAccount = token.accountId,
                status = "BPB Worker installed. Token and panel metadata are encrypted with Android Keystore.",
                generatedConfig = null,
                newlyDeployedPanel = panel
            )
        }

    fun refresh(panel: ManagedPanel, account: String = "", token: String = "") =
        runJob("Refreshing dashboard…") {
            val snapshot = if (panel.type == PanelType.XUI) {
                dashboard.serverSnapshot(panel)
            } else {
                val effectiveToken = panel.apiToken.ifBlank { token }
                val effectiveAccount = panel.accountId.ifBlank { account }
                require(effectiveToken.isNotBlank()) { "Enter or reinstall with a Cloudflare management token" }
                dashboard.workerSnapshot(panel, effectiveAccount, effectiveToken)
            }
            _state.value.copy(
                snapshots = _state.value.snapshots + (panel.id to snapshot),
                status = "Dashboard refreshed"
            )
        }

    fun publishWorker(
        panel: ManagedPanel,
        account: String = "",
        token: String = "",
        enabled: Boolean
    ) = runJob("Updating Worker publication…") {
        val effectiveToken = panel.apiToken.ifBlank { token }
        val effectiveAccount = panel.accountId.ifBlank { account }
        require(effectiveToken.isNotBlank()) { "Cloudflare management token is required" }
        dashboard.setWorkerEnabled(panel, effectiveAccount, effectiveToken, enabled)
        _state.value.copy(
            snapshots = _state.value.snapshots - panel.id,
            status = "Worker ${if (enabled) "published" else "disabled"}"
        )
    }

    private fun assertScanNetwork() {
        if (VpnController.connectionState.value.isVpnInterfaceActive) {
            appendLog("[INFO] VPN is on • probes bypass it and measure the phone's own network")
        }
        val current = connectivity.activeNetwork
        if (current != null) {
            scannedNetwork = current
        }
    }

    /** Re-reads saved panels after the Servers tab added or removed a 3X-UI panel. */
    fun reloadPanels() {
        _state.update { it.copy(panels = store.load()) }
    }

    fun clearServerProbe() {
        _state.update { it.copy(serverProbeStatus = null, serverProbeBusy = false) }
    }

    fun probeServer(host: String, port: Int) {
        val cleanHost = host.trim()
        if (cleanHost.isBlank()) {
            clearServerProbe()
            return
        }
        val targetPort = if (port in 1..65535) port else 22
        _state.update { it.copy(serverProbeBusy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            val start = System.currentTimeMillis()
            var reachable = false
            var latency = 0L
            var errMessage = ""
            try {
                java.net.Socket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.connect(java.net.InetSocketAddress(cleanHost, targetPort), 2500)
                    latency = (System.currentTimeMillis() - start).coerceAtLeast(1)
                    reachable = true
                }
            } catch (e: Exception) {
                errMessage = e.message ?: "Connection timed out"
            }

            // Probe if 3X-UI default port (2053) is already open and responding
            var existingPanel = false
            var panelPort: Int? = null
            if (reachable) {
                for (checkPort in listOf(2053, 2052, 2096, 443, 8443)) {
                    if (checkPort == targetPort) continue
                    try {
                        java.net.Socket().use { s ->
                            s.connect(java.net.InetSocketAddress(cleanHost, checkPort), 1000)
                            existingPanel = true
                            panelPort = checkPort
                        }
                        if (existingPanel) break
                    } catch (_: Exception) {}
                }
            }

            val result = if (reachable) {
                val hostKey = runCatching {
                    provisioner.discoverSshHostKey(cleanHost, targetPort)
                }.getOrElse { e ->
                    errMessage = "SSH is reachable but host key discovery failed: ${e.message ?: "unknown error"}"
                    ""
                }
                if (hostKey.isBlank()) {
                    ServerProbeResult(false, latency, errMessage)
                } else {
                    val msg = if (existingPanel) {
                        "SSH verified (${latency}ms) • host key ready • panel detected on port $panelPort"
                    } else {
                        "SSH verified (${latency}ms) • host key ready for confirmation"
                    }
                    ServerProbeResult(true, latency, msg, existingPanel, panelPort, hostKey)
                }
            } else {
                ServerProbeResult(false, 0L, "Unreachable: $errMessage")
            }

            _state.update { it.copy(serverProbeStatus = result, serverProbeBusy = false) }
        }
    }

    private suspend fun scanCheckpoint() {
        while (_state.value.scanPaused) {
            currentCoroutineContext().ensureActive()
            delay(200)
        }
        currentCoroutineContext().ensureActive()
        assertScanNetwork()
    }

    fun setSelectedTargetProfileId(id: String?) {
        _state.update { it.copy(selectedTargetProfileId = id) }
        val profile = savedProfiles.value.firstOrNull { it.id == id }
        if (profile != null) {
            checkOriginHealth(profile)
        } else {
            _state.update { it.copy(originHealth = CleanIpOptimizer.OriginHealth.Unknown) }
        }
    }

    fun checkOriginHealth(profile: com.example.data.model.VlessProfile) {
        viewModelScope.launch {
            _state.update { it.copy(originChecking = true) }
            val health = CleanIpOptimizer().checkOriginHealth(profile)
            if (_state.value.selectedTargetProfileId != profile.id) return@launch
            _state.update { it.copy(originHealth = health, originChecking = false) }
            when (health) {
                is CleanIpOptimizer.OriginHealth.Online ->
                    appendLog("[ORIGIN] '${profile.name}' is ONLINE (${health.message})")
                is CleanIpOptimizer.OriginHealth.Down ->
                    appendLog("[ORIGIN] ⚠️ '${profile.name}' origin is DOWN: ${health.reason}")
                is CleanIpOptimizer.OriginHealth.Incompatible ->
                    appendLog("[ORIGIN] ℹ️ '${profile.name}' is incompatible: ${health.reason}")
                CleanIpOptimizer.OriginHealth.Unknown -> Unit
            }
        }
    }

    fun setCustomSubnet(subnet: String) {
        _state.update { it.copy(customSubnet = subnet) }
    }

    fun setSpeedTestEnabled(enabled: Boolean) {
        _state.update { it.copy(speedTestEnabled = enabled) }
    }

    fun setIpv6Scan(enabled: Boolean) {
        _state.update { it.copy(ipv6Scan = enabled) }
    }

    private fun currentNetworkKey(): String? =
        runCatching { com.example.vpn.smart.NetworkIdentity.current(getApplication<android.app.Application>()) }.getOrNull()

    /** Reads how many configs the automatic mode optimized on this network (for the "IP optimized" status). */
    fun refreshAutoStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            val n = currentNetworkKey()?.let { RayApplication.instance.activeCleanIpOverrides(it).size } ?: 0
            _state.update { it.copy(autoOptimized = n) }
        }
    }

    /** Reset of the automatic mode on this network: every config dials its own address again on the next connect. */
    fun resetAutoOverrides() {
        viewModelScope.launch(Dispatchers.IO) {
            val removed = currentNetworkKey()?.let { RayApplication.instance.resetCleanIpOverrides(it) } ?: 0
            _state.update { it.copy(autoOptimized = 0, status = getApplication<android.app.Application>().getString(com.example.R.string.ui_auto_clean_ip_reset_done, removed)) }
        }
    }

    private fun stageLabel(stage: com.example.vpn.cleanip.CdnEdgeScanner.Stage): String = getApplication<android.app.Application>().getString(when (stage) {
        com.example.vpn.cleanip.CdnEdgeScanner.Stage.HANDSHAKE -> com.example.R.string.ui_clean_ip_stage_handshake
        com.example.vpn.cleanip.CdnEdgeScanner.Stage.NARROW -> com.example.R.string.ui_clean_ip_stage_narrow
        com.example.vpn.cleanip.CdnEdgeScanner.Stage.TRACE -> com.example.R.string.ui_clean_ip_stage_trace
        com.example.vpn.cleanip.CdnEdgeScanner.Stage.SPEED -> com.example.R.string.ui_clean_ip_stage_speed
    })

    /** The scanned edges as plain text, one address per line (for other scanners, panels and BPB's clean-IP list). */
    fun exportPlain(): String = com.example.vpn.cleanip.CleanIpExport.plain(_state.value.edges.map { it.ip })

    /** The scanned edges as CSV with their measures. */
    fun exportCsv(): String = com.example.vpn.cleanip.CleanIpExport.csv(_state.value.edges.sortedBy { it.score }.map { e ->
        com.example.vpn.cleanip.CleanIpExport.Row(e.ip, e.medianMs, e.jitterMs, e.lossPercent, e.downloadSpeedKbps,
            e.country.takeIf { c -> c != "CF" && c.length in 2..4 && c.all(Char::isUpperCase) }, e.qualityGrade, e.originVerified)
    })

    private suspend fun matchingFor(profile: com.example.data.model.VlessProfile?): List<com.example.data.model.VlessProfile> =
        com.example.vpn.cleanip.CleanIpApply.matching(RayApplication.instance.serverRepository.getAllProfilesOnce(), profile,
            isCopy = { CleanIpOptimizer.isCleanIpCopy(it) })

    /**
     * One tap: every saved config on the same origin as the scanned one (TLS name, Host, port) gets a copy on one of the
     * verified edges, spread over /24s. Originals and subscriptions are never edited.
     */
    fun applyToMatching() = runJob("Saving clean-IP copies of matching configs…") {
        val app = RayApplication.instance
        val scanned = scannedProfile ?: error("Select a CDN config and scan it first.")
        val edges = _state.value.edges.filter { it.originVerified }
        check(edges.isNotEmpty()) { "No verified clean IPs. Run a scan first." }
        val targets = matchingFor(scanned)
        check(targets.isNotEmpty()) { "No saved config uses the same server and host as '${scanned.name}'." }
        val byIp = edges.associateBy { it.ip }
        val copies = com.example.vpn.cleanip.CleanIpApply.assign(targets, edges.sortedBy { it.score }.map { it.ip })
            .mapNotNull { (p, ip) -> byIp[ip]?.let { CleanIpOptimizer.reviveProfile(p, it, asClone = true) } }
        val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(copies)
        _state.value.copy(status = "Saved ${inserted.size + duplicates.size} copies of ${targets.size} matching configs on verified clean IPs (originals unchanged).")
    }

    fun scanEdges(
        region: String = "All Regions",
        port: Int = 443,
        customSubnet: String? = null,
        speedTest: Boolean = true
    ) = runJob("Scanning Cloudflare clean IPs ($region)…") {
        val app = RayApplication.instance
        val profiles = app.serverRepository.getAllProfilesOnce()
        val targetId = _state.value.selectedTargetProfileId
            ?: app.settingsRepository.settingsFlow.value.selectedProfileId
        val chosen = profiles.firstOrNull { it.id == targetId }
        // A config that cannot take a clean IP (Reality, raw TCP, DNS tunnels) is not scanned through: every
        // edge would fail its checks. Without a usable choice, the first config that can take one is used.
        // The chosen config's front decides the scan (CleanEdgePlan, as Smart Connect's stage E): Cloudflare
        // WebSocket/HTTPUpgrade takes the origin-checked WebSocket scan below; XHTTP, gRPC, H2 and Fastly,
        // CloudFront or Gcore fronts take a handshake scan of their own CDN, each edge then checked with a real
        // request; on a network that proxies Cloudflare TLS by name, Cloudflare is not scanned at all.
        if (chosen != null && customSubnet.isNullOrBlank() && _state.value.customSubnet.isBlank() &&
            com.example.vpn.cleanip.CdnEdgeScanner.fronted(chosen)) {
            val network = com.example.vpn.smart.NetworkIdentity.current(getApplication<android.app.Application>())
            val cdn = app.cdnCleanIps.cdnOf(chosen)
            val proxied = if (cdn == com.example.vpn.cleanip.Cdn.CLOUDFLARE) app.cdnCleanIps.cloudflareProxied(network, app.networkCountry()) else false
            val decision = com.example.vpn.cleanip.CleanEdgePlan.decide(chosen, cdn, proxied)
            if (!decision.runs) {
                resetLogs("[CDN_SCANNER_SKIP] target=${chosen.name} ${decision.skipped}")
                app.cleanIpCache.proxyReasons(network).forEach { appendLog("[SNI_PROXY] $it") }
                scannedProfile = null
                return@runJob _state.value.copy(edges = emptyList(), status = "No scan: ${decision.skipped}.", scanPaused = false)
            }
            // IPv6 lives in the handshake scan, whose edges are then verified with a real request through the config.
            if (!decision.websocketScan || (_state.value.ipv6Scan && decision.cdn == com.example.vpn.cleanip.Cdn.CLOUDFLARE))
                return@runJob scanCdnEdges(chosen, decision.cdn!!, network, speedTest)
        }
        val profile = chosen?.takeIf { CleanIpOptimizer.canRevive(it) }
            ?: profiles.firstOrNull { CleanIpOptimizer.canRevive(it) }?.takeIf { chosen == null }

        scannedNetwork = connectivity.activeNetwork
        scannedProfile = profile
        scannedPort = profile?.port ?: port
        val profileLabel = profile?.name ?: "General Cloudflare CDN"
        resetLogs("[CF_SCANNER_START] region=$region port=$port target=$profileLabel speedTest=$speedTest")
        if (chosen != null && profile == null) {
            appendLog("[INFO] '${chosen.name}' cannot use a Cloudflare clean IP (it needs WebSocket, HTTPUpgrade or gRPC over TLS); scanning general Cloudflare edges")
        }
        _state.update {
            it.copy(
                edges = emptyList(),
                tested = 0,
                reachable = 0,
                scanTotal = 100,
                scanProfileName = profileLabel,
                currentScanIp = "",
                scanPaused = false,
                scanStartedAt = android.os.SystemClock.elapsedRealtime(),
                scanStage = ""
            )
        }

        val network = com.example.vpn.smart.NetworkIdentity.current(getApplication<android.app.Application>())
        val scoreScope = profile?.let {
            com.example.vpn.connectivity.EndpointScoringEngine.destinationScope(network, it, scannedPort ?: port)
        }
        val edges = CleanIpOptimizer().scan(
            p = profile,
            // Validate the actual port of the config that will later use this edge.
            targetPort = scannedPort ?: port,
            region = region,
            customSubnet = customSubnet?.ifBlank { null } ?: _state.value.customSubnet.ifBlank { null },
            enableSpeedTest = speedTest,
            candidateCount = 100,
            assertNetwork = {
                check(com.example.vpn.smart.NetworkIdentity.current(getApplication<android.app.Application>()) == network) {
                    "Physical network changed during the scan"
                }
            },
            checkpoint = ::scanCheckpoint,
            // Addresses that passed on this network before are retested first.
            preferred = runCatching {
                RayApplication.instance.endpointScores.remembered(scoreScope ?: network, limit = 4)
            }.getOrDefault(emptyList())
        ) { progress ->
            _state.update {
                it.copy(
                    tested = progress.tested,
                    reachable = progress.reachable,
                    scanTotal = progress.totalCandidates,
                    currentScanIp = progress.currentIp
                )
            }
            if (progress.tested > 0 && progress.tested % 10 == 0) {
                appendLog(
                    "[SCAN] tested=${progress.tested}/${progress.totalCandidates} " +
                        "reachable=${progress.reachable} current=${progress.currentIp}"
                )
            }
        }

        scannedProfile = profile
        scannedAt = android.os.SystemClock.elapsedRealtime()
        appendLog("[CF_SCANNER_DONE] clean candidates found=${edges.size}")
        // Addresses that completed the WebSocket upgrade with this config's own server feed recovery.
        runCatching {
            assertScanNetwork()
            val now = System.currentTimeMillis()
            RayApplication.instance.endpointScores.record(edges.filter { it.originVerified && scoreScope != null }.map {
                com.example.vpn.connectivity.EndpointScoringEngine.Measurement(it.ip, scoreScope, now, true, it.medianMs)
            })
        }
        val matching = runCatching { matchingFor(profile).size }.getOrDefault(0)
        _state.value.copy(
            edges = edges,
            matchingCount = matching,
            scanStage = "",
            status = if (profile != null) "Found ${edges.size} clean Cloudflare IPs that reach '${profile.name}'."
                else "Found ${edges.size} Cloudflare IPs that answer from this network.",
            scanPaused = false
        )
    }

    /**
     * Handshake scan of [cdn]'s edges with [profile]'s own TLS name (cached per network), then one real request
     * through the config on each edge; only edges that carried it are listed, so they can be saved like a
     * WebSocket-checked Cloudflare edge.
     */
    private suspend fun scanCdnEdges(
        profile: com.example.data.model.VlessProfile,
        cdn: com.example.vpn.cleanip.Cdn,
        network: String,
        speedTest: Boolean
    ): PanelManagerUiState {
        val app = RayApplication.instance
        scannedNetwork = connectivity.activeNetwork
        scannedProfile = null
        scannedPort = profile.port
        resetLogs("[CDN_SCANNER_START] cdn=${cdn.label} transport=${profile.transport} target=${profile.name}")
        val ipv6 = _state.value.ipv6Scan && cdn.ranges6.isNotEmpty()
        val samples = 48
        _state.update {
            it.copy(edges = emptyList(), tested = 0, reachable = 0, scanTotal = samples, scanProfileName = profile.name,
                currentScanIp = "", scanPaused = false, scanStartedAt = android.os.SystemClock.elapsedRealtime(), scanStage = "")
        }
        val scope = com.example.vpn.connectivity.EndpointScoringEngine.destinationScope(network, profile, profile.port)
        // Scanner v2 pipeline: TCP + TLS with the config's name -> narrowing around the best /24s -> one HTTP request
        // (data flow + colo) -> optional speed sample -> a real request through the config itself.
        val found = app.cdnCleanIps.find(profile, network, app.networkCountry(),
            preferred = runCatching { app.endpointScores.remembered(scope, limit = 4) }.getOrDefault(emptyList()),
            speedTop = if (speedTest) 2 else 0, checkProxy = false, knownCdn = cdn, samples = samples,
            narrow = 16, traceTop = 8, ipv6Samples = if (ipv6) 16 else 0, deadlineMs = 45_000L, fresh = true) { p ->
            _state.update { it.copy(tested = p.tested, scanTotal = p.total.coerceAtLeast(1), reachable = p.passed,
                scanStage = stageLabel(p.stage), currentScanIp = stageLabel(p.stage)) }
        }
        appendLog("[CDN_SCANNER] ${found.ips.size} edges completed TLS for the config's name${if (found.fromCache) " (remembered on this network)" else ""}" +
            (if (ipv6) " · IPv6 ${found.ips.count { it.contains(':') }}" else "") +
            found.edges.mapNotNull { it.colo }.distinct().takeIf { it.isNotEmpty() }?.let { " · colo ${it.joinToString(",")}" }.orEmpty())
        scanCheckpoint()
        val verifyLabel = getApplication<android.app.Application>().getString(com.example.R.string.ui_clean_ip_stage_verify)
        _state.update { it.copy(tested = 0, scanTotal = found.ips.size.coerceAtLeast(1), scanStage = verifyLabel, currentScanIp = verifyLabel) }
        val outcomes = if (found.ips.isEmpty()) emptyList() else com.example.xray.RealDelayProbe.measure(
            found.ips.map { com.example.vpn.cleanip.AutoCleanIp.pin(profile, it) }, cdnEdgeProbeSec)
        scanCheckpoint()
        val info = found.edges.associateBy { it.ip }
        val edges = found.ips.zip(outcomes).mapNotNull { (ip, o) ->
            (o as? com.example.xray.RealDelayProbe.Outcome.Delay)?.let {
                val e = info[ip]
                CleanIpOptimizer.verifiedCdnEdge(ip, cdn, it.latencyMs, profile.name, colo = e?.colo,
                    jitterMs = e?.jitterMs ?: 0L, downloadKbps = e?.downloadKbps ?: 0L)
            }
        }.sortedBy { it.medianMs }
        val now = System.currentTimeMillis()
        runCatching {
            app.endpointScores.record(edges.map { com.example.vpn.connectivity.EndpointScoringEngine.Measurement(it.ip, scope, now, true, it.medianMs) })
        }
        scannedProfile = profile
        scannedAt = android.os.SystemClock.elapsedRealtime()
        appendLog("[CDN_SCANNER_DONE] edges that carried a real request=${edges.size}")
        val matching = runCatching { matchingFor(profile).size }.getOrDefault(0)
        return _state.value.copy(
            edges = edges,
            reachable = edges.size,
            matchingCount = matching,
            scanStage = "",
            status = "Found ${edges.size} clean ${cdn.label} edges that reach '${profile.name}'.",
            scanPaused = false
        )
    }

    fun toggleScanPause() {
        if (!_state.value.busy) return
        _state.update {
            val paused = !it.scanPaused
            it.copy(
                scanPaused = paused,
                status = if (paused) "IP scan paused" else "IP scan resumed"
            )
        }
        appendLog(if (_state.value.scanPaused) "[CONTROL] paused" else "[CONTROL] resumed")
    }

    fun applyEdge(edge: CleanIpOptimizer.Result, connect: Boolean) =
        runJob(if (connect) "Saving clean IP and connecting…" else "Saving clean IP…") {
            val app = RayApplication.instance
            // Never fabricate a random UUID/Cloudflare-host profile: such a node cannot authenticate.
            val profile = scannedProfile ?: error("Select a CDN-compatible config and scan that origin first.")
            check(scannedPort == profile.port && edge.originVerified && edge in _state.value.edges) {
                "This IP was not verified against the config's origin and port. Scan the selected config again."
            }
            val variant = CleanIpOptimizer.variant(profile, edge)
            val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(listOf(variant))
            val saved = inserted.firstOrNull()
                ?: duplicates.firstOrNull()?.let {
                    app.serverRepository.getProfileByFingerprint(it.effectiveFingerprint)
                }
                ?: error("Unable to save clean-IP profile")

            app.settingsRepository.setSelectedProfileId(saved.id)
            val originState = _state.value.originHealth
            val warn = if (originState is CleanIpOptimizer.OriginHealth.Down) " ⚠️ Warning: origin server is offline." else ""
            var message = "Clean IP ${edge.ip} (${edge.formattedSpeed}) saved and selected.$warn"
            if (connect) {
                if (VpnService.prepare(getApplication()) == null) {
                    VpnController.startVpn(getApplication(), saved)
                    message = "Clean IP ${edge.ip} saved, selected and connected.$warn"
                } else {
                    message = "Clean IP ${edge.ip} saved. Connect from Home once VPN permission is granted.$warn"
                }
            }
            _state.value.copy(status = message)
        }

    fun reviveProfile(
        targetProfile: com.example.data.model.VlessProfile,
        edge: CleanIpOptimizer.Result,
        asClone: Boolean,
        connectNow: Boolean
    ) = runJob(if (connectNow) "Optimizing configuration and connecting…" else "Optimizing configuration…") {
        check(CleanIpOptimizer.canRevive(targetProfile)) { cannotTakeCleanIp(targetProfile) }
        check(edge.originVerified && edge in _state.value.edges &&
            scannedProfile?.effectiveFingerprint == targetProfile.effectiveFingerprint &&
            scannedPort == targetProfile.port) {
            "Clean IP was not checked against this exact config, host and port. Select it and run a fresh scan."
        }
        val app = RayApplication.instance
        val revived = CleanIpOptimizer.reviveProfile(targetProfile, edge, asClone)

        val finalProfile = if (asClone) {
            val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(listOf(revived))
            inserted.firstOrNull() ?: duplicates.firstOrNull()?.let {
                app.serverRepository.getProfileByFingerprint(it.effectiveFingerprint)
            } ?: revived
        } else {
            app.serverRepository.update(revived)
            revived
        }

        app.settingsRepository.setSelectedProfileId(finalProfile.id)
        val originState = _state.value.originHealth
        val originWarning = if (originState is CleanIpOptimizer.OriginHealth.Down) {
            " ⚠️ Note: Origin backend was detected offline (HTTP ${originState.httpCode ?: "Down"}). Clean IP is bound, but connectivity will fail until the backend server is back online."
        } else ""

        var msg = "Configuration '${targetProfile.name}' optimized with Clean IP ${edge.ip} (${edge.qualityGrade} • ${edge.medianMs}ms • ${edge.formattedSpeed}).$originWarning"
        if (connectNow) {
            if (VpnService.prepare(getApplication()) == null) {
                VpnController.startVpn(getApplication(), finalProfile)
                msg = "Configuration '${targetProfile.name}' optimized with ${edge.ip} and connected!$originWarning"
            }
        }
        _state.value.copy(status = msg)
    }

    fun batchReviveAllBlockedProfiles() = runJob("Optimizing compatible Cloudflare configurations with clean IPs…") {
        val app = RayApplication.instance
        val all = app.serverRepository.getAllProfilesOnce()
        val edges = _state.value.edges
        check(edges.isNotEmpty()) { "No clean IPs available. Run a scan first." }
        check(all.isNotEmpty()) { "No configurations to optimize. Import or create a configuration first." }

        // Copies made by an earlier run are not copied again (that only piled up duplicates).
        val eligible = all.filter { CleanIpOptimizer.canRevive(it) && !CleanIpOptimizer.isCleanIpCopy(it) }
        check(eligible.isNotEmpty()) {
            "No config can take a Cloudflare clean IP. It needs WebSocket, HTTPUpgrade or gRPC over TLS with a checked certificate; Reality, raw TCP, WireGuard and DNS tunnels connect to their server directly."
        }

        val revivedList = eligible.mapIndexed { index, profile ->
            val edge = edges[index % edges.size]
            CleanIpOptimizer.reviveProfile(profile, edge, asClone = true)
        }

        val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(revivedList)
        val totalRevived = inserted.size + duplicates.size

        inserted.firstOrNull()?.let { app.settingsRepository.setSelectedProfileId(it.id) }

        _state.value.copy(
            status = "Saved $totalRevived copies on clean IPs (originals unchanged). The IPs were checked against " +
                "'${scannedProfile?.name ?: "Cloudflare"}'; test each copy before relying on it."
        )
    }

    /** The config on [edge] as a link (vless://) or share code, or null with the reason in the status line. */
    fun copyRevivedUri(profile: com.example.data.model.VlessProfile, edge: CleanIpOptimizer.Result): String? {
        if (!CleanIpOptimizer.canRevive(profile)) {
            _state.update { it.copy(error = cannotTakeCleanIp(profile)) }
            return null
        }
        return runCatching { com.example.ui.share.shareText(CleanIpOptimizer.reviveProfile(profile, edge, asClone = false)) }
            .onFailure { e -> _state.update { it.copy(error = e.message ?: "Unable to build the link") } }
            .getOrNull()
    }

    /** The config a clean IP is saved into: the scanned one, else the chosen one, else the first that can take one. */
    private suspend fun cleanIpTarget(): com.example.data.model.VlessProfile? {
        scannedProfile?.let { return it }
        val app = RayApplication.instance
        val all = app.serverRepository.getAllProfilesOnce()
        val id = _state.value.selectedTargetProfileId ?: app.settingsRepository.settingsFlow.value.selectedProfileId
        all.firstOrNull { it.id == id }?.let { chosen ->
            check(CleanIpOptimizer.canRevive(chosen)) { cannotTakeCleanIp(chosen) }
            return chosen
        }
        return all.firstOrNull { CleanIpOptimizer.canRevive(it) }
            ?: if (all.isEmpty()) null else error("No config can take a Cloudflare clean IP. It needs WebSocket, HTTPUpgrade or gRPC over TLS.")
    }

    private fun cannotTakeCleanIp(p: com.example.data.model.VlessProfile): String = when {
        p.security.equals("reality", true) -> "'${p.name}' uses Reality, which connects to its server directly; a Cloudflare clean IP cannot carry it."
        !CleanIpOptimizer.isCloudflareCompatible(p) -> "'${p.name}' does not go through Cloudflare (it needs WebSocket, HTTPUpgrade or gRPC with a domain)."
        p.allowInsecure -> "'${p.name}' skips the certificate check; a clean IP is only used with a checked certificate."
        p.rawConfig.isNotBlank() -> "'${p.name}' is a raw JSON config; its address cannot be replaced safely."
        else -> "'${p.name}' does not use TLS, so it cannot be moved to a clean IP."
    }

    fun applyEdges() = runJob("Saving ranked clean-IP configurations…") {
        val app = RayApplication.instance
        val profile = cleanIpTarget()
            ?: com.example.data.model.VlessProfile(
                name = "Cloudflare Clean IP",
                address = "104.16.0.1",
                port = 443,
                uuid = java.util.UUID.randomUUID().toString(),
                sni = "cloudflare.com",
                host = "cloudflare.com"
            )

        val edges = _state.value.edges
        check(edges.isNotEmpty()) { "No validated edges" }
        val variants = edges.map { CleanIpOptimizer.variant(profile, it) }
        val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(variants)
        val first = inserted.firstOrNull { it.address == edges.first().ip }
            ?: duplicates.firstOrNull { it.address == edges.first().ip }
                ?.let { app.serverRepository.getProfileByFingerprint(it.effectiveFingerprint) }
        check(first != null) { "Unable to select the best edge" }
        app.settingsRepository.setSelectedProfileId(first.id)
        _state.value.copy(
            status = "Saved ${variants.size} ranked edge profiles. Best selected for connection."
        )
    }

    fun cancel() {
        job?.cancel()
        _state.update {
            it.copy(
                busy = false,
                scanPaused = false,
                status = "Cancelled. Remote resources already created may remain active."
            )
        }
        appendLog("[CONTROL] stopped")
    }

    fun installXui(
        host: String,
        port: Int,
        username: String,
        password: String,
        fingerprint: String
    ) {
        val target = "${username.ifBlank { "root" }}@$host:$port"
        _state.update {
            it.copy(
                installingServer = true,
                installServerTarget = target,
                newlyInstalledServerPanel = null
            )
        }
        runJob("Deploying 3X-UI on $target…") {
            resetLogs("[SSH] Establishing encrypted connection to $target")
            val panel = provisioner.installXui(
                XuiInstallRequest(host, port, username, password, fingerprint),
                ::appendLog
            )
            // A retry on the same server replaces the earlier record instead of adding a duplicate.
            store.load()
                .filter { it.type == PanelType.XUI && it.host.equals(panel.host, ignoreCase = true) }
                .forEach { store.delete(it.id) }
            store.save(panel)
            _state.value.copy(
                panels = store.load(),
                status = "3X-UI panel deployed successfully on $host!",
                generatedConfig = null,
                installingServer = false,
                newlyInstalledServerPanel = panel
            )
        }
    }

    fun dismissNewlyInstalledServer() {
        _state.update { it.copy(newlyInstalledServerPanel = null, installingServer = false) }
    }

    fun updatePanelPort(panel: ManagedPanel, newPort: Int) {
        val rewritten = runCatching {
            val u = java.net.URI(panel.url)
            java.net.URI(u.scheme, u.userInfo, u.host, newPort, u.path, u.query, u.fragment).toString()
        }.getOrDefault(panel.url)
        val updated = panel.copy(url = rewritten)
        store.save(updated)
        _state.update {
            it.copy(
                panels = store.load(),
                status = "Panel port updated to $newPort"
            )
        }
    }

    /** "Add to VPN" for a 3X-UI server: creates a real, verified inbound and imports its link. */
    fun importServerToProfiles(panel: ManagedPanel) = createQuickConfig(panel)

    fun deployBpb(token: String, account: String = "", email: String = "", password: String = "") {
        runJob("Deploying BPB Worker directly to Cloudflare…") {
            resetLogs("[INSTALL] Connecting to Cloudflare v4 API")
            val panel = provisioner.deployBpbWorker(
                CloudflareInstallRequest(
                    apiToken = token.trim(),
                    accountId = account.trim(),
                    accountEmail = email.trim(),
                    panelPassword = password.trim()
                ),
                ::appendLog
            )
            store.save(panel)
            _state.value.copy(
                panels = store.load(),
                status = "BPB Worker deployed successfully! Private link ready.",
                generatedConfig = null,
                newlyDeployedPanel = panel
            )
        }
    }

    fun dismissNewlyDeployedPanel() {
        _state.update { it.copy(newlyDeployedPanel = null) }
    }

    /** Attaches the user's own domain to a BPB worker via the Cloudflare API, then saves the panel. */
    fun attachCustomDomain(panel: ManagedPanel, domain: String) {
        runJob("Attaching $domain to the Cloudflare worker…") {
            resetLogs("[DOMAIN] Connecting to Cloudflare v4 API")
            val updated = provisioner.attachCustomDomain(panel, domain, ::appendLog)
            store.save(updated)
            val fresh = store.load()
            _state.value.copy(
                panels = fresh,
                newlyDeployedPanel = _state.value.newlyDeployedPanel?.let { shown ->
                    if (shown.id == updated.id) fresh.firstOrNull { it.id == updated.id } else shown
                },
                status = "Custom domain attached. The certificate can take a few minutes to go live."
            )
        }
    }

    /** Detaches a custom domain from a BPB worker via the Cloudflare API, then saves the panel. */
    fun removeCustomDomain(panel: ManagedPanel, domain: String) {
        runJob("Removing $domain from the Cloudflare worker…") {
            resetLogs("[DOMAIN] Connecting to Cloudflare v4 API")
            val updated = provisioner.removeCustomDomain(panel, domain, ::appendLog)
            store.save(updated)
            val fresh = store.load()
            _state.value.copy(
                panels = fresh,
                newlyDeployedPanel = _state.value.newlyDeployedPanel?.let { shown ->
                    if (shown.id == updated.id) fresh.firstOrNull { it.id == updated.id } else shown
                },
                status = "Custom domain removed."
            )
        }
    }

    fun importBpbToProfiles(panel: ManagedPanel) {
        runJob("Importing BPB configuration to VPN profiles…") {
            val app = RayApplication.instance
            val host = panel.host.ifBlank { android.net.Uri.parse(panel.url).host.orEmpty() }
            check(host.isNotBlank()) { "The panel has no host name" }
            check(panel.vlessUuid.isNotBlank()) {
                "This panel was created by an older version and its VLESS identity was not saved. " +
                    "Delete it and deploy BPB again."
            }
            val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
            val path = "/vl/" + (1..16).map { "abcdefghijklmnopqrstuvwxyz0123456789".random() }.joinToString("")
            val name = panel.name.ifBlank { "BPB Worker" }
            // Same shape BPB itself exports for Xray clients: WebSocket over TLS with early data.
            val uri = "vless://${panel.vlessUuid}@$host:443?encryption=none&host=${enc(host)}&type=ws" +
                "&security=tls&path=${enc("$path?ed=2560")}&sni=${enc(host)}&fp=chrome&alpn=${enc("http/1.1")}" +
                "#${enc(name)}"
            val profile = when (val parsed = com.example.vless.VlessParser.parse(uri)) {
                is com.example.core.AppResult.Success -> parsed.data
                is com.example.core.AppResult.Error -> error(parsed.userFriendlyMessage)
            }
            val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(listOf(profile))
            val saved = inserted.firstOrNull() ?: duplicates.firstOrNull()?.let {
                app.serverRepository.getProfileByFingerprint(it.effectiveFingerprint)
            } ?: profile
            app.settingsRepository.setSelectedProfileId(saved.id)

            val ping = describePing(saved)

            // Also add the worker's own subscription so all of its configs (every port and clean
            // address it publishes) are imported and kept up to date.
            val subNote = if (panel.securePath.isNotBlank()) {
                val subUrl = "https://$host/${panel.securePath}/sub/raw?app=xray"
                val existing = app.subscriptionRepository.getSubscriptionByUrl(subUrl)
                val result = if (existing != null) app.subscriptionManager.syncSubscription(existing)
                else app.subscriptionManager.addAndSyncSubscription(name, subUrl)
                if (result.isSuccess) "Subscription added: ${result.totalFound} configs (${result.addedCount} new)."
                else "Subscription could not be loaded yet: ${result.errorMessage.orEmpty()}"
            } else ""
            // Keep FIX BPB applied to newly imported configs once the user has turned it on.
            val fixNote = if (hasBpbFix(host)) "FIX BPB settings offered to ${applyBpbFix(host)} configs." else ""
            _state.value.copy(status = listOf("BPB profile imported and selected.", ping, subNote, fixNote)
                .filter { it.isNotBlank() }.joinToString(" "))
        }
    }

    /**
     * FIX BPB: tests derived copies of one of this worker's TLS configs (TLS fragment masks, the plain
     * Go TLS stack with its cipher list, other fingerprints) with real requests through the worker. The
     * saved configs are never changed: the copy that carried traffic is recorded for this network, offered
     * to the worker's other TLS configs, and tried first (one request) when they connect. A copy that
     * stops working is withdrawn and the saved config is used again.
     */
    fun fixBpbProfiles(panel: ManagedPanel) {
        runJob("Testing FIX BPB settings through the worker…") {
            val host = panel.host.ifBlank { android.net.Uri.parse(panel.url).host.orEmpty() }
            val owned = RayApplication.instance.serverRepository.getAllProfilesOnce()
                .filter { com.example.panels.BpbFix.belongsTo(it, host) }
            check(owned.isNotEmpty()) {
                "No configs from this BPB panel yet. Tap \"Add to Maximus VPN Profiles\" first, then FIX BPB."
            }
            val sample = owned.filter { com.example.panels.BpbFix.canApply(it) }
                .let { tls -> tls.firstOrNull { it.address.equals(host, ignoreCase = true) } ?: tls.firstOrNull() }
            check(sample != null) { "This BPB panel has no TLS configs, which are the ones FIX BPB tests." }
            val network = com.example.vpn.smart.NetworkKey.current(getApplication<android.app.Application>())
            val recovery = RayApplication.instance.bpbRecovery
            val status = withContext(Dispatchers.IO) {
                val plain = com.example.xray.RealDelayProbe.measure(sample, 8)
                if (plain is com.example.xray.RealDelayProbe.Outcome.NotRun) {
                    return@withContext "FIX BPB could not test (${plain.reason}). Disconnect the VPN and tap FIX BPB again; nothing was changed."
                }
                // Edge addresses validated on this network (EndpointScoringEngine) become endpoint alternatives.
                val endpoints = RayApplication.instance.endpointScores.validated(network)
                val candidates = recovery.generate(sample, com.example.vpn.diagnostics.FailureStage.TLS_HANDSHAKE_FAILED, network, endpoints,
                    RayApplication.instance.recoveryContext(network))
                val tested = recovery.test(candidates) { ps -> com.example.xray.RealDelayProbe.measure(ps, 8).map(::asRecoveryResult) }
                recordFragmentTrials(plain, tested, network)
                // Endpoint alternatives that were tried through the proxy refine their own scores.
                RayApplication.instance.endpointScores.record(tested.mapNotNull { c ->
                    val ip = c.endpoint ?: return@mapNotNull null
                    when (val t = c.test) {
                        is com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Passed ->
                            com.example.vpn.connectivity.EndpointScoringEngine.Measurement(ip, network, System.currentTimeMillis(), true, t.latencyMs)
                        is com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Failed ->
                            com.example.vpn.connectivity.EndpointScoringEngine.Measurement(ip, network, System.currentTimeMillis(), false, null)
                        else -> null
                    }
                })
                val fragments = RayApplication.instance.fragmentProfiles
                val winner = tested.firstOrNull {
                    it.test is com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Passed &&
                        // Fragmentation that does no better than the plain config here is not kept.
                        !(it.recoveryProfileKey in fragmentKeys &&
                            fragments.decide(it.recoveryProfileKey, network) == com.example.vpn.connectivity.FragmentProfileEngine.Decision.REVERT)
                }
                appendLog("[BPB] FIX BPB tested ${tested.size} derived settings: ${winner?.recoveryProfileKey ?: "none worked"}")
                when {
                    winner != null -> {
                        val shared = adoptRecovery(host, winner, network)
                        val ms = (winner.test as com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Passed).latencyMs
                        val reconnect = if (VpnController.connectionState.value.isTunnelUp) " Reconnect the VPN to use them." else ""
                        "FIX BPB found settings that work ($ms ms through the worker) and will use them for " +
                            "${shared + 1} config${if (shared == 0) "" else "s"} on this network. Your saved configs are unchanged.$reconnect"
                    }
                    plain is com.example.xray.RealDelayProbe.Outcome.Delay ->
                        "These BPB configs already work as they are (${plain.latencyMs} ms through the worker) and no " +
                            "FIX BPB setting did, so nothing was added."
                    else -> "No request got through this BPB worker, with or without FIX BPB: " +
                        "${(plain as com.example.xray.RealDelayProbe.Outcome.Failed).reason}. " +
                        "Check the worker's UUID and proxy IP in the BPB panel; configs were left unchanged."
                }
            }
            _state.value.copy(status = status)
        }
    }

    private val fragmentKeys: Set<String> = com.example.vpn.connectivity.FragmentProfileEngine.PROFILES.map { it.key }.toSet()

    /** The plain config's result and each fragmentation profile's, for the keep-or-revert comparison. */
    private fun recordFragmentTrials(
        plain: com.example.xray.RealDelayProbe.Outcome,
        tested: List<com.example.vpn.connectivity.DerivedRecoveryCandidate>,
        network: String
    ) {
        val engine = RayApplication.instance.fragmentProfiles
        val now = System.currentTimeMillis()
        fun trial(key: String, ok: Boolean, ms: Long?, reason: String?) = engine.record(
            com.example.vpn.connectivity.FragmentProfileEngine.Trial(key, network, now, handshakeOk = ok, internetOk = ok, latencyMs = ms,
                failureStage = reason?.let { com.example.vpn.diagnostics.FailureStage.fromText(it) })
        )
        when (plain) {
            is com.example.xray.RealDelayProbe.Outcome.Delay -> trial(com.example.vpn.connectivity.FragmentProfileEngine.PLAIN, true, plain.latencyMs, null)
            is com.example.xray.RealDelayProbe.Outcome.Failed -> trial(com.example.vpn.connectivity.FragmentProfileEngine.PLAIN, false, null, plain.reason)
            else -> Unit
        }
        tested.filter { it.recoveryProfileKey in fragmentKeys }.forEach { c ->
            when (val t = c.test) {
                is com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Passed -> trial(c.recoveryProfileKey, true, t.latencyMs, null)
                is com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Failed -> trial(c.recoveryProfileKey, false, null, t.reason)
                else -> Unit
            }
        }
    }

    private fun asRecoveryResult(o: com.example.xray.RealDelayProbe.Outcome) = when (o) {
        is com.example.xray.RealDelayProbe.Outcome.Delay -> com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Passed(o.latencyMs)
        is com.example.xray.RealDelayProbe.Outcome.Failed -> com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.Failed(o.reason)
        is com.example.xray.RealDelayProbe.Outcome.NotRun -> com.example.vpn.connectivity.DerivedRecoveryCandidate.TestResult.NotRun(o.reason)
    }

    /** True when FIX BPB found working settings for one of this worker's configs on the current network. */
    private suspend fun hasBpbFix(host: String): Boolean {
        val network = com.example.vpn.smart.NetworkKey.current(getApplication<android.app.Application>())
        return RayApplication.instance.serverRepository.getAllProfilesOnce()
            .any { com.example.panels.BpbFix.belongsTo(it, host) && RayApplication.instance.bpbRecovery.active(it, network) != null }
    }

    /** Offers [winner]'s settings to the worker's other TLS configs; returns how many got them. */
    private suspend fun adoptRecovery(host: String, winner: com.example.vpn.connectivity.DerivedRecoveryCandidate, network: String): Int {
        var count = 0
        RayApplication.instance.serverRepository.getAllProfilesOnce()
            .filter { com.example.panels.BpbFix.belongsTo(it, host) && com.example.panels.BpbFix.canApply(it) }
            .filter { it.effectiveFingerprint != winner.parentFingerprint }
            .forEach {
                RayApplication.instance.recoveryLedger.adopt(it.effectiveFingerprint, winner.recoveryProfileKey, network,
                    System.currentTimeMillis(), winner.expiresAt)
                count++
            }
        return count
    }

    /** Offers this worker's working FIX BPB settings to newly imported configs; returns how many got them. */
    private suspend fun applyBpbFix(host: String): Int {
        val network = com.example.vpn.smart.NetworkKey.current(getApplication<android.app.Application>())
        val winner = RayApplication.instance.serverRepository.getAllProfilesOnce()
            .filter { com.example.panels.BpbFix.belongsTo(it, host) }
            .firstNotNullOfOrNull { RayApplication.instance.bpbRecovery.active(it, network) } ?: return 0
        return adoptRecovery(host, winner, network)
    }

    private suspend fun describePing(profile: com.example.data.model.VlessProfile): String =
        when (val st = com.example.vpn.ServerTester.testServer(profile).status) {
            is com.example.data.model.ServerTestStatus.Available -> if (st.viaTcp) "TCP ${st.latencyMs} ms (handshake only)" else "Ping ${st.latencyMs} ms ✓"
            is com.example.data.model.ServerTestStatus.Slow -> if (st.viaTcp) "TCP ${st.latencyMs} ms (handshake only)" else "Ping ${st.latencyMs} ms (slow link)"
            is com.example.data.model.ServerTestStatus.Unavailable -> "Ping failed: ${st.reason}"
            is com.example.data.model.ServerTestStatus.InvalidConfig -> "Config check failed: ${st.error}"
            else -> ""
        }

    fun createQuickConfig(panel: ManagedPanel) {
        runJob("Creating a Reality configuration on ${panel.host}…") {
            val app = RayApplication.instance
            appendLog("[3X-UI] Creating VLESS Reality inbound on ${panel.host}")
            val result = provisioner.createQuickConfig(panel)
            appendLog("[3X-UI] Inbound created and verified in the panel")

            val profile = when (val parsed = com.example.vless.VlessParser.parse(result.configUri)) {
                is com.example.core.AppResult.Success -> parsed.data
                is com.example.core.AppResult.Error ->
                    error("3X-UI exported a link Maximus could not read: ${parsed.userFriendlyMessage}")
            }
            val (inserted, duplicates) = app.serverRepository.insertAllWithDeduplication(listOf(profile))
            val saved = inserted.firstOrNull() ?: duplicates.firstOrNull()?.let {
                app.serverRepository.getProfileByFingerprint(it.effectiveFingerprint)
            } ?: profile
            app.settingsRepository.setSelectedProfileId(saved.id)

            val ping = describePing(saved)
            appendLog("[3X-UI] $ping")
            val note = listOf(result.note, ping).filter { it.isNotBlank() }.joinToString(". ")
            _state.value.copy(
                panels = store.load(),
                status = "Configuration created and added to VPN profiles. $ping",
                generatedConfig = result.copy(note = note)
            )
        }
    }

    fun dismissGeneratedConfig() {
        _state.update { it.copy(generatedConfig = null) }
    }

    fun delete(panel: ManagedPanel) {
        store.delete(panel.id)
        _state.value = _state.value.copy(
            panels = store.load(),
            snapshots = _state.value.snapshots - panel.id,
            status = "Panel removed from this device."
        )
    }

    private fun resetLogs(first: String) {
        _state.update { it.copy(logs = listOf(first)) }
    }

    private fun appendLog(line: String) {
        _state.update { state ->
            state.copy(logs = (state.logs + com.example.core.SecretRedactor.redact(line).take(1000)).takeLast(14))
        }
    }

    private fun runJob(message: String, block: suspend () -> PanelManagerUiState) {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, status = message, error = "")
        job = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { block() }
                _state.value = next.copy(busy = false, error = "")
            } catch (t: CancellationException) {
                _state.update { it.copy(busy = false, scanPaused = false, installingServer = false) }
                throw t
            } catch (t: Exception) {
                _state.value = _state.value.copy(
                    busy = false,
                    scanPaused = false,
                    installingServer = false,
                    status = "",
                    error = com.example.core.SecretRedactor.redact(t.message ?: "Operation failed")
                )
                appendLog("[ERROR] ${t.message ?: "Operation failed"}")
            }
        }
    }
}

