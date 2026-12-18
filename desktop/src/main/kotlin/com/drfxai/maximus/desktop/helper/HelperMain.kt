package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.ipc.IpcCodec
import com.drfxai.maximus.core.ipc.IpcOp
import com.drfxai.maximus.core.ipc.IpcResponse
import com.drfxai.maximus.core.ipc.IpcServer
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.AppPaths
import com.drfxai.maximus.desktop.win.Elevation
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

/**
 * The privileged helper: `MAXIMUS VPN.exe --helper --control-dir <dir> [--exit-when-idle]`, started elevated (UAC or
 * the optional logon task). It reads the token the UI wrote to <dir>/control.token, serves the IPC on a loopback
 * port it writes to <dir>/helper.port, and runs connections. With --exit-when-idle it exits after 10 minutes without
 * a request while not connected.
 */
object HelperMain {
    const val TOKEN_FILE = "control.token"
    const val PORT_FILE = "helper.port"
    private const val IDLE_EXIT_MS = 10 * 60 * 1000L

    /**
     * Entry point for `--helper`. Nothing may escape main: an uncaught exception makes the jpackage launcher show a
     * bare "Failed to launch JVM" box. Errors go to the helper log and to <control dir>/helper.error for the UI, and
     * the process ends with System.exit so the launcher shows nothing.
     */
    fun main(args: Array<String>) {
        noDnsCache()
        val controlDir = runCatching { HelperArgs.controlDir(args) }.getOrNull() ?: AppPaths.controlDir
        val code = try {
            HelperLog.append("${java.time.Instant.now()} helper ${com.drfxai.maximus.desktop.BuildInfo.VERSION} starting")
            runCatching { HelperLog.clearError(controlDir) }
            run(args, controlDir)
            0
        } catch (t: Throwable) {
            val logPath = HelperLog.file.absolutePath
            HelperLog.append("${java.time.Instant.now()} helper stopped: " + HelperLog.stackTrace(t))
            runCatching { File(controlDir, HelperLog.ERROR_FILE).writeText(HelperLog.errorNote(t, logPath), Charsets.UTF_8) }
            2
        }
        kotlin.system.exitProcess(code)
    }

    /**
     * The helper's checks must see the tunnel's DNS, never an answer the JVM cached before the tunnel came up (a
     * filtered network's block-page address made the YouTube check fail within seconds). Set before any lookup.
     */
    fun noDnsCache() {
        java.security.Security.setProperty("networkaddress.cache.ttl", "0")
        java.security.Security.setProperty("networkaddress.cache.negative.ttl", "0")
    }

