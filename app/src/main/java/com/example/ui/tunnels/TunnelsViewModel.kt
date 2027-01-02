package com.example.ui.tunnels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.ConnectionState
import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ToolScript
import com.example.vpn.subscription.ConfigChannelFetcher
import com.example.vpn.tunnels.CarrierType
import com.example.vpn.tunnels.RelayAutopilot
import com.example.vpn.tunnels.RelayAutopilotScripts
import com.example.vpn.tunnels.SampleRing
import com.example.vpn.tunnels.TunnelHealth
import com.example.vpn.tunnels.TunnelItem
import com.example.vpn.tunnels.TunnelPrefsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Everything the Tunnels tab needs from the app, so the ViewModel is tested without Android ([TunnelsViewModelTest]).
 * The app's implementation is [AppTunnelsBackend].
 */
interface TunnelsBackend {
    val profiles: Flow<List<VlessProfile>>
    val connection: StateFlow<ConnectionState>
    val prefs: TunnelPrefsStore
    /** The owner's relays: Iran servers saved in Panels → Servers with a confirmed host key and a login. */
    fun ownerRelays(): List<ManagedServer>
    /** Runs [script] on [server] over the pinned SSH session; its `##RESULT` values. Throws with the server's reason. */
    suspend fun runOnRelay(server: ManagedServer, script: ToolScript): Map<String, String>
    fun carrierOf(profile: VlessProfile): CarrierType
    fun connect(profile: VlessProfile)
    fun disconnect()
    fun reconnect()
    suspend fun test(profiles: List<VlessProfile>): Map<String, ServerTestStatus>
    fun network(): String
    fun samples(id: String): List<Long>
    fun exportText(profile: VlessProfile): String
    fun recordTest(network: String, id: String, latencyMs: Long?, ok: Boolean)
    fun quarantineLeftMs(network: String, id: String): Long
    fun releaseQuarantine(network: String, id: String)
    fun channelSettings(): ConfigChannelFetcher.Settings
    fun saveChannelSettings(s: ConfigChannelFetcher.Settings)
    fun channelStatus(): ConfigChannelFetcher.Status
    /** Reads the signed config channel now; (ok, message). */
    suspend fun refreshChannel(): Pair<Boolean, String>
    /** Imports an XDRIVE direct config or `maximus-xdrive:` link; the reason on refusal. */
    suspend fun importXDrive(text: String): Result<String>
    fun now(): Long = System.currentTimeMillis()
}

data class RelayUi(
    val servers: List<Pair<String, String>> = emptyList(),
    val selectedId: String? = null,
    val loading: Boolean = false,
    val error: String? = null,
    /** "active", "inactive", "missing" (no autopilot on the server), or null before the first read. */
    val service: String? = null,
    val autopilot: RelayAutopilot? = null,
    val stale: Boolean = false,
    val log: List<String> = emptyList(),
    val readAt: Long = 0L
) {
    /** Owner-only actions are offered only when a relay of the owner's is configured on this phone. */
    val ownerConfigured: Boolean get() = servers.isNotEmpty()
}

/** Device → relay → carrier → exit, for the animated path diagram. */
data class PathDiagram(
    val relayName: String? = null,
    val carrier: CarrierType? = null,
    val carrierTag: String? = null,
    val exitName: String? = null,
    val live: Boolean = false,
    val viaRelay: Boolean = false
)

data class LogsUi(val title: String, val lines: List<String>, val loading: Boolean = false)

data class ChannelUi(
    val settings: ConfigChannelFetcher.Settings = ConfigChannelFetcher.Settings(),
    val status: ConfigChannelFetcher.Status = ConfigChannelFetcher.Status(),
    val running: Boolean = false
)

data class TunnelsUiState(
    val phone: List<TunnelItem> = emptyList(),
    val relayItems: List<TunnelItem> = emptyList(),
    val health: TunnelHealth = TunnelHealth.of(emptyList()),
    val relay: RelayUi = RelayUi(),
    val path: PathDiagram = PathDiagram(),
    val testing: Boolean = false,
    val busy: Set<String> = emptySet(),
    val message: String? = null,
    val logs: LogsUi? = null,
    val channel: ChannelUi = ChannelUi(),
    val xdriveDirect: Boolean = false,
    val network: String? = null,
    /** Local test results by profile id (latency ms, or null for failed). */
    val tested: Map<String, Long?> = emptyMap()
)

