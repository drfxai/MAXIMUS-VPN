package com.example.vpn.tunnels

import android.content.Context

/**
 * What the owner chose on the Tunnels tab for paths on the phone: the pinned (preferred) path, parked paths (left out of
 * the Tunnels tab's bulk tests and marked parked), the XDRIVE direct switch, and the relay server the tab reads.
 * [Store] keeps the logic testable without Android.
 */
interface TunnelPrefsStore {
    fun pinned(): String?
    fun setPinned(id: String?)
    fun parked(): Set<String>
    fun setParked(ids: Set<String>)
    fun xdriveDirect(): Boolean
    fun setXdriveDirect(on: Boolean)
    fun relayServerId(): String?
    fun setRelayServerId(id: String?)

    class InMemory : TunnelPrefsStore {
        private var pin: String? = null
        private var park: Set<String> = emptySet()
        private var xd = false
        private var relay: String? = null
        override fun pinned() = pin
        override fun setPinned(id: String?) { pin = id }
        override fun parked() = park
        override fun setParked(ids: Set<String>) { park = ids }
        override fun xdriveDirect() = xd
        override fun setXdriveDirect(on: Boolean) { xd = on }
        override fun relayServerId() = relay
        override fun setRelayServerId(id: String?) { relay = id }
    }
}

class TunnelPrefs(context: Context) : TunnelPrefsStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    override fun pinned(): String? = prefs.getString(K_PIN, null)
    override fun setPinned(id: String?) { prefs.edit().putString(K_PIN, id).apply() }
    override fun parked(): Set<String> = prefs.getStringSet(K_PARK, emptySet()).orEmpty().toSet()
    override fun setParked(ids: Set<String>) { prefs.edit().putStringSet(K_PARK, ids.toSet()).apply() }
    override fun xdriveDirect(): Boolean = prefs.getBoolean(K_XDRIVE_DIRECT, false)
    override fun setXdriveDirect(on: Boolean) { prefs.edit().putBoolean(K_XDRIVE_DIRECT, on).apply() }
    override fun relayServerId(): String? = prefs.getString(K_RELAY, null)
    override fun setRelayServerId(id: String?) { prefs.edit().putString(K_RELAY, id).apply() }

    companion object {
        const val PREFS = "tunnels_tab"
        const val K_PIN = "pin"
        const val K_PARK = "park"
        const val K_XDRIVE_DIRECT = "xdrive_direct"
        const val K_RELAY = "relay_server"
    }
}
