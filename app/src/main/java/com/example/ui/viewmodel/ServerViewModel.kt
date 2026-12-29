package com.example.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.RayApplication
import com.example.core.AppResult
import com.example.data.model.ServerTestResult
import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.data.repository.ServerRepository
import com.example.data.repository.SettingsRepository
import com.example.panels.InboundGenerationResult
import com.example.panels.ManagedPanel
import com.example.panels.PanelStore
import com.example.panels.PanelType
import com.example.panels.ThreeXUiConfigGenerator
import com.example.panels.ThreeXUiProtocol
import com.example.panels.ThreeXUiSecurity
import com.example.vless.BatchParseResult
import com.example.vless.VlessParser
import com.example.vless.VlessValidator
import com.example.vpn.ServerTester
import com.example.vpn.engine.UniversalImportEngine
import com.example.xray.XrayLogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.map

enum class ServerSortOption {
    DEFAULT,
    /** Working on this network first, then slow, untested, dead and unresolved (ServerHealthBook.bestHere). */
    BEST_HERE,
    SCORE,
    LATENCY,
    DOWNLOAD_SPEED,
    STABILITY,
    NAME
}

class ServerViewModel(
    private val repository: ServerRepository = RayApplication.instance.serverRepository,
    private val settingsRepository: SettingsRepository = RayApplication.instance.settingsRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _onlyFavorites = MutableStateFlow(false)
    val onlyFavorites: StateFlow<Boolean> = _onlyFavorites.asStateFlow()

    private val _sortOption = MutableStateFlow(ServerSortOption.DEFAULT)
    val sortOption: StateFlow<ServerSortOption> = _sortOption.asStateFlow()

    private val _isTestingAll = MutableStateFlow(false)
    val isTestingAll: StateFlow<Boolean> = _isTestingAll.asStateFlow()

    private val _serverTestingStates = MutableStateFlow<Map<String, ServerTestStatus>>(emptyMap())
    val serverTestingStates: StateFlow<Map<String, ServerTestStatus>> = _serverTestingStates.asStateFlow()

    private val panelStore = PanelStore(RayApplication.instance)
    private val threeXUiGenerator = ThreeXUiConfigGenerator()

    private val _managedPanels = MutableStateFlow<List<ManagedPanel>>(emptyList())
    val managedPanels: StateFlow<List<ManagedPanel>> = _managedPanels.asStateFlow()

    private val _selected3xuiPanel = MutableStateFlow<ManagedPanel?>(null)
    val selected3xuiPanel: StateFlow<ManagedPanel?> = _selected3xuiPanel.asStateFlow()

    private val _isGenerating3xuiConfig = MutableStateFlow(false)
    val isGenerating3xuiConfig: StateFlow<Boolean> = _isGenerating3xuiConfig.asStateFlow()

    private val _lastGenerated3xuiResult = MutableStateFlow<InboundGenerationResult?>(null)
    val lastGenerated3xuiResult: StateFlow<InboundGenerationResult?> = _lastGenerated3xuiResult.asStateFlow()

    private val _showGeneratedDialog = MutableStateFlow(false)
    val showGeneratedDialog: StateFlow<Boolean> = _showGeneratedDialog.asStateFlow()

    private val healthPrefs by lazy { RayApplication.instance.getSharedPreferences("server_health", android.content.Context.MODE_PRIVATE) }
    private val healthBook by lazy {
        com.example.vpn.health.ServerHealthBook({ healthPrefs.getString("v", null) }, { healthPrefs.edit().putString("v", it).apply() })
    }
    private fun healthNetwork(): String = runCatching { com.example.vpn.smart.NetworkKey.current(RayApplication.instance) }.getOrDefault("unknown")

    private val _networkHealth = MutableStateFlow<Map<String, com.example.vpn.health.ServerHealthBook.Entry>>(emptyMap())
    /** What the last test of each server found on the current network (working, slow, dead, unresolved). */
    val networkHealth: StateFlow<Map<String, com.example.vpn.health.ServerHealthBook.Entry>> = _networkHealth.asStateFlow()

    /** TCP ping times of this session (never stored), used by the latency sort after real latencies. */
    private val sessionTcpLock = Any()
    private val sessionTcp = mutableMapOf<String, Long>()
    private val _sessionTcpMs = MutableStateFlow<Map<String, Long>>(emptyMap())

    private val _groupBySubscription = MutableStateFlow(false)
    val groupBySubscription: StateFlow<Boolean> = _groupBySubscription.asStateFlow()
    fun toggleGroupBySubscription() { _groupBySubscription.value = !_groupBySubscription.value }

    /** Subscription address -> its name, for the group headers. */
    val subscriptionNames: StateFlow<Map<String, String>> = runCatching { RayApplication.instance.subscriptionRepository.allSubscriptions }
        .getOrNull()?.map { subs -> subs.associate { it.url to it.name } }
        ?.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())
        ?: MutableStateFlow(emptyMap<String, String>()).asStateFlow()

    /** Re-reads the current network's results (after a network change or a test). */
    fun refreshNetworkHealth() {
        viewModelScope.launch(Dispatchers.IO) { _networkHealth.value = runCatching { healthBook.forNetwork(healthNetwork()) }.getOrDefault(emptyMap()) }
    }

    init {
        refreshPanels()
        refreshNetworkHealth()
    }

    fun refreshPanels() {
        val loaded = panelStore.load()
        _managedPanels.value = loaded
        val xuiPanels = loaded.filter { it.type == PanelType.XUI && it.host.isNotBlank() && (it.password.isNotBlank() || it.apiToken.isNotBlank()) }
        if (_selected3xuiPanel.value == null || !xuiPanels.any { it.id == _selected3xuiPanel.value?.id }) {
            _selected3xuiPanel.value = xuiPanels.firstOrNull()
        }
    }

    fun setSelected3xuiPanel(panel: ManagedPanel?) {
        _selected3xuiPanel.value = panel
    }

    fun dismissGeneratedDialog() {
        _showGeneratedDialog.value = false
    }

    private val _generation3xuiError = MutableStateFlow("")
    val generation3xuiError: StateFlow<String> = _generation3xuiError.asStateFlow()

    fun dismissGeneration3xuiError() {
        _generation3xuiError.value = ""
    }

    private fun usable3xuiPanel(panel: ManagedPanel?): ManagedPanel? =
        (panel ?: _managedPanels.value.firstOrNull {
            it.type == PanelType.XUI && it.host.isNotBlank() && (it.password.isNotBlank() || it.apiToken.isNotBlank())
        })?.takeIf { it.host.isNotBlank() && (it.password.isNotBlank() || it.apiToken.isNotBlank()) }

    /**
     * Runs one generation on the real panel, imports exactly the verified link, then pings the new
     * endpoint from this device and reports the outcome in the result dialog.
     */
    private fun runGeneration(
        panel: ManagedPanel?,
        label: String,
        onComplete: (InboundGenerationResult) -> Unit,
        generate: (ManagedPanel) -> InboundGenerationResult
    ) {
        if (_isGenerating3xuiConfig.value) return
        val target = usable3xuiPanel(panel)
        if (target == null) {
            val msg = "Install a 3X-UI panel first (Panels → Servers), then create configurations."
            XrayLogManager.w("3X-UI", "Aborted config generation: $msg")
            _generation3xuiError.value = msg
            return
        }
        _generation3xuiError.value = ""
        _isGenerating3xuiConfig.value = true
        viewModelScope.launch {
            try {
                XrayLogManager.i("3X-UI", "Creating $label on ${target.host}...")
                val result = withContext(Dispatchers.IO) { generate(target) }
                // Import exactly the link that the panel/runtime serves. Hysteria2 and WireGuard
                // profiles were already parsed from their links by the generator.
                val canonicalProfile = if (!result.clientUri.startsWith("vless://")) result.profile
                else when (val parsed = VlessParser.parse(result.clientUri)) {
                    is AppResult.Success -> parsed.data
                    is AppResult.Error -> error(
                        "3X-UI exported a client link Maximus could not parse: ${parsed.userFriendlyMessage}"
                    )
                }
                repository.insert(canonicalProfile)
                settingsRepository.setSelectedProfileId(canonicalProfile.id)

                val ping = when (val st = ServerTester.testServer(canonicalProfile).status) {
                    is ServerTestStatus.Available -> if (st.viaTcp) "TCP ${st.latencyMs} ms (handshake only)" else "Ping ${st.latencyMs} ms ✓"
                    is ServerTestStatus.Slow -> if (st.viaTcp) "TCP ${st.latencyMs} ms (handshake only)" else "Ping ${st.latencyMs} ms (slow link)"
                    is ServerTestStatus.Unavailable -> "Ping failed: ${st.reason}"
                    is ServerTestStatus.InvalidConfig -> "Config check failed: ${st.error}"
                    else -> ""
                }
                val finalResult = result.copy(
                    profile = canonicalProfile,
                    statusMessage = listOf(result.statusMessage, ping).filter { it.isNotBlank() }.joinToString(". ")
                )
                _lastGenerated3xuiResult.value = finalResult
                _showGeneratedDialog.value = true
                XrayLogManager.i("3X-UI", "Created '${canonicalProfile.name}' and added it to Maximus VPN. $ping")
                onComplete(finalResult)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Configuration could not be created"
                XrayLogManager.e("3X-UI", "Failed to create $label: $msg", e)
                _generation3xuiError.value = msg
            } finally {
                _isGenerating3xuiConfig.value = false
            }
        }
    }

    /** One tap: VLESS + Reality + Vision on a free port (443 when available). */
    fun quickRecommendedConfig(
        panel: ManagedPanel? = _selected3xuiPanel.value,
        onComplete: (InboundGenerationResult) -> Unit = {}
    ) = runGeneration(panel, "a Reality configuration", onComplete) { target ->
        threeXUiGenerator.generateRecommended(target)
    }

    fun rapidCreateVlessTcpConfig(
        panel: ManagedPanel? = _selected3xuiPanel.value,
        targetPort: Int? = null,
        allowVlessEncryptionWithoutTls: Boolean = false,
        onComplete: (InboundGenerationResult) -> Unit = {}
    ) = runGeneration(panel, "a VLESS TCP configuration", onComplete) { target ->
        threeXUiGenerator.generateRapidVlessTcp(panel = target, targetPort = targetPort,
            allowVlessEncryptionWithoutTls = allowVlessEncryptionWithoutTls)
    }

    fun generateAndAdd3xuiConfig(
        panel: ManagedPanel? = _selected3xuiPanel.value,
        protocol: ThreeXUiProtocol,
        security: ThreeXUiSecurity,
        customPort: Int? = null,
        customHostOrSni: String? = null,
        customPath: String? = null,
        /** The user's explicit opt-in to VLESS Encryption without TLS after the Xray #7508 warning. */
        allowVlessEncryptionWithoutTls: Boolean = false,
        onComplete: (InboundGenerationResult) -> Unit = {}
    ) = runGeneration(panel, "${protocol.displayName} + ${security.displayName} inbound", onComplete) { target ->
        threeXUiGenerator.generateInbound(
            panel = target,
            protocol = protocol,
            security = security,
            customPort = customPort,
            customHostOrSni = customHostOrSni,
            customPath = customPath,
            allowVlessEncryptionWithoutTls = allowVlessEncryptionWithoutTls
        )
    }

    val selectedProfileId: StateFlow<String?> = settingsRepository.settingsFlow
        .combine(MutableStateFlow(Unit)) { settings, _ -> settings.selectedProfileId }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val serverList: StateFlow<List<VlessProfile>> = combine(
        repository.allProfiles,
        _searchQuery,
        _onlyFavorites,
        _sortOption,
        combine(_networkHealth, _sessionTcpMs) { h, t -> h to t }
    ) { profiles, query, favoritesOnly, sort, (health, tcpMs) ->
        var list = profiles
        if (favoritesOnly) {
            list = list.filter { it.isFavorite }
        }
        if (query.isNotBlank()) {
            list = list.filter {
                it.name.contains(query, ignoreCase = true) ||
                        it.address.contains(query, ignoreCase = true) ||
                        it.transport.contains(query, ignoreCase = true) ||
                        it.security.contains(query, ignoreCase = true) ||
                        it.protocolType.name.contains(query, ignoreCase = true)
            }
        }
        when (sort) {
            ServerSortOption.SCORE -> list.sortedByDescending { it.overallScore }
            ServerSortOption.LATENCY -> com.example.vpn.health.NodeHealth.byLatency(list, tcpMs)
            ServerSortOption.DOWNLOAD_SPEED -> list.sortedByDescending { it.downloadMbps }
            ServerSortOption.STABILITY -> list.sortedByDescending { it.stability }
            ServerSortOption.NAME -> list.sortedBy { it.name.lowercase() }
            ServerSortOption.DEFAULT -> list
            ServerSortOption.BEST_HERE -> com.example.vpn.health.ServerHealthBook.bestHere(list, health, System.currentTimeMillis())
        }
    }.flowOn(Dispatchers.Default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun toggleFavoritesFilter() {
        _onlyFavorites.value = !_onlyFavorites.value
    }

    fun setSortOption(option: ServerSortOption) {
        _sortOption.value = option
    }

    /**
     * "Auto" on a subscription's header: Smart Connect with the race limited to that subscription's configs
     * ([com.example.vpn.smart.SubscriptionGroup]), starting from one that worked here. False when the VPN
     * permission is still needed (the start config is selected; the user connects once with the power button).
     */
    fun autoConnectGroup(group: String, members: List<VlessProfile>, working: Set<String>): Boolean {
        val start = com.example.vpn.smart.SubscriptionGroup.start(members, selectedProfileId.value) { it.id in working } ?: return true
        settingsRepository.setSelectedProfileId(start.id)
        if (android.net.VpnService.prepare(RayApplication.instance) != null) return false
        XrayLogManager.i("UI", "Auto group: Smart Connect within ${com.example.vpn.smart.SubscriptionGroup.describe(group)} (${members.size} configs).")
        com.example.vpn.VpnController.startVpn(RayApplication.instance, start, smart = true, group = group)
        return true
    }

    fun selectServer(profile: VlessProfile) {
        XrayLogManager.i("UI", "Selected active server profile: '${profile.name}' (${profile.address}:${profile.port})")
        settingsRepository.setSelectedProfileId(profile.id)
        // Picking a node while the VPN is on (or still connecting) switches to it at once, exactly as the
        // power button connects: that config as saved, no pre-test, search or switch to another server.
        val state = com.example.vpn.VpnController.connectionState.value
        if ((state.isTunnelUp || state.isBusy) && state.status != com.example.data.model.ConnectionStatus.DISCONNECTING &&
            state.activeProfile?.id != profile.id) {
            XrayLogManager.i("VPN", "Switching the connection to the node picked in Nodes: '${profile.name}'.")
            com.example.vpn.VpnController.startVpn(RayApplication.instance, profile, exact = true)
        }
    }

    fun toggleFavorite(profile: VlessProfile) {
        viewModelScope.launch {
            val newState = !profile.isFavorite
            XrayLogManager.i("UI", "Toggled favorite for '${profile.name}': $newState")
            repository.toggleFavorite(profile.id, newState)
        }
    }

    /** A downloaded free config (from the signed free list). */
    fun isFreeConfig(profile: VlessProfile): Boolean =
        com.example.vpn.hub.FreeConfigList.isList(profile.sourceSubscription.orEmpty()) ||
            com.example.vpn.hub.FreeConfigList.isList(profile.subscriptionUrl.orEmpty())

    /**
     * Deletes every free config and nothing else. A connected session keeps running on its own copy,
     * and diagnostic history stays; [onDone] gets how many were deleted.
     */
    fun deleteAllFree(onDone: (Int) -> Unit) {
        viewModelScope.launch {
            val n = runCatching { RayApplication.instance.subscriptionManager.deleteAllFree() }
                .onFailure { XrayLogManager.e("UI", "Delete Free failed: ${it.message}", it) }
                .getOrDefault(0)
            onDone(n)
        }
    }

    fun deleteServer(profileId: String) {
        viewModelScope.launch {
            val profile = repository.getProfileById(profileId)
            XrayLogManager.i("UI", "Deleted server profile: '${profile?.name ?: profileId}'")
            // A free config also leaves the last-known-good bookkeeping and its test metadata.
            if (profile != null && isFreeConfig(profile)) RayApplication.instance.subscriptionManager.deleteFree(profile) else repository.delete(profileId)
        }
    }

    suspend fun getServer(profileId: String): VlessProfile? = repository.getProfileById(profileId)

    /**
     * Saves an edited node. Returns null on success, or the reason it was refused. When the node is
     * the one carrying the live tunnel, the tunnel is restarted so the new settings take effect.
     */
    suspend fun updateServer(profile: VlessProfile): String? {
        val error = try {
            VlessValidator.validate(profile)
            com.example.vpn.engine.RuntimeCapabilities.unsupportedReason(profile)
        } catch (e: Exception) {
            e.localizedMessage ?: "Invalid configuration"
        }
        if (error != null) return error
        val saved = profile.copy(canonicalFingerprint = "")
        repository.update(saved)
        XrayLogManager.i("UI", "Edited server profile: '${saved.name}' (${saved.address}:${saved.port})")
        val settings = settingsRepository.getSettings()
        if (settings.selectedProfileId == saved.id && com.example.vpn.VpnController.connectionState.value.let { it.isTunnelUp && !it.isBusy }) {
            XrayLogManager.i("VPN", "Applying edited settings of '${saved.name}' to the active tunnel...")
            com.example.vpn.VpnController.startVpn(RayApplication.instance, saved)
        }
        return null
    }

    /** SHA-256 of the server's TLS certificate, for pinning. */
    suspend fun fetchCertificateFingerprint(address: String, port: Int, sni: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching { com.example.vpn.CertificateFingerprint.fetch(address, port, sni) }
        }

    fun duplicateServer(profile: VlessProfile) {
        viewModelScope.launch {
            val duplicate = profile.copy(
                id = java.util.UUID.randomUUID().toString(),
                name = "${profile.name} (Copy)",
                createdAt = System.currentTimeMillis()
            )
            XrayLogManager.i("UI", "Duplicated server '${profile.name}' -> '${duplicate.name}'")
            repository.insert(duplicate)
        }
    }

    fun addServer(profile: VlessProfile): AppResult<Unit> {
        return try {
            VlessValidator.validate(profile)
            viewModelScope.launch {
                repository.insert(profile)
                if (settingsRepository.getSettings().selectedProfileId == null) {
                    settingsRepository.setSelectedProfileId(profile.id)
                }
            }
            XrayLogManager.i("UI", "Successfully manually added server profile: '${profile.name}' (${profile.address}:${profile.port})")
            AppResult.Success(Unit)
        } catch (e: Exception) {
            val err = e.localizedMessage ?: "Invalid configuration"
            XrayLogManager.e("UI", "Failed to add manual server '${profile.name}': $err", e)
            AppResult.Error(e, err)
        }
    }

    fun importConfigurationUniversal(rawInput: String, sourceUrl: String? = null): AppResult<List<VlessProfile>> {
        return try {
            XrayLogManager.i("PARSER", "Universal parser analyzing input (${rawInput.length} chars, source=${sourceUrl ?: "direct"})...")
            val parseResult = UniversalImportEngine.importText(rawInput, sourceFileName = sourceUrl)
            if (parseResult.validProfiles.isNotEmpty()) {
                viewModelScope.launch {
                    val (inserted, duplicates) = repository.insertAllWithDeduplication(parseResult.validProfiles)
                    if (settingsRepository.getSettings().selectedProfileId == null && inserted.isNotEmpty()) {
                        settingsRepository.setSelectedProfileId(inserted.first().id)
                    }
                    XrayLogManager.i("PARSER", "Successfully imported ${inserted.size} profiles (${duplicates.size} duplicates filtered).")
                }
                AppResult.Success(parseResult.validProfiles)
            } else {
                val ex = Exception("No valid proxy profiles found in input.")
                XrayLogManager.w("PARSER", "Universal import completed but found 0 valid profiles.")
                AppResult.Error(ex, ex.message ?: "No profiles found.")
            }
        } catch (e: Exception) {
            val err = "Import failed: ${e.localizedMessage}"
            XrayLogManager.e("PARSER", err, e)
            AppResult.Error(e, err)
        }
    }

    fun importFromVlessUri(rawUri: String): AppResult<VlessProfile> {
        val result = VlessParser.parse(rawUri)
        if (result is AppResult.Success) {
            XrayLogManager.i("PARSER", "Parsed VLESS URI for server: '${result.data.name}' (${result.data.address}:${result.data.port})")
            viewModelScope.launch {
                repository.insert(result.data)
                if (settingsRepository.getSettings().selectedProfileId == null) {
                    settingsRepository.setSelectedProfileId(result.data.id)
                }
            }
        } else if (result is AppResult.Error) {
            XrayLogManager.w("PARSER", "VLESS URI parse error: ${result.userFriendlyMessage}")
        }
        return result
    }

    fun importBatch(rawText: String): BatchParseResult {
        XrayLogManager.i("PARSER", "Batch parsing text input (${rawText.lines().size} lines)...")
        val batchResult = VlessParser.parseBatch(rawText)
        val successCount = batchResult.successfulProfiles.size
        val failCount = batchResult.failedEntries.size
        XrayLogManager.i("PARSER", "Batch parse completed: $successCount succeeded, $failCount failed.")
        if (batchResult.successfulProfiles.isNotEmpty()) {
            viewModelScope.launch {
                repository.insertAllWithDeduplication(batchResult.successfulProfiles)
            }
        }
        return batchResult
    }

    /** The long-press "Test connectivity" kept for callers: a real-delay test of [profile]. */
    fun testServer(profile: VlessProfile) = pingServer(profile, ServerTester.PingMethod.REAL_DELAY)

    /** The long-press "TCP ping" / "Real delay" of one node: [ServerTester.ping], the same call "Ping all" makes. */
    fun pingServer(profile: VlessProfile, method: ServerTester.PingMethod) {
        viewModelScope.launch {
            _serverTestingStates.value = _serverTestingStates.value + (profile.id to ServerTestStatus.Testing)
            val result = try {
                ServerTester.ping(profile, method)
            } catch (e: kotlinx.coroutines.CancellationException) {
                _serverTestingStates.value = _serverTestingStates.value - profile.id
                throw e
            } catch (e: Exception) {
                ServerTestResult(profile.id, ServerTestStatus.Unavailable(e.message ?: "Test failed"))
            }
            applyPingResult(profile, result, healthNetwork())
            lastRunTested.update { it?.plus(profile.id) }
            publishSessionTcp()
        }
    }

    /**
     * One node's result, written as its test ends: the row, the per-network health and (a real request only) the
     * stored latency. A result for a server the user edited meanwhile is for the old config and is dropped.
     * True when a real latency was stored.
     */
    private suspend fun applyPingResult(original: VlessProfile, result: ServerTestResult, network: String): Boolean {
        val current = runCatching { repository.getProfileById(original.id) }.getOrNull()
        if (!com.example.vpn.health.NodeHealth.sameConfig(original, current)) {
            XrayLogManager.i("UI", "Ping: '${original.name}' changed during the test; its result was dropped.")
            _serverTestingStates.value = _serverTestingStates.value - original.id
            return false
        }
        _serverTestingStates.value = _serverTestingStates.value + (original.id to result.status)
        val status = result.status
        val tcpMs = when {
            status is ServerTestStatus.Available && status.viaTcp -> status.latencyMs
            status is ServerTestStatus.Slow && status.viaTcp -> status.latencyMs
            else -> null
        }
        synchronized(sessionTcpLock) { if (tcpMs != null) sessionTcp[original.id] = tcpMs else sessionTcp.remove(original.id) }
        runCatching {
            com.example.vpn.health.ServerHealthBook.entryOf(status, System.currentTimeMillis())?.let { healthBook.record(network, mapOf(original.id to it)) }
            _networkHealth.value = healthBook.forNetwork(network)
        }
        // Only a real request's time is stored; a TCP handshake or "not measured" keeps the last value.
        val update = com.example.vpn.health.NodeHealth.latencyUpdate(status)
        if (update.write) repository.updateLatency(original.id, update.latencyMs)
        return update.write && update.latencyMs != null
    }

    private fun publishSessionTcp() {
        _sessionTcpMs.value = synchronized(sessionTcpLock) { sessionTcp.toMap() }
    }

    private var testAllJob: kotlinx.coroutines.Job? = null

    /**
     * Nodes whose test ended (a result was written) in the latest "Ping all", or tested one by one since; null before the
     * first "Ping all" of this session. A stopped run leaves out the nodes it never reached.
     */
    private val lastRunTested = MutableStateFlow<Set<String>?>(null)

    /** Servers finished and in total in the current "Ping all" run. */
    private val _testAllProgress = MutableStateFlow(0 to 0)
    val testAllProgress: StateFlow<Pair<Int, Int>> = _testAllProgress.asStateFlow()

    /** Ping all with a real request through each node (kept for callers). */
    fun testAllServers() = pingAll(ServerTester.PingMethod.REAL_DELAY)

    /**
     * "Ping all": [method] ("TCP ping" or "Real delay") on every node of the list shown, through exactly the call the
     * node's own long-press action makes ([ServerTester.ping]), [com.example.vpn.health.NodePingBatch.PARALLEL] at a
     * time with a per-node time limit; each row updates as its test ends. Afterwards the list is shown fastest first.
     * [stopTestAll] ends the run at once; rows already tested keep their result.
     */
    fun pingAll(method: ServerTester.PingMethod) {
        if (_isTestingAll.value) return
        val currentProfiles = serverList.value
        if (currentProfiles.isEmpty()) return
        _isTestingAll.value = true
        lastRunTested.value = emptySet()
        _testAllProgress.value = 0 to currentProfiles.size
        testAllJob = viewModelScope.launch {
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            val measured = java.util.concurrent.atomic.AtomicBoolean(false)
            var tcpMeasured = false
            try {
                val network = healthNetwork()
                XrayLogManager.i("UI", "Ping all (${method.name}): ${currentProfiles.size} node(s), ${com.example.vpn.health.NodePingBatch.PARALLEL} at a time.")
                com.example.vpn.health.NodePingBatch.run(
                    items = currentProfiles,
                    ping = { p -> ServerTester.ping(p, method) },
                    onError = { p, e -> ServerTestResult(p.id, ServerTestStatus.Unavailable(e.message ?: "Test failed")) },
                    onStart = { p -> _serverTestingStates.value = _serverTestingStates.value + (p.id to ServerTestStatus.Testing) },
                    onResult = { p, r ->
                        if (applyPingResult(p, r, network)) measured.set(true)
                        lastRunTested.update { (it ?: emptySet()) + p.id }
                        val n = done.incrementAndGet()
                        _testAllProgress.value = n to currentProfiles.size
                    }
                )
                tcpMeasured = method == ServerTester.PingMethod.TCP
            } finally {
                // A stopped run leaves no row spinning.
                _serverTestingStates.value = _serverTestingStates.value.filterValues { it !is ServerTestStatus.Testing }
                publishSessionTcp()
                _isTestingAll.value = false
            }
            if (_sortOption.value == ServerSortOption.DEFAULT) {
                if (measured.get()) _sortOption.value = ServerSortOption.BEST_HERE
                else if (tcpMeasured) _sortOption.value = ServerSortOption.LATENCY
            }
        }
    }

    /**
     * Subscription/free nodes proven dead on this network: by the last "Ping all", or by a test within the last day
     * (dead, or unresolved even over DNS-over-HTTPS). See NodeHealth.unreachable for what is never removed.
     */
    fun unreachableAfterTest(): List<VlessProfile> {
        val now = System.currentTimeMillis()
        val remembered = _networkHealth.value.mapNotNull { (id, e) ->
            com.example.vpn.health.ServerHealthBook.fresh(e, now)?.takeIf {
                it.status == com.example.vpn.health.ServerHealthBook.Status.DEAD || it.status == com.example.vpn.health.ServerHealthBook.Status.UNRESOLVED
            }?.let { id to (ServerTestStatus.Unavailable(it.detail ?: "dead on this network") as ServerTestStatus) }
        }.toMap()
        return com.example.vpn.health.NodeHealth.unreachable(serverList.value, remembered + _serverTestingStates.value, selectedProfileId.value,
            lastRunTested.value)
    }

    /** Saved servers that are exact duplicates of another (see ServerDedupe); one of each is kept. */
    fun duplicates(): List<String> = com.example.vpn.health.ServerDedupe.duplicates(serverList.value, selectedProfileId.value)

    /** Removes [duplicates] after the user confirmed; [onDone] gets how many were removed. */
    fun removeDuplicates(onDone: (Int) -> Unit) {
        val ids = duplicates()
        viewModelScope.launch {
            var removed = 0
            for (id in ids) runCatching { repository.delete(id); removed++ }
                .onFailure { XrayLogManager.w("UI", "Could not remove a duplicate server: ${it.message}") }
            runCatching { healthBook.forget(ids) }
            XrayLogManager.i("UI", "Removed $removed duplicate servers.")
            onDone(removed)
        }
    }

    /** Removes [unreachableAfterTest] after the user confirmed; [onDone] gets how many were removed. */
    fun removeUnreachable(onDone: (Int) -> Unit) {
        val dead = unreachableAfterTest()
        viewModelScope.launch {
            var removed = 0
            for (profile in dead) {
                runCatching {
                    if (isFreeConfig(profile)) RayApplication.instance.subscriptionManager.deleteFree(profile) else repository.delete(profile.id)
                    removed++
                }.onFailure { XrayLogManager.w("UI", "Could not remove an unreachable node: ${it.message}") }
            }
            _serverTestingStates.value = _serverTestingStates.value - dead.map { it.id }.toSet()
            runCatching { healthBook.forget(dead.map { it.id }) }
            _networkHealth.value = _networkHealth.value - dead.map { it.id }.toSet()
            XrayLogManager.i("UI", "Removed $removed unreachable subscription nodes after Ping All.")
            onDone(removed)
        }
    }

    /** Stops "Ping all"; servers already tested keep their result. */
    fun stopTestAll() {
        testAllJob?.cancel()
    }

    fun exportUri(profile: VlessProfile): String {
        return VlessParser.toUri(profile)
    }

    /**
     * Adds [url] (the subscription, then any mirrors by line) as a subscription and downloads it. [name] is the name an
     * app import link carried; without one the panel's profile-title names it. [onResult] also gets what the provider
     * reported (title, usage, expiry, update interval) after a successful download.
     */
    fun fetchRemoteSubscription(
        url: String,
        name: String? = null,
        onResult: (AppResult<Int>, com.example.vpn.subscription.SubscriptionHealth.State?) -> Unit
    ) {
        viewModelScope.launch {
            try {
                val manager = RayApplication.instance.subscriptionManager
                val syncResult = withContext(Dispatchers.IO) {
                    manager.addAndSyncSubscription(name = name.orEmpty(), url = url)
                }
                if (syncResult.isSuccess) {
                    onResult(AppResult.Success(syncResult.addedCount), runCatching { manager.health.get(syncResult.subscriptionId) }.getOrNull())
                } else {
                    val msg = syncResult.errorMessage ?: "Failed to download subscription"
                    onResult(AppResult.Error(Exception(msg), msg), null)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val err = e.localizedMessage ?: "Subscription download error"
                onResult(AppResult.Error(e, err), null)
            }
        }
    }
}
