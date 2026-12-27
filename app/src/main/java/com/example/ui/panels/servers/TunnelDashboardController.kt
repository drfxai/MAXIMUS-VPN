package com.example.ui.panels.servers

import com.example.panels.servers.ManagedServer
import com.example.panels.servers.RemoteShell
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.tunnel.BackPackRole
import com.example.panels.servers.tunnel.ServerBackup
import com.example.panels.servers.tunnel.SpeedTestResult
import com.example.panels.servers.tunnel.TunnelBackup
import com.example.panels.servers.tunnel.TunnelBackupStore
import com.example.panels.servers.tunnel.TunnelHistory
import com.example.panels.servers.tunnel.TunnelHistoryStore
import com.example.panels.servers.tunnel.TunnelManager
import com.example.panels.servers.tunnel.TunnelMetrics
import com.example.panels.servers.tunnel.TunnelOps
import com.example.panels.servers.tunnel.TunnelSpec
import com.example.panels.servers.tunnel.TunnelStatus
import com.example.panels.servers.tunnel.TunnelWeb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.crypto.SecretKey

/** What the tunnel dashboard shows. */
data class TunnelDashState(
    val iranId: String? = null,
    val metrics: TunnelMetrics? = null,
    val history: TunnelHistory = TunnelHistory(),
    val loading: Boolean = false,
    val error: String = "",
    val busy: String = "",
    val speed: List<SpeedTestResult>? = null,
    val speedRunning: Boolean = false,
    val speedPerPath: Boolean = false,
    val speedSize: Int = TunnelOps.SPEED_SIZES[1],
    val logSource: TunnelOps.LogSource = TunnelOps.LogSource.TUNNEL,
    val logAbroad: Boolean = false,
    val logs: List<String>? = null,
    val logsLoading: Boolean = false,
    /** Server id -> its backup archives, once listed. */
    val serverBackups: Map<String, List<ServerBackup>> = emptyMap(),
    val backupsLoading: Set<String> = emptySet(),
    val phoneBackups: List<TunnelBackup.Header> = emptyList(),
    /** The phone port the web panel is forwarded to while it is open. */
    val webLocalPort: Int? = null,
    val webToken: String? = null
)

/**
 * The Maximus Tunnel dashboard: a quick read of both servers every [REFRESH_MS] while it is open
 * (kept as history on the phone), the speed test, logs by source, the web panel, and backups on the
 * phone and on the servers. Path checks, restarts, rotation, updates and removal stay in
 * [TunnelController], which opens this screen.
 */
