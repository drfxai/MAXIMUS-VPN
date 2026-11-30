package com.drfxai.maximus.desktop.win

import com.drfxai.maximus.core.store.DataProtector
import com.drfxai.maximus.core.store.PlainProtector
import com.drfxai.maximus.desktop.AppPaths
import java.io.File

/** Windows DPAPI (CryptProtectData, current user): node files are readable only by this Windows account. */
object DpapiProtector : DataProtector {
    override val id = "dpapi"
    private val entropy = "MAXIMUS VPN nodes v1".toByteArray()
    private const val UI_FORBIDDEN = 0x1

    override fun protect(plain: ByteArray): ByteArray =
        com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(plain, entropy, UI_FORBIDDEN, "MAXIMUS VPN", null)

    override fun unprotect(sealed: ByteArray): ByteArray =
        com.sun.jna.platform.win32.Crypt32Util.cryptUnprotectData(sealed, entropy, UI_FORBIDDEN, null)

    /** DPAPI on Windows; plain files elsewhere (development only). */
    fun forThisOs(): DataProtector = if (AppPaths.isWindows) this else PlainProtector
}

/** Starting the helper with administrator rights (one UAC prompt), and the commands around it. Pure where possible. */
object Elevation {
    /** PowerShell single-quoted literal. */
    fun psQuote(s: String): String = "'" + s.replace("'", "''") + "'"

    /** A Windows command-line argument, quoted per CommandLineToArgvW rules. */
    fun winArg(s: String): String {
        if (s.isNotEmpty() && s.none { it == ' ' || it == '\t' || it == '"' }) return s
        val sb = StringBuilder("\"")
        var backslashes = 0
        for (c in s) {
            when (c) {
                '\\' -> backslashes++
                '"' -> { sb.append("\\".repeat(backslashes * 2 + 1)).append('"'); backslashes = 0 }
                else -> { sb.append("\\".repeat(backslashes)).append(c); backslashes = 0 }
            }
        }
        sb.append("\\".repeat(backslashes * 2)).append('"')
        return sb.toString()
    }

    /** The helper's arguments; the control directory travels ASCII-safe (see HelperArgs). */
    fun helperArgs(controlDir: File, exitWhenIdle: Boolean): List<String> =
        com.drfxai.maximus.desktop.helper.HelperArgs.build(controlDir, exitWhenIdle)

    /** powershell.exe arguments that start [exe] elevated and hidden with [args]. */
    fun elevatedCommand(exe: String, args: List<String>): List<String> {
        val argLine = args.joinToString(" ") { winArg(it) }
        val script = "Start-Process -FilePath ${psQuote(exe)} -ArgumentList ${psQuote(argLine)} -Verb RunAs -WindowStyle Hidden"
        return listOf("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script)
    }

    /** Starts the helper elevated; false when there is no launcher (not packaged) or Windows refused. */
    fun startHelper(controlDir: File): Boolean {
        val exe = AppPaths.launcher ?: return false
        val p = ProcessBuilder(elevatedCommand(exe, helperArgs(controlDir, exitWhenIdle = true))).redirectErrorStream(true).start()
        p.inputStream.readAllBytes()
        return p.waitFor() == 0
    }

    const val TASK_NAME = "MAXIMUS VPN Helper"

    /** schtasks.exe arguments for a logon task that starts the helper with highest privileges (no UAC prompt later). */
    fun installTaskCommand(exe: String, controlDir: File): List<String> {
        val tr = (listOf(exe) + helperArgs(controlDir, exitWhenIdle = false)).joinToString(" ") { winArg(it) }
        return listOf("schtasks.exe", "/Create", "/F", "/TN", TASK_NAME, "/SC", "ONLOGON", "/RL", "HIGHEST", "/TR", tr)
    }

    fun removeTaskCommand(): List<String> = listOf("schtasks.exe", "/Delete", "/F", "/TN", TASK_NAME)

    fun run(command: List<String>): Pair<Int, String> {
        val p = ProcessBuilder(command).redirectErrorStream(true).start()
        val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
        return p.waitFor() to out.take(400)
    }
}

/** Start the app at sign-in (HKCU Run), minimized to the tray. */
object Autostart {
    private const val KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val NAME = "MAXIMUS VPN"

    fun command(exe: String): String = Elevation.winArg(exe) + " --minimized"

    fun isEnabled(): Boolean = AppPaths.isWindows && runCatching {
        com.sun.jna.platform.win32.Advapi32Util.registryValueExists(com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER, KEY, NAME)
    }.getOrDefault(false)

    fun set(enabled: Boolean): Boolean {
        if (!AppPaths.isWindows) return false
        val exe = AppPaths.launcher ?: return false
        return runCatching {
            val hk = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            if (enabled) com.sun.jna.platform.win32.Advapi32Util.registrySetStringValue(hk, KEY, NAME, command(exe))
            else if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(hk, KEY, NAME))
                com.sun.jna.platform.win32.Advapi32Util.registryDeleteValue(hk, KEY, NAME)
            true
        }.getOrDefault(false)
    }
}