/**
 * The Tunnels tab (build 229): every tunnel path on the phone (the running session, the owner's relay/reverse
 * tunnels, XDRIVE, DNS/Soar) and, when the owner's relay is configured, its autopilot's paths, with the actions to
 * manage them. Phone actions: start / stop / restart, pin, park, test. Relay actions (owner only, over the pinned SSH
 * session of Panels → Servers): pin / unpin, park / unpark, bulk test, start / stop / restart of the path's own unit,
 * logs. The relay is re-read every [RELAY_REFRESH_MS] while the tab is open.
 */
class TunnelsViewModel(private val backend: TunnelsBackend) : ViewModel() {
    private val _state = MutableStateFlow(TunnelsUiState())
    val state: StateFlow<TunnelsUiState> = _state.asStateFlow()

    private val relaySamples = SampleRing(30)
    private var lastProfiles: List<VlessProfile> = emptyList()
    private var lastConnection: ConnectionState = ConnectionState()
    private var refreshJob: Job? = null

    init {
        val relays = runCatching { backend.ownerRelays() }.getOrDefault(emptyList())
        val chosen = backend.prefs.relayServerId()?.takeIf { id -> relays.any { it.id == id } } ?: relays.firstOrNull()?.id
        _state.update {
            it.copy(
                relay = RelayUi(servers = relays.map { s -> s.id to s.displayName }, selectedId = chosen),
                xdriveDirect = backend.prefs.xdriveDirect(),
                channel = runCatching { ChannelUi(backend.channelSettings(), backend.channelStatus()) }.getOrDefault(ChannelUi()),
                network = runCatching { backend.network() }.getOrNull()
            )
        }
        viewModelScope.launch {
            combine(backend.profiles, backend.connection) { p, c -> p to c }.collect { (p, c) ->
                lastProfiles = p
                lastConnection = c
                rebuildPhone()
            }
        }
    }

    /** Starts the periodic relay read (the screen calls it when shown). */
    fun startAutoRefresh() {
        if (refreshJob?.isActive == true || !_state.value.relay.ownerConfigured) return
        refreshJob = viewModelScope.launch {
            while (isActive) {
                refreshRelay()
                delay(RELAY_REFRESH_MS)
            }
        }
    }

