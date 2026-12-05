package com.drfxai.maximus.desktop.win

import com.drfxai.maximus.desktop.AppPaths

/**
 * The `maximus:` URL protocol for this Windows user (HKCU\Software\Classes\maximus), written on each start of the
 * installed app so it follows the app when it moves or updates. Per user, so no elevation and nothing machine-wide.
 * Windows starts `"<launcher>" --open-url "<link>"`; [com.drfxai.maximus.desktop.SingleInstance.linkFromArgs] then takes
 * exactly one argument after `--open-url` and ignores every other flag (a link that breaks out of its quotes cannot add
 * `--helper` or `--selftest`). A running app receives the link through [com.drfxai.maximus.desktop.SingleInstance].
 * Nothing is added from a link without the confirm dialog.
 */
object UrlProtocol {
    const val SCHEME = "maximus"
    private const val KEY = "Software\\Classes\\$SCHEME"

    /** The `shell\open\command` value for [exe]. */
    fun command(exe: String): String = "\"$exe\" ${com.drfxai.maximus.desktop.SingleInstance.OPEN_URL} \"%1\""

    /** The values to write, key path to (value name to data); "" is the key's default value. */
    fun entries(exe: String): Map<String, Map<String, String>> = linkedMapOf(
        KEY to mapOf("" to "URL:MAXIMUS VPN", "URL Protocol" to ""),
        "$KEY\\DefaultIcon" to mapOf("" to "\"$exe\",0"),
        "$KEY\\shell\\open\\command" to mapOf("" to command(exe)),
    )

    /** Registers the protocol for the installed app; false in a dev run or off Windows. Never throws. */
    fun register(): Boolean {
        if (!AppPaths.isWindows) return false
        val exe = AppPaths.launcher ?: return false
        return runCatching {
            val hk = com.sun.jna.platform.win32.WinReg.HKEY_CURRENT_USER
            entries(exe).forEach { (key, values) ->
                if (!com.sun.jna.platform.win32.Advapi32Util.registryKeyExists(hk, key))
                    com.sun.jna.platform.win32.Advapi32Util.registryCreateKey(hk, key)
                values.forEach { (name, data) ->
                    val current = runCatching { com.sun.jna.platform.win32.Advapi32Util.registryGetStringValue(hk, key, name) }.getOrNull()
                    if (current != data) com.sun.jna.platform.win32.Advapi32Util.registrySetStringValue(hk, key, name, data)
                }
            }
            true
        }.getOrDefault(false)
    }
}