    fun run(args: Array<String>, controlDir: File = HelperArgs.controlDir(args) ?: AppPaths.controlDir) {
        val exitWhenIdle = HelperArgs.EXIT_WHEN_IDLE in args
        val token = File(controlDir, TOKEN_FILE).takeIf { it.isFile }?.readText()?.trim()
        require(!token.isNullOrEmpty() && token.length >= 32) { "no control token in $controlDir" }
        val log = LogBook(fileSink = HelperLog.file)
        // Everything the elevated helper writes or later runs lives in the administrators-only %ProgramData% folder,
        // never in the user's %LOCALAPPDATA% (which any program running as the user could change between two starts).
        val secure = runCatching { SecureDirs.ensure { log.add("helper", it) }; true }
            .onFailure { log.add("helper", "could not secure ${SecureDirs.root}: ${it.message}; downloaded engines and updates are off") }
            .getOrDefault(false)
        val runDir = SecureDirs.run.apply { mkdirs() }
        val engineDir = engineDirFor(AppPaths.launcher, secure) { log.add("helper", it) }
        val store = EngineStore(SecureDirs.programs)
        val files = EngineFiles(engineDir, store.takeIf { secure })
        val manager = ConnectionManager(files, runDir, log, firewall = GatewayFirewall())
        // An Unlock DNS session that did not end cleanly (crash, power loss) left the adapters on the loopback forwarder.
        runCatching { DnsAdapters.restore(runDir, UnlockSession::powershell) }
        val lastRequest = AtomicLong(System.currentTimeMillis())
        val stop = CountDownLatch(1)
        log.add("helper", "helper started; engines in $engineDir; missing: ${files.missing()}")
        val server = IpcServer(token, { req ->
            lastRequest.set(System.currentTimeMillis())
            when (req.op) {
                IpcOp.PING, IpcOp.STATUS -> IpcResponse(true, status = manager.status())
                IpcOp.CONNECT -> req.connect?.let { IpcResponse(true, status = manager.connect(it)) } ?: IpcResponse(false, "missing connect request")
                IpcOp.DISCONNECT -> IpcResponse(true, status = manager.disconnect())
                IpcOp.VERIFY -> IpcResponse(true, status = manager.verify())
                IpcOp.LOGS -> IpcResponse(true, logs = log.tail(500))
                IpcOp.INSTALL_TASK -> {
                    val exe = AppPaths.launcher
                    // A highest-privilege logon task may only point at the installed (admin-writable) app, never at a
                    // portable copy in a user-writable folder.
                    if (exe == null || !installedUnderProgramFiles(exe)) IpcResponse(false, "only the installed (MSI) app can start the helper at logon")
                    else Elevation.run(Elevation.installTaskCommand(exe, controlDir)).let { (code, out) -> IpcResponse(code == 0, if (code == 0) null else out) }
                }
                IpcOp.REMOVE_TASK -> Elevation.run(Elevation.removeTaskCommand()).let { (code, out) -> IpcResponse(code == 0, if (code == 0) null else out) }
                IpcOp.SHUTDOWN -> { manager.disconnect(); stop.countDown(); IpcResponse(true) }
                IpcOp.ENGINES -> IpcResponse(true, engines = store.states())
                IpcOp.INSTALL_ENGINE, IpcOp.REMOVE_ENGINE -> {
                    val r = req.engine
                    when {
                        r == null -> IpcResponse(false, "missing engine request")
                        !secure -> IpcResponse(false, "the administrators-only engine folder is not available")
                        manager.status().state != TunnelState.IDLE && manager.status().state != TunnelState.FAILED ->
                            IpcResponse(false, "disconnect before changing engines")
                        else -> runCatching {
                            if (req.op == IpcOp.INSTALL_ENGINE) store.install(r.id, File(r.path ?: error("no file")))
                            else store.remove(r.id)
                            log.add("helper", "engine ${r.id} ${if (req.op == IpcOp.INSTALL_ENGINE) "installed" else "removed"}")
                            IpcResponse(true, engines = store.states())
                        }.getOrElse { IpcResponse(false, it.message ?: "engine change failed", engines = store.states()) }
                    }
                }
                IpcOp.INSTALL_UPDATE -> {
                    val r = req.update
                    when {
                        r == null -> IpcResponse(false, "missing update request")
                        !secure -> IpcResponse(false, "the administrators-only update folder is not available")
                        else -> runCatching {
                            val checked = UpdateInstaller.check(r, SecureDirs.staging, com.drfxai.maximus.desktop.BuildInfo.VERSION,
                                UpdateInstaller.publicKey(), com.drfxai.maximus.desktop.BuildInfo.BUILD, UpdateInstaller::authenticodeOf)
                            log.add("helper", "update V${checked.manifest.version}${checked.manifest.build?.let { " build $it" } ?: ""} verified (signed manifest, size, SHA-256, Authenticode); installing")
                            manager.disconnect()
                            UpdateInstaller.launch(checked.file)
                            // The installer replaces this program's files: answer, then exit.
                            Thread({ Thread.sleep(1500); stop.countDown() }, "update-exit").apply { isDaemon = true }.start()
                            IpcResponse(true)
                        }.getOrElse { IpcResponse(false, it.message ?: "update refused") }
                    }
                }
            }
        }).start()
        File(controlDir, PORT_FILE).writeText(server.port.toString())
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { manager.stopAll() } })
        while (!stop.await(15, java.util.concurrent.TimeUnit.SECONDS)) {
            val idle = System.currentTimeMillis() - lastRequest.get() > IDLE_EXIT_MS
            val state = manager.status().state
            if (exitWhenIdle && idle && (state == TunnelState.IDLE || state == TunnelState.FAILED)) break
        }
        manager.stopAll()
        server.close()
        File(controlDir, PORT_FILE).delete()
    }

    /**
     * The engines the helper runs: the installed app's own folder under Program Files (administrators-only), or for a
     * portable copy (a folder its user can change) a copy in the administrators-only folder, made at start.
     */
    fun engineDirFor(launcher: String?, secure: Boolean, log: (String) -> Unit): File {
        val bundled = AppPaths.engineDir
        if (!AppPaths.isWindows || (launcher != null && installedUnderProgramFiles(launcher))) return bundled
        if (!secure) { log("portable copy: the administrators-only folder is not available; engines run from $bundled"); return bundled }
        return runCatching { SecureDirs.bundledCopy(bundled, log) }.getOrElse { log("portable copy: ${it.message}; engines run from $bundled"); bundled }
    }

    fun installedUnderProgramFiles(exe: String): Boolean {
        val roots = listOfNotNull(System.getenv("ProgramFiles"), System.getenv("ProgramW6432")).map { File(it).canonicalPath.lowercase() + File.separator }
        val path = runCatching { File(exe).canonicalPath.lowercase() }.getOrNull() ?: return false
        return roots.any { path.startsWith(it) }
    }

    /** The UI side: the token it shares with the helper, created once. */
    fun ensureToken(controlDir: File): String {
        val f = File(controlDir, TOKEN_FILE)
        f.takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.length >= 32 }?.let { return it }
        val t = IpcCodec.newToken()
        f.writeText(t)
        return t
    }
}
