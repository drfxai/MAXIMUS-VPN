package com.example.panels.servers.tunnel

import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerJson
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * An encrypted backup of one tunnel as this phone knows it: both server records (sign-in details,
 * Maximus Tunnel and BackPack settings: ids, seeds, tokens, public keys, forwards, web panel) and the
 * dashboard history. REALITY private keys and certificates never leave the servers, so they are not
 * in it (a server backup holds those). AES-256-GCM, with a key from the user's passphrase
 * (PBKDF2-HMAC-SHA256, [ITERATIONS] rounds, exportable to another phone) or a key that never leaves
 * this phone's Android Keystore (cannot be opened anywhere else). The header (label, time, pair, mode,
 * salt, IV) is readable without the key and authenticated as GCM associated data.
 */
object TunnelBackup {
    const val FORMAT = "maximus-tunnel-backup"
    const val VERSION = 1
    const val EXTENSION = ".mxtb"
    const val ITERATIONS = 210_000
    const val MIN_PASSPHRASE = 8
    private const val GCM_TAG_BITS = 128

    enum class Mode(val id: String) {
        PASSPHRASE("passphrase"), KEYSTORE("keystore");
        companion object { fun byId(id: String?) = entries.firstOrNull { it.id == id } }
    }

    data class Header(
        val id: String,
        val label: String,
        val createdAt: Long,
        val mode: Mode,
        /** "Tehran → Frankfurt", for the list. */
        val pair: String,
        val iranId: String,
        val salt: ByteArray,
        val iv: ByteArray,
        val iterations: Int
    ) {
        /** The header as GCM associated data: a fixed order, free text base64-encoded, so no JSON key order matters. */
        fun aad(): ByteArray = listOf(FORMAT, VERSION.toString(), id, b64(label.toByteArray()), createdAt.toString(), mode.id,
            b64(pair.toByteArray()), iranId, b64(salt), b64(iv), iterations.toString()).joinToString("|").toByteArray()

        fun json(): JSONObject = JSONObject()
            .put("format", FORMAT).put("v", VERSION).put("id", id).put("label", label).put("createdAt", createdAt)
            .put("mode", mode.id).put("pair", pair).put("iranId", iranId)
            .put("salt", b64(salt)).put("iv", b64(iv)).put("iter", iterations)
    }

    data class Contents(val servers: List<ManagedServer>, val history: Map<String, String> = emptyMap())

    private val random = SecureRandom()
    private fun b64(b: ByteArray) = Base64.getEncoder().encodeToString(b)
    private fun unb64(s: String) = Base64.getDecoder().decode(s)
    private fun bytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int = ITERATIONS): SecretKey {
        require(passphrase.size >= MIN_PASSPHRASE) { "Use a passphrase of at least $MIN_PASSPHRASE characters" }
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            return SecretKeySpec(raw, "AES")
        } finally { spec.clearPassword() }
    }

    /**
     * Seals [contents]. With [Mode.PASSPHRASE] the key comes from [passphrase]; with
     * [Mode.KEYSTORE] it is [keystoreKey], which the caller gets from the Android Keystore.
     */
    fun seal(
        contents: Contents, label: String, pair: String, iranId: String, mode: Mode,
        passphrase: CharArray? = null, keystoreKey: SecretKey? = null,
        iterations: Int = ITERATIONS, now: Long = System.currentTimeMillis()
    ): String {
        val salt = bytes(16)
        val iv = bytes(12)
        val header = Header(UUID.randomUUID().toString(), label.take(80), now, mode, pair.take(120), iranId, salt, iv, iterations)
        val key = when (mode) {
            Mode.PASSPHRASE -> deriveKey(requireNotNull(passphrase) { "Enter a passphrase" }, salt, iterations)
            Mode.KEYSTORE -> requireNotNull(keystoreKey) { "The phone's backup key is not available" }
        }
        val plain = JSONObject()
            .put("servers", ServerJson.encode(contents.servers))
            .put("history", JSONObject(contents.history as Map<*, *>))
            .toString().toByteArray()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(header.aad())
        val sealed = cipher.doFinal(plain)
        plain.fill(0)
        return header.json().put("data", b64(sealed)).toString()
    }

    /** Reads the header of a backup file without its key; null when it is not a backup. */
    fun header(text: String): Header? = runCatching {
        val o = JSONObject(text)
        require(o.getString("format") == FORMAT && o.getInt("v") == VERSION)
        Header(
            id = o.getString("id"), label = o.optString("label"), createdAt = o.getLong("createdAt"),
            mode = requireNotNull(Mode.byId(o.getString("mode"))), pair = o.optString("pair"), iranId = o.optString("iranId"),
            salt = unb64(o.getString("salt")), iv = unb64(o.getString("iv")), iterations = o.getInt("iter")
        ).also { require(it.iv.size == 12 && it.salt.size >= 16 && it.iterations in 10_000..10_000_000) }
    }.getOrNull()

    /** Opens a backup; throws with a plain message when the passphrase or key is wrong or the file was changed. */
    fun open(text: String, passphrase: CharArray? = null, keystoreKey: SecretKey? = null): Contents {
        val header = requireNotNull(header(text)) { "This is not a Maximus Tunnel backup" }
        val key = when (header.mode) {
            Mode.PASSPHRASE -> deriveKey(requireNotNull(passphrase) { "Enter the backup's passphrase" }, header.salt, header.iterations)
            Mode.KEYSTORE -> requireNotNull(keystoreKey) { "This backup can only be opened on the phone that made it" }
        }
        val plain = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, header.iv))
                updateAAD(header.aad())
                doFinal(unb64(JSONObject(text).getString("data")))
            }
        } catch (e: javax.crypto.AEADBadTagException) {
            throw IllegalArgumentException(if (header.mode == Mode.PASSPHRASE) "Wrong passphrase, or the backup was changed" else "This backup was made on another phone or was changed")
        }
        val o = JSONObject(String(plain))
        plain.fill(0)
        val history = o.optJSONObject("history")?.let { h -> h.keys().asSequence().associateWith { h.optString(it) } }.orEmpty()
        return Contents(ServerJson.decode(o.getString("servers")), history)
    }
}

/** The backups kept on this phone, one file each under [dir]. */
class TunnelBackupStore(private val dir: File) {
    private val NAME = Regex("^[0-9a-f-]{36}\\${TunnelBackup.EXTENSION}$")

    fun list(): List<TunnelBackup.Header> = (dir.listFiles() ?: emptyArray())
        .filter { NAME.matches(it.name) }
        .mapNotNull { f -> runCatching { TunnelBackup.header(f.readText()) }.getOrNull() }
        .sortedByDescending { it.createdAt }

    /** Keeps a sealed backup (made here or imported); returns its header. */
    fun save(text: String): TunnelBackup.Header {
        val h = requireNotNull(TunnelBackup.header(text)) { "This is not a Maximus Tunnel backup" }
        require(text.length < MAX_BYTES) { "The backup is too large" }
        dir.mkdirs()
        File(dir, h.id + TunnelBackup.EXTENSION).writeText(text)
        return h
    }

    fun read(id: String): String {
        val f = File(dir, id + TunnelBackup.EXTENSION)
        require(NAME.matches(f.name) && f.isFile) { "That backup is gone" }
        return f.readText()
    }

    fun delete(id: String): Boolean {
        val f = File(dir, id + TunnelBackup.EXTENSION)
        return NAME.matches(f.name) && f.delete()
    }

    companion object { const val MAX_BYTES = 4 * 1024 * 1024 }
}
