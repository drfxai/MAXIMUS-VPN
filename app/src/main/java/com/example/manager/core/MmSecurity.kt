package com.example.manager.core

import java.security.MessageDigest
import java.util.Base64

/**
 * Masks secrets before any text reaches the screen log, a diagnostics export or a crash report:
 * every known secret value, private key blocks, credentials in URLs and the usual `password=...`
 * shapes installers print.
 */
object MmRedactor {
    const val MASK = "••••"

    private val PRIVATE_KEY = Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z0-9 ]*PRIVATE KEY-----|$)")
    private val URL_USERINFO = Regex("(?i)\\b([a-z][a-z0-9+.-]{1,20}://)([^/@\\s:]+):([^/@\\s]+)@")
    private val KEY_VALUE = Regex(
        "(?i)\\b(password|passwd|secret|token|api[_-]?key|private[_-]?key|privatekey|setup[_-]?key|auth|psk|obfs-password|uuid)" +
            "([\"']?\\s*[=:]\\s*)([\"']?)([^\\s\"',;&]{4,})"
    )
    private val BEARER = Regex("(?i)\\b(bearer)\\s+[A-Za-z0-9._~+/=-]{8,}")
    private val FLAG = Regex("(?i)(-(?:password|passwd|p|token|secret)\\s+)([^\\s]{4,})")

    fun redact(text: String, secrets: Collection<String> = emptyList()): String {
        var out = text
        secrets.filter { it.length >= 4 }.sortedByDescending { it.length }.forEach { out = out.replace(it, MASK) }
        out = PRIVATE_KEY.replace(out, "[private key hidden]")
        out = URL_USERINFO.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}:$MASK@" }
        out = BEARER.replace(out) { "${it.groupValues[1]} $MASK" }
        out = FLAG.replace(out) { "${it.groupValues[1]}$MASK" }
        out = KEY_VALUE.replace(out) { "${it.groupValues[1]}${it.groupValues[2]}${it.groupValues[3]}$MASK" }
        return out
    }

    /** The secrets of [server] and its installs, for [redact]. */
    fun secretsOf(server: MmServer): List<String> = buildList {
        add(server.password); add(server.privateKey)
        server.installs.forEach { addAll(it.secrets.values) }
    }.filter { it.isNotBlank() }
}

/** Trust on first use for SSH host keys. */
object MmHostKeys {
    enum class Verdict { TRUSTED, FIRST_USE, CHANGED }

    /** OpenSSH's `SHA256:` fingerprint of a raw public key blob (base64, no padding). */
    fun fingerprint(keyBlob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(keyBlob))

    fun normalize(fp: String): String = fp.trim().removePrefix("SHA256:").trimEnd('=')

    /**
     * [stored] is what the user confirmed before (blank when the server is new), [presented] what the
     * server shows now. A changed key is never accepted silently: nothing is sent to that server.
     */
    fun verdict(stored: String, presented: String): Verdict = when {
        presented.isBlank() -> Verdict.CHANGED
        stored.isBlank() -> Verdict.FIRST_USE
        MessageDigest.isEqual(normalize(stored).toByteArray(), normalize(presented).toByteArray()) -> Verdict.TRUSTED
        else -> Verdict.CHANGED
    }

    /** A short form that is easy to compare by eye: the first and last 8 characters. */
    fun short(fp: String): String {
        val n = normalize(fp)
        return if (n.length <= 20) n else "${n.take(8)}…${n.takeLast(8)}"
    }
}
