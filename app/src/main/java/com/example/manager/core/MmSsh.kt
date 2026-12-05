package com.example.manager.core

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class MmHostKeyChanged(val stored: String, val presented: String) :
    IllegalStateException("This server's SSH host key changed since you trusted it. Nothing was sent.")

class MmSshError(message: String, val kind: Kind = Kind.OTHER, val port: Int = 0) : IllegalStateException(message) {
    enum class Kind { AUTH_PASSWORD, AUTH_KEY, TIMEOUT, REFUSED, UNKNOWN_HOST, NO_HOST_KEY, NOT_READY, OTHER }
}

data class MmExecResult(val exitCode: Int, val output: String) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * SSH for Maximus Manager, on JSch (mwiede fork, BSD-3-Clause). Host keys are pinned: a session
 * only opens when the server shows the fingerprint the user confirmed, and the password or key is
 * never sent to a server whose key changed.
 */
object MmSsh {
    private val configured = AtomicBoolean(false)

    /**
     * Ed25519 keys (generation, loading and signing) use JSch's Bouncy Castle classes, since
     * Android's own crypto does not offer EdDSA on every supported release.
     */
    fun configureCrypto() {
        if (!configured.compareAndSet(false, true)) return
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        JSch.setConfig("keypairgen_fromprivate.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
    }

    data class HostKeyInfo(val fingerprint: String, val type: String)

    /** Reads the server's host key without signing in (no password or key is sent). */
    fun scanHostKey(host: String, port: Int, timeoutMs: Int = 12_000): HostKeyInfo {
        configureCrypto()
        repeat(2) { attempt ->
            val repo = RecordingRepository(expected = "")
            val session = JSch().apply { hostKeyRepository = repo }.getSession("maximus-probe", host, port).apply {
                setConfig("StrictHostKeyChecking", "yes")
                setConfig("PreferredAuthentications", "none")
                timeout = timeoutMs * (attempt + 1)
            }
            try {
                runCatching { session.connect(timeoutMs * (attempt + 1)) }
                if (repo.observed.isNotBlank()) return HostKeyInfo(repo.observed, repo.observedType)
            } finally {
                runCatching { session.disconnect() }
            }
        }
        throw MmSshError("$host:$port did not show an SSH host key. Check the address, the SSH port and the firewall.", MmSshError.Kind.NO_HOST_KEY, port)
    }

    fun connect(server: MmServer, portOverride: Int? = null, timeoutMs: Int = 25_000): MmSession {
        configureCrypto()
        if (server.hostKeySha256.isBlank()) throw MmSshError("Confirm this server's fingerprint first", MmSshError.Kind.NOT_READY)
        if (!server.canSignIn) throw MmSshError("Add the server's password or key first", MmSshError.Kind.NOT_READY)
        val port = portOverride ?: server.port
        val repo = RecordingRepository(server.hostKeySha256)
        val jsch = JSch().apply { hostKeyRepository = repo }
        if (server.auth == MmAuth.KEY) jsch.addIdentity("maximus-manager", server.privateKey.toByteArray(), null, null)
        val session = jsch.getSession(server.username, server.host, port).apply {
            if (server.auth == MmAuth.PASSWORD) setPassword(server.password)
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("PreferredAuthentications", if (server.auth == MmAuth.KEY) "publickey" else "password,keyboard-interactive")
            userInfo = PasswordOnlyUserInfo(server.password.takeIf { server.auth == MmAuth.PASSWORD })
            setServerAliveInterval(15_000)
            setServerAliveCountMax(6)
            timeout = timeoutMs
        }
        try {
            session.connect(timeoutMs)
            runCatching { session.timeout = 0 }
        } catch (e: Exception) {
            runCatching { session.disconnect() }
            if (repo.observed.isNotBlank() && MmHostKeys.verdict(server.hostKeySha256, repo.observed) == MmHostKeys.Verdict.CHANGED) {
                throw MmHostKeyChanged(server.hostKeySha256, repo.observed)
            }
            throw friendly(e, server, port)
        }
        return MmSession(session, server)
    }

    internal fun friendly(e: Exception, server: MmServer, port: Int): MmSshError {
        val msg = e.message.orEmpty()
        return when {
            msg.contains("Auth fail", true) || msg.contains("Auth cancel", true) ->
                if (server.auth == MmAuth.KEY) MmSshError("The server refused this key for '${server.username}'.", MmSshError.Kind.AUTH_KEY, port)
                else MmSshError("Sign-in failed: wrong user name or password, or password login is off.", MmSshError.Kind.AUTH_PASSWORD, port)
            msg.contains("timeout", true) || msg.contains("timed out", true) ->
                MmSshError("The server did not answer on port $port. Check the address, the SSH port and the cloud firewall.", MmSshError.Kind.TIMEOUT, port)
            msg.contains("refused", true) -> MmSshError("Port $port refused the connection. Is SSH running on that port?", MmSshError.Kind.REFUSED, port)
            msg.contains("UnknownHost", true) || e.cause is java.net.UnknownHostException || e is java.net.UnknownHostException ->
                MmSshError("The server name could not be found.", MmSshError.Kind.UNKNOWN_HOST, port)
            else -> MmSshError("Could not connect (${MmRedactor.redact(msg, listOf(server.password)).take(100)})", MmSshError.Kind.OTHER, port)
        }
    }

    private class PasswordOnlyUserInfo(private val password: String?) : UserInfo {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String? = password
        override fun promptPassword(message: String?): Boolean = password != null
        override fun promptPassphrase(message: String?): Boolean = false
        override fun promptYesNo(message: String?): Boolean = false
        override fun showMessage(message: String?) {}
    }

    /** Records what the server shows and accepts it only when it matches [expected]. */
    internal class RecordingRepository(private val expected: String) : HostKeyRepository {
        @Volatile var observed: String = ""
        @Volatile var observedType: String = ""

        override fun check(host: String?, key: ByteArray?): Int {
            if (key == null) return HostKeyRepository.CHANGED
            observed = MmHostKeys.fingerprint(key)
            observedType = keyType(key)
            return if (MmHostKeys.verdict(expected, observed) == MmHostKeys.Verdict.TRUSTED) HostKeyRepository.OK else HostKeyRepository.CHANGED
        }

        override fun add(hostkey: HostKey?, ui: UserInfo?) {}
        override fun remove(host: String?, type: String?) {}
        override fun remove(host: String?, type: String?, key: ByteArray?) {}
        override fun getKnownHostsRepositoryID(): String = "Maximus Manager pinned host keys"
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
    }

    /** The algorithm name at the start of an SSH public key blob (uint32 length + name). */
    internal fun keyType(blob: ByteArray): String {
        if (blob.size < 4) return ""
        val len = ((blob[0].toInt() and 0xff) shl 24) or ((blob[1].toInt() and 0xff) shl 16) or
            ((blob[2].toInt() and 0xff) shl 8) or (blob[3].toInt() and 0xff)
        if (len <= 0 || len > 64 || blob.size < 4 + len) return ""
        return String(blob, 4, len, Charsets.US_ASCII)
    }
}

/** A signed-in SSH session. Close it when done. */
class MmSession internal constructor(private val session: Session, val server: MmServer) : Closeable {
    val isConnected: Boolean get() = session.isConnected
    private val secrets = MmRedactor.secretsOf(server)

