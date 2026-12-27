package com.example.ui.panels.servers

import com.example.data.model.VlessProfile
import com.example.panels.servers.ActionProgress
import com.example.panels.servers.CheckItem
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.tunnel.BackPackManager
import com.example.panels.servers.tunnel.BackPackPort
import com.example.panels.servers.tunnel.BackPackRole
import com.example.panels.servers.tunnel.BackPackSpec
import com.example.panels.servers.tunnel.PortForward
import com.example.panels.servers.tunnel.TunnelChecks
import com.example.panels.servers.tunnel.TunnelConfigs
import com.example.panels.servers.tunnel.TunnelManager
import com.example.panels.servers.tunnel.TunnelPorts
import com.example.panels.servers.tunnel.TunnelScripts
import com.example.panels.servers.tunnel.TunnelSpec
import com.example.panels.servers.tunnel.TunnelStatus
import com.example.panels.servers.tunnel.TunnelTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface TunnelRoute {
    data object None : TunnelRoute
    data object Setup : TunnelRoute
    data class Detail(val iranId: String) : TunnelRoute
    /** A BackPack tunnel: a new one, or the one [TunnelState.backpack] manages. */
    data object BackPack : TunnelRoute
    /** The dashboard of one tunnel (see [TunnelDashboardController]). */
    data class Dashboard(val iranId: String) : TunnelRoute
}

data class TunnelState(
    val route: TunnelRoute = TunnelRoute.None,
    val setup: TunnelSetupUi? = null,
    /** Iran server id -> last status read on it. */
    val status: Map<String, TunnelStatus> = emptyMap(),
    val checking: Set<String> = emptySet(),
    val busy: String = "",
    val error: String = "",
    val logs: List<String>? = null,
    val testing: Set<String> = emptySet(),
    /** Iran server id -> (passed, text) of the last phone test. */
    val tests: Map<String, Pair<Boolean, String>> = emptyMap(),
    /** The BackPack screen (setup or manage); null when it is closed. */
    val backpack: BackPackFormUi? = null,
    /** "iranId/role" -> last BackPack status read on the Iran server. */
    val bpStatus: Map<String, com.example.panels.servers.tunnel.BackPackStatus> = emptyMap(),
    val bpChecking: Set<String> = emptySet()
)

/**
 * Maximus Tunnel for the Panels screens: the Tunnel tab, the setup and the tunnel page. A tunnel is
 * stored as the tunnel tool on both of its servers (see [TunnelSpec]); the phone's config lives in
 * the normal server list. All SSH work runs on the IO dispatcher.
 */
