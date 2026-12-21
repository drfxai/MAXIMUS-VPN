package com.example.vpn.antisanction

import android.content.Context

/**
 * What "رفع تحریم سریع" keeps on the phone: the user's FreeSocks subscription address (its nodes live with the app's other
 * subscription nodes, so the importer's offline copy and mirrors apply), whether other traffic goes direct, and per
 * network the node and path that last passed the AI check, so a repeat connect starts with them. The MASQUE gateway and
 * TLS name that worked are remembered per network by CleanH2PeerMemory / AetherSniProbe, as for every MASQUE start.
 */
class AntiSanctionStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var subscriptionUrl: String?
        get() = prefs.getString(KEY_SUB, null)?.takeIf { it.isNotBlank() }
        set(value) { prefs.edit().putString(KEY_SUB, value?.trim()).apply() }

    /** Other traffic leaves through the phone's own network (default), so the free quota is spent on AI only. */
    var restDirect: Boolean
        get() = prefs.getBoolean(KEY_REST_DIRECT, true)
        set(value) { prefs.edit().putBoolean(KEY_REST_DIRECT, value).apply() }

    /**
     * How far the setup wizard got before a key was saved: 0 never opened, 1 reached "get your free key". Home's
     * progress ring reads it (the saved key itself is step 2, a successful connect step 3).
     */
    var setupStep: Int
        get() = prefs.getInt(KEY_SETUP_STEP, 0)
        set(value) { if (value > setupStep) prefs.edit().putInt(KEY_SETUP_STEP, value).apply() }

    /** True once a session through the anti-sanction exit came up (setup step 3 done). */
    var verified: Boolean
        get() = prefs.getBoolean(KEY_VERIFIED, false)
        set(value) { prefs.edit().putBoolean(KEY_VERIFIED, value).apply() }

    /**
     * The node that passed here last; else the newest one that passed on any network. Iran rig, PR #385: right after
     * the tunnel comes up the network key can differ from the one the AI check saved under, so a repeat connect found
     * nothing. It only decides which node is asked first, so another network's record is a fair first guess.
     */
    fun lastGood(network: String?, now: Long = System.currentTimeMillis()): LastGood? =
        network?.let { LastGood.decode(prefs.getString(KEY_LAST + it, null), now) }
            ?: LastGood.newest(prefs.all.filterKeys { it.startsWith(KEY_LAST) }.values.map { it as? String }, now)

    fun recordGood(network: String?, good: LastGood) {
        if (network.isNullOrBlank()) return
        prefs.edit().putString(KEY_LAST + network, good.encode()).apply()
    }

    fun forget(network: String?) {
        if (!network.isNullOrBlank()) prefs.edit().remove(KEY_LAST + network).apply()
    }

    data class LastGood(val nodeId: String, val path: AntiSanctionRace.Path, val at: Long) {
        fun encode(): String = listOf(nodeId.replace("|", ""), path.name, at.toString()).joinToString("|")

        companion object {
            /** A record older than [TTL_MS] is ignored: networks and FreeSocks keys change. Pure. */
            fun decode(text: String?, now: Long): LastGood? {
                val parts = text?.split('|') ?: return null
                if (parts.size != 3) return null
                val path = AntiSanctionRace.Path.entries.firstOrNull { it.name == parts[1] } ?: return null
                val at = parts[2].toLongOrNull() ?: return null
                if (parts[0].isBlank() || now - at !in 0 until TTL_MS) return null
                return LastGood(parts[0], path, at)
            }

            /** The most recent valid record among [texts]. Pure. */
            fun newest(texts: Collection<String?>, now: Long): LastGood? = texts.mapNotNull { decode(it, now) }.maxByOrNull { it.at }
        }
    }

    companion object {
        const val PREFS = "anti_sanction_chain"
        private const val KEY_SUB = "subscriptionUrl"
        private const val KEY_REST_DIRECT = "restDirect"
        private const val KEY_LAST = "lastGood#"
        private const val KEY_SETUP_STEP = "setupStep"
        private const val KEY_VERIFIED = "verified"
        const val TTL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