    fun stopAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = null
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }
    fun closeLogs() = _state.update { it.copy(logs = null) }

    // ------------------------------------------------------------------ phone

    internal fun rebuildPhone() {
        val now = backend.now()
        val network = runCatching { backend.network() }.getOrDefault("other")
        val c = lastConnection
        val pinned = backend.prefs.pinned()
        val parked = backend.prefs.parked()
        val tested = _state.value.tested
        val active = c.activeProfile?.takeIf { c.isTunnelUp }
        val shown = lastProfiles.filter { p ->
            p.id == active?.id || p.id == pinned || p.id in parked || backend.carrierOf(p) in TUNNEL_CARRIERS
        }.let { list -> if (active != null && list.none { it.id == active.id }) listOf(active) + list else list }
        val items = shown.map { p ->
            val current = p.id == active?.id
            val q = backend.quarantineLeftMs(network, p.id)
            val status = when {
                p.id in parked -> TunnelItem.Status.PARKED
                current && c.status == com.example.data.model.ConnectionStatus.CONNECTED -> TunnelItem.Status.RUNNING
                current && c.status == com.example.data.model.ConnectionStatus.DEGRADED -> TunnelItem.Status.DEGRADED
                current -> TunnelItem.Status.TESTING
                q > 0 -> TunnelItem.Status.QUARANTINED
                p.id in tested && tested[p.id] == null -> TunnelItem.Status.DOWN
                p.id in tested -> TunnelItem.Status.STANDBY
                else -> TunnelItem.Status.IDLE
            }
            TunnelItem(
                id = "phone:${p.id}", name = p.name, source = TunnelItem.Source.PHONE, carrier = backend.carrierOf(p), status = status,
                latencyMs = if (current) c.pingMs else tested[p.id] ?: p.lastLatencyMs,
                throughputBps = if (current) c.downloadSpeedBps.takeIf { it > 0 }?.let { it * 8 } else null,
                uptimeS = if (current) c.connectedDurationSeconds.takeIf { it > 0 } else null,
                quarantineLeftS = (q / 1000).takeIf { it > 0 },
                pinned = p.id == pinned, parked = p.id in parked, current = current,
                lastError = if (current) c.errorMessage else null, profileId = p.id
            )
        }.sortedWith(compareByDescending<TunnelItem> { it.current }.thenByDescending { it.pinned }.thenBy { it.parked }
            .thenBy { it.carrier.ordinal }.thenBy { it.name.lowercase() })
        _state.update { s ->
            val all = items + s.relayItems
            s.copy(phone = items, health = TunnelHealth.of(all), network = network, path = diagram(items, s.relay))
        }
    }

    private fun profile(itemId: String): VlessProfile? = lastProfiles.firstOrNull { "phone:${it.id}" == itemId || it.id == itemId }
        ?: lastConnection.activeProfile?.takeIf { "phone:${it.id}" == itemId || it.id == itemId }

    fun start(itemId: String) {
        val p = profile(itemId) ?: return
        backend.releaseQuarantine(runCatching { backend.network() }.getOrDefault("other"), p.id)
        backend.connect(p)
        _state.update { it.copy(message = "Starting ${p.name}") }
    }

    fun stop() {
        backend.disconnect()
        _state.update { it.copy(message = "Stopping the tunnel") }
    }

    fun restart() {
        backend.reconnect()
        _state.update { it.copy(message = "Restarting the tunnel") }
    }

    fun togglePin(itemId: String) {
        val p = profile(itemId) ?: return
        backend.prefs.setPinned(if (backend.prefs.pinned() == p.id) null else p.id)
        rebuildPhone()
    }

    fun togglePark(itemId: String) {
        val p = profile(itemId) ?: return
        val now = backend.prefs.parked()
        backend.prefs.setParked(if (p.id in now) now - p.id else now + p.id)
        if (backend.prefs.pinned() == p.id && p.id !in now) backend.prefs.setPinned(null)
        rebuildPhone()
    }

    fun configText(itemId: String): String? = profile(itemId)?.let { runCatching { backend.exportText(it) }.getOrNull() }

    /** Tests every phone path that is not parked and not the running one (the running one reports its own ping). */
    fun testAll() = test(_state.value.phone.filter { !it.parked && !it.current }.mapNotNull { it.profileId })

    fun testOne(itemId: String) = profile(itemId)?.let { test(listOf(it.id)) }

    private fun test(ids: List<String>) {
        if (_state.value.testing || ids.isEmpty()) return
        val targets = lastProfiles.filter { it.id in ids }
        _state.update { it.copy(testing = true) }
        viewModelScope.launch {
            try {
                val network = runCatching { backend.network() }.getOrDefault("other")
                val results = backend.test(targets)
                val map = results.mapValues { (_, st) ->
                    when (st) {
                        is ServerTestStatus.Available -> st.latencyMs
                        is ServerTestStatus.Slow -> st.latencyMs
                        else -> null
                    }
                }
                results.forEach { (id, st) ->
                    if (st is ServerTestStatus.Idle || st is ServerTestStatus.Testing) return@forEach
                    backend.recordTest(network, id, map[id], map[id] != null)
                }
                val shown = map.filterKeys { id -> results[id] !is ServerTestStatus.Idle }
                _state.update { it.copy(testing = false, tested = it.tested + shown,
                    message = "${shown.values.count { v -> v != null }} of ${shown.size} paths answered") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(testing = false, message = e.message ?: "Test failed") }
            }
            rebuildPhone()
        }
    }

    // ------------------------------------------------------------------ relay (owner only)

    fun selectRelay(id: String) {
        if (_state.value.relay.servers.none { it.first == id }) return
        backend.prefs.setRelayServerId(id)
        _state.update { it.copy(relay = it.relay.copy(selectedId = id, autopilot = null, log = emptyList(), error = null)) }
        viewModelScope.launch { refreshRelay() }
    }

    private fun relayServer(): ManagedServer? {
        val id = _state.value.relay.selectedId ?: return null
        return backend.ownerRelays().firstOrNull { it.id == id }
    }

    suspend fun refreshRelay() {
        val server = relayServer() ?: return
        _state.update { it.copy(relay = it.relay.copy(loading = true, error = null)) }
        try {
            val r = backend.runOnRelay(server, RelayAutopilotScripts.read())
            val service = r["AP"]
            val ap = RelayAutopilot.parse(RelayAutopilotScripts.decode(r["AP_STATE"]))
                ?.copy(ownerParked = RelayAutopilot.parseParked(RelayAutopilotScripts.decode(r["AP_PARK"])))
            val log = RelayAutopilotScripts.decode(r["AP_LOG"]).lines().filter { it.isNotBlank() }.takeLast(120)
            val items = ap?.paths?.map { TunnelItem.ofRelay(it, ap) }.orEmpty()
            ap?.paths?.forEach { p -> if (p.ewmaBps > 0) relaySamples.add(p.tag, p.ewmaBps * 8) }
            val nowS = backend.now() / 1000
            _state.update { s ->
                val relay = s.relay.copy(loading = false, service = service, autopilot = ap, stale = ap?.stale(nowS) ?: false,
                    log = log, readAt = backend.now(),
                    error = if (service == "missing") "The autopilot is not installed on this server" else null)
                s.copy(relay = relay, relayItems = items, health = TunnelHealth.of(s.phone + items), path = diagram(s.phone, relay))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.update { it.copy(relay = it.relay.copy(loading = false, error = e.message ?: "Could not read the relay")) }
        }
    }

    fun relaySamples(tag: String): List<Long> = relaySamples.of(tag)

    fun phoneSamples(profileId: String): List<Long> = runCatching { backend.samples(profileId) }.getOrDefault(emptyList())

    /** Reads the relay now (the refresh button). */
    fun refreshRelayNow() {
        viewModelScope.launch { refreshRelay() }
    }

    private fun relayAction(key: String, label: String, script: () -> ToolScript) {
        val server = relayServer() ?: return
        if (key in _state.value.busy) return
        _state.update { it.copy(busy = it.busy + key) }
        viewModelScope.launch {
            try {
                backend.runOnRelay(server, script())
                _state.update { it.copy(message = label) }
                refreshRelay()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(message = e.message ?: "The relay refused the action") }
            } finally {
                _state.update { it.copy(busy = it.busy - key) }
            }
        }
    }

    private fun tagOf(itemId: String): String? = itemId.removePrefix("relay:").takeIf { itemId.startsWith("relay:") && RelayAutopilotScripts.validTag(it) }

    fun relayPin(itemId: String) {
        val tag = tagOf(itemId) ?: return
        val unpin = _state.value.relay.autopilot?.pin == tag
        relayAction("pin:$tag", if (unpin) "Unpinned $tag" else "Pinned $tag") { RelayAutopilotScripts.pin(if (unpin) null else tag) }
    }

    fun relayPark(itemId: String) {
        val tag = tagOf(itemId) ?: return
        val parked = _state.value.relay.autopilot?.ownerParked?.contains(tag) == true
        relayAction("park:$tag", if (parked) "Released $tag" else "Parked $tag") { RelayAutopilotScripts.park(tag, !parked) }
    }

    fun relayBulk(itemId: String? = null) {
        val tags = itemId?.let { listOfNotNull(tagOf(it)) }
            ?: _state.value.relay.autopilot?.paths?.filter { it.tierHold == null && !it.crashLooping }?.map { it.tag }.orEmpty()
        if (tags.isEmpty()) return
        relayAction("bulk:${itemId ?: "all"}", "Bulk test queued for ${tags.size} path(s)") { RelayAutopilotScripts.bulk(tags) }
    }

    /** start / stop / restart the unit behind a relay path; only a unit the autopilot's state names for a path. */
    fun relayUnit(itemId: String, verb: String) {
        val tag = tagOf(itemId) ?: return
        val unit = _state.value.relay.autopilot?.path(tag)?.unit ?: return
        if (unit !in (_state.value.relay.autopilot?.units ?: emptySet())) return
        relayAction("unit:$tag", "${verb.replaceFirstChar { it.uppercase() }}: $unit") { RelayAutopilotScripts.unit(unit, verb) }
    }

    fun relayLogs(itemId: String?) {
        val server = relayServer() ?: return
        val tag = itemId?.let(::tagOf)
        val unit = tag?.let { _state.value.relay.autopilot?.path(it)?.unit }
        if (unit == null) {
            _state.update { it.copy(logs = LogsUi("maximus-autopilot", it.relay.log)) }
            return
        }
        _state.update { it.copy(logs = LogsUi(unit, emptyList(), loading = true)) }
        viewModelScope.launch {
            try {
                val r = backend.runOnRelay(server, RelayAutopilotScripts.unitLog(unit))
                val lines = RelayAutopilotScripts.decode(r["AP_UNIT_LOG"]).lines().filter { it.isNotBlank() }
                _state.update { it.copy(logs = LogsUi(unit, lines)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(logs = LogsUi(unit, listOf(e.message ?: "Could not read the log"))) }
            }
        }
    }

    // ------------------------------------------------------------------ channel + XDRIVE direct

    fun saveChannel(dns: String, drive: String) {
        val driveId = if (drive.isBlank()) "" else com.example.vpn.subscription.SignedConfigChannel.driveIdFrom(drive)
        val dnsOk = dns.isBlank() || com.example.vpn.subscription.SignedConfigChannel.validDnsName(dns)
        if (driveId == null || !dnsOk) {
            _state.update { it.copy(message = if (!dnsOk) "Invalid DNS name" else "Invalid Google Drive link or file id") }
            return
        }
        val s = ConfigChannelFetcher.Settings(dns.trim(), driveId)
        backend.saveChannelSettings(s)
        _state.update { it.copy(channel = it.channel.copy(settings = s), message = "Channel saved") }
    }

    fun refreshChannel() {
        if (_state.value.channel.running) return
        _state.update { it.copy(channel = it.channel.copy(running = true)) }
        viewModelScope.launch {
            val (ok, msg) = try { backend.refreshChannel() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                false to (e.message ?: "Channel read failed") }
            _state.update { it.copy(channel = ChannelUi(backend.channelSettings(), backend.channelStatus(), false),
                message = if (ok) msg else "Channel: $msg") }
        }
    }

    fun setXdriveDirect(on: Boolean) {
        backend.prefs.setXdriveDirect(on)
        _state.update { it.copy(xdriveDirect = on) }
    }

    fun importXDrive(text: String) {
        viewModelScope.launch {
            val r = backend.importXDrive(text)
            _state.update { it.copy(message = r.fold({ n -> "Imported $n" }, { e -> e.message ?: "Not an XDRIVE config" })) }
        }
    }

    // ------------------------------------------------------------------ diagram

    private fun diagram(phone: List<TunnelItem>, relay: RelayUi): PathDiagram {
        val cur = phone.firstOrNull { it.current }
        val ap = relay.autopilot
        val viaRelay = cur != null && cur.carrier.domestic && cur.carrier != CarrierType.XDRIVE && cur.carrier != CarrierType.DNS &&
            cur.carrier != CarrierType.SOAR
        val relayPath = ap?.current?.let { ap.path(it) }
        val carrier = when {
            viaRelay && relayPath != null -> relayPath.carrier
            cur != null -> cur.carrier
            relayPath != null -> relayPath.carrier
            else -> null
        }
        return PathDiagram(
            relayName = if (viaRelay || (cur == null && relayPath != null)) relay.servers.firstOrNull { it.first == relay.selectedId }?.second ?: "Relay" else null,
            carrier = carrier,
            carrierTag = if (viaRelay || cur == null) relayPath?.tag else cur?.name,
            exitName = "Exit",
            live = cur?.status == TunnelItem.Status.RUNNING || (cur == null && relayPath?.live == true),
            viaRelay = viaRelay || (cur == null && relayPath != null)
        )
    }

    override fun onCleared() {
        stopAutoRefresh()
        super.onCleared()
    }

    companion object {
        const val RELAY_REFRESH_MS = 20_000L
        /** Carriers the tab lists even when not running: the tunnels the owner manages. */
        val TUNNEL_CARRIERS = setOf(CarrierType.REVERSE, CarrierType.RELAY, CarrierType.XDRIVE, CarrierType.DNS, CarrierType.SOAR)
    }
}
