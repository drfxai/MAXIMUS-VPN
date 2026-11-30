package com.drfxai.maximus.desktop.win

import com.drfxai.maximus.core.net.ProxyState
import com.drfxai.maximus.core.net.SystemProxyPlan
import com.drfxai.maximus.desktop.AppPaths
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Windows System Proxy mode: points the current user's Internet Settings at the app's loopback proxy, after saving
 * what was there. The saved copy lives on disk (proxy-backup.json) so it is restored on Disconnect, on Exit, by a
 * shutdown hook, and on the next launch after a crash, but only while the settings are still ours.
 */
object SystemProxy {
    private const val KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings"
    private const val INTERNET_OPTION_SETTINGS_CHANGED = 39
    private const val INTERNET_OPTION_REFRESH = 37
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable private data class Backup(val saved: ProxyState, val port: Int)

    private interface WinInet : Library { fun InternetSetOptionW(h: Pointer?, option: Int, buf: Pointer?, len: Int): Boolean }
    private val wininet: WinInet? by lazy { if (AppPaths.isWindows) runCatching { Native.load("wininet", WinInet::class.java) }.getOrNull() else null }

    private val backupFile: File get() = File(AppPaths.userDir, "proxy-backup.json")

    private val hk get() = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER

    fun read(): ProxyState {
        if (!AppPaths.isWindows) return ProxyState()
        fun str(name: String) = runCatching {
            if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(hk, KEY, name)) com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(hk, KEY, name) else null
        }.getOrNull()
        val enable = runCatching {
            if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(hk, KEY, "ProxyEnable")) com.sun.jna.platform.win32.Advapi32Util.registryGetIntValue(hk, KEY, "ProxyEnable") else 0
        }.getOrDefault(0)
        return ProxyState(enable, str("ProxyServer"), str("ProxyOverride"), str("AutoConfigURL"))
    }

    private fun write(s: ProxyState) {
        if (!AppPaths.isWindows) return
        com.sun.jna.platform.win32.Advapi32Util.registrySetIntValue(hk, KEY, "ProxyEnable", s.proxyEnable)
        fun setOrDelete(name: String, v: String?) {
            if (v != null) com.sun.jna.platform.win32.Advapi32Util.registrySetStringValue(hk, KEY, name, v)
            else if (com.sun.jna.platform.win32.Advapi32Util.registryValueExists(hk, KEY, name)) com.sun.jna.platform.win32.Advapi32Util.registryDeleteValue(hk, KEY, name)
        }
        setOrDelete("ProxyServer", s.proxyServer)
        setOrDelete("ProxyOverride", s.proxyOverride)
        setOrDelete("AutoConfigURL", s.autoConfigUrl)
        wininet?.let { it.InternetSetOptionW(null, INTERNET_OPTION_SETTINGS_CHANGED, null, 0); it.InternetSetOptionW(null, INTERNET_OPTION_REFRESH, null, 0) }
    }

    /** Saves the current settings (once) and points Windows at 127.0.0.1:[port]. */
    @Synchronized fun apply(port: Int, iranDirect: Boolean): Boolean = runCatching {
        if (!backupFile.isFile) backupFile.writeText(json.encodeToString(Backup.serializer(), Backup(read(), port)))
        else backupFile.writeText(json.encodeToString(Backup.serializer(), json.decodeFromString(Backup.serializer(), backupFile.readText()).copy(port = port)))
        write(SystemProxyPlan.ours(port, iranDirect))
        true
    }.getOrDefault(false)

    /** Puts the saved settings back if they are still ours, and forgets the backup. Safe to call any time. */
    @Synchronized fun restore(): Boolean {
        val b = runCatching { json.decodeFromString(Backup.serializer(), backupFile.readText()) }.getOrNull() ?: return false
        val ok = runCatching {
            if (SystemProxyPlan.isOurs(read(), b.port)) write(SystemProxyPlan.restoreTarget(b.saved))
            true
        }.getOrDefault(false)
        if (ok) backupFile.delete()
        return ok
    }

    /** On launch: a backup left by a crash means the proxy may still point at a dead port. */
    fun recoverAfterCrash(): Boolean = backupFile.isFile && restore()

    fun installShutdownHook() { Runtime.getRuntime().addShutdownHook(Thread({ runCatching { restore() } }, "proxy-restore")) }
}