    fun redact(text: String) = MmRedactor.redact(text, secrets)

    /**
     * Runs [script] with `sh -s` (the script goes in on stdin, so it never shows in the server's
     * process list), streaming redacted output lines to [onLine]. When the account is not root, the
     * script gets `SUDO` set to `sudo -n` (after unlocking sudo with the account password when the
     * server was added with a password).
     *
     * With [redactLines] false, [onLine] gets the lines as the server wrote them; the caller then
     * redacts whatever it shows (an installer reads its own generated credentials from the output).
     * The returned output is always redacted.
     */
    fun run(
        script: String,
        timeoutMs: Long = 120_000,
        onLine: (String) -> Unit = {},
        cancelled: () -> Boolean = { false },
        redactLines: Boolean = true
    ): MmExecResult {
        val channel = session.openChannel("exec") as ChannelExec
        channel.setCommand("sh -s")
        channel.setInputStream(ByteArrayInputStream(MmCommands.withSudo(script, server).toByteArray(Charsets.UTF_8)))
        return pump(channel, timeoutMs, if (redactLines) { line -> onLine(redact(line)) } else onLine, cancelled)
    }

    /** Runs one short read-only command line (already validated by [MmCommands]). */
    fun exec(command: String, timeoutMs: Long = 60_000): MmExecResult = run(command, timeoutMs)

