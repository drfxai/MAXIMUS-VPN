package com.example.manager.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.manager.core.MmAuth
import com.example.manager.core.MmCommands
import com.example.manager.core.MmFacts
import com.example.manager.core.MmHostKeyChanged
import com.example.manager.core.MmKeys
import com.example.manager.core.MmParsers
import com.example.manager.core.MmServer
import com.example.manager.core.MmSession
import com.example.manager.core.MmShell
import com.example.manager.core.MmSsh
import com.example.manager.core.MmSshError
import com.example.R
import com.example.manager.core.MmStore
import com.example.manager.core.MmTerminalBuffer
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
    val lastSavedId: String? = null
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
        val servers = runCatching { store.servers() }
        _state.update {
            it.copy(servers = servers.getOrDefault(emptyList()), storeError = servers.exceptionOrNull()?.message)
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
        stopLogs()
        closeTerminal()
        session?.close(); session = null
    }
}
