package com.example.ui.panels.servers

import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerLogSanitizer
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.panel.HiddifyAdminApi
import com.example.panels.servers.panel.HiddifyBulk
import com.example.panels.servers.panel.HiddifyProtocolAdvisor
import com.example.panels.servers.panel.HiddifyWarp
import com.example.panels.servers.panel.HiddifyPanelProvider
import com.example.panels.servers.panel.HiddifyUsers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.OutputStream

enum class HiddifyTab { USERS, SERVER, PROTOCOLS, BACKUP }

/** A restore that was checked (dry run) and waits for the user's confirmation. */
data class HiddifyRestorePlan(
    val serverFile: String?,
    val phoneBackup: ByteArray?,
    val summary: HiddifyAdminApi.BackupSummary
) {
    override fun equals(other: Any?) = other is HiddifyRestorePlan && other.serverFile == serverFile &&
        other.summary == summary && other.phoneBackup?.size == phoneBackup?.size
    override fun hashCode() = (serverFile?.hashCode() ?: 0) * 31 + summary.hashCode()
}

data class HiddifyUiState(
    val serverId: String? = null,
    val tab: HiddifyTab = HiddifyTab.USERS,
    val page: HiddifyAdminApi.UsersPage? = null,
    val loading: Boolean = false,
    val busy: String = "",
    val error: String = "",
    val query: String = "",
    val filter: HiddifyUsers.Filter = HiddifyUsers.Filter.ALL,
    /** The user-link domain links are built on; the panel's own address by default. */
    val linkBase: String? = null,
    val stats: HiddifyAdminApi.SystemStats? = null,
    val protocols: List<HiddifyAdminApi.ProtocolSwitch>? = null,
    val protocolEdits: Map<String, Boolean> = emptyMap(),
    /** apply_config or reinstall: what saved protocol switches still need before they take effect. */
    val pendingApply: String? = null,
    val backups: List<HiddifyAdminApi.BackupFile>? = null,
    val restorePlan: HiddifyRestorePlan? = null,
    val nowMs: Long = System.currentTimeMillis(),
    /** Selection mode on the users list (bulk actions for resellers). */
    val selecting: Boolean = false,
    val selected: Set<String> = emptySet(),
    val telegram: HiddifyAdminApi.TelegramState? = null,
    /** The bot's @username, known after the token was saved from this screen (never the token). */
    val telegramBot: String? = null,
    /** DNS-tunnel links per user page, only for users whose links were opened and only when the panel lists any. */
    val tunnelLinks: Map<String, List<HiddifyAdminApi.TunnelLink>> = emptyMap(),
    /** Hiddify's server-side WARP, read over SSH (null until read). */
    val warp: HiddifyWarp.State? = null,
    val warpOutcome: HiddifyWarp.Outcome? = null,
    val warpLoading: Boolean = false
)

/**
 * The Hiddify panel on the phone: users (list, search, create, edit, enable, reset, delete, links),
 * the server's load, protocol switches and backups, all over Hiddify's own admin API v2. The admin
 * link is read from the encrypted server store, recovered over SSH when missing, and only ever sent
 * to its own origin ([HiddifyAdminApi]).
 */
