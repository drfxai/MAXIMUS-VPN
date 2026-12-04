package com.example.manager.core

import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import java.io.ByteArrayOutputStream

/**
 * SSH key pairs made on the phone. Ed25519 is the default (it is what modern OpenSSH recommends);
 * ECDSA P-256 is offered for old servers. The private key is stored only in the encrypted store and
 * never leaves the phone; only the public line is shown so the user can add it to the server.
 */
object MmKeys {
    enum class Type(val jschType: Int, val bits: Int, val label: String) {
        ED25519(KeyPair.ED25519, 256, "Ed25519"),
        ECDSA_P256(KeyPair.ECDSA, 256, "ECDSA P-256")
    }

    data class Generated(val type: Type, val privateKeyPem: String, val publicKeyLine: String) {
        override fun toString(): String = "Generated(type=$type, public=$publicKeyLine)"
    }

    fun generate(type: Type = Type.ED25519, comment: String = "maximus-manager"): Generated {
        MmSsh.configureCrypto()
        val kp = KeyPair.genKeyPair(JSch(), type.jschType, type.bits)
        try {
            val priv = ByteArrayOutputStream().also { kp.writeOpenSSHv1PrivateKey(it, null, comment) }.toString("US-ASCII")
            val pub = ByteArrayOutputStream().also { kp.writePublicKey(it, comment) }.toString("US-ASCII").trim()
            return Generated(type, priv, pub)
        } finally {
            kp.dispose()
        }
    }

    /** The public key line for an imported private key, or null when the text is not a usable key. */
    fun publicLineOf(privateKey: String, comment: String = "maximus-manager"): String? = runCatching {
        MmSsh.configureCrypto()
        val kp = KeyPair.load(JSch(), privateKey.toByteArray(), null)
        try {
            if (kp.isEncrypted) return null
            ByteArrayOutputStream().also { kp.writePublicKey(it, comment) }.toString("US-ASCII").trim()
        } finally {
            kp.dispose()
        }
    }.getOrNull()

    private val PUBLIC_LINE = Regex("^(ssh-ed25519|ecdsa-sha2-nistp256|ecdsa-sha2-nistp384|ssh-rsa) [A-Za-z0-9+/=]{40,1200}( [A-Za-z0-9@._-]{1,64})?$")

    fun isPublicLine(line: String): Boolean = PUBLIC_LINE.matches(line.trim())
}