class TunnelDashboardController(
    private val scope: CoroutineScope,
    private val servers: () -> List<ManagedServer>,
    private val save: (ManagedServer) -> Unit,
    private val message: (String) -> Unit,
    private val manager: TunnelManager,
    private val history: TunnelHistoryStore?,
    private val backups: TunnelBackupStore?,
    /** The phone's own backup key in the Android Keystore; null where there is none. */
    private val keystoreKey: () -> SecretKey? = { null },
    private val openUrl: (String) -> Unit = {},
    /** Re-creates the phone's config of a restored tunnel; returns the new profile id. */
    private val restoreProfile: suspend (ManagedServer, TunnelSpec, ManagedServer) -> String? = { _, _, _ -> null }
) {
    private val _state = MutableStateFlow(TunnelDashState())
    val state: StateFlow<TunnelDashState> = _state.asStateFlow()
    private var poll: Job? = null
    private var webShell: RemoteShell? = null
    private var webClose: Job? = null

    private fun server(id: String?) = servers().firstOrNull { it.id == id }
    private fun specOf(s: ManagedServer?): TunnelSpec? = s?.tool(ServerToolCatalog.MAXIMUS_TUNNEL)?.let { TunnelSpec.fromSettings(it.settings) }
    private fun pair(): Triple<ManagedServer, TunnelSpec, ManagedServer?>? {
        val iran = server(_state.value.iranId) ?: return null
        val spec = specOf(iran) ?: return null
        return Triple(iran, spec, server(spec.abroadId))
    }

    fun spec(): TunnelSpec? = pair()?.second
    fun iran(): ManagedServer? = pair()?.first
    fun abroad(): ManagedServer? = pair()?.third

    fun open(iranId: String) {
        if (_state.value.iranId != iranId) closeWeb()
        _state.value = TunnelDashState(iranId = iranId, history = history?.let { runCatching { it.load(iranId) }.getOrNull() } ?: TunnelHistory(),
            phoneBackups = listPhoneBackups(iranId))
        poll?.cancel()
        poll = scope.launch {
            while (isActive) {
                refreshNow()
                delay(REFRESH_MS)
            }
        }
    }

    fun close() {
        poll?.cancel(); poll = null
        closeWeb()
        _state.value = TunnelDashState()
    }

    fun refresh() { scope.launch { refreshNow() } }

    private suspend fun refreshNow() {
        val (iran, _, abroad) = pair() ?: return
        if (_state.value.loading) return
        _state.update { it.copy(loading = true) }
        val r = runCatching { withContext(Dispatchers.IO) { manager.metrics(iran, abroad) } }
        val m = r.getOrNull()
        val h = if (m != null) history?.let { store -> runCatching { withContext(Dispatchers.IO) { store.add(iran.id, TunnelHistory.of(m)) } }.getOrNull() } else null
        _state.update { st ->
            if (st.iranId != iran.id) st else st.copy(loading = false, metrics = m ?: st.metrics,
                history = h ?: m?.let { st.history.add(TunnelHistory.of(it)) } ?: st.history,
                error = r.exceptionOrNull()?.message.orEmpty())
        }
    }

    /** Adds a full path check (from the tunnel page) to the history. */
    fun record(iranId: String, status: TunnelStatus) {
        val h = history?.let { runCatching { it.add(iranId, TunnelHistory.of(status)) }.getOrNull() } ?: return
        _state.update { if (it.iranId == iranId) it.copy(history = h) else it }
    }

    fun change(next: TunnelDashState) = _state.update {
        it.copy(speedPerPath = next.speedPerPath, speedSize = next.speedSize, logSource = next.logSource, logAbroad = next.logAbroad)
    }

    private fun busy(text: String, block: suspend (ManagedServer, TunnelSpec, ManagedServer?) -> Unit) {
        val (iran, spec, abroad) = pair() ?: return
        if (_state.value.busy.isNotBlank()) return
        _state.update { it.copy(busy = text, error = "") }
        scope.launch {
            try { block(iran, spec, abroad) } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _state.update { it.copy(error = e.message ?: "The action failed") }
            } finally { _state.update { it.copy(busy = "") } }
        }
    }

    // ------------------------------------------------------------------ speed test and logs

    fun speedTest() {
        val (iran, _, _) = pair() ?: return
        if (_state.value.speedRunning) return
        val st = _state.value
        _state.update { it.copy(speedRunning = true, error = "") }
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { manager.speedTest(iran, st.speedPerPath, st.speedSize) } }
            _state.update { it.copy(speedRunning = false, speed = r.getOrNull() ?: it.speed, error = r.exceptionOrNull()?.message.orEmpty()) }
        }
    }

    fun loadLogs() {
        val (iran, _, abroad) = pair() ?: return
        val st = _state.value
        val target = if (st.logAbroad) abroad ?: return else iran
        _state.update { it.copy(logsLoading = true, error = "") }
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { manager.logs(target, st.logSource) } }
            _state.update { it.copy(logsLoading = false, logs = r.getOrNull() ?: it.logs, error = r.exceptionOrNull()?.message.orEmpty()) }
        }
    }

    // ------------------------------------------------------------------ web panel

    fun setWeb(on: Boolean, public: Boolean, newToken: Boolean) = busy(if (on) "Setting up the web panel…" else "Turning the web panel off…") { iran, spec, _ ->
        closeWeb()
        val saved = withContext(Dispatchers.IO) { manager.setWeb(iran, spec, on, public, newToken) }
        save(saved)
        message(when {
            !on -> "Web panel turned off"
            newToken -> "The web panel has a new token; the old one no longer signs in"
            else -> "Web panel is on"
        })
        refreshNow()
    }

    /** Forwards a phone port to the loopback panel and opens it in the browser, signed in by the URL fragment. */
    fun openWeb() = busy("Opening the web panel…") { iran, spec, _ ->
        if (spec.webPublic) { openUrl(TunnelWeb.url(spec, iran.host) + "#t=" + spec.webToken); return@busy }
        val port = _state.value.webLocalPort ?: run {
            val (shell, local) = withContext(Dispatchers.IO) { manager.openWebForward(iran, spec) }
            webShell = shell
            _state.update { it.copy(webLocalPort = local) }
            webClose?.cancel()
            webClose = scope.launch { delay(WEB_FORWARD_MS); closeWeb() }
            local
        }
        openUrl("http://127.0.0.1:$port/#t=${spec.webToken}")
    }

    fun closeWeb() {
        webClose?.cancel(); webClose = null
        val s = webShell
        webShell = null
        if (s != null) scope.launch(Dispatchers.IO) { runCatching { s.close() } }
        _state.update { it.copy(webLocalPort = null) }
    }

    fun revealToken(show: Boolean) = _state.update { it.copy(webToken = if (show) spec()?.webToken else null) }

    // ------------------------------------------------------------------ server backups

    fun loadServerBackups(serverId: String) {
        val s = server(serverId) ?: return
        _state.update { it.copy(backupsLoading = it.backupsLoading + serverId) }
        scope.launch {
            val r = runCatching { withContext(Dispatchers.IO) { manager.serverBackups(s) } }
            _state.update { st -> st.copy(backupsLoading = st.backupsLoading - serverId,
                serverBackups = r.getOrNull()?.let { st.serverBackups + (serverId to it) } ?: st.serverBackups,
                error = r.exceptionOrNull()?.message.orEmpty()) }
        }
    }

    fun createServerBackup(serverId: String) = busy("Backing up the server…") { _, _, _ ->
        val s = server(serverId) ?: return@busy
        val name = withContext(Dispatchers.IO) { manager.createServerBackup(s) }
        message("Saved $name on ${s.displayName}")
        loadServerBackups(serverId)
    }

    fun deleteServerBackup(serverId: String, name: String) = busy("Deleting the backup…") { _, _, _ ->
        val s = server(serverId) ?: return@busy
        withContext(Dispatchers.IO) { manager.deleteServerBackup(s, name) }
        loadServerBackups(serverId)
    }

    fun restoreServerBackup(serverId: String, name: String) = busy("Putting the backup back…") { _, _, _ ->
        val s = server(serverId) ?: return@busy
        withContext(Dispatchers.IO) { manager.restoreServerBackup(s, name) }
        message("Restored $name on ${s.displayName}; the files before it were kept as a backup too")
        loadServerBackups(serverId)
        refreshNow()
    }

    // ------------------------------------------------------------------ phone backups

    /** This tunnel's backups first, newest first, then the others. */
    private fun listPhoneBackups(iranId: String?): List<TunnelBackup.Header> =
        runCatching { backups?.list().orEmpty() }.getOrDefault(emptyList())
            .let { list -> list.filter { it.iranId == iranId } + list.filter { it.iranId != iranId } }

    private fun reloadPhoneBackups() = _state.update { it.copy(phoneBackups = listPhoneBackups(it.iranId)) }

    /** Seals both servers of this tunnel and its history; [passphrase] null uses the phone's Keystore key. */
    fun createPhoneBackup(label: String, passphrase: CharArray?) = busy("Making the backup…") { iran, _, abroad ->
        val store = requireNotNull(backups) { "Backups are not available on this phone" }
        val list = listOfNotNull(iran, abroad)
        val hist = history?.let { runCatching { it.load(iran.id).toJson() }.getOrNull() }
        val text = withContext(Dispatchers.Default) {
            TunnelBackup.seal(TunnelBackup.Contents(list, if (hist != null) mapOf(iran.id to hist) else emptyMap()),
                label.ifBlank { "Backup" }, "${iran.displayName} → ${abroad?.displayName ?: "?"}", iran.id,
                if (passphrase != null) TunnelBackup.Mode.PASSPHRASE else TunnelBackup.Mode.KEYSTORE,
                passphrase = passphrase, keystoreKey = if (passphrase == null) keystoreKey() else null)
        }
        passphrase?.fill(' ')
        withContext(Dispatchers.IO) { store.save(text) }
        reloadPhoneBackups()
        message("Backup saved on this phone")
    }

    fun deletePhoneBackup(id: String) {
        runCatching { backups?.delete(id) }
        reloadPhoneBackups()
    }

    /** The sealed file to export (it stays encrypted). */
    fun exportText(id: String): String? = runCatching { backups?.read(id) }.getOrNull()

    fun importText(text: String) {
        val r = runCatching { requireNotNull(backups).save(text) }
        reloadPhoneBackups()
        message(if (r.isSuccess) "Backup imported" else r.exceptionOrNull()?.message ?: "Could not import the backup")
    }

    /**
     * Restores the phone's records of a backed-up tunnel: both servers (sign-in, settings, tokens) and
     * its history, then re-creates the phone's config. The servers themselves are not touched; use
     * Update to send the restored settings to them.
     */
    fun restorePhoneBackup(id: String, passphrase: CharArray?) = busy("Restoring the backup…") { _, _, _ ->
        val store = requireNotNull(backups) { "Backups are not available on this phone" }
        val text = withContext(Dispatchers.IO) { store.read(id) }
        val contents = withContext(Dispatchers.Default) { TunnelBackup.open(text, passphrase, keystoreKey()) }
        passphrase?.fill(' ')
        contents.servers.forEach { save(it) }
        contents.history.forEach { (iranId, json) ->
            TunnelHistory.fromJson(json).samples.forEach { s -> runCatching { history?.add(iranId, s) } }
        }
        val iran = contents.servers.firstOrNull { it.location == ServerLocation.IRAN && specOf(it) != null }
        val spec = specOf(iran)
        val abroad = contents.servers.firstOrNull { it.id == spec?.abroadId }
        if (iran != null && spec != null && abroad != null) {
            restoreProfile(iran, spec, abroad)?.let { pid ->
                save(iran.withTool(iran.tool(ServerToolCatalog.MAXIMUS_TUNNEL)!!.copy(profileId = pid)))
            }
        }
        message("Restored ${contents.servers.size} servers from the backup")
        reloadPhoneBackups()
    }

    // ------------------------------------------------------------------ replacing a server

    /** Servers that can take [side]'s place: signed in, on that side, not in this pair and without a tunnel of their own. */
    fun replaceCandidates(side: ServerLocation): List<ManagedServer> {
        val (iran, spec, abroad) = pair() ?: return emptyList()
        return servers().filter { s ->
            s.location == side && s.canSignIn && s.id != iran.id && s.id != spec.abroadId && s.id != abroad?.id &&
                s.tool(ServerToolCatalog.MAXIMUS_TUNNEL) == null
        }
    }

    /** Progress of work [TunnelController] runs for this tunnel (a server replacement). */
    fun external(busy: String, line: String? = null) = _state.update { st ->
        st.copy(busy = busy, logs = if (line == null) st.logs else (st.logs.orEmpty() + line).takeLast(60))
    }

    fun externalError(text: String) = _state.update { it.copy(error = text) }

    /** Keeps the history of a tunnel whose Iran server was replaced. */
    fun moveHistory(fromIranId: String, toIranId: String) {
        runCatching { history?.move(fromIranId, toIranId) }
    }

    /** BackPack tunnels of this pair, for the dashboard's links. */
    fun backPackRoles(): List<BackPackRole> {
        val iran = iran() ?: return emptyList()
        return BackPackRole.entries.filter { iran.tool(it.toolId) != null }
    }

    companion object {
        const val REFRESH_MS = 20_000L
        /** The SSH forward to the web panel closes after this long. */
        const val WEB_FORWARD_MS = 30 * 60_000L
    }
}
