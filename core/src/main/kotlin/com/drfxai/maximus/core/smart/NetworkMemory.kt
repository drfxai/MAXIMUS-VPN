package com.drfxai.maximus.core.smart

import com.drfxai.maximus.core.engine.PsiphonRegionBook
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * What the app remembers per network, on this PC only. A network is never stored by name, address or SSID: its key is
 * [NetworkKey.of] (a salted SHA-256 of what identifies it, cut to 12 hex digits), and the salt is random per install,
 * so the same network gives different keys on different PCs and the file says nothing readable about where it was.
 */
@Serializable
data class NetworkMemory(
    val salt: String = "",
    val psiphon: PsiphonRegionBook = PsiphonRegionBook(),
    /** Smart Connect's last verified winner per network (candidate key and when). */
    val winners: Map<String, Winner> = emptyMap(),
) {
    @Serializable
    data class Winner(val candidate: String, val at: Long)

    /** The candidate that won Smart Connect on [network] within [WINNER_TTL_MS], or null. */
    fun winner(network: String?, now: Long): String? =
        network?.let { winners[it] }?.takeIf { now - it.at in 0 until WINNER_TTL_MS }?.candidate

    fun withWinner(network: String, candidate: String, now: Long): NetworkMemory {
        val next = (winners + (network to Winner(candidate, now))).filter { now - it.value.at in 0 until WINNER_TTL_MS }
            .entries.sortedByDescending { it.value.at }.take(MAX_NETWORKS).associate { it.key to it.value }
        return copy(winners = next)
    }

    /** A remembered winner that failed here is forgotten, so the next Smart Connect starts from the plan again. */
    fun withoutWinner(network: String, candidate: String): NetworkMemory =
        if (winners[network]?.candidate == candidate) copy(winners = winners - network) else this

    /** The same memory with a salt (a new install's first save). */
    fun salted(): NetworkMemory = if (salt.isNotEmpty()) this else copy(salt = NetworkKey.newSalt())

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun parse(text: String?): NetworkMemory = text?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: NetworkMemory()
        fun render(m: NetworkMemory): String = json.encodeToString(serializer(), m)
        const val WINNER_TTL_MS = 7 * 24 * 60 * 60_000L
        const val MAX_NETWORKS = 8
    }
}

object NetworkKey {
    fun newSalt(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /**
     * The key of a network from its identifying [parts] (for example the adapter's hardware address, its subnet and the
     * Wi-Fi name, all read locally and never stored). Null when nothing identifies it. Pure.
     */
    fun of(salt: String, parts: List<String?>): String? {
        val clean = parts.mapNotNull { it?.trim()?.takeIf(String::isNotEmpty) }
        if (clean.isEmpty() || salt.isEmpty()) return null
        val d = MessageDigest.getInstance("SHA-256").digest((salt + "\u0000" + clean.joinToString("\u0000")).toByteArray(Charsets.UTF_8))
        return d.take(6).joinToString("") { "%02x".format(it) }
    }
}