class TunnelController(
    private val scope: CoroutineScope,
    private val servers: () -> List<ManagedServer>,
    private val rows: () -> List<ServerRowUi>,
    private val save: (ManagedServer) -> Unit,
    private val message: (String) -> Unit,
    private val success: () -> Unit,
    private val testProfile: suspend (VlessProfile) -> Pair<Boolean, String>,
    /** Puts [VlessProfile] in the server list, replacing the profile with the old id; returns the new id. */
    private val storeProfile: suspend (String?, VlessProfile) -> String?,
    private val deleteProfile: suspend (String) -> Unit,
    private val manager: TunnelManager,
    private val backpack: BackPackManager = BackPackManager(),
    val dashboard: TunnelDashboardController = TunnelDashboardController(scope, servers, save, message, manager, null, null)
) {
    private val _state = MutableStateFlow(TunnelState())
    val state: StateFlow<TunnelState> = _state.asStateFlow()
    private var job: Job? = null
    private var checks: TunnelChecks? = null

    private fun server(id: String?) = servers().firstOrNull { it.id == id }

    private fun specOf(s: ManagedServer?): TunnelSpec? = s?.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.let { TunnelSpec.fromSettings(it.settings) }

    /** The Iran server of every tunnel with its spec and the server abroad. */
    private fun tunnels(): List<Triple<ManagedServer, TunnelSpec, ManagedServer>> = servers()
        .filter { it.location == ServerLocation.IRAN }
        .mapNotNull { iran ->
            val spec = specOf(iran)?.takeIf { it.iranId == iran.id } ?: return@mapNotNull null
            val abroad = server(spec.abroadId) ?: return@mapNotNull null
            Triple(iran, spec, abroad)
        }

    // ------------------------------------------------------------------ tab and cards

    fun tabUi(): TunnelTabUi {
        val all = servers()
        val list = tunnels()
        val freeIran = all.count { it.location == ServerLocation.IRAN && specOf(it) == null }
        val freeAbroad = all.count { it.location == ServerLocation.ABROAD && specOf(it) == null }
        return TunnelTabUi(
            tunnels = list.map { (iran, spec, abroad) -> card(iran, spec, abroad) },
            hasIran = all.any { it.location == ServerLocation.IRAN },
            hasAbroad = all.any { it.location == ServerLocation.ABROAD },
            canAddMore = freeIran > 0 && freeAbroad > 0,
            backpack = backPackCards()
        )
    }

    private fun card(iran: ManagedServer, spec: TunnelSpec, abroad: ManagedServer): TunnelCardUi {
        val st = _state.value
        val status = st.status[iran.id]
        val total = spec.transports.sumOf { if (it in TunnelTransport.ROTATING && spec.rotationHours > 0) 2 else 1 }
        val health = when {
            iran.id in st.checking -> Health.CHECKING
            status == null -> Health.CHECKING
            !status.running || status.working == 0 -> Health.OFFLINE
            else -> Health.ONLINE
        }
        return TunnelCardUi(
            iranId = iran.id, iranName = iran.displayName, iranHost = iran.host,
            abroadName = abroad.displayName, abroadHost = abroad.host,
            health = health, latencyMs = status?.best?.let { status.paths[it] },
            transports = TunnelTransport.entries.filter { it in spec.transports },
            rotationText = if (spec.rotationHours > 0) "Ports move every ${spec.rotationHours} h" else "Fixed ports",
            working = status?.working, total = status?.paths?.size ?: total
        )
    }

    private fun paths(spec: TunnelSpec, status: TunnelStatus?): List<TunnelPathUi> {
        val now = System.currentTimeMillis()
        val best = status?.best
        return TunnelTransport.entries.filter { it in spec.transports }.flatMap { t ->
            if (t !in TunnelTransport.ROTATING) {
                val port = if (t == TunnelTransport.HYSTERIA2) spec.hyPort else spec.entryPort
                listOf(TunnelPathUi(t, port, false, status?.paths?.get(t.tagPrefix), status != null && t.tagPrefix in status.paths, best == t.tagPrefix,
                    status?.evidence?.get(t.tagPrefix)?.state, status?.traffic?.get(t.tagPrefix)?.let(::trafficText)))
            } else {
                val ports = TunnelPorts.current(spec, t, now)
                ports.mapIndexed { i, port ->
                    // Tags name the port; tunnels not updated since still report "now" and "prev".
                    val tag = TunnelConfigs.pathTag(t, port).takeIf { status == null || it in status.paths || it in status.evidence }
                        ?: "${t.tagPrefix}-${if (i == 0) "now" else "prev"}"
                    TunnelPathUi(t, port, i > 0, status?.paths?.get(tag), status != null && tag in status.paths, best == tag,
                        status?.evidence?.get(tag)?.state, status?.traffic?.get(tag)?.let(::trafficText))
                }
            }
        }
    }

    // ------------------------------------------------------------------ tunnel page

    fun openDetail(iranId: String) {
        _state.update { it.copy(route = TunnelRoute.Detail(iranId), logs = null, error = "") }
        val known = _state.value.status[iranId]
        if (known == null || System.currentTimeMillis() - known.checkedAt > 60_000) check(iranId)
    }

    fun openDashboard(iranId: String) {
        _state.update { it.copy(route = TunnelRoute.Dashboard(iranId), error = "") }
        dashboard.open(iranId)
    }

    /** Back from the dashboard to the tunnel page. */
    fun closeDashboard() {
        val id = (_state.value.route as? TunnelRoute.Dashboard)?.iranId
        dashboard.close()
        if (id != null) _state.update { it.copy(route = TunnelRoute.Detail(id)) } else close()
    }

    /** Turns one way across on or off: opens the update with that change, the user confirms it there. */
    fun togglePath(iranId: String, t: TunnelTransport) {
        val spec = specOf(server(iranId)) ?: return
        val next = if (t in spec.transports) spec.transports - t else spec.transports + t
        if (next.isEmpty()) { message("Keep at least one way across"); return }
        dashboard.close()
        openSetup(iranId, next)
    }

    fun detailUi(iranId: String): TunnelDetailUi? {
        val iran = server(iranId) ?: return null
        val spec = specOf(iran) ?: return null
        val abroad = server(spec.abroadId) ?: return null
        val st = _state.value
        val status = st.status[iranId]
        val next = TunnelPorts.nextChangeMs(spec.rotationHours)
        val test = st.tests[iranId]
        return TunnelDetailUi(
            card = card(iran, spec, abroad),
            paths = paths(spec, status),
            checking = iranId in st.checking,
            checkedText = status?.let { "Checked ${ago(it.checkedAt)} from the Iran server" }.orEmpty(),
            entryPort = spec.entryPort,
            rotationHours = spec.rotationHours,
            nextChangeText = next?.let { "Next change in ${duration(it - System.currentTimeMillis())}" } ?: "Fixed ports. Turn on rotation in Update to move them",
            entrySni = spec.entrySni, exitSni = spec.exitSni,
            profileName = TunnelConfigs.name(iran, abroad),
            link = runCatching { TunnelConfigs.entryLink(spec, iran, abroad) }.getOrNull(),
            busy = st.busy, error = st.error,
            testing = iranId in st.testing, testResult = test?.second, testOk = test?.first,
            logs = st.logs,
            forwards = spec.forwards.map { f -> f.toString() + (status?.traffic?.get(f.tag)?.let { "  ·  " + trafficText(it) } ?: "") },
            watchOn = spec.watchdog,
            watch = status?.watch,
            tuning = spec.tuning
        )
    }

    fun check(iranId: String) {
        val iran = server(iranId) ?: return
        if (iranId in _state.value.checking) return
        _state.update { it.copy(checking = it.checking + iranId, error = "") }
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { manager.status(iran) } }
            r.getOrNull()?.let { status -> withContext(Dispatchers.IO) { dashboard.record(iranId, status) } }
            _state.update { st ->
                st.copy(
                    checking = st.checking - iranId,
                    status = r.getOrNull()?.let { st.status + (iranId to it) } ?: st.status,
                    error = r.exceptionOrNull()?.message.orEmpty()
                )
            }
        }
    }

    /** Checks every tunnel once when the tab opens. */
    fun checkAll() = tunnels().forEach { (iran, _, _) -> if (_state.value.status[iran.id] == null) check(iran.id) }

    fun test(iranId: String) {
        val iran = server(iranId) ?: return
        val spec = specOf(iran) ?: return
        val abroad = server(spec.abroadId) ?: return
        _state.update { it.copy(testing = it.testing + iranId) }
        scope.launch {
            val r = runCatching { testProfile(TunnelConfigs.entryProfile(spec, iran, abroad)) }.getOrElse { false to (it.message ?: "Test failed") }
            _state.update { it.copy(testing = it.testing - iranId, tests = it.tests + (iranId to r)) }
            _state.update { st -> st.setup?.let { s -> st.copy(setup = s.copy(testing = false, testResult = r.second, testOk = r.first)) } ?: st }
        }
    }

    private fun action(iranId: String, busy: String, block: suspend (ManagedServer, TunnelSpec, ManagedServer) -> Unit) {
        val iran = server(iranId) ?: return
        val spec = specOf(iran) ?: return
        val abroad = server(spec.abroadId) ?: return
        if (_state.value.busy.isNotBlank()) return
        _state.update { it.copy(busy = busy, error = "") }
        job = scope.launch {
            try {
                block(iran, spec, abroad)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(error = e.message ?: "The action failed") }
            } finally {
                _state.update { it.copy(busy = "") }
            }
        }
    }

    fun reseed(iranId: String) = action(iranId, "Moving the ports on both servers…") { iran, spec, abroad ->
        val (i, a) = withContext(Dispatchers.IO) { manager.reseed(iran, abroad, spec) }
        save(i); save(a)
        message("Ports moved on both servers")
        check(iranId)
    }

    fun restart(iranId: String) = action(iranId, "Restarting both servers' tunnel…") { iran, _, abroad ->
        withContext(Dispatchers.IO) { manager.restart(abroad); manager.restart(iran) }
        message("Tunnel restarted")
        check(iranId)
    }

    fun logs(iranId: String) = action(iranId, "Reading logs…") { iran, _, _ ->
        val lines = withContext(Dispatchers.IO) { manager.logs(iran) }
        _state.update { it.copy(logs = lines) }
    }

    fun remove(iranId: String) = action(iranId, "Removing the tunnel…") { iran, spec, abroad ->
        val abroadResult = runCatching { withContext(Dispatchers.IO) { manager.uninstall(abroad, spec) } }
        save(abroadResult.getOrElse { abroad.withoutTool(ServerToolCatalog.MAXIMUS_TUNNEL) })
        save(withContext(Dispatchers.IO) { manager.uninstall(iran, spec) })
        iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.profileId?.let { runCatching { deleteProfile(it) } }
        _state.update { it.copy(route = TunnelRoute.None, status = it.status - iranId) }
        dashboard.close()
        message(if (abroadResult.isSuccess) "Tunnel removed from both servers" else "Removed in Iran; the server abroad did not answer, remove it there later")
    }

    // ------------------------------------------------------------------ setup

    fun openSetup(editIranId: String? = null, transports: Set<TunnelTransport>? = null) {
        val all = rows()
        val iranRows = all.filter { it.location == ServerLocation.IRAN }
        val abroadRows = all.filter { it.location == ServerLocation.ABROAD }
        val editSpec = specOf(server(editIranId))
        checks = null
        val ui = TunnelSetupUi(
            iranRows = iranRows, abroadRows = abroadRows,
            iranId = editSpec?.iranId ?: iranRows.singleOrNull { it.health != Health.SIGN_IN && specOf(server(it.id)) == null }?.id,
            abroadId = editSpec?.abroadId ?: abroadRows.singleOrNull { it.health != Health.SIGN_IN && specOf(server(it.id)) == null }?.id,
            update = editSpec != null,
            spoofEnabled = editSpec?.spoof != null,
            spoofIran = editSpec?.spoof?.iranSources?.joinToString(",").orEmpty(),
            spoofAbroad = editSpec?.spoof?.abroadSources?.joinToString(",").orEmpty(),
            spoofUpload = editSpec?.spoof?.upload ?: "tcp",
            spoofDownload = editSpec?.spoof?.download ?: "tcp",
            // Updating a tunnel set up before link tuning and the watchdog turns both on; the user can switch them off.
            tuning = editSpec?.takeIf { it.watchPort > 0 || it.tuning }?.tuning ?: true,
            watchdog = editSpec?.takeIf { it.watchPort > 0 || it.tuning }?.watchdog ?: true,
            forwardsText = editSpec?.forwards?.joinToString("\n").orEmpty(),
            transports = transports ?: editSpec?.transports ?: TunnelTransport.entries.toSet(),
            // On for every new tunnel; an update keeps the tunnel's own choice once it has one.
            webPanel = editSpec?.takeIf { it.webPort > 0 }?.webPanel ?: true,
            rotationHours = editSpec?.rotationHours ?: 24,
            entrySni = editSpec?.entrySni.orEmpty(), exitSni = editSpec?.exitSni.orEmpty(),
            steps = manager.steps
        )
        _state.update { it.copy(route = TunnelRoute.Setup, setup = ui, error = "") }
        if (editSpec != null) next()
    }

    fun pickIran(id: String) = _state.update { st -> st.copy(setup = st.setup?.copy(iranId = id, checks = null)) }
    fun pickAbroad(id: String) = _state.update { st -> st.copy(setup = st.setup?.copy(abroadId = id, checks = null)) }
    fun change(ui: TunnelSetupUi) = _state.update { it.copy(setup = ui) }

    fun next() {
        val ui = _state.value.setup ?: return
        when (ui.stage) {
            TunnelStage.PICK -> {
                val iran = server(ui.iranId) ?: return
                val abroad = server(ui.abroadId) ?: return
                _state.update { it.copy(setup = ui.copy(stage = TunnelStage.CHECK, checks = null, error = "")) }
                scope.launch {
                    val r = runCatching { withContext(Dispatchers.IO) { manager.check(iran, abroad) } }
                    r.onSuccess { c ->
                        checks = c
                        save(c.iran); save(c.abroad)
                        val taken = listOfNotNull(
                            specOf(c.iran)?.takeIf { it.abroadId != abroad.id }?.let { CheckItem("Iran server is free", false, "it already has a tunnel to another server") },
                            specOf(c.abroad)?.takeIf { it.iranId != iran.id }?.let { CheckItem("Server abroad is free", false, "it already serves another Iran server") }
                        )
                        _state.update { st ->
                            st.copy(setup = st.setup?.let { s ->
                                s.copy(
                                    checks = c.items + taken,
                                    // A new tunnel starts with every way the check found open; an update keeps its choice.
                                    transports = if (s.update) s.transports else c.recommended,
                                    recommended = c.recommended,
                                    iranSites = c.iranSites, abroadSites = c.abroadSites,
                                    entrySni = s.entrySni.ifBlank { c.iranSites.firstOrNull() ?: TunnelScripts.IRAN_SNI.first() },
                                    exitSni = s.exitSni.ifBlank { c.abroadSites.firstOrNull() ?: TunnelScripts.ABROAD_SNI.first() }
                                )
                            })
                        }
                    }.onFailure { e ->
                        _state.update { st -> st.copy(setup = st.setup?.copy(checks = listOf(CheckItem("Signed in to both servers", false, e.message.orEmpty())))) }
                    }
                }
            }
            TunnelStage.CHECK -> if (ui.checksPass) _state.update { it.copy(setup = ui.copy(stage = TunnelStage.OPTIONS)) }
            else -> Unit
        }
    }

    fun back() {
        val ui = _state.value.setup ?: return close()
        when (ui.stage) {
            TunnelStage.RUNNING -> return
            TunnelStage.CHECK -> if (ui.update) close() else _state.update { it.copy(setup = ui.copy(stage = TunnelStage.PICK)) }
            TunnelStage.OPTIONS -> _state.update { it.copy(setup = ui.copy(stage = TunnelStage.CHECK)) }
            else -> close()
        }
    }

    fun install() {
        val ui = _state.value.setup ?: return
        val c = checks ?: return
        val iran = server(ui.iranId) ?: return
        val abroad = server(ui.abroadId) ?: return
        val previous = specOf(iran)?.takeIf { it.abroadId == abroad.id }
        _state.update { it.copy(setup = ui.copy(stage = TunnelStage.RUNNING, currentStep = 1, log = emptyList(), error = "")) }
        val progress = object : ActionProgress {
            override fun step(index: Int) = _state.update { st -> st.copy(setup = st.setup?.copy(currentStep = index)) }
            override fun log(line: String) = _state.update { st -> st.copy(setup = st.setup?.let { it.copy(log = (it.log + line).takeLast(80)) }) }
        }
        job = scope.launch {
            try {
                val selected = if (ui.spoofEnabled) setOf(TunnelTransport.HYSTERIA2) else ui.transports
                val forwards = PortForward.parseUser(ui.forwardsText)
                val bpBackup = bpSpec(iran, BackPackRole.BACKUP)?.takeIf { it.abroadId == abroad.id && it.hasExit }
                val planned = manager.plan(c, selected, ui.rotationHours, previous, ui.tuning, ui.watchdog, forwards, webPanel = ui.webPanel,
                    bpFailoverPort = bpBackup?.exitPort ?: 0).let { p ->
                    val carrier = if (ui.spoofEnabled) {
                        val old = previous?.spoof
                        val ports = c.iran.facts!!.tcpPorts + c.iran.facts!!.udpPorts + c.abroad.facts!!.tcpPorts + c.abroad.facts!!.udpPorts +
                            setOf(p.entryPort, p.hyPort, p.hyLocalPort, p.rvProbePort, p.apiPort, p.watchPort) + p.forwards.flatMap { it.ports }
                        val port = old?.port ?: com.example.panels.servers.ServerRandom.port(ports)
                        val localPort = old?.localPort ?: com.example.panels.servers.ServerRandom.port(ports + port)
                        com.example.panels.servers.tunnel.SpoofCarrierSpec(
                            com.example.panels.servers.tunnel.SpoofCarrierSpec.sources(ui.spoofIran),
                            com.example.panels.servers.tunnel.SpoofCarrierSpec.sources(ui.spoofAbroad),
                            ui.spoofUpload, ui.spoofDownload, port, localPort).validate()
                    } else null
                    val exit = ui.exitSni.ifBlank { p.exitSni }
                    // A camouflage site picked by hand stays one of the rotating sites of a hardened link.
                    val exitSnis = if (p.exitSnis.isEmpty() || exit in p.exitSnis) p.exitSnis
                        else (listOf(exit) + p.exitSnis).take(p.exitSnis.size)
                    p.copy(entrySni = ui.entrySni.ifBlank { p.entrySni }, exitSni = exit, exitSnis = exitSnis, spoof = carrier)
                }
                val out = withContext(Dispatchers.IO) { manager.install(iran, abroad, planned, ui.renewKeys, progress) }
                val oldProfile = iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.profileId
                val profileId = storeProfile(oldProfile, out.profile)
                var savedIran = out.iran.withTool(out.iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!.copy(profileId = profileId))
                save(savedIran); save(out.abroad)
                // BackPack links of this pair set up before the tunnel had its BackPack exit get it now.
                savedIran = runCatching { syncBackPack(savedIran, out.abroad, progress) }
                    .onFailure { progress.log("BackPack links were not updated: ${it.message.orEmpty().take(160)}") }.getOrDefault(savedIran)
                val status = out.status
                _state.update { st ->
                    st.copy(
                        status = if (status == null) st.status else st.status + (savedIran.id to status),
                        setup = st.setup?.copy(
                            stage = TunnelStage.DONE, currentStep = manager.steps.size + 1,
                            health = out.health,
                            paths = paths(out.spec, status),
                            profileName = out.profile.name, link = out.link
                        )
                    )
                }
                success()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    // Leave the screen closable: a stopped setup is a failed one, not a running one.
                    _state.update { st -> st.copy(setup = st.setup?.copy(stage = TunnelStage.FAILED, error = "The setup was stopped")) }
                    throw e
                }
                _state.update { st -> st.copy(setup = st.setup?.copy(stage = TunnelStage.FAILED, error = e.message ?: "The setup stopped")) }
            }
        }
    }

    fun retry() = _state.update { st -> st.copy(setup = st.setup?.copy(stage = TunnelStage.OPTIONS, error = "")) }

    fun testSetup() {
        val id = _state.value.setup?.iranId ?: return
        _state.update { st -> st.copy(setup = st.setup?.copy(testing = true, testResult = null)) }
        test(id)
    }

    fun openFromSetup() {
        val id = _state.value.setup?.iranId ?: return
        _state.update { it.copy(setup = null) }
        openDetail(id)
    }

    fun close() {
        if (_state.value.setup?.stage == TunnelStage.RUNNING) return
        if (_state.value.route is TunnelRoute.Dashboard) dashboard.close()
        _state.update { it.copy(route = TunnelRoute.None, setup = null, logs = null, error = "", busy = "") }
    }

    fun cancel() { job?.cancel() }

    // ------------------------------------------------------------------ BackPack engine

    private fun bpKey(iranId: String, role: BackPackRole) = "$iranId/${role.id}"

    private fun bpSpec(iran: ManagedServer?, role: BackPackRole): BackPackSpec? =
        iran?.tool(role.toolId)?.let { BackPackSpec.fromSettings(it.settings) }?.takeIf { it.iranId == iran.id }

    /** Every BackPack tunnel, from the Iran servers that hold one. */
    private fun backPackCards(): List<BackPackCardUi> = servers().filter { it.location == ServerLocation.IRAN }.flatMap { iran ->
        BackPackRole.entries.mapNotNull { role ->
            val spec = bpSpec(iran, role) ?: return@mapNotNull null
            val abroad = server(spec.abroadId) ?: return@mapNotNull null
            val key = bpKey(iran.id, role)
            val st = _state.value
            val status = st.bpStatus[key]
            BackPackCardUi(
                iranId = iran.id, role = role, iranName = iran.displayName, abroadName = abroad.displayName,
                transport = spec.transport.title, preset = spec.preset.title, tunnelPort = spec.tunnelPort,
                ports = spec.ports.joinToString(", "),
                health = when {
                    key in st.bpChecking || status == null -> Health.CHECKING
                    status.online -> Health.ONLINE
                    else -> Health.OFFLINE
                }
            )
        }
    }

    /** Checks every BackPack tunnel once when the tab opens. */
    fun checkAllBackPack() = backPackCards().forEach { c -> if (_state.value.bpStatus[bpKey(c.iranId, c.role)] == null) checkBackPack(c.iranId, c.role) }

    /**
     * Opens the BackPack screen: the installed tunnel of [iranId] in [role] when there is one, else a new
     * one. From a Maximus Tunnel page ([iranId] given, no role) it starts as a backup link of that pair.
     */
    fun openBackPack(iranId: String? = null, role: BackPackRole? = null) {
        val all = rows()
        val iranRows = all.filter { it.location == ServerLocation.IRAN }
        val abroadRows = all.filter { it.location == ServerLocation.ABROAD }
        val iran = server(iranId)
        val existing = role?.let { bpSpec(iran, it) }
        val maximus = specOf(iran)
        val pickedRole = role ?: if (maximus != null || bpSpec(iran, BackPackRole.MAIN) != null) BackPackRole.BACKUP else BackPackRole.MAIN
        var ui = BackPackFormUi(
            iranRows = iranRows, abroadRows = abroadRows,
            iranId = iran?.id ?: iranRows.singleOrNull { it.health != Health.SIGN_IN }?.id,
            abroadId = existing?.abroadId ?: maximus?.abroadId ?: abroadRows.singleOrNull { it.health != Health.SIGN_IN }?.id,
            role = existing?.role ?: pickedRole,
            transport = existing?.transport ?: com.example.panels.servers.tunnel.BackPackTransport.DEFAULT,
            preset = existing?.preset ?: com.example.panels.servers.tunnel.BackPackPreset.DEFAULT,
            tunnelPortText = existing?.tunnelPort?.toString().orEmpty(),
            portsText = existing?.ports?.joinToString(", ").orEmpty(),
            existing = existing != null,
            status = existing?.let { _state.value.bpStatus[bpKey(iran!!.id, it.role)] },
            proxyProtocol = existing?.proxyProtocol ?: false
        )
        if (existing == null) ui = withDefaults(ui)
        ui = withExit(ui)
        _state.update { it.copy(route = TunnelRoute.BackPack, backpack = ui, error = "") }
        if (existing != null && ui.status == null) checkBackPack(iran!!.id, existing.role)
    }

    /** Fills the tunnel port and the forwarded ports from what the app knows of both servers. */
    private fun withDefaults(ui: BackPackFormUi): BackPackFormUi {
        val iran = server(ui.iranId) ?: return ui
        val abroad = server(ui.abroadId) ?: return ui
        val busy = backpack.iranBusy(iran, ui.role, null)
        val port = com.example.panels.servers.ServerRandom.port(busy)
        return ui.copy(tunnelPortText = port.toString(),
            portsText = backpack.defaultPorts(iran, abroad, ui.role, null, port).joinToString(", "))
    }

    fun changeBackPack(next: BackPackFormUi) = _state.update { st ->
        val old = st.backpack
        val moved = old != null && !next.existing && (old.iranId != next.iranId || old.abroadId != next.abroadId || old.role != next.role)
        st.copy(backpack = withExit(if (moved) withDefaults(next) else next))
    }

    private fun withExit(ui: BackPackFormUi): BackPackFormUi {
        val iran = server(ui.iranId)
        val abroad = server(ui.abroadId)
        return ui.copy(tunnelExit = iran != null && abroad != null && backpack.exitTargetOf(iran, abroad) > 0)
    }

    fun installBackPack() {
        val ui = _state.value.backpack ?: return
        if (ui.stage == BackPackStage.RUNNING) return
        val iran = server(ui.iranId) ?: return
        val abroad = server(ui.abroadId) ?: return
        _state.update { it.copy(backpack = ui.copy(stage = BackPackStage.RUNNING, currentStep = 1, log = emptyList(), error = "")) }
        val progress = object : ActionProgress {
            override fun step(index: Int) = _state.update { st -> st.copy(backpack = st.backpack?.copy(currentStep = index)) }
            override fun log(line: String) = _state.update { st -> st.copy(backpack = st.backpack?.let { it.copy(log = (it.log + line).takeLast(80)) }) }
        }
        job = scope.launch {
            try {
                val previous = bpSpec(iran, ui.role)
                if (previous != null && previous.abroadId != abroad.id) error("This Iran server already has a BackPack ${ui.role.id} link to another server; remove it first")
                val port = ui.tunnelPortText.trim().takeIf { it.isNotEmpty() }?.let { requireNotNull(it.toIntOrNull()) { "The tunnel port must be a number" } }
                val ports = BackPackPort.parseUser(ui.portsText)
                val planned = backpack.plan(iran, abroad, ui.role, ui.transport, ui.preset, port, ports, previous, ui.proxyProtocol)
                val out = withContext(Dispatchers.IO) { backpack.install(iran, abroad, planned, progress) }
                save(out.abroad)
                val linked = afterBackPack(out.iran, out.spec, iran.tool(ui.role.toolId)?.profileId, progress)
                save(linked)
                val key = bpKey(out.iran.id, out.spec.role)
                _state.update { st ->
                    st.copy(
                        bpStatus = out.status?.let { st.bpStatus + (key to it) } ?: st.bpStatus,
                        backpack = st.backpack?.copy(stage = BackPackStage.DONE, currentStep = backpack.steps.size + 1, existing = true,
                            status = out.status, tunnelPortText = out.spec.tunnelPort.toString(), portsText = out.spec.ports.joinToString(", "))
                    )
                }
                success()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) {
                    _state.update { st -> st.copy(backpack = st.backpack?.copy(stage = BackPackStage.FAILED, error = "The setup was stopped")) }
                    throw e
                }
                _state.update { st -> st.copy(backpack = st.backpack?.copy(stage = BackPackStage.FAILED, error = e.message ?: "The setup stopped")) }
            }
        }
    }

    fun checkBackPack(iranId: String, role: BackPackRole) {
        val iran = server(iranId) ?: return
        val key = bpKey(iranId, role)
        if (key in _state.value.bpChecking) return
        _state.update { it.copy(bpChecking = it.bpChecking + key) }
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { backpack.status(iran, role) } }
            _state.update { st ->
                val status = r.getOrNull()
                st.copy(
                    bpChecking = st.bpChecking - key,
                    bpStatus = status?.let { st.bpStatus + (key to it) } ?: st.bpStatus,
                    backpack = st.backpack?.let { f ->
                        if (f.existing && f.iranId == iranId && f.role == role)
                            f.copy(status = status ?: f.status, error = r.exceptionOrNull()?.message.orEmpty()) else f
                    }
                )
            }
        }
    }

    private fun bpAction(busy: String, block: suspend (ManagedServer, BackPackSpec, ManagedServer) -> Unit) {
        val ui = _state.value.backpack ?: return
        val iran = server(ui.iranId) ?: return
        val spec = bpSpec(iran, ui.role) ?: return
        val abroad = server(spec.abroadId)
        if (ui.busy.isNotBlank()) return
        _state.update { st -> st.copy(backpack = st.backpack?.copy(busy = busy, error = "")) }
        job = scope.launch {
            try {
                block(iran, spec, abroad ?: iran)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { st -> st.copy(backpack = st.backpack?.copy(error = e.message ?: "The action failed")) }
            } finally {
                _state.update { st -> st.copy(backpack = st.backpack?.copy(busy = "")) }
            }
        }
    }

    fun backPackLogs() = bpAction("Reading logs…") { iran, spec, _ ->
        val lines = withContext(Dispatchers.IO) { backpack.logs(iran, spec.role) }
        _state.update { st -> st.copy(backpack = st.backpack?.copy(logs = lines)) }
    }

    /** Uninstalls the open BackPack tunnel from both servers (abroad first, so it stops dialling). */
    fun removeBackPack() = bpAction("Removing the BackPack tunnel…") { iranNow, spec, abroad ->
        var iran = iranNow
        // The balancer stops falling back to this link before it goes away.
        if (spec.role == BackPackRole.BACKUP) iran = runCatching { withContext(Dispatchers.IO) { manager.bpLink(iran, 0) } }.getOrDefault(iran)
        iran.tool(spec.role.toolId)?.profileId?.let { runCatching { deleteProfile(it) } }
        val abroadResult = if (abroad.id == iran.id) Result.failure<ManagedServer>(IllegalStateException("server abroad not found"))
            else runCatching { withContext(Dispatchers.IO) { backpack.uninstall(abroad, spec.role) } }
        if (abroad.id != iran.id) save(abroadResult.getOrElse { abroad.withoutTool(spec.role.toolId) })
        save(withContext(Dispatchers.IO) { backpack.uninstall(iran, spec.role) })
        _state.update { it.copy(route = TunnelRoute.None, backpack = null, bpStatus = it.bpStatus - bpKey(iran.id, spec.role)) }
        message(if (abroadResult.isSuccess) "BackPack tunnel removed from both servers" else "Removed in Iran; the server abroad did not answer, remove it there later")
    }

    /**
     * After a BackPack link was set up or changed: its phone profile (when it carries the tunnel's exit) and,
     * for the BACKUP link, the balancer's failover. Returns the Iran server to save.
     */
    private suspend fun afterBackPack(iranOut: ManagedServer, spec: BackPackSpec, oldProfile: String?, progress: ActionProgress?): ManagedServer {
        var iran = iranOut
        val tunnel = specOf(iran)?.takeIf { it.abroadId == spec.abroadId && it.exitPublicKey.isNotEmpty() }
        val tool = iran.tool(spec.role.toolId)
        if (tool != null) {
            if (spec.hasExit && tunnel != null) {
                val pid = runCatching { storeProfile(oldProfile, com.example.panels.servers.tunnel.TunnelConfigs.backPackProfile(tunnel, iran, spec.exitPort, spec.role)) }
                    .onFailure { progress?.log("The phone profile could not be saved: ${it.message.orEmpty().take(120)}") }.getOrNull()
                if (pid != null) { iran = iran.withTool(tool.copy(profileId = pid)); progress?.log("Phone profile added for this BackPack link") }
            } else if (oldProfile != null) runCatching { deleteProfile(oldProfile) }
        }
        if (spec.role == BackPackRole.BACKUP && tunnel != null) {
            val port = if (spec.hasExit) spec.exitPort else 0
            iran = runCatching { withContext(Dispatchers.IO) { manager.bpLink(iran, port) } }
                .onSuccess { progress?.log(if (port > 0) "Automatic failover to this link is on" else "Automatic failover is off for this link") }
                .onFailure { progress?.log("Automatic failover could not be set: ${it.message.orEmpty().take(160)}") }
                .getOrDefault(iran)
        }
        return iran
    }

    /**
     * After a tunnel install or update: BackPack links of the pair that do not carry the tunnel's exit yet
     * (set up before it existed) are updated to carry it, then get their profile and failover.
     */
    private suspend fun syncBackPack(iranNow: ManagedServer, abroad: ManagedServer, setupProgress: ActionProgress): ManagedServer {
        var iran = iranNow
        // Log lines only: the tunnel setup's own steps stay as they are.
        val progress = object : ActionProgress {
            override fun step(index: Int) = Unit
            override fun log(line: String) = setupProgress.log(line)
        }
        for (role in BackPackRole.entries) {
            val bp = bpSpec(iran, role)?.takeIf { it.abroadId == abroad.id } ?: continue
            if (bp.proxyProtocol) continue
            val oldProfile = iran.tool(role.toolId)?.profileId
            val spec = if (!bp.hasExit && backpack.exitTargetOf(iran, abroad) > 0) {
                progress.log("Updating the BackPack ${role.id} link to carry the tunnel's exit")
                val planned = backpack.plan(iran, abroad, role, bp.transport, bp.preset, bp.tunnelPort, bp.ports, bp)
                val out = withContext(Dispatchers.IO) { backpack.install(iran, abroad, planned, progress) }
                iran = out.iran; save(out.abroad)
                out.spec
            } else bp
            iran = afterBackPack(iran, spec, oldProfile, progress)
            save(iran)
        }
        return iran
    }

    // ------------------------------------------------------------------ replacing a server

    /**
     * Moves the tunnel of [iranId] from its Iran server or its server abroad ([side]) to [newId], a server
     * already added with its new address and sign-in, without losing anything: the same spec (UUIDs, short
     * ids, ports, forwards, rotation, web panel token, failover), the same REALITY key when the old server
     * still answers (so the phone or the other side needs no new one), BackPack links with their tokens,
     * and the history. The new server is set up and the other side re-pointed in one install; if it fails,
     * the other side is put back (the install's own rollback) and what reached the new server is removed,
     * so the old pair keeps running. [removeOld] uninstalls the tunnel from the old server afterwards.
     */
    fun replaceServer(iranId: String, side: ServerLocation, newId: String, removeOld: Boolean) {
        val iran = server(iranId) ?: return
        val spec = specOf(iran) ?: return
        val abroad = server(spec.abroadId) ?: return
        val fresh = server(newId) ?: return
        if (job?.isActive == true) return
        val old = if (side == ServerLocation.IRAN) iran else abroad
        val progress = object : ActionProgress {
            override fun step(index: Int) = Unit
            override fun log(line: String) = dashboard.external("Replacing ${old.displayName}…", line)
        }
        dashboard.external("Replacing ${old.displayName}…", "Moving the tunnel from ${old.displayName} to ${fresh.displayName}")
        job = scope.launch {
            try {
                require(fresh.location == side && fresh.canSignIn) { "Pick a signed-in server in the same place" }
                require(fresh.tool(ServerToolCatalog.MAXIMUS_TUNNEL) == null) { "${fresh.displayName} already has a tunnel" }
                val newIran = if (side == ServerLocation.IRAN) fresh else iran
                val newAbroad = if (side == ServerLocation.ABROAD) fresh else abroad
                progress.log("Checking ${newIran.displayName} and ${newAbroad.displayName}")
                val c = withContext(Dispatchers.IO) { manager.check(newIran, newAbroad) }
                save(c.iran); save(c.abroad)
                c.items.firstOrNull { !it.ok && it.blocking }?.let { error("${it.label}: ${it.detail}") }
                if (side == ServerLocation.IRAN) {
                    val busy = (c.iran.facts?.tcpPorts.orEmpty()) intersect (setOf(spec.entryPort) + spec.forwards.flatMap { it.ports })
                    require(busy.isEmpty()) { "Port ${busy.first()} is already used on ${fresh.displayName}; free it first" }
                }
                // Same REALITY key on the new server when the old one still answers.
                val key = withContext(Dispatchers.IO) { manager.readKey(old, side == ServerLocation.ABROAD) }
                if (key != null) {
                    withContext(Dispatchers.IO) { manager.writeKey(c.iran.takeIf { side == ServerLocation.IRAN } ?: c.abroad, side == ServerLocation.ABROAD, key) }
                    progress.log("Copied the REALITY key, so nothing else needs a new one")
                } else progress.log("The old server did not answer; the new one makes its own key and the other side takes it")
                val planned = manager.plan(c, spec.transports, spec.rotationHours, spec, spec.tuning, spec.watchdog, spec.forwards,
                    hardened = spec.hardened, webPanel = spec.webPanel, webPublic = spec.webPublic,
                    bpFailover = spec.bpFailover, bpFailoverPort = 0)
                    .copy(entrySni = spec.entrySni, exitSni = spec.exitSni, exitSnis = spec.exitSnis, spoof = spec.spoof,
                        exitPublicKey = spec.exitPublicKey, hyCertPem = spec.hyCertPem)
                val out = try {
                    withContext(Dispatchers.IO) { manager.install(c.iran, c.abroad, planned, false, progress) }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    progress.log("The new server failed; putting things back")
                    withContext(Dispatchers.IO) { runCatching { manager.uninstall(fresh, planned) } }
                    throw IllegalStateException("Nothing changed: ${e.message ?: "the setup failed"}", e)
                }
                val oldProfile = iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.profileId
                val profileId = storeProfile(oldProfile, out.profile)
                var savedIran = out.iran.withTool(out.iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!.copy(profileId = profileId))
                var savedAbroad = out.abroad
                // The old server's records: its tunnel (and, for an Iran server, its BackPack links) moved away.
                var oldSaved = old.withoutTool(ServerToolCatalog.MAXIMUS_TUNNEL)
                if (side == ServerLocation.IRAN) {
                    // BackPack links move with their tokens.
                    for (role in BackPackRole.entries) {
                        val bp = bpSpec(iran, role) ?: continue
                        oldSaved = oldSaved.withoutTool(role.toolId)
                        val oldBpProfile = iran.tool(role.toolId)?.profileId
                        val moved = runCatching {
                            val planned2 = backpack.plan(savedIran, savedAbroad, role, bp.transport, bp.preset, bp.tunnelPort, bp.ports,
                                bp.copy(iranId = savedIran.id), bp.proxyProtocol)
                            withContext(Dispatchers.IO) { backpack.install(savedIran, savedAbroad, planned2, progress) }
                        }.onFailure { progress.log("BackPack ${role.id} link was not moved: ${it.message.orEmpty().take(140)}") }.getOrNull()
                        if (moved != null) {
                            savedAbroad = moved.abroad
                            savedIran = afterBackPack(moved.iran, moved.spec, oldBpProfile, progress)
                        }
                        if (removeOld) withContext(Dispatchers.IO) { runCatching { backpack.uninstall(old, role) } }
                    }
                    dashboard.moveHistory(iran.id, savedIran.id)
                } else {
                    for (role in BackPackRole.entries) {
                        val bp = bpSpec(iran, role)?.takeIf { it.abroadId == abroad.id } ?: continue
                        oldSaved = oldSaved.withoutTool(role.toolId)
                        val moved = runCatching {
                            val planned2 = backpack.plan(savedIran, savedAbroad, role, bp.transport, bp.preset, bp.tunnelPort, bp.ports,
                                bp.copy(abroadId = savedAbroad.id), bp.proxyProtocol)
                            withContext(Dispatchers.IO) { backpack.install(savedIran, savedAbroad, planned2, progress) }
                        }.onFailure { progress.log("BackPack ${role.id} link was not moved: ${it.message.orEmpty().take(140)}") }.getOrNull()
                        if (moved != null) {
                            savedAbroad = moved.abroad
                            savedIran = afterBackPack(moved.iran, moved.spec, savedIran.tool(role.toolId)?.profileId, progress)
                        }
                        if (removeOld) withContext(Dispatchers.IO) { runCatching { backpack.uninstall(old, role) } }
                    }
                }
                save(savedIran); save(savedAbroad)
                if (removeOld) {
                    val r = withContext(Dispatchers.IO) { runCatching { manager.uninstall(old, spec) } }
                    progress.log(if (r.isSuccess) "Removed the tunnel from ${old.displayName}" else "${old.displayName} did not answer; remove the tunnel there later")
                }
                save(oldSaved)
                dashboard.external("")
                message("The tunnel now runs on ${fresh.displayName}")
                _state.update { it.copy(status = it.status - iranId) }
                if (side == ServerLocation.IRAN) openDashboard(savedIran.id) else dashboard.refresh()
            } catch (e: Exception) {
                dashboard.external("")
                if (e is kotlinx.coroutines.CancellationException) throw e
                dashboard.externalError(e.message ?: "The replacement failed; nothing changed")
            }
        }
    }

    fun closeBackPack() {
        if (_state.value.backpack?.stage == BackPackStage.RUNNING) return
        _state.update { it.copy(route = TunnelRoute.None, backpack = null) }
    }

    private fun ago(t: Long): String {
        val s = (System.currentTimeMillis() - t) / 1000
        return when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            else -> "${s / 3600} h ago"
        }
    }

    private fun duration(ms: Long): String {
        val m = (ms / 60_000).coerceAtLeast(0)
        return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }
}

/** "↑ 1.2 MB · ↓ 30 MB" for the bytes one path or forwarded port carried. */
internal fun trafficText(t: TunnelStatus.Traffic): String = "↑ ${bytesText(t.up)} · ↓ ${bytesText(t.down)}"

internal fun bytesText(b: Long): String = when {
    b >= 1L shl 30 -> "%.1f GB".format(java.util.Locale.US, b / 1073741824.0)
    b >= 1L shl 20 -> "%.1f MB".format(java.util.Locale.US, b / 1048576.0)
    b >= 1L shl 10 -> "%.0f KB".format(java.util.Locale.US, b / 1024.0)
    else -> "$b B"
}