class HiddifyManagerController(
    private val scope: CoroutineScope,
    private val servers: () -> List<ManagedServer>,
    private val save: (ManagedServer) -> Unit,
    private val message: (String) -> Unit,
    private val api: () -> HiddifyAdminApi,
    /** Reads the admin link from the server over SSH (Hiddify's current.json); returns the server with it stored. */
    private val recoverAdmin: (ManagedServer) -> ManagedServer,
    /** Adds a subscription to this phone's Nodes; returns how many configs were added. */
    private val importSubscription: suspend (String, String) -> Int,
    /** Reads Hiddify's server-side WARP over SSH; null where SSH is not available. */
    private val warpRead: ((ManagedServer) -> HiddifyWarp.State)? = null,
    /** Tries WARP endpoints on the server over SSH, keeping the first that works. */
    private val warpTry: ((ManagedServer, List<String>) -> HiddifyWarp.Outcome)? = null
) {
    private val _state = MutableStateFlow(HiddifyUiState())
    val state: StateFlow<HiddifyUiState> = _state.asStateFlow()
    private var job: Job? = null

    private fun server(): ManagedServer? = servers().firstOrNull { it.id == _state.value.serverId }

    fun open(serverId: String) {
        if (_state.value.serverId != serverId) _state.value = HiddifyUiState(serverId = serverId)
        refreshUsers()
    }

    fun close() {
        job?.cancel(); job = null
        _state.value = HiddifyUiState()
    }

    fun selectTab(tab: HiddifyTab) {
        _state.update { it.copy(tab = tab, error = "") }
        when (tab) {
            HiddifyTab.USERS -> if (_state.value.page == null) refreshUsers()
            HiddifyTab.SERVER -> refreshStats()
            HiddifyTab.PROTOCOLS -> if (_state.value.protocols == null) refreshProtocols()
            HiddifyTab.BACKUP -> if (_state.value.backups == null) refreshBackups()
        }
    }

    fun setQuery(q: String) = _state.update { it.copy(query = q.take(80)) }
    fun setFilter(f: HiddifyUsers.Filter) = _state.update { it.copy(filter = f) }
    fun setLinkBase(base: String) = _state.update { it.copy(linkBase = base) }
    fun clearError() = _state.update { it.copy(error = "") }

    fun visibleUsers(): List<HiddifyAdminApi.User> = _state.value.let { s ->
        HiddifyUsers.select(s.page?.users.orEmpty(), s.query, s.filter, s.nowMs)
    }

    fun links(user: HiddifyAdminApi.User): HiddifyAdminApi.UserLinks? {
        val s = _state.value
        val domains = s.page?.linkDomains.orEmpty()
        val base = domains.firstOrNull { it.base == s.linkBase }?.base ?: domains.firstOrNull()?.base ?: return null
        return runCatching { HiddifyAdminApi.links(base, user.uuid, user.name) }.getOrNull()
    }

    // ------------------------------------------------------------------ plumbing

    private suspend fun adminUrl(): String {
        val s = server() ?: error("This server is no longer saved")
        HiddifyPanelProvider.validatedAdminUrl(s.tool(ServerToolCatalog.HIDDIFY)?.settings?.get(HiddifyPanelProvider.K_ADMIN_URL))?.let { return it }
        val updated = withContext(Dispatchers.IO) { recoverAdmin(s) }
        save(updated)
        return HiddifyPanelProvider.validatedAdminUrl(updated.tool(ServerToolCatalog.HIDDIFY)?.settings?.get(HiddifyPanelProvider.K_ADMIN_URL))
            ?: error("Hiddify returned no valid HTTPS admin link")
    }

    private fun fail(e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        _state.update { it.copy(error = ServerLogSanitizer.redact(e.message ?: "The action failed").take(400)) }
    }

    /** One read at a time; it does not block actions. */
    private fun load(block: suspend (String) -> Unit) {
        if (_state.value.loading) return
        _state.update { it.copy(loading = true, error = "") }
        scope.launch {
            try { block(adminUrl()) } catch (e: Exception) { fail(e) } finally { _state.update { it.copy(loading = false) } }
        }
    }

    /** One change at a time; a change is never repeated by itself. */
    private fun act(busy: String, block: suspend (String) -> Unit) {
        if (_state.value.busy.isNotBlank()) return
        _state.update { it.copy(busy = busy, error = "") }
        job = scope.launch {
            try { block(adminUrl()) } catch (e: Exception) { fail(e) } finally { _state.update { it.copy(busy = "") } }
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun replaceUser(u: HiddifyAdminApi.User) = _state.update { s ->
        val page = s.page ?: return@update s
        s.copy(page = page.copy(users = page.users.map { if (it.uuid == u.uuid) u else it }.let { list ->
            if (list.any { it.uuid == u.uuid }) list else listOf(u) + list
        }), nowMs = System.currentTimeMillis())
    }

    // ------------------------------------------------------------------ users

    fun refreshUsers() = load { url ->
        val page = io { api().users(url) }
        _state.update { s ->
            s.copy(page = page, nowMs = System.currentTimeMillis(),
                linkBase = s.linkBase?.takeIf { b -> page.linkDomains.any { it.base == b } } ?: page.linkDomains.firstOrNull()?.base)
        }
    }

    /** The operation id is kept on the server record first, so a lost answer is recovered, not repeated. */
    fun createUser(name: String, days: Int, limitGb: Double, addToPhone: Boolean, onDone: (HiddifyAdminApi.User) -> Unit) = act("Creating user…") { url ->
        var s = server() ?: error("This server is no longer saved")
        val tool = requireNotNull(s.tool(ServerToolCatalog.HIDDIFY))
        val op = tool.settings[K_PENDING] ?: java.util.UUID.randomUUID().toString()
        s = s.withTool(tool.copy(settings = tool.settings + (K_PENDING to op)))
        save(s)
        val user = io { api().createUser(url, name, days, limitGb, op) }
        server()?.let { cur -> cur.tool(ServerToolCatalog.HIDDIFY)?.let { t -> save(cur.withTool(t.copy(settings = t.settings - K_PENDING))) } }
        replaceUser(user)
        message("User ${user.name} created")
        onDone(user)
        if (addToPhone) addUserToPhone(user)
    }

    fun updateUser(uuid: String, edit: HiddifyAdminApi.UserEdit, done: String, onDone: () -> Unit = {}) = act("Saving…") { url ->
        val user = io { api().updateUser(url, uuid, edit) }
        replaceUser(user)
        message(done)
        onDone()
    }

    fun setEnabled(user: HiddifyAdminApi.User, enable: Boolean) =
        updateUser(user.uuid, HiddifyAdminApi.UserEdit(enable = enable), if (enable) "${user.name} turned on" else "${user.name} turned off")

    fun resetUsage(user: HiddifyAdminApi.User) = updateUser(user.uuid, HiddifyAdminApi.UserEdit(resetUsage = true), "Usage of ${user.name} reset")

    fun resetDays(user: HiddifyAdminApi.User) = updateUser(user.uuid, HiddifyAdminApi.UserEdit(resetDays = true), "Days of ${user.name} restart at the next connection")

    fun deleteUser(user: HiddifyAdminApi.User, onDone: () -> Unit) = act("Deleting user…") { url ->
        io { api().deleteUser(url, user.uuid) }
        _state.update { s -> s.copy(page = s.page?.let { p -> p.copy(users = p.users.filterNot { it.uuid == user.uuid }) }) }
        message("${user.name} deleted")
        onDone()
    }

    /** Adds the user's subscription to this phone's Nodes (the panel's "auto" link, every protocol the panel has on). */
    fun addUserToPhone(user: HiddifyAdminApi.User) {
        val links = links(user) ?: return message("The panel has no user-link domain yet")
        scope.launch {
            runCatching { importSubscription("Hiddify ${user.name}".take(60), links.sub) }
                .onSuccess { message("Added to Nodes: $it configs. Test them before relying on them.") }
                .onFailure { fail(it) }
        }
    }

    // ------------------------------------------------------------------ server and protocols

    fun refreshStats() = load { url ->
        val stats = io { api().systemStats(url) }
        _state.update { it.copy(stats = stats) }
    }

    fun refreshProtocols() = load { url ->
        val list = io { api().protocols(url) }
        _state.update { it.copy(protocols = list, protocolEdits = emptyMap()) }
    }

    fun toggleProtocol(key: String, enabled: Boolean) = _state.update { s ->
        val original = s.protocols?.firstOrNull { it.key == key }?.enabled
        s.copy(protocolEdits = if (original == enabled) s.protocolEdits - key else s.protocolEdits + (key to enabled))
    }

    fun discardProtocols() = _state.update { it.copy(protocolEdits = emptyMap()) }

    fun saveProtocols() {
        val edits = _state.value.protocolEdits
        if (edits.isEmpty()) return
        act("Saving protocols…") { url ->
            val (list, mode) = io { api().setProtocols(url, edits) }
            _state.update { it.copy(protocols = list, protocolEdits = emptyMap(), pendingApply = mode.takeIf { m -> m != "nothing" } ?: it.pendingApply) }
            message(if (mode == "nothing") "Saved" else "Saved. Apply them so clients see the change.")
        }
    }

    /** Runs Hiddify's apply (or reinstall when a switch needs it). Connections drop for a moment. */
    fun applyNow() {
        val action = if (_state.value.pendingApply == "reinstall") "install" else "apply"
        act("Starting Hiddify $action…") { url ->
            val running = io { api().runningActions(url) }
            check(running.isEmpty()) { "Hiddify is still running: ${running.joinToString()}" }
            io { api().startApply(url, action) }
            _state.update { it.copy(pendingApply = null) }
            message("Hiddify is applying the change. It takes a few minutes; the panel may not answer meanwhile.")
        }
    }

    // ------------------------------------------------------------------ backups

    fun refreshBackups() = load { url ->
        val (list, telegram) = io { api().backupState(url) }
        _state.update { it.copy(backups = list, telegram = telegram) }
    }

    fun makeServerBackup() = act("Making a backup on the server…") { url ->
        val name = io { api().makeServerBackup(url) }
        val list = io { api().backups(url) }
        _state.update { it.copy(backups = list) }
        message("Backup $name kept on the server")
    }

    /** Saves a backup of the panel to a file the user picked. It holds every user and admin key. */
    fun saveBackupToPhone(open: () -> OutputStream?) = act("Downloading backup…") { url ->
        val bytes = io { (open() ?: error("Could not open the file")).use { api().downloadBackup(url, it) } }
        message("Backup saved (${HiddifyUsers.gb(bytes / 1024.0 / 1024.0 / 1024.0)}). Keep it private: it holds every user and admin key.")
    }

    fun planRestore(serverFile: String?, phoneBackup: ByteArray?) = act("Checking the backup…") { url ->
        val (summary, _) = io { api().prepareRestore(url, serverFile, phoneBackup, HiddifyAdminApi.RestoreOptions(false, false, false), dryRun = true) }
        _state.update { it.copy(restorePlan = HiddifyRestorePlan(serverFile, phoneBackup, summary)) }
    }

    fun cancelRestore() = _state.update { it.copy(restorePlan = null) }

    /** Restores the confirmed plan, then Hiddify reinstalls itself. A changed admin path is recovered over SSH next time. */
    fun runRestore(options: HiddifyAdminApi.RestoreOptions) {
        val plan = _state.value.restorePlan ?: return
        act("Restoring… Hiddify reinstalls itself afterwards") { url ->
            val (_, token) = io { api().prepareRestore(url, plan.serverFile, plan.phoneBackup, options, dryRun = false) }
            io { api().runRestore(url, requireNotNull(token)) }
            if (plan.summary.adminPathChanges && options.settings) forgetAdminUrl()
            _state.update { it.copy(restorePlan = null, page = null, protocols = null) }
            message("Restore started. Hiddify reinstalls itself now; give it a few minutes before refreshing.")
        }
    }

    // ------------------------------------------------------------------ minimal protocol set

    fun protocolAdvice(): HiddifyProtocolAdvisor.Advice? = _state.value.protocols?.let { HiddifyProtocolAdvisor.advise(it) }

    /** Turns off what the advisor found redundant (the user confirmed the list); the usual Apply step follows. */
    fun applyMinimalSet() {
        val edits = protocolAdvice()?.edits.orEmpty()
        if (edits.isEmpty()) return
        act("Turning off ${edits.size} protocols…") { url ->
            val (list, mode) = io { api().setProtocols(url, edits) }
            _state.update { it.copy(protocols = list, protocolEdits = emptyMap(), pendingApply = mode.takeIf { m -> m != "nothing" } ?: it.pendingApply) }
            message(if (mode == "nothing") "Saved" else "Saved. Apply them so clients see the change.")
        }
    }

    // ------------------------------------------------------------------ bulk users

    fun setSelecting(on: Boolean) = _state.update { it.copy(selecting = on, selected = if (on) it.selected else emptySet()) }

    fun toggleSelected(uuid: String) = _state.update { s ->
        s.copy(selected = if (uuid in s.selected) s.selected - uuid else (s.selected + uuid).take(HiddifyBulk.MAX_SELECTED).toSet())
    }

    fun selectAllShown() = _state.update { s ->
        val shown = visibleUsers().map { it.uuid }
        s.copy(selected = if (shown.isNotEmpty() && s.selected.containsAll(shown)) s.selected - shown.toSet()
            else (s.selected + shown).take(HiddifyBulk.MAX_SELECTED).toSet())
    }

    fun selectedUsers(): List<HiddifyAdminApi.User> = _state.value.let { s -> s.page?.users.orEmpty().filter { it.uuid in s.selected } }

    /** One confirmed action on the selected users; progress shows in the busy line, then the list is read again. */
    fun bulk(action: HiddifyAdminApi.BulkAction, days: Int = 0, gb: Double = 0.0) {
        val users = selectedUsers()
        if (users.isEmpty()) return
        act("Working… 0/${users.size}") { url ->
            val done = io { api().bulkAction(url, action, users, days, gb) { d, t -> _state.update { it.copy(busy = "Working… $d/$t") } } }
            val page = io { api().users(url) }
            _state.update { it.copy(page = page, selected = emptySet(), selecting = false, nowMs = System.currentTimeMillis()) }
            message("$done users updated")
        }
    }

    /**
     * Bulk create. The operation id is kept on the server record with its name and count, so the
     * same request after a lost answer resumes (one-by-one) or is caught by the name check (bulk).
     */
    fun bulkCreate(prefix: String, count: Int, days: Int, limitGb: Double, onDone: () -> Unit) = act("Creating users… 0/$count") { url ->
        var s = server() ?: error("This server is no longer saved")
        val tool = requireNotNull(s.tool(ServerToolCatalog.HIDDIFY))
        val key = "$count|${prefix.trim()}"
        val op = tool.settings[K_PENDING_BULK]?.split('|', limit = 2)?.takeIf { it.size == 2 && it[1] == key }?.get(0)
            ?: java.util.UUID.randomUUID().toString()
        s = s.withTool(tool.copy(settings = tool.settings + (K_PENDING_BULK to "$op|$key")))
        save(s)
        val result = io { api().bulkCreate(url, prefix, count, days, limitGb, op) { d, t -> _state.update { it.copy(busy = "Creating users… $d/$t") } } }
        server()?.let { cur -> cur.tool(ServerToolCatalog.HIDDIFY)?.let { t -> save(cur.withTool(t.copy(settings = t.settings - K_PENDING_BULK))) } }
        val page = io { api().users(url) }
        _state.update { it.copy(page = page, nowMs = System.currentTimeMillis()) }
        message(buildString {
            append("${result.created} users created")
            if (result.alreadyThere > 0) append(" (${result.alreadyThere} were already there)")
            if (result.activating) append(". The servers are still getting them; their links work in a minute or two.")
        })
        onDone()
    }

    // ------------------------------------------------------------------ Telegram bot

    /** Sends the token to the panel only; it is not kept by the app. */
    fun setTelegramToken(token: String, onDone: () -> Unit) = act("Connecting the bot…") { url ->
        val r = io { api().setTelegramBotToken(url, token) }
        val (_, telegram) = io { api().backupState(url) }
        _state.update { it.copy(telegram = telegram, telegramBot = r.username ?: it.telegramBot) }
        if (r.ok) { message(r.username?.let { "Bot @$it connected" } ?: "Bot connected"); onDone() }
        else error(r.error ?: "Hiddify could not reach the bot with this token")
    }

    fun telegramConnectLink(): String? {
        val bot = _state.value.telegramBot ?: return null
        val s = server() ?: return null
        val url = HiddifyPanelProvider.validatedAdminUrl(s.tool(ServerToolCatalog.HIDDIFY)?.settings?.get(HiddifyPanelProvider.K_ADMIN_URL)) ?: return null
        return runCatching { HiddifyAdminApi.telegramConnectLink(bot, url) }.getOrNull()
    }

    fun sendBackupToTelegram() = act("Sending a backup to Telegram…") { url ->
        io { api().sendBackupToTelegram(url) }
        message("Backup sent to your Telegram")
    }

    // ------------------------------------------------------------------ last-resort links

    /** Reads the user's DNS-tunnel links once per user page; shows nothing when the panel has none. */
    fun loadTunnelLinks(user: HiddifyAdminApi.User) {
        val page = links(user)?.page ?: return
        if (page in _state.value.tunnelLinks) return
        _state.update { it.copy(tunnelLinks = it.tunnelLinks + (page to emptyList())) }
        scope.launch {
            val list = runCatching { io { api().lastResortLinks(page) } }.getOrDefault(emptyList())
            _state.update { it.copy(tunnelLinks = it.tunnelLinks + (page to list)) }
        }
    }

    // ------------------------------------------------------------------ WARP endpoint (over SSH)

    val warpAvailable: Boolean get() = warpRead != null && warpTry != null

    fun refreshWarp() {
        val read = warpRead ?: return
        if (_state.value.warpLoading) return
        val s = server() ?: return
        _state.update { it.copy(warpLoading = true, error = "") }
        scope.launch {
            try {
                val st = io { read(s) }
                _state.update { it.copy(warp = st) }
            } catch (e: Exception) { fail(e) } finally { _state.update { it.copy(warpLoading = false) } }
        }
    }

    /** Tries the candidates on the server one by one; the first that carries WARP traffic stays. */
    fun tryWarpEndpoints(text: String) {
        val run = warpTry ?: return
        val ips = HiddifyWarp.candidates(text)
        if (ips.isEmpty()) { _state.update { it.copy(error = "Enter at least one public IPv4 endpoint") }; return }
        if (_state.value.busy.isNotBlank()) return
        val s = server() ?: return
        _state.update { it.copy(busy = "Trying ${ips.size} WARP endpoints on the server…", error = "", warpOutcome = null) }
        job = scope.launch {
            try {
                val out = io { run(s, ips) }
                _state.update { it.copy(warp = out.state, warpOutcome = out) }
                message(out.winner?.let { "WARP now uses $it" } ?: "No endpoint worked; the previous one was put back")
            } catch (e: Exception) { fail(e) } finally { _state.update { it.copy(busy = "") } }
        }
    }

    private fun forgetAdminUrl() {
        val s = server() ?: return
        val t = s.tool(ServerToolCatalog.HIDDIFY) ?: return
        save(s.withTool(t.copy(settings = t.settings - HiddifyPanelProvider.K_ADMIN_URL)))
    }

    companion object {
        /** The operation id of a user creation that has not been confirmed yet. */
        const val K_PENDING = "panel_pending_user"
        /** "<operation id>|<count>|<prefix>" of a bulk creation that has not been confirmed yet. */
        const val K_PENDING_BULK = "panel_pending_bulk"
    }
}