    private fun pump(channel: ChannelExec, timeoutMs: Long, onLine: (String) -> Unit, cancelled: () -> Boolean): MmExecResult {
        val stdout = channel.inputStream
        val stderr = channel.errStream
        val output = ByteArrayOutputStream()
        val lines = LineSplitter(onLine)
        try {
            channel.connect(15_000)
            val deadline = System.nanoTime() + timeoutMs * 1_000_000
            val buffer = ByteArray(8192)
            while (true) {
                var read = false
                for (stream in listOf(stdout, stderr)) {
                    while (stream.available() > 0) {
                        val n = stream.read(buffer, 0, minOf(buffer.size, stream.available()))
                        if (n > 0) {
                            read = true
                            if (output.size() < MAX_OUTPUT) output.write(buffer, 0, minOf(n, MAX_OUTPUT - output.size()))
                            lines.feed(String(buffer, 0, n, Charsets.UTF_8))
                        }
                    }
                }
                if (channel.isClosed && stdout.available() == 0 && stderr.available() == 0) break
                if (cancelled()) { lines.flush(); return MmExecResult(EXIT_CANCELLED, redact(output.toString("UTF-8"))) }
                if (System.nanoTime() > deadline) throw MmSshError("The server did not finish in time; check it before trying again")
                if (!read) Thread.sleep(40)
            }
            lines.flush()
            return MmExecResult(channel.exitStatus, redact(output.toString("UTF-8")))
        } finally {
            channel.disconnect()
        }
    }

    /** An interactive shell with a pseudo terminal, for the in-app terminal. */
    fun openShell(cols: Int = 80, rows: Int = 24): MmShell {
        val channel = session.openChannel("shell") as ChannelShell
        channel.setPtyType("xterm-256color", cols, rows, 0, 0)
        val input = channel.inputStream
        val output = channel.outputStream
        channel.connect(15_000)
        return MmShell(channel, input, output)
    }

    /** Forwards a free local port on the phone (127.0.0.1 only) to [remotePort] on the server's loopback. */
    fun forwardLocal(remotePort: Int, remoteHost: String = "127.0.0.1"): Int {
        require(remotePort in 1..65535)
        return session.setPortForwardingL("127.0.0.1", 0, remoteHost, remotePort)
    }

    fun stopForward(localPort: Int) { runCatching { session.delPortForwardingL("127.0.0.1", localPort) } }

    override fun close() { runCatching { session.disconnect() } }

    companion object {
        const val MAX_OUTPUT = 2 * 1024 * 1024
        const val EXIT_CANCELLED = -2
    }
}

/** The in-app terminal's shell channel. */
class MmShell internal constructor(private val channel: ChannelShell, val input: InputStream, private val output: OutputStream) : Closeable {
    val isOpen: Boolean get() = channel.isConnected && !channel.isClosed

    fun send(bytes: ByteArray) { output.write(bytes); output.flush() }

    fun send(text: String) = send(text.toByteArray(Charsets.UTF_8))

    fun resize(cols: Int, rows: Int) { runCatching { channel.setPtySize(cols, rows, 0, 0) } }

    override fun close() { runCatching { channel.disconnect() } }
}

/** Splits streamed text into lines. */
internal class LineSplitter(private val onLine: (String) -> Unit) {
    private val pending = StringBuilder()

    fun feed(chunk: String) {
        pending.append(chunk)
        while (true) {
            val nl = pending.indexOf("\n")
            if (nl < 0) break
            onLine(pending.substring(0, nl).trimEnd('\r'))
            pending.delete(0, nl + 1)
        }
        if (pending.length > 16_384) { onLine(pending.toString()); pending.setLength(0) }
    }

    fun flush() { if (pending.isNotEmpty()) { onLine(pending.toString().trimEnd('\r')); pending.setLength(0) } }
}
