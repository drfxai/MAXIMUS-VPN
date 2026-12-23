package com.example.manager.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.manager.cloud.MmCloudflare
import com.example.manager.cloud.MmCloudflareError
import com.example.manager.cloud.MmPanelHealth
import com.example.manager.core.MmAuth
import com.example.manager.core.MmCloudflareDeploy
import com.example.manager.core.MmCommands
import com.example.manager.core.MmFacts
import com.example.manager.core.MmHostKeyChanged
import com.example.manager.core.MmInstall
import com.example.manager.core.MmKeys
import com.example.manager.core.MmParsers
import com.example.manager.core.MmRedactor
import com.example.manager.core.MmServer
import com.example.manager.core.MmSession
import com.example.manager.core.MmShell
import com.example.manager.core.MmSsh
import com.example.manager.core.MmSshError
import com.example.manager.core.MmStore
import com.example.manager.core.MmTerminalBuffer
import com.example.manager.install.MmCheck
import com.example.manager.install.MmClientLinks
import com.example.manager.install.MmInstallOptions
import com.example.manager.install.MmInstallParser
import com.example.manager.install.MmInstallPlans
import com.example.manager.install.MmPreflight
import com.example.manager.install.MmRecipe
import com.example.manager.install.MmSecrets
import com.example.manager.install.MmServerConfigs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class MmTrustPrompt(val draft: MmServer, val fingerprint: String, val keyType: String)

data class MmKeyChangedPrompt(val serverId: String, val stored: String, val presented: String)

data class MmUiState(
    val servers: List<MmServer> = emptyList(),
    val busy: Boolean = false,
    val busyLabel: String = "",
    val error: String? = null,
    val message: String? = null,
    val facts: Map<String, MmFacts> = emptyMap(),
    val factsLoading: Set<String> = emptySet(),
    val trust: MmTrustPrompt? = null,
    val keyChanged: MmKeyChangedPrompt? = null,
    val actionLog: List<String> = emptyList(),
    val logLines: List<String> = emptyList(),
    val logsFollowing: Boolean = false,
    val terminal: List<String> = emptyList(),
    val terminalOpen: Boolean = false,
    val storeError: String? = null,
    val lastSavedId: String? = null,
    val preflight: List<MmCheck> = emptyList(),
    val preflightFor: MmRecipe? = null,
    val installing: Boolean = false,
    val installStep: Int = 0,
    val installLog: List<String> = emptyList(),
    /** The install that just finished; its credentials are shown once. */
    val installResult: MmInstall? = null,
    val cfTokenSaved: Boolean = false,
    val cfAccounts: List<MmCloudflare.Account> = emptyList(),
    val cfDeploys: List<MmCloudflareDeploy> = emptyList(),
    val cfHealth: Map<String, MmPanelHealth> = emptyMap(),
    val cfLog: List<String> = emptyList(),
    val alertsOn: Boolean = false
)

class MaximusManagerViewModel(app: Application) : AndroidViewModel(app) {
    private val store = MmStore.forContext(app)
    private val _state = MutableStateFlow(MmUiState())
    val state: StateFlow<MmUiState> = _state.asStateFlow()

    private val sessionLock = Mutex()
    private var session: MmSession? = null
    private var logsJob: Job? = null
    private var logsSession: MmSession? = null
    private var terminalSession: MmSession? = null
    private var shell: MmShell? = null
    private val terminalBuffer = MmTerminalBuffer(maxLines = 1500)

    init { reload() }

    private fun reload() {
        val snapshot = runCatching { store.load() }
        _state.update {
            it.copy(servers = snapshot.getOrNull()?.servers.orEmpty(), storeError = snapshot.exceptionOrNull()?.message,
                cfDeploys = snapshot.getOrNull()?.cloudflare.orEmpty(), cfTokenSaved = !snapshot.getOrNull()?.cfToken.isNullOrBlank(),
                alertsOn = MmHealthAlerts.enabled(getApplication<Application>()))
        }
    }

    fun server(id: String?): MmServer? = _state.value.servers.firstOrNull { it.id == id }

