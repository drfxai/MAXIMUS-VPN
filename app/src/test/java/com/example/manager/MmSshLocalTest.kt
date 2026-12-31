package com.example.manager

import com.example.manager.core.MmAuth
import com.example.manager.core.MmCommands
import com.example.manager.core.MmHostKeyChanged
import com.example.manager.core.MmKeys
import com.example.manager.core.MmParsers
import com.example.manager.core.MmServer
import com.example.manager.core.MmSsh
import com.example.manager.core.MmSshError
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.forward.AcceptAllForwardingFilter
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.shell.InteractiveProcessShellFactory
import org.apache.sshd.server.shell.ProcessShellCommandFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Maximus Manager's SSH against a real SSH server (Apache MINA SSHD) inside the test, running
 * commands with the machine's own `sh`. No network or remote server is used.
 */
class MmSshLocalTest {
    private lateinit var server: SshServer
    private val passwordTries = AtomicInteger()
    private val keyTypes = mutableListOf<String>()

    @Before
    fun start() {
        assumeTrue("needs a POSIX sh", File("/bin/sh").exists())
        val dir = Files.createTempDirectory("mm-sshd")
        server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(dir.resolve("hostkey.ser"))
            passwordAuthenticator = PasswordAuthenticator { user, pw, _ -> passwordTries.incrementAndGet(); user == "tester" && pw == "pw-123456" }
            publickeyAuthenticator = PublickeyAuthenticator { user, key, _ -> synchronized(keyTypes) { keyTypes += key.algorithm }; user == "tester" }
            commandFactory = ProcessShellCommandFactory.INSTANCE
            shellFactory = InteractiveProcessShellFactory.INSTANCE
            forwardingFilter = AcceptAllForwardingFilter.INSTANCE
            start()
        }
    }

    @After
    fun stop() { if (::server.isInitialized) server.stop(true) }

    private fun base(): MmServer {
        val fp = MmSsh.scanHostKey("127.0.0.1", server.port).fingerprint
        return MmServer(name = "local", host = "127.0.0.1", port = server.port, username = "tester", password = "pw-123456", hostKeySha256 = fp)
    }

    @Test
    fun scansHostKeyWithoutSigningIn() {
        val info = MmSsh.scanHostKey("127.0.0.1", server.port)
        assertTrue(info.fingerprint.startsWith("SHA256:"))
        assertTrue(info.type.isNotBlank())
        assertEquals(0, passwordTries.get())
        assertEquals(info.fingerprint, MmSsh.scanHostKey("127.0.0.1", server.port).fingerprint)
    }

    @Test
    fun runsScriptsStreamsLinesAndRedactsSecrets() {
        MmSsh.connect(base()).use { s ->
            val lines = mutableListOf<String>()
            val r = s.run("echo one\necho two 1>&2\necho 'pw is pw-123456'\nexit 3", 30_000, onLine = { lines += it })
            assertEquals(3, r.exitCode)
            assertTrue(lines.containsAll(listOf("one", "two")))
            assertFalse(r.output.contains("pw-123456"))
            assertFalse(lines.any { it.contains("pw-123456") })
            assertTrue(s.run("true").ok)
        }
    }

    @Test
    fun rawLinesWhenTheCallerRedacts() {
        MmSsh.connect(base()).use { s ->
            val lines = mutableListOf<String>()
            val r = s.run("echo 'pw is pw-123456'", 30_000, onLine = { lines += it }, redactLines = false)
            assertTrue(lines.any { it.contains("pw-123456") })
            assertFalse(r.output.contains("pw-123456"))
        }
    }

    @Test
    fun refusesAChangedHostKeyBeforeSendingThePassword() {
        val wrong = base().copy(hostKeySha256 = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        passwordTries.set(0)
        try {
            MmSsh.connect(wrong).close()
            fail("connected with a wrong host key")
        } catch (e: MmHostKeyChanged) {
            assertNotEquals(e.stored, e.presented)
            assertEquals(base().hostKeySha256, e.presented)
        }
        assertEquals("the password must never reach a server with a changed key", 0, passwordTries.get())
    }

    @Test
    fun wrongPasswordIsAnAuthError() {
        try {
            MmSsh.connect(base().copy(password = "nope-nope")).close()
            fail("signed in with a wrong password")
        } catch (e: MmSshError) {
            assertEquals(MmSshError.Kind.AUTH_PASSWORD, e.kind)
        }
    }

    @Test
    fun signsInWithAPhoneEd25519Key() {
        val key = MmKeys.generate(MmKeys.Type.ED25519)
        val keyed = base().copy(auth = MmAuth.KEY, password = "", privateKey = key.privateKeyPem, publicKey = key.publicKeyLine)
        MmSsh.connect(keyed).use { assertTrue(it.run("echo maximus-ok").output.contains("maximus-ok")) }
        assertTrue(keyTypes.toString(), keyTypes.any { it.contains("ed25519", true) || it.contains("EdDSA", true) || it == "Ed25519" })
    }

    @Test
    fun factsScriptRunsAndParsesOnThisMachine() {
        MmSsh.connect(base()).use { s ->
            // A busy CI machine (the release job runs tests beside lint and R8) can make the optional
            // probes slow; give the pass room, and on a miss say which section it was stuck in.
            val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val output = try {
                s.run(MmCommands.facts(), 120_000, onLine = { lines += it }).output
            } catch (e: MmSshError) {
                val sections = synchronized(lines) { lines.filter { it.startsWith("@@") } }
                throw AssertionError("facts script did not finish: ${e.message}; last section ${sections.lastOrNull() ?: "none"}; sections $sections", e)
            }
            val f = MmParsers.facts(output)
            val seen = output.lineSequence().filter { it.startsWith("@@") }.toList()
            assertTrue("facts script must reach @@END; sections $seen; bytes ${output.length}; tail <<${output.takeLast(1500)}>>", output.lineSequence().any { it == "@@END" })
            assertTrue(f.cpus >= 1)
            assertTrue(f.mem.totalKb > 0)
            assertTrue(f.kernel.isNotBlank())
            assertTrue(f.uptimeSec > 0)
        }
    }

    @Test
    fun factsBoundsEveryOptionalProbe() {
        val script = MmCommands.facts().lines()
        for (probe in listOf("ss -Htul", "systemctl list-units", "ufw status", "sshd -T", "apt-check ", "sudo -n true")) {
            val uses = script.filter { it.contains(probe) }
            assertTrue("$probe is missing", uses.isNotEmpty())
            assertTrue("$probe must run under lim: $uses", uses.all { line -> Regex("lim \\d+ [^;|&]*" + Regex.escape(probe)).containsMatchIn(line) })
        }
    }

    @Test
    fun forwardsALocalPortToTheServerLoopback() {
        ServerSocket(0).use { echo ->
            thread(isDaemon = true) {
                runCatching { echo.accept().use { c -> c.getOutputStream().write(c.getInputStream().read()); c.getOutputStream().flush() } }
            }
            MmSsh.connect(base()).use { s ->
                val local = s.forwardLocal(echo.localPort)
                Socket("127.0.0.1", local).use { c ->
                    c.soTimeout = 10_000
                    c.getOutputStream().write(42); c.getOutputStream().flush()
                    assertEquals(42, c.getInputStream().read())
                }
                s.stopForward(local)
            }
        }
    }

    @Test
    fun interactiveShell() {
        MmSsh.connect(base()).use { s ->
            val sh = s.openShell()
            sh.send("echo shell-$((40+2))\n")
            val out = StringBuilder()
            val deadline = System.currentTimeMillis() + 15_000
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline && !out.contains("shell-42")) {
                if (sh.input.available() > 0) out.append(String(buf, 0, sh.input.read(buf), Charsets.UTF_8)) else Thread.sleep(20)
            }
            sh.close()
            assertTrue(out.toString(), out.contains("shell-42"))
        }
    }
}
