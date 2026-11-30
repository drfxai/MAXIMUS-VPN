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

    fun run(args: Array<String>) {
        val controlDir = args.indexOf("--control-dir").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let(::File) ?: AppPaths.controlDir
        val exitWhenIdle = "--exit-when-idle" in args
        val token = File(controlDir, TOKEN_FILE).takeIf { it.isFile }?.readText()?.trim()
        require(!token.isNullOrEmpty() && token.length >= 32) { "no control token in $controlDir" }
        val log = LogBook()
        val runDir = File(controlDir.parentFile, "run").apply { mkdirs() }
        val manager = ConnectionManager(EngineFiles(AppPaths.engineDir), runDir, log)
        val lastRequest = AtomicLong(System.currentTimeMillis())
        val stop = CountDownLatch(1)
        log.add("helper", "helper started; engines in ${AppPaths.engineDir}; missing: ${EngineFiles(AppPaths.engineDir).missing()}")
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