    private fun t(id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    /** A localized message for an error thrown by the core. */
    private fun describe(e: Throwable): String = when (e) {
        is MmHostKeyChanged -> t(R.string.mm_err_host_key_changed)
        is MmSshError -> when (e.kind) {
            MmSshError.Kind.AUTH_PASSWORD -> t(R.string.mm_err_auth_password)
            MmSshError.Kind.AUTH_KEY -> t(R.string.mm_err_auth_key)
            MmSshError.Kind.TIMEOUT -> t(R.string.mm_err_timeout, e.port)
            MmSshError.Kind.REFUSED -> t(R.string.mm_err_refused, e.port)
            MmSshError.Kind.UNKNOWN_HOST -> t(R.string.mm_err_unknown_host)
            MmSshError.Kind.NO_HOST_KEY -> t(R.string.mm_err_no_host_key, e.port)
            else -> e.message.orEmpty()
        }
        is MmUserError -> e.message.orEmpty()
        is com.example.manager.cloud.MmNoWorkersSubdomain -> t(R.string.mm_cf_err_no_subdomain)
        is MmCloudflareError -> e.message.orEmpty()
        else -> e.message ?: e.javaClass.simpleName
    }

    /** An error whose message is already localized. */
    private class MmUserError(message: String) : IllegalStateException(message)

    private fun fail(id: Int, vararg args: Any): Nothing = throw MmUserError(t(id, *args))

    fun dismiss() = _state.update { it.copy(error = null, message = null) }

    private fun launchBusy(label: String, block: suspend () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, busyLabel = label, error = null, message = null) }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: Exception) {
                _state.update { it.copy(error = describe(e)) }
            } finally {
                _state.update { it.copy(busy = false, busyLabel = "") }
            }
        }
    }

    // ------------------------------------------------------------ servers

    /** Step 1 of adding or re-checking a server: read its host key, then ask the user to trust it. */
    fun checkHostKey(draft: MmServer) = launchBusy(t(R.string.mm_busy_reading_key)) {
        val info = MmSsh.scanHostKey(draft.host, draft.port)
        val existing = server(draft.id)
        if (existing != null && existing.hostKeySha256.isNotBlank() && existing.host == draft.host && existing.port == draft.port &&
            com.example.manager.core.MmHostKeys.verdict(existing.hostKeySha256, info.fingerprint) == com.example.manager.core.MmHostKeys.Verdict.TRUSTED
        ) {
            saveAndTest(draft.copy(hostKeySha256 = existing.hostKeySha256, hostKeyType = existing.hostKeyType))
        } else {
            _state.update { it.copy(trust = MmTrustPrompt(draft, info.fingerprint, info.type)) }
        }
    }

    fun cancelTrust() = _state.update { it.copy(trust = null) }

    /** Step 2: the user confirmed the fingerprint. Sign in once to check the login, then save. */
    fun confirmTrust() {
        val prompt = _state.value.trust ?: return
        _state.update { it.copy(trust = null) }
        launchBusy(t(R.string.mm_busy_signing_in)) { saveAndTest(prompt.draft.copy(hostKeySha256 = prompt.fingerprint, hostKeyType = prompt.keyType)) }
    }

    private suspend fun saveAndTest(server: MmServer) {
        MmSsh.connect(server).use { s ->
            val facts = MmParsers.facts(s.run(MmCommands.facts(), 60_000).output)
            store.upsert(server)
            reload()
            _state.update { it.copy(facts = it.facts + (server.id to facts), lastSavedId = server.id, message = t(R.string.mm_msg_saved, server.name)) }
        }
        dropSession(server.id)
    }

    fun consumeSaved() = _state.update { it.copy(lastSavedId = null) }

    fun delete(id: String) {
        dropSession(id)
        runCatching { store.remove(id) }.onFailure { e -> _state.update { it.copy(error = e.message) } }
        reload()
    }

    fun generateKey(type: MmKeys.Type): MmKeys.Generated = MmKeys.generate(type)

    /**
     * Adds the phone's [key] to the account's authorized_keys over the current (password) session,
     * checks that a fresh key sign-in works, and only then switches the server to key login.
     */
    fun switchToKey(id: String, key: MmKeys.Generated) = launchBusy(t(R.string.mm_busy_adding_key)) {
        val server = server(id) ?: fail(R.string.mm_err_not_found)
        if (!MmKeys.isPublicLine(key.publicKeyLine)) fail(R.string.mm_key_invalid)
        withSession(id) { s ->
            val r = s.run(
                """
                umask 077; mkdir -p "${'$'}HOME/.ssh"; touch "${'$'}HOME/.ssh/authorized_keys"
                grep -qxF ${MmCommands.quote(key.publicKeyLine)} "${'$'}HOME/.ssh/authorized_keys" || printf '%s\n' ${MmCommands.quote(key.publicKeyLine)} >> "${'$'}HOME/.ssh/authorized_keys"
                chmod 700 "${'$'}HOME/.ssh"; chmod 600 "${'$'}HOME/.ssh/authorized_keys"; echo added
                """.trimIndent()
            )
            if (!r.ok) fail(R.string.mm_err_key_rejected)
        }
        val keyed = server.copy(auth = MmAuth.KEY, privateKey = key.privateKeyPem, publicKey = key.publicKeyLine)
        val works = runCatching { MmSsh.connect(keyed).use { it.run("echo maximus-ok").output.contains("maximus-ok") } }.getOrDefault(false)
        if (!works) fail(R.string.mm_err_key_login_failed)
        store.upsert(keyed.copy(password = if (server.username == "root") "" else server.password))
        dropSession(id)
        reload()
        _state.update { it.copy(message = t(R.string.mm_msg_key_login)) }
    }

    fun trustChangedKey() {
        val p = _state.value.keyChanged ?: return
        val server = server(p.serverId) ?: return
        _state.update { it.copy(keyChanged = null) }
        runCatching { store.upsert(server.copy(hostKeySha256 = p.presented)) }
        reload()
        refresh(p.serverId)
    }

    fun dismissKeyChanged() = _state.update { it.copy(keyChanged = null) }

    // ------------------------------------------------------------ sessions

    private suspend fun <T> withSession(id: String, block: (MmSession) -> T): T = sessionLock.withLock {
        val server = server(id) ?: fail(R.string.mm_err_not_found)
        val current = session?.takeIf { it.isConnected && it.server.id == id && it.server == server }
        val s = current ?: run {
            session?.close()
            try {
                MmSsh.connect(server).also { session = it }
            } catch (e: MmHostKeyChanged) {
                _state.update { it.copy(keyChanged = MmKeyChangedPrompt(id, e.stored, e.presented)) }
                throw e
            }
        }
        block(s)
    }

    private fun dropSession(id: String) {
        val s = session
        if (s != null && s.server.id == id) { s.close(); session = null }
    }

    fun refresh(id: String) {
        if (id in _state.value.factsLoading) return
        _state.update { it.copy(factsLoading = it.factsLoading + id, error = null) }
        viewModelScope.launch {
            try {
                val facts = withContext(Dispatchers.IO) { withSession(id) { MmParsers.facts(it.run(MmCommands.facts(), 60_000).output) } }
                _state.update { it.copy(facts = it.facts + (id to facts)) }
            } catch (e: Exception) {
                _state.update { it.copy(error = describe(e)) }
            } finally {
                _state.update { it.copy(factsLoading = it.factsLoading - id) }
            }
        }
    }

    /** Runs a dashboard action and shows its output; refreshes the dashboard afterwards. */
    fun runAction(id: String, label: String, script: String, timeoutMs: Long = 10 * 60_000L, refreshAfter: Boolean = true) =
        launchBusy(label) {
            _state.update { it.copy(actionLog = listOf("$ $label")) }
            val r = withSession(id) { s -> s.run(script, timeoutMs, onLine = { line -> appendAction(line) }) }
            appendAction(if (r.ok) "✓" else "✗ exit ${r.exitCode}")
            if (!r.ok) _state.update { it.copy(error = t(R.string.mm_err_action_failed, label, r.exitCode)) }
            if (refreshAfter) withContext(Dispatchers.Main) { refresh(id) }
        }

    private fun appendAction(line: String) = _state.update { it.copy(actionLog = (it.actionLog + line).takeLast(600)) }

    fun clearActionLog() = _state.update { it.copy(actionLog = emptyList()) }

    fun reboot(id: String) = launchBusy(t(R.string.mm_busy_rebooting)) {
        withSession(id) { it.run(MmCommands.reboot(), 30_000) }
        dropSession(id)
        _state.update { it.copy(message = t(R.string.mm_msg_rebooting), facts = it.facts - id) }
    }

    /**
     * Moves SSH to [newPort] without ever locking the user out: SSH first listens on both ports,
     * the phone signs in again on the new one (with the same pinned host key), and only then is the
     * old port closed. If the new sign-in fails, the change is undone over the session that is
     * still open.
     */
    fun changeSshPort(id: String, newPort: Int) = launchBusy(t(R.string.mm_busy_ssh_port)) {
        val server = server(id) ?: fail(R.string.mm_err_not_found)
        val old = server.port
        _state.update { it.copy(actionLog = listOf("$ SSH port $old → $newPort")) }
        withSession(id) { s ->
            val staged = s.run(MmCommands.sshPortStage(old, newPort), 120_000, onLine = ::appendAction)
            if (!staged.ok) fail(R.string.mm_err_ssh_stage, newPort)
            appendAction(t(R.string.mm_log_ssh_verify, newPort))
            val verified = runCatching { MmSsh.connect(server, portOverride = newPort).use { it.run("echo maximus-ok").output.contains("maximus-ok") } }.getOrDefault(false)
            if (!verified) {
                appendAction(t(R.string.mm_log_ssh_undo, newPort))
                s.run(MmCommands.sshPortRevert(newPort), 120_000, onLine = ::appendAction)
                fail(R.string.mm_err_ssh_verify, newPort, old)
            }
            val done = s.run(MmCommands.sshPortFinalize(old, newPort), 120_000, onLine = ::appendAction)
            if (!done.ok) fail(R.string.mm_err_ssh_finalize, old, newPort)
        }
        store.upsert(server.copy(port = newPort))
        dropSession(id)
        reload()
        _state.update { it.copy(message = t(R.string.mm_msg_ssh_port, newPort)) }
    }

    // ------------------------------------------------------------ installers

    fun clearInstall() = _state.update { it.copy(preflight = emptyList(), preflightFor = null, installLog = emptyList(), installStep = 0, installResult = null) }

    /** Reads the server again and checks [recipe] against it. */
    fun preflight(id: String, recipe: MmRecipe, options: MmInstallOptions) = launchBusy(t(R.string.mm_busy_preflight)) {
        val facts = withSession(id) { MmParsers.facts(it.run(MmCommands.facts(), 60_000).output) }
        _state.update { it.copy(facts = it.facts + (id to facts), preflight = MmPreflight.check(recipe, facts, options), preflightFor = recipe) }
    }

    fun install(id: String, recipe: MmRecipe, options: MmInstallOptions) {
        if (_state.value.busy) return
        _state.update { it.copy(installing = true, installStep = 0, installLog = emptyList(), installResult = null) }
        launchBusy(t(R.string.mm_busy_installing, recipe.title)) {
            try {
                val server = server(id) ?: fail(R.string.mm_err_not_found)
                val facts = _state.value.facts[id] ?: fail(R.string.mm_err_preflight_first)
                if (MmPreflight.blocked(MmPreflight.check(recipe, facts, options))) fail(R.string.mm_err_preflight_failed)
                val plan = MmInstallPlans.plan(recipe, server, facts, options)
                val secrets = MmRedactor.secretsOf(server) + plan.secrets
                val parser = MmInstallParser()
                val r = withSession(id) { s ->
                    s.run(plan.script, plan.timeoutMs, onLine = { raw ->
                        val shown = parser.feed(raw)
                        if (shown != null) _state.update { it.copy(installLog = (it.installLog + MmRedactor.redact(shown, secrets)).takeLast(400)) }
                        if (parser.step != _state.value.installStep) _state.update { it.copy(installStep = parser.step) }
                    }, redactLines = false)
                }
                if (!r.ok) fail(R.string.mm_err_install_failed, recipe.title, r.exitCode)
                var installed = plan.finish(parser.results, parser.links)
                if (recipe == MmRecipe.XUI) installed = xuiFirstInbound(id, server, installed, options)
                store.addInstall(id, installed)
                reload()
                _state.update { it.copy(installResult = installed, message = t(R.string.mm_msg_installed, recipe.title)) }
            } finally {
                _state.update { it.copy(installing = false) }
                withContext(Dispatchers.Main) { refresh(id) }
            }
        }
    }

    /** Signs in to the new 3X-UI over the SSH session and creates its first VLESS + REALITY inbound. */
    private suspend fun xuiFirstInbound(id: String, server: MmServer, installed: MmInstall, o: MmInstallOptions): MmInstall {
        val panelPort = installed.secrets["panelPort"]?.toIntOrNull() ?: return installed
        val path = installed.secrets["webBasePath"].orEmpty()
        val uuid = MmSecrets.uuid(); val keys = MmSecrets.realityKeys(); val sid = MmSecrets.hex(8)
        return withSession(id) { s ->
            val local = s.forwardLocal(panelPort)
            try {
                val api = com.example.panels.XuiApiClient("http://127.0.0.1:$local/$path/", username = installed.secrets["username"].orEmpty(),
                    password = installed.secrets["password"].orEmpty())
                api.requireAccess()
                // Post-quantum keys come from the panel's own Xray, like the REALITY keys 3X-UI makes for itself.
                val pq = o.pq(MmRecipe.XUI)
                val vlessEnc = if (pq.vlessEncryption) api.newVlessEncryption() else null
                val mldsa = if (pq.mldsa65) api.newMldsa65() else null
                val (settings, stream, sniffing) = MmServerConfigs.xuiRealityInbound(uuid, keys, sid, o.realitySni, vlessEnc, mldsa)
                api.addInbound("maximus-reality", o.realityPort, "vless", settings, stream, sniffing)
                s.run(MmCommands.ufwRule(true, o.realityPort, MmCommands.Proto.TCP), 30_000)
                val encryption = vlessEnc?.second ?: "none"; val verify = mldsa?.second.orEmpty()
                installed.copy(ports = listOf("${o.realityPort}/tcp"),
                    secrets = installed.secrets + mapOf("uuid" to uuid, "realityPrivateKey" to keys.privateKey, "realityPublicKey" to keys.publicKey, "shortId" to sid) +
                        MmInstallPlans.pqSecrets(encryption, verify),
                    links = listOf(MmClientLinks.vlessReality(server.host, o.realityPort, uuid, keys.publicKey, sid, o.realitySni, "${MmInstallPlans.label(server)} · 3X-UI REALITY",
                        encryption = encryption, mldsa65Verify = verify)))
            } catch (e: Exception) {
                appendInstall(t(R.string.mm_log_xui_inbound_failed, e.message.orEmpty()))
                installed
            } finally {
                s.stopForward(local)
            }
        }
    }

    private fun appendInstall(line: String) = _state.update { it.copy(installLog = (it.installLog + line).takeLast(400)) }

    fun uninstall(id: String, install: MmInstall) = launchBusy(t(R.string.mm_busy_uninstalling, install.title)) {
        val script = MmInstallPlans.uninstall(install) ?: fail(R.string.mm_err_not_found)
        _state.update { it.copy(actionLog = listOf("$ uninstall ${install.title}")) }
        val r = withSession(id) { s -> s.run(script, 20 * 60_000L, onLine = { appendAction(it) }) }
        if (!r.ok) fail(R.string.mm_err_install_failed, install.title, r.exitCode)
        store.removeInstall(id, install.id)
        reload()
        _state.update { it.copy(message = t(R.string.mm_msg_uninstalled, install.title), installResult = null) }
        withContext(Dispatchers.Main) { refresh(id) }
    }

    /** Adds [links] to the app's own server list (the same import as pasting them). */
    fun importLinks(links: List<String>) = launchBusy(t(R.string.mm_busy_importing)) {
        val result = com.example.vpn.engine.UniversalImportEngine.importText(links.joinToString("\n"))
        val repo = com.example.RayApplication.instance.serverRepository
        val (inserted, duplicates) = repo.insertAllWithDeduplication(result.validProfiles)
        _state.update { it.copy(message = t(R.string.mm_msg_imported, inserted.size, duplicates.size + result.duplicateCount)) }
        if (result.validProfiles.isEmpty()) fail(R.string.mm_err_import_none)
    }

    // ------------------------------------------------------------ panels over SSH

    private var panelSession: MmSession? = null
    private val panelForwards = mutableMapOf<String, Int>()

    /**
     * Opens a panel that listens on the server's loopback: forwards a local port on the phone through
     * SSH and hands [open] the local address. The tunnel stays up while Maximus Manager is open.
     */
    fun openPanel(id: String, install: MmInstall, open: (String) -> Unit) = launchBusy(t(R.string.mm_busy_opening_panel)) {
        val url = java.net.URI(install.panelUrl)
        val remotePort = url.port.takeIf { it > 0 } ?: fail(R.string.mm_err_not_found)
        val server = server(id) ?: fail(R.string.mm_err_not_found)
        val s = panelSession?.takeIf { it.isConnected && it.server.id == id } ?: MmSsh.connect(server).also { panelSession?.close(); panelSession = it; panelForwards.clear() }
        val local = panelForwards.getOrPut("$id:$remotePort") { s.forwardLocal(remotePort) }
        val target = "http://127.0.0.1:$local${url.rawPath.orEmpty()}"
        withContext(Dispatchers.Main) { open(target) }
        _state.update { it.copy(message = t(R.string.mm_msg_panel_open, install.secrets["username"].orEmpty())) }
    }

    fun closePanels() { panelSession?.close(); panelSession = null; panelForwards.clear() }

    // ------------------------------------------------------------ Cloudflare (Maximus-Panel)

    private fun cloudflare(token: String = store.load().cfToken): MmCloudflare {
        if (token.isBlank()) fail(R.string.mm_cf_err_no_token)
        return try { MmCloudflare(token) } catch (e: IllegalArgumentException) { fail(R.string.mm_cf_err_token_format) }
    }

    /** Checks the token, then keeps it encrypted (Android Keystore) with the rest of the manager's data. */
    fun cfSaveToken(token: String) = launchBusy(t(R.string.mm_busy_cf_token)) {
        val cf = cloudflare(token.trim())
        cf.verify()
        val accounts = cf.accounts()
        if (accounts.isEmpty()) fail(R.string.mm_cf_err_no_accounts)
        store.setCloudflareToken(token.trim())
        reload()
        _state.update { it.copy(cfAccounts = accounts, message = t(R.string.mm_cf_msg_token_saved)) }
    }

    fun cfForgetToken() { store.setCloudflareToken(""); reload(); _state.update { it.copy(cfAccounts = emptyList()) } }

    fun cfLoadAccounts() = launchBusy(t(R.string.mm_busy_cf_token)) {
        val accounts = cloudflare().accounts()
        _state.update { it.copy(cfAccounts = accounts) }
    }

    private fun cfLog(line: String) = _state.update { it.copy(cfLog = (it.cfLog + line).takeLast(100)) }

    fun cfDeploy(account: MmCloudflare.Account, scriptName: String) = launchBusy(t(R.string.mm_busy_cf_deploy)) {
        val name = scriptName.trim().lowercase()
        if (!MmCloudflare.SCRIPT.matches(name)) fail(R.string.mm_cf_err_name)
        _state.update { it.copy(cfLog = emptyList()) }
        val cf = cloudflare()
        cfLog(t(R.string.mm_cf_log_download))
        val build = cf.latestPanel()
        val deploy = cf.deploy(account, name, build) { cfLog(it) }
        store.saveCloudflare(deploy)
        reload()
        cfLog(t(R.string.mm_cf_log_done, deploy.url))
        _state.update { it.copy(message = t(R.string.mm_cf_msg_deployed, build.version)) }
        cfCheckNow(deploy)
    }

    fun cfUpdate(deploy: MmCloudflareDeploy) = launchBusy(t(R.string.mm_busy_cf_update)) {
        _state.update { it.copy(cfLog = emptyList()) }
        val cf = cloudflare()
        cfLog(t(R.string.mm_cf_log_download))
        val build = cf.latestPanel()
        if (build.version == deploy.version) {
            _state.update { it.copy(message = t(R.string.mm_cf_msg_up_to_date, build.version)) }
        } else {
            val next = cf.update(deploy, build) { cfLog(it) }
            store.saveCloudflare(next)
            reload()
            _state.update { it.copy(message = t(R.string.mm_cf_msg_updated, build.version)) }
        }
        cfCheckNow(deploy)
    }

    fun cfCheck(deploy: MmCloudflareDeploy) = launchBusy(t(R.string.mm_busy_cf_check)) { cfCheckNow(deploy) }

    private fun cfCheckNow(deploy: MmCloudflareDeploy) {
        val h = MmCloudflare.check(MmCloudflare.defaultClient(), deploy.url)
        _state.update { it.copy(cfHealth = it.cfHealth + (deploy.url to h)) }
    }

    /** Forgets a deploy on this phone; the Worker stays in the user's Cloudflare account. */
    fun cfForget(deploy: MmCloudflareDeploy) { store.removeCloudflare(deploy.accountId, deploy.scriptName); reload() }

    fun setAlerts(on: Boolean) { MmHealthAlerts.setEnabled(getApplication<Application>(), on); reload() }

    // ------------------------------------------------------------ logs

    fun startLogs(id: String, unit: String?, follow: Boolean) {
        stopLogs()
        val server = server(id) ?: return
        val script = runCatching { MmCommands.journal(unit, 200, follow) }.getOrElse { e -> _state.update { it.copy(error = e.message) }; return }
        _state.update { it.copy(logLines = emptyList(), logsFollowing = follow, error = null) }
        logsJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val s = MmSsh.connect(server).also { logsSession = it }
                s.run(script, if (follow) 6 * 3_600_000L else 60_000L, onLine = { line ->
                    _state.update { st -> st.copy(logLines = (st.logLines + line).takeLast(2000)) }
                }, cancelled = { !isActive })
            } catch (e: Exception) {
                if (isActive) _state.update { it.copy(error = describe(e)) }
            } finally {
                logsSession?.close(); logsSession = null
                _state.update { it.copy(logsFollowing = false) }
            }
        }
    }

    fun stopLogs() {
        logsJob?.cancel(); logsJob = null
        logsSession?.close(); logsSession = null
        _state.update { it.copy(logsFollowing = false) }
    }

    // ------------------------------------------------------------ terminal

    fun openTerminal(id: String) {
        if (shell?.isOpen == true) return
        val server = server(id) ?: return
        terminalBuffer.clear()
        _state.update { it.copy(terminal = emptyList(), terminalOpen = true, error = null) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val s = MmSsh.connect(server).also { terminalSession = it }
                val sh = s.openShell(100, 32).also { shell = it }
                val buf = ByteArray(8192)
                while (isActive && sh.isOpen) {
                    val n = if (sh.input.available() > 0) sh.input.read(buf, 0, minOf(buf.size, sh.input.available())) else 0
                    if (n > 0) {
                        terminalBuffer.feed(String(buf, 0, n, Charsets.UTF_8))
                        _state.update { it.copy(terminal = terminalBuffer.lines(s::redact)) }
                    } else Thread.sleep(30)
                }
            } catch (e: Exception) {
                _state.update { it.copy(error = describe(e)) }
            } finally {
                closeTerminal()
            }
        }
    }

    fun terminalSend(text: String) {
        val sh = shell ?: return
        viewModelScope.launch(Dispatchers.IO) { runCatching { sh.send(text) } }
    }

    fun closeTerminal() {
        shell?.close(); shell = null
        terminalSession?.close(); terminalSession = null
        _state.update { it.copy(terminalOpen = false) }
    }

    override fun onCleared() {
        closePanels()
        stopLogs()
        closeTerminal()
        session?.close(); session = null
    }
}
