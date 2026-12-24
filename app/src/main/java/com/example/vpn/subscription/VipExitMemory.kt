package com.example.vpn.subscription

import android.content.Context
import java.util.Locale

/**
 * The exit country this phone measured through each VIP server, so a server whose name and profile carry no country
 * ("VIP Trojan Fast") gets its map pin and flag after the first connection. Keyed by the server's address and port
 * (stable across list refreshes, unlike profile ids); at most [MAX] servers, the oldest dropped first. Only the ISO
 * country code is kept, never the exit IP.
 */
class VipExitMemory(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("vip_exit_countries", Context.MODE_PRIVATE)

    fun all(): Map<String, String> = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it.substringAfter('|') } }.toMap()

    fun remember(serverKey: String, country: String?, now: Long = System.currentTimeMillis()) {
        val code = country?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.matches(Regex("[A-Z]{2}")) } ?: return
        if (prefs.getString(serverKey, null)?.substringAfter('|') == code) return
        val edit = prefs.edit().putString(serverKey, "$now|$code")
        val entries = prefs.all.entries.filter { it.key != serverKey }
        if (entries.size >= MAX) {
            entries.sortedBy { (it.value as? String)?.substringBefore('|')?.toLongOrNull() ?: 0L }
                .take(entries.size - MAX + 1).forEach { edit.remove(it.key) }
        }
        edit.apply()
    }

    companion object {
        const val MAX = 64
        fun key(address: String, port: Int): String = "${address.trim().lowercase(Locale.ROOT)}:$port"
    }
}
