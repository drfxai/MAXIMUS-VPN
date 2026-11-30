package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.IpcOp
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.helper.HelperLog
import java.io.File

/**
 * `MAXIMUS VPN.exe --selftest <result file> [--connect psiphon|lantern]` (CI on the installed app): starts the helper
 * exactly as the Connect button does (HelperClient: token, elevated launch via PowerShell RunAs, port file, IPC),
 * pings it, optionally runs an engine-only connect (no system tunnel), then shuts the helper down. Writes key=value
 * lines to the result file and exits 0 when the helper answered (and the engine check, if asked, carried traffic).
 */
object SelfTest {
    const val ARG = "--selftest"

    fun main(args: Array<String>) {
        val out = args.indexOf(ARG).let { args.getOrNull(it + 1) }?.let(::File) ?: File(AppPaths.userDir, "selftest.txt")
        val engine = args.indexOf("--connect").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }?.let(EngineId::fromKey)
        val lines = ArrayList<String>()
        fun note(k: String, v: Any?) { lines += "$k=$v"; runCatching { out.writeText(lines.joinToString("\n") + "\n") } }
        var ok = false
        try {
            note("launcher", AppPaths.launcher)
            note("control_dir", AppPaths.controlDir.absolutePath)
            val client = HelperClient()
            val ping = client.call(IpcOp.PING)
            note("helper_ping", ping.ok)
            note("helper_version", ping.status?.helperVersion)
            ok = ping.ok
            if (ok && engine != null) {
                client.call(IpcOp.CONNECT, ConnectRequest(false, Candidate(engine), killSwitch = false, engineCheckOnly = true))
                val deadline = System.currentTimeMillis() + 240_000
                var state: TunnelState? = null
                while (System.currentTimeMillis() < deadline) {
                    Thread.sleep(2000)
                    val s = client.call(IpcOp.STATUS, start = false).status ?: continue
                    state = s.state
                    if (state == TunnelState.CONNECTED || state == TunnelState.FAILED) {
                        note("engine_failure", s.failure?.let { "${it.code} ${it.detail.orEmpty().take(200)}" })
                        note("engine_exit_country", s.exit?.country)
                        break
                    }
                }
                note("engine_state", state)
                client.call(IpcOp.LOGS, start = false).logs.orEmpty().filter { "[helper]" in it || "[psiphon] started" in it || "exited" in it }
                    .takeLast(40).forEachIndexed { i, l -> note("log$i", l) }
                client.call(IpcOp.DISCONNECT, start = false)
                ok = state == TunnelState.CONNECTED
            }
            runCatching { client.call(IpcOp.SHUTDOWN, start = false) }
        } catch (t: Throwable) {
            note("error", (t.message ?: t.javaClass.simpleName).replace("\n", " | "))
            note("helper_error", HelperLog.readError(AppPaths.controlDir)?.replace("\n", " | "))
        }
        note("ok", ok)
        kotlin.system.exitProcess(if (ok) 0 else 1)
    }
}
