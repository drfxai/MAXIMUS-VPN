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
) {
    /** The same memory with a salt (a new install's first save). */
    fun salted(): NetworkMemory = if (salt.isNotEmpty()) this else copy(salt = NetworkKey.newSalt())

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun parse(text: String?): NetworkMemory = text?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: NetworkMemory()
        fun render(m: NetworkMemory): String = json.encodeToString(serializer(), m)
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
