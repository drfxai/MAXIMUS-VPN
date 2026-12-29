package com.example.vpn.lab

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Developer switches kept in LAB → Developer. Every switch is off by default.
 *
 * Secret Chat: the chat preview is not end-to-end encrypted (chat/CryptoE2ee.kt refuses to derive a shared key), so
 * Home neither offers its button nor its promo card unless a developer turns this on. The chat code and its route
 * stay in the app; only the entry points on Home are hidden.
 */
object LabFlags {
    const val PREFS = "maximus_lab_flags"
    const val KEY_SECRET_CHAT_ON_HOME = "secret_chat_on_home"
    const val SECRET_CHAT_ON_HOME_DEFAULT = false

    private val secretChatOnHome = MutableStateFlow(SECRET_CHAT_ON_HOME_DEFAULT)

    @Volatile
    private var loaded = false

    /** Whether Home offers Secret Chat; read once from storage, then kept current by [setSecretChatOnHome]. */
    fun secretChatOnHome(context: Context): StateFlow<Boolean> {
        if (!loaded) synchronized(this) {
            if (!loaded) {
                secretChatOnHome.value = prefs(context).getBoolean(KEY_SECRET_CHAT_ON_HOME, SECRET_CHAT_ON_HOME_DEFAULT)
                loaded = true
            }
        }
        return secretChatOnHome.asStateFlow()
    }

    fun setSecretChatOnHome(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_SECRET_CHAT_ON_HOME, enabled).apply()
        synchronized(this) {
            secretChatOnHome.value = enabled
            loaded = true
        }
    }

    /** For tests: forget the cached value so the next read goes back to storage. */
    internal fun resetForTest() = synchronized(this) {
        loaded = false
        secretChatOnHome.value = SECRET_CHAT_ON_HOME_DEFAULT
    }

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
