package com.example.manager.install

import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/** Secrets the phone makes for a new install. They are kept only on the server and in the phone's encrypted store. */
object MmSecrets {
    private val random = SecureRandom()

    data class RealityKeys(val privateKey: String, val publicKey: String) {
        override fun toString(): String = "RealityKeys(public=$publicKey)"
    }

    /** An X25519 key pair in the base64url (no padding) form Xray and sing-box use for REALITY. */
    fun realityKeys(): RealityKeys {
        val gen = X25519KeyPairGenerator().apply { init(X25519KeyGenerationParameters(random)) }
        val pair = gen.generateKeyPair()
        val priv = (pair.private as X25519PrivateKeyParameters).encoded
        val pub = (pair.public as X25519PublicKeyParameters).encoded
        return RealityKeys(b64url(priv), b64url(pub))
    }

    /** The public key for a REALITY private key (to check a stored pair). */
    fun realityPublicOf(privateKey: String): String =
        b64url(X25519PrivateKeyParameters(Base64.getUrlDecoder().decode(privateKey), 0).generatePublicKey().encoded)

    fun uuid(): String = UUID.randomUUID().toString()

    /** Letters and digits only, so the value is safe in URLs, YAML, JSON and shell words. */
    fun token(length: Int = 24): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        return (1..length).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    fun hex(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }

    /** A random port in [range] that is not in [taken]. */
    fun port(range: IntRange = 20_000..60_000, taken: Set<Int> = emptySet()): Int {
        repeat(200) { val p = range.first + random.nextInt(range.last - range.first + 1); if (p !in taken) return p }
        error("No free port")
    }

    private fun b64url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * Share links for what the installers create, in the forms the app's own importer reads
 * (UniversalImportEngine): vless:// REALITY, hysteria2:// and trojan:// with a pinned
 * certificate, tuic:// with a pinned certificate, dnstt://.
 */
object MmClientLinks {
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    fun authority(host: String) = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
    private fun query(vararg pairs: Pair<String, String>) = pairs.filter { it.second.isNotEmpty() }.joinToString("&") { "${it.first}=${enc(it.second)}" }

    /**
     * A VLESS + REALITY + Vision link. [encryption] is the client half of VLESS Encryption ("none" when off) and
     * [mldsa65Verify] REALITY's ML-DSA-65 public key (`pqv`, left out when empty). The fingerprint stays "chrome":
     * Xray REALITY servers v26.9.8+ only accept a ClientHello with an X25519MLKEM768 key share (XTLS/Xray-core#7259).
     */
    fun vlessReality(host: String, port: Int, uuid: String, publicKey: String, shortId: String, sni: String, name: String,
                     flow: String = "xtls-rprx-vision", fingerprint: String = "chrome",
                     encryption: String = "none", mldsa65Verify: String = ""): String {
        require(encryption == "none" || MmPq.ENCRYPTION.matches(encryption)) { "Invalid VLESS Encryption value" }
        require(mldsa65Verify.isEmpty() || MmPq.MLDSA65_VERIFY.matches(mldsa65Verify)) { "Invalid ML-DSA-65 key" }
        return "vless://$uuid@${authority(host)}:$port?" + query(
            "encryption" to encryption, "flow" to flow, "security" to "reality", "sni" to sni, "fp" to fingerprint,
            "pbk" to publicKey, "sid" to shortId, "pqv" to mldsa65Verify, "type" to "tcp"
        ) + "#" + enc(name)
    }

    /** [pin] is the certificate's SHA-256 (hex). */
    fun hysteria2(host: String, port: Int, password: String, sni: String, pin: String, obfsPassword: String, name: String): String =
        "hysteria2://${enc(password)}@${authority(host)}:$port?" + query(
            "sni" to sni, "alpn" to "h3", "obfs" to if (obfsPassword.isNotEmpty()) "salamander" else "", "obfs-password" to obfsPassword,
            "pinSHA256" to pin
        ) + "#" + enc(name)

    fun tuic(host: String, port: Int, uuid: String, password: String, sni: String, pin: String, name: String): String =
        "tuic://$uuid:${enc(password)}@${authority(host)}:$port?" + query(
            "congestion_control" to "bbr", "alpn" to "h3", "sni" to sni, "udp_relay_mode" to "native", "pinsha256" to pin
        ) + "#" + enc(name)

    fun trojan(host: String, port: Int, password: String, sni: String, pin: String, name: String): String =
        "trojan://${enc(password)}@${authority(host)}:$port?" + query(
            "security" to "tls", "sni" to sni, "type" to "tcp", "fp" to "chrome", "pcs" to pin
        ) + "#" + enc(name)

    /** Resolvers default to the installer list (DoH, DoT and UDP, in order); [doh] replaces it with one DoH resolver. */
    fun dnstt(pubkey: String, domain: String, name: String, doh: String = "", alphabet: String = "",
              socksUser: String = "", socksPass: String = ""): String =
        "dnstt://$pubkey@$domain?" + (if (doh.isNotEmpty()) "doh=${enc(doh)}" else com.example.vpn.sidecar.DnsttSidecar.installerResolverQuery()) +
            (if (alphabet.isNotEmpty()) "&alphabet=${enc(alphabet)}" else "") +
            com.example.vpn.sidecar.DnsttSidecar.socksLoginQuery(socksUser, socksPass) + "#${enc(name)}"

    /** A plain subscription (base64 of the links, one per line), as most clients read it. */
    fun subscription(links: List<String>): String = Base64.getEncoder().encodeToString(links.joinToString("\n").toByteArray())
}
