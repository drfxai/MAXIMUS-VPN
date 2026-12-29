package com.example.ui.lab

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.RayApplication
import com.example.ai.agents.AiChat
import com.example.ai.agents.LabAgent
import com.example.ai.agents.ResearchAgent
import com.example.ai.gateway.AiException
import com.example.ai.gateway.AiGatewayHolder
import com.example.data.model.ConnectionStatus
import com.example.ui.ai.relative
import com.example.vpn.RayVpnService
import com.example.vpn.engine.registry.EngineState
import com.example.vpn.lab.EngineProbe
import com.example.vpn.lab.LabBrief
import com.example.vpn.engine.RuntimeCapabilities
import com.example.vpn.sidecar.ChainRunner
import com.example.vpn.sidecar.EngineChain
import com.example.vpn.share.LocalProxyService
import com.example.vpn.lab.research.GitHubReleaseSource
import com.example.vpn.lab.research.ResearchPipeline
import com.example.vpn.lab.research.ResearchStore
import com.example.vpn.smart.NetworkKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** Holds the LAB screen's state: the controller's snapshot plus the saved configs (names only) and research. */
class NetworkLabViewModel(app: Application) : AndroidViewModel(app) {
    private val lab = RayApplication.instance.lab
    private val revival = RayApplication.instance.configRevival
    private var revivalJob: Job? = null
    private var chainTest: Job? = null
    private val gateway = AiGatewayHolder.get(app)
    private val chat = AiChat { consumer, request -> gateway.chat(consumer, request) }
    private val research = run {
        val prefs = app.getSharedPreferences("lab_research", Application.MODE_PRIVATE)
        ResearchStore(load = { prefs.getString("v1", null) }, save = { prefs.edit().putString("v1", it).apply() })
    }
    private val pipeline = ResearchPipeline()
    private val local = MutableStateFlow(NetworkLabUiState())
    private val _state = MutableStateFlow(NetworkLabUiState())
    val state: StateFlow<NetworkLabUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            combine(lab.state, local, RayVpnService.vpnState, LocalProxyService.state) { snap, l, vpn, proxy ->
                val vpnOn = vpn.status != ConnectionStatus.DISCONNECTED
                if (vpnOn || proxy.running || proxy.starting) chainTest?.cancel()
                l.copy(snapshot = snap, vpnOn = vpnOn, aiReady = gateway.isConfigured())
            }.collect { _state.value = it }
        }
        loadConfigs()
        loadResearch()
        val split = app.getSharedPreferences("network_experiments", Application.MODE_PRIVATE).getBoolean("warp_split_tls", false)
        local.update { it.copy(transportTools = it.transportTools.copy(warpSplit = split)) }
    }

    private fun loadConfigs() = viewModelScope.launch {
        val configs = withContext(Dispatchers.IO) { runCatching { RayApplication.instance.serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList()) }
        val eligible = runCatching { revival.eligibleCount(configs) }.getOrDefault(0)
        val detected = com.example.vpn.connectivity.NetworkFirewalls.detect(NetworkKey.current(getApplication<Application>()))
        // The same engine states diagnostics and the report read: bundled, configured, and what ran here.
        val network = runCatching { com.example.vpn.smart.NetworkIdentity.current(getApplication<Application>()) }.getOrDefault("other")
        val engines = runCatching { com.example.vpn.engine.registry.EngineRegistry.statuses(network) }.getOrDefault(emptyList())
        val unavailable = setOf(EngineState.UNSUPPORTED, EngineState.NOT_BUNDLED, EngineState.NOT_CONFIGURED)
        val chainEngines = engines.filter { it.engineId in EngineChain.CHAINABLE && it.state !in unavailable }
            .mapTo(mutableSetOf()) { it.engineId }
        val options = configs.map { p ->
            LabConfigOption(p.id, p.name.ifBlank { "Config" }, listOf(p.protocolType.displayName, p.transport.uppercase().ifBlank { null }, p.security.uppercase().ifBlank { null })
                .filterNotNull().filter { it != "NONE" }.joinToString(" · "),
                supportsDomainFronting = com.example.vpn.experimental.FrontedTunnel.canUseBase(p),
                supportsSavedNodeChain = EngineChain.canUseSavedNode(p))
        }
        local.update { it.copy(revival = it.revival.copy(eligible = eligible, detected = detected), configs = options,
            chain = it.chain.copy(readyEngines = chainEngines, availabilityLoaded = true)) }
    }

    private var endpointJob: Job? = null
    private var cleanIpJob: Job? = null

    /** Build 181 Phase 5: Smart SNI and ECH status for the current network (LAB → Transport tools). */
    fun refreshSmartStatus() = viewModelScope.launch {
        val (sni, ech, personal) = withContext(Dispatchers.IO) {
            val net = com.example.vpn.connections.BuiltinMethodMemory.network()
            Triple(runCatching { com.example.vpn.smartsni.SmartSni.status(net) }.getOrDefault(""),
                runCatching { com.example.vpn.smartsni.SmartEch.status(net) }.getOrDefault(""),
                runCatching { com.example.vpn.smartsni.PersonalEch.status(net) }.getOrDefault(""))
        }
        local.update { it.copy(transportTools = it.transportTools.copy(smartSni = sni, echStatus = ech, personalEch = personal)) }
    }

    /** "Scan clean IPs": Smart SNI probe when nothing is known here, the bounded clean-IP scan, and the ECH key. */
    fun scanCleanIps() {
        if (cleanIpJob?.isActive == true || _state.value.vpnOn) return
        cleanIpJob = viewModelScope.launch {
            local.update { it.copy(transportTools = it.transportTools.copy(cleanIpScanning = true, cleanIpError = "")) }
            try {
                val report = withContext(Dispatchers.IO) {
                    val app = getApplication<Application>()
                    val net = com.example.vpn.smart.NetworkIdentity.current(app)
                    val log: (String) -> Unit = { com.example.xray.XrayLogManager.i("CLEANIP", it) }
                    if (com.example.vpn.smartsni.SmartSniSettings.smartSni && com.example.vpn.smartsni.SmartSni.ranked(net).isEmpty())
                        com.example.vpn.smartsni.SmartSni.probe(net, edges = com.example.vpn.cleanip.CdnRanges.sample(com.example.vpn.cleanip.Cdn.CLOUDFLARE, 3), log = log)
                    val r = com.example.vpn.cleanip.SmartIpScan.scan(net, com.example.vpn.smartsni.SmartSni.pick(net), log = log)
                    if (com.example.vpn.smartsni.SmartSniSettings.smartEch) com.example.vpn.smartsni.SmartEch.refresh(net, log = log)
                    check(net == com.example.vpn.smart.NetworkIdentity.current(app) && !_state.value.vpnOn) {
                        "Network changed; results discarded. Run again on the new network."
                    }
                    r
                }
                local.update { it.copy(transportTools = it.transportTools.copy(cleanIpScan = report)) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { local.update { it.copy(transportTools = it.transportTools.copy(cleanIpError = e.message ?: "Scan failed")) } }
            finally {
                local.update { it.copy(transportTools = it.transportTools.copy(cleanIpScanning = false)) }
                refreshSmartStatus()
            }
        }
    }

    fun scanEndpoints(raw: String) {
        if (endpointJob?.isActive == true || _state.value.vpnOn) return
        endpointJob = viewModelScope.launch {
            local.update { it.copy(transportTools = it.transportTools.copy(running = true, results = emptyList(), message = "Measuring TCP reachability")) }
            try {
                val app = getApplication<Application>()
                val targets = com.example.vpn.experimental.ReachabilityScanner.targets(raw)
                val cm = requireNotNull(app.getSystemService(android.net.ConnectivityManager::class.java)) { "Connectivity service unavailable" }
                val network = cm.activeNetwork?.takeIf { n -> cm.getNetworkCapabilities(n)?.let { caps ->
                    caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)
                } == true } ?: error("No physical network")
                val key = com.example.vpn.smart.NetworkIdentity.current(app)
                val results = com.example.vpn.experimental.ReachabilityScanner.scan(targets, key) { network.socketFactory.createSocket() }
                check(key == com.example.vpn.smart.NetworkIdentity.current(app) && cm.activeNetwork == network && !_state.value.vpnOn) {
                    "Network changed; results discarded. Run again on the new network."
                }
                local.update { it.copy(transportTools = it.transportTools.copy(results = results, message = "TCP measurements only; tunnel traffic not tested")) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { local.update { it.copy(transportTools = it.transportTools.copy(message = e.message ?: "Scan failed")) } }
            finally { local.update { it.copy(transportTools = it.transportTools.copy(running = false)) } }
        }
    }

    fun stopEndpoints() { endpointJob?.cancel() }

    fun setWarpSplit(enabled: Boolean) {
        getApplication<Application>().getSharedPreferences("network_experiments", Application.MODE_PRIVATE)
            .edit().putBoolean("warp_split_tls", enabled).apply()
        local.update { it.copy(transportTools = it.transportTools.copy(warpSplit = enabled)) }
    }

    fun saveFronted(id: String, endpoint: String, sni: String, host: String, splitHello: Boolean, decoy: String, fakeTtl: Int) {
        if (local.value.transportTools.running || _state.value.vpnOn) return
        local.update { it.copy(transportTools = it.transportTools.copy(running = true, message = "Testing the fronted profile through native Xray")) }
        viewModelScope.launch {
            try {
                val (clone, evidence) = withContext(Dispatchers.IO) {
                    val networkBefore = NetworkKey.current(getApplication<Application>())
                    val repository = RayApplication.instance.serverRepository
                    val base = repository.getAllProfilesOnce().firstOrNull { it.id == id } ?: error("Choose a base profile")
                    val front = com.example.vpn.experimental.FrontedTunnel.build(base, endpoint, sni, host, splitHello)
                    val p = if (decoy.isBlank()) front else com.example.vpn.sidecar.ByedpiSidecar.enable(front, decoy, fakeTtl)
                    val result = if (decoy.isBlank()) com.example.xray.RealDelayProbe.measure(p, 8) else {
                        val probe = com.example.vpn.lab.EngineProbe.testProfile(getApplication<Application>(), p, 8, requests = 2)
                        if (probe.stage.carriesTraffic && probe.latencyMs != null) com.example.xray.RealDelayProbe.Outcome.Delay(probe.latencyMs)
                        else com.example.xray.RealDelayProbe.Outcome.NotRun(probe.failure ?: "Native fake-SNI path did not pass")
                    }
                    check(networkBefore == NetworkKey.current(getApplication<Application>()) && !_state.value.vpnOn) {
                        "Network changed during testing; retry on the current network"
                    }
                    // Only an actual proxied request can populate the tested timestamp.
                    val saved = if (result is com.example.xray.RealDelayProbe.Outcome.Delay)
                        p.copy(lastLatencyMs = result.latencyMs, lastTestedTimestamp = System.currentTimeMillis()) else p
                    repository.insert(saved)
                    saved to result
                }
                loadConfigs()
                val message = when (evidence) {
                    is com.example.xray.RealDelayProbe.Outcome.Delay -> "Saved ${clone.name}: proxy traffic verified (${evidence.latencyMs} ms)"
                    is com.example.xray.RealDelayProbe.Outcome.Failed -> "Saved unverified: ${evidence.reason}"
                    is com.example.xray.RealDelayProbe.Outcome.NotRun -> "Saved unverified: ${evidence.reason}"
                }
                local.update { it.copy(transportTools = it.transportTools.copy(message = message)) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { local.update { it.copy(transportTools = it.transportTools.copy(message = e.message ?: "Could not save profile")) } }
            finally { local.update { it.copy(transportTools = it.transportTools.copy(running = false)) } }
        }
    }

    private fun loadResearch() {
        local.value = local.value.copy(research = research.all().map { r ->
            LabResearchItem(r.id, r.title, r.state.title, r.source, listOf(r.summary, r.compatibility).filter { it.isNotBlank() }.joinToString(" "), r.createdAt)
        })
    }

    fun open(section: LabSection?) {
        if (section != LabSection.CHAIN) chainTest?.cancel()
        if (section == LabSection.TRANSPORT_TOOLS) refreshSmartStatus()
        local.update { it.copy(section = section) }
        if (section == LabSection.CHAIN) loadConfigs()
    }

    /** Revives the dead Cloudflare configs (VPN off); results stay on the Revive page. */
    fun revive() {
        if (revivalJob?.isActive == true) return
        revivalJob = viewModelScope.launch {
            local.update { it.copy(revival = it.revival.copy(running = true, done = 0, total = 0, current = "Starting")) }
            val chosen = local.value.revival.chosen
            val report = withContext(Dispatchers.IO) {
                val profiles = runCatching { RayApplication.instance.serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
                val network = NetworkKey.current(getApplication<Application>())
                revival.run(profiles, network, cancelled = { !isActive }, firewall = chosen) { p ->
                    local.update { it.copy(revival = it.revival.copy(done = p.done, total = p.total, current = p.current ?: it.revival.current)) }
                }
            }
            local.update { it.copy(revival = it.revival.copy(running = false, current = null, results = report.results, ranAt = System.currentTimeMillis(),
                echResolvers = report.echResolvers, cleanIps = report.cleanIps, scannedForIps = report.scannedForIps,
                detected = if (chosen == null) report.firewall else it.revival.detected)) }
        }.also { job ->
            job.invokeOnCompletion { local.update { it.copy(revival = it.revival.copy(running = false, current = null)) } }
        }
    }

    fun stopRevive() { revivalJob?.cancel() }

    private var servicesJob: Job? = null
    private val serviceHttp by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true)
            .build()
    }

    /** Opens each service's front page from the app (through the VPN when it is on) and judges the answer. */
    fun checkServices() {
        if (servicesJob?.isActive == true) return
        val throughVpn = _state.value.vpnOn
        servicesJob = viewModelScope.launch {
            local.update { it.copy(services = it.services.copy(running = true, partial = emptyList())) }
            val report = withContext(Dispatchers.IO) {
                com.example.vpn.lab.ServiceCheck.run(fetch = { url ->
                    val start = System.nanoTime()
                    serviceHttp.newCall(okhttp3.Request.Builder().url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36")
                        .header("Accept-Language", "en-US,en;q=0.9").build()).execute().use { r ->
                        com.example.vpn.lab.ServiceCheck.Response(r.code, r.request.url.toString(), r.peekBody(65_536).string(),
                            (System.nanoTime() - start) / 1_000_000)
                    }
                }, throughVpn = throughVpn, cancelled = { !isActive }) { res ->
                    local.update { it.copy(services = it.services.copy(partial = it.services.partial + res)) }
                }
            }
            local.update { it.copy(services = ServicesUi(report = report)) }
        }.also { job -> job.invokeOnCompletion { local.update { it.copy(services = it.services.copy(running = false)) } } }
    }

    fun stopServices() { servicesJob?.cancel() }

    private var shadowJob: Job? = null

    /** Runs one ShadowLink discovery pass (reuses the service HTTP client) and keeps the report on the ShadowLink page. */
    fun runShadowLink() {
        if (shadowJob?.isActive == true) return
        val throughVpn = _state.value.vpnOn
        shadowJob = viewModelScope.launch {
            local.update { it.copy(shadowLink = it.shadowLink.copy(running = true)) }
            val report = withContext(Dispatchers.IO) {
                val networkKey = NetworkKey.current(getApplication<Application>())
                val prior = runCatching {
                    val prefs = getApplication<Application>().getSharedPreferences("network_memory", Application.MODE_PRIVATE)
                    com.example.vpn.smart.NetworkMemory(load = { prefs.getString("v1", null) }, save = {}).workingKinds(networkKey)
                }.getOrDefault(emptyList())
                com.example.vpn.shadowlink.ShadowLink.discover(
                    context = getApplication(),
                    fetch = { url ->
                        val start = System.nanoTime()
                        serviceHttp.newCall(okhttp3.Request.Builder().url(url)
                            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0 Mobile Safari/537.36")
                            .header("Accept-Language", "en-US,en;q=0.9").build()).execute().use { r ->
                            com.example.vpn.lab.ServiceCheck.Response(r.code, r.request.url.toString(), r.peekBody(65_536).string(),
                                (System.nanoTime() - start) / 1_000_000)
                        }
                    },
                    throughVpn = throughVpn,
                    priorWorkingKinds = prior,
                    cancelled = { !isActive }
                )
            }
            val plan = withContext(Dispatchers.IO) { runCatching { planConfigs(report) }.getOrDefault(emptyList()) }
            local.update { it.copy(shadowLink = ShadowLinkUi(report = report, plan = plan)) }
        }.also { job -> job.invokeOnCompletion { local.update { it.copy(shadowLink = it.shadowLink.copy(running = false)) } } }
    }

    /** Ranks the user's saved configs for this network using ShadowLink's recommended transport order. */
    private suspend fun planConfigs(report: com.example.vpn.shadowlink.ShadowLinkReport): List<com.example.vpn.coordinator.EngineCoordinator.PlannedConfig> {
        val profiles = runCatching { RayApplication.instance.serverRepository.getAllProfilesOnce() }.getOrDefault(emptyList())
        if (profiles.isEmpty()) return emptyList()
        val candidates = profiles.map { p ->
            com.example.vpn.coordinator.EngineCoordinator.Candidate(
                id = p.id,
                label = p.name.ifBlank { "Config" },
                transport = com.example.vpn.connectivity.TransportCapabilityEngine.transportOf(p),
                engineId = com.example.vpn.sidecar.Sidecars.forProfile(p)?.id ?: "xray"
            )
        }
        val recommended = report.recommendedTransports.map { it.transport }
        return com.example.vpn.coordinator.EngineCoordinator.plan(recommended, candidates).ordered.take(5)
    }

    fun stopShadowLink() { shadowJob?.cancel() }

    fun savePsiphonSettings(raw: String) {
        viewModelScope.launch {
            val error = com.example.vpn.sidecar.PsiphonSidecar.validateNetworkSettings(raw)
            if (error != null) { lab.showMessage(error); return@launch }
            withContext(Dispatchers.IO) {
                com.example.data.security.SecureStorage(getApplication<Application>())
                    .encryptAndSave("psiphon_network_settings_v1", raw.trim())
            }
            loadConfigs()
            lab.showMessage("Psiphon settings saved securely. They apply on the next connection.")
        }
    }

    fun chainHops(hops: List<String>) = editChain { it.copy(hopIds = hops) }

    fun chainRegion(code: String) = editChain { it.copy(region = code) }

    private fun editChain(edit: (ChainUi) -> ChainUi) = local.update {
        if (it.chain.busy) it else it.copy(chain = edit(it.chain).copy(savedName = null, testPassed = null, testMessage = null))
    }

    private fun chainProfile(ui: ChainUi, configs: List<LabConfigOption>): com.example.data.model.VlessProfile {
        ui.problem(configs)?.let { error(it) }
        val chain = ui.engineChain()
        val names = configs.associate { it.id to it.name }
        val profile = ChainRunner.profile(chain, names, EngineChain::titleOf).copy(
            name = chain.hops.asReversed().joinToString("  →  ") { names[it.profileId] ?: EngineChain.titleOf(it.engineId) }
        )
        RuntimeCapabilities.unsupportedReason(profile)?.let { error(it) }
        return profile
    }

    fun testChain() {
        val app = getApplication<Application>()
        val draft = local.value
        if (draft.chain.busy || RayVpnService.vpnState.value.status != ConnectionStatus.DISCONNECTED) return
        if (LocalProxyService.state.value.let { it.running || it.starting }) {
            lab.showMessage("Stop the local proxy before testing this chain.")
            return
        }
        val snap = lab.state.value
        if (snap.running != null || snap.analysisRunning) {
            lab.showMessage("Finish the active LAB test before testing this chain.")
            return
        }
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return
        val network = manager.activeNetwork
        val capabilities = network?.let { manager.getNetworkCapabilities(it) }
        if (capabilities == null || capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            lab.showMessage("A physical connection without an active VPN is required to test the chain.")
            return
        }
        local.update { it.copy(chain = it.chain.copy(testing = true, testPassed = null, testMessage = null)) }
        chainTest = viewModelScope.launch {
            try {
                val result = runInterruptible(Dispatchers.IO) {
                    val profile = chainProfile(draft.chain, draft.configs)
                    val mode = RayApplication.instance.settingsRepository.getSettings().operationalMode
                    EngineProbe.testProfile(app, profile, timeoutSec = 12, requests = 2, mode = mode)
                }
                if (manager.activeNetwork != network) {
                    local.update { it.copy(chain = it.chain.copy(testMessage = "The connection changed. Run the test again.")) }
                    return@launch
                }
                val passed = result.stage.carriesTraffic && result.outcomes.size >= 2 && result.outcomes.all { it }
                val status = when {
                    passed -> "Traffic verified through the whole chain" + (result.latencyMs?.let { " · $it ms" } ?: "")
                    result.stage.carriesTraffic -> "One request passed, but the chain was not stable."
                    else -> result.failure?.let { "Traffic unverified. $it" } ?: "Traffic did not reach the internet through this chain."
                }
                local.update { it.copy(chain = it.chain.copy(testPassed = passed, testMessage = status)) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                local.update { it.copy(chain = it.chain.copy(testPassed = false, testMessage = "Could not start the chain.")) }
            } finally {
                local.update { it.copy(chain = it.chain.copy(testing = false)) }
            }
        }
    }

    fun cancelChainTest() {
        if (chainTest?.isActive != true) return
        chainTest?.cancel()
        local.update { it.copy(chain = it.chain.copy(testMessage = "Chain test cancelled.")) }
    }

    /** Saves the chain as a node without starting or switching the active VPN. */
    fun saveChain() {
        val draft = local.value
        if (draft.chain.busy) return
        local.update { it.copy(chain = it.chain.copy(saving = true)) }
        viewModelScope.launch {
            try {
                val profile = withContext(Dispatchers.IO) {
                    val profile = chainProfile(draft.chain, draft.configs)
                    val repository = RayApplication.instance.serverRepository
                    repository.getProfileByFingerprint(profile.canonicalFingerprint)
                        ?: profile.copy(id = "chain-${profile.canonicalFingerprint}").also { repository.insert(it) }
                }
                local.update { it.copy(chain = it.chain.copy(savedName = profile.name)) }
                lab.showMessage("Saved the chain “${profile.name}” to Nodes.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                lab.showMessage("Could not save the connection chain.")
            } finally {
                local.update { it.copy(chain = it.chain.copy(saving = false)) }
            }
        }
    }

    fun chooseFirewall(f: com.example.vpn.connectivity.NetworkFirewalls.Firewall?) = local.update { it.copy(revival = it.revival.copy(chosen = f)) }
    fun pick(show: Boolean) { local.value = local.value.copy(picking = show); if (show) loadConfigs() }
    fun run(profileId: String) { pick(false); open(LabSection.LIVE); lab.experiment(profileId, userStarted = true) }
    fun fullAnalysis() {
        open(LabSection.LIVE)
        // Optional AI checkpoint inside the loop; without a configured provider the LAB runs exactly the same.
        lab.familyAdvisor = if (gateway.isConfigured()) { brief, families -> LabAgent(chat).rankFamilies(brief, families) } else null
        lab.fullAnalysis()
    }
    fun refreshNetwork() = viewModelScope.launch { lab.refreshNetwork(userStarted = true) }

    /**
     * USE RECOMMENDED: selects the saved config the LAB measured best, as if the user picked it on the
     * Servers screen. Nothing is changed in the config, and nothing connects until the user taps Connect.
     */
    fun useRecommended(profileId: String, name: String) {
        RayApplication.instance.settingsRepository.setSelectedProfileId(profileId)
        lab.showMessage("Selected $name. Connect to use it; the config itself is unchanged.")
    }

    /** Advisory only: the answer becomes an unverified discovery and a list of changes the user may choose to test. */
    fun askAgent() {
        if (local.value.advising) return
        local.value = local.value.copy(advising = true)
        viewModelScope.launch {
            try {
                val advice = LabAgent(chat).advise(LabBrief.of(lab.state.value))
                lab.recordAdvice(advice.explanation, advice.patterns, advice.confidence, advice.model)
                local.value = local.value.copy(suggestions = advice.suggestions.map { LabSuggestionUi(it.field, it.value, it.why) })
            } catch (e: AiException) {
                local.value = local.value.copy(suggestions = emptyList())
                lab.showMessage("LAB Agent could not answer: ${e.error.userMessage()} The LAB itself is unaffected.")
            } finally {
                local.value = local.value.copy(advising = false)
            }
        }
    }

    /** Tests a suggestion on the config of the latest experiment on this network, if there is one. */
    fun testSuggestion(s: LabSuggestionUi) {
        val snap = lab.state.value
        val parent = snap.experiments.firstOrNull { it.contextKey == snap.network?.contextKey }?.parentProfileId ?: return
        open(LabSection.LIVE)
        lab.testSuggestion(parent, s.field, s.value)
    }

    /** Reads release notes from allowlisted sources; with AI set up, the notes are also summarized (labelled as such). */
    fun refreshResearch() = viewModelScope.launch {
        val now = System.currentTimeMillis()
        val found = withContext(Dispatchers.IO) {
            GitHubReleaseSource.ALLOWED.filter { it == "XTLS/Xray-core" }.flatMap { repo ->
                runCatching { pipeline.candidates(repo, GitHubReleaseSource(repo).releases(), now) }.getOrDefault(emptyList())
            }
        }
        val added = research.merge(found, now)
        research.all().forEach { research.update(pipeline.review(it, now)) }
        if (gateway.isConfigured()) {
            added.take(2).forEach { c ->
                runCatching { ResearchAgent(chat).summarize(c.title, c.summary) }.getOrNull()?.let { s ->
                    research.update(c.copy(summary = s.summary, summaryBy = "AI summary"))
                }
            }
        }
        loadResearch()
    }
}

@Composable
fun NetworkLabScreen(onNavigateBack: () -> Unit, viewModel: NetworkLabViewModel = viewModel(),
    onBuiltinConnection: (Boolean) -> Unit = {}, initialSection: LabSection? = null) {
    val state by viewModel.state.collectAsState()
    val lab = RayApplication.instance.lab
    val context = androidx.compose.ui.platform.LocalContext.current
    val secretChatOnHome by com.example.vpn.lab.LabFlags.secretChatOnHome(context).collectAsState()
    val closeSection: () -> Unit = {
        viewModel.open(null)
        if (initialSection != null) onNavigateBack()
    }
    BackHandler(enabled = state.section != null || state.picking || initialSection != null) {
        if (state.picking) viewModel.pick(false) else closeSection()
    }
    LaunchedEffect(initialSection) {
        if (initialSection != null) viewModel.open(initialSection)
        viewModel.refreshNetwork()
    }
    NetworkLabContent(
        state = (if (initialSection == null) state else state.copy(section = initialSection)).copy(secretChatOnHome = secretChatOnHome),
        actions = remember(viewModel, onBuiltinConnection, initialSection, onNavigateBack, context) {
            NetworkLabActions(
                onOpen = { if (it == null) closeSection() else viewModel.open(it) }, onPick = viewModel::pick, onRun = viewModel::run, onFullAnalysis = viewModel::fullAnalysis, onCancel = lab::cancel,
                onAutomation = lab::setAutomation, onRefreshNetwork = { viewModel.refreshNetwork() }, onRetest = { viewModel.open(LabSection.LIVE); lab.retest(it) },
                onDisable = lab::setDisabled, onRetire = lab::retire, onDismissMessage = lab::dismissMessage,
                onResearchRefresh = { viewModel.refreshResearch() }, onAskAgent = viewModel::askAgent, onTestSuggestion = viewModel::testSuggestion,
                onUseRecommended = viewModel::useRecommended, onRevive = viewModel::revive, onStopRevive = viewModel::stopRevive,
                onFirewall = viewModel::chooseFirewall, onCheckServices = viewModel::checkServices, onStopServices = viewModel::stopServices,
                onRunShadowLink = viewModel::runShadowLink, onStopShadowLink = viewModel::stopShadowLink,
                onScanEndpoints = viewModel::scanEndpoints, onStopEndpoints = viewModel::stopEndpoints, onScanCleanIps = viewModel::scanCleanIps,
                onSaveFronted = viewModel::saveFronted, onWarpSplit = viewModel::setWarpSplit,
                onChainHops = viewModel::chainHops, onTestChain = viewModel::testChain, onCancelChainTest = viewModel::cancelChainTest, onChainRegion = viewModel::chainRegion, onSaveChain = viewModel::saveChain, onPsiphonSettings = viewModel::savePsiphonSettings,
                onBuiltinConnection = onBuiltinConnection,
                onSecretChatOnHome = { com.example.vpn.lab.LabFlags.setSecretChatOnHome(context, it) }
            )
        },
        relativeTime = ::relative
    )
}
