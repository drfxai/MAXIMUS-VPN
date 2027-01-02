package com.example.vpn.subscription

import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import java.util.Base64

/**
 * Build 229: the owner's signed config channel, for when every HTTPS subscription address is blocked. The same signed
 * envelope is published in two places that survive an HTTPS block differently:
 *
 * 1. **DNS TXT** records of a name the user sets (e.g. `_mxc.example.com`), read through domestic and public resolvers
 *    over plain DNS ([DnsTxtClient]); a long envelope is split into `mxc1:<i>/<n>:<chunk>` records.
 * 2. **A Google Drive file** (its file id), downloaded from Google's own hosts.
 *
 * Envelope: `MXC1.<payload base64url>.<signature base64url>`; the signature is Ed25519 over the ASCII bytes
 * `MXC1.<payload base64url>`, checked against the public key built into the app ([PUBLIC_KEY]). The payload is JSON:
 * `{"v":1,"id":"maximus-channel","seq":<n>,"iat":<ms>,"exp":<ms>,"configs":"<subscription text>"}`. An unsigned, badly
 * signed, expired, future-dated, foreign-id or older (sequence below the last accepted one) envelope is refused. The
 * configs are imported as ordinary nodes under [SOURCE]; they never go into the VIP list or any default list.
 *
 * Signing tool: scripts/config-channel/mxc-sign.py (the private key stays with the owner).
 */
object SignedConfigChannel {
    /** Ed25519 public key (raw 32 bytes, base64) of the owner's channel signing key. */
    const val PUBLIC_KEY = "qmZ/nOl+UQK3x3RMNFsIQjGknZkMW/k5zKW9J5ERT+M="
    const val PREFIX = "MXC1."
    const val CHANNEL_ID = "maximus-channel"
    /** The source the imported nodes are filed under (a subscription list of their own, never VIP). */
    const val SOURCE = "mxc://signed-channel"
    const val CHUNK_PREFIX = "mxc1:"
    /** A payload issued further ahead than this is a clock error or a forgery. */
    const val MAX_FUTURE_MS = 2L * 24 * 3_600_000L
    const val MAX_ENVELOPE = 256 * 1024

    class Refused(message: String) : Exception(message)

    data class Verified(val configs: String, val sequence: Long, val issuedAt: Long, val expires: Long)

    /** Checks [envelope] and returns its payload; throws [Refused] with the reason. */
    fun verify(envelope: String, minSequence: Long, now: Long = System.currentTimeMillis(), key: String = PUBLIC_KEY): Verified {
        val text = envelope.trim()
        if (text.length > MAX_ENVELOPE) throw Refused("The signed config is too large")
        if (!text.startsWith(PREFIX)) throw Refused("Not a signed MAXIMUS config (unsigned copies are refused)")
        val parts = text.split('.')
        if (parts.size != 3 || parts[1].isEmpty() || parts[2].isEmpty()) throw Refused("The signed config is malformed")
        val payloadBytes = b64url(parts[1]) ?: throw Refused("The signed config is malformed")
        val sig = b64url(parts[2]) ?: throw Refused("The signature is malformed")
        if (sig.size != 64) throw Refused("The signature is malformed")
        val keyBytes = runCatching { Base64.getDecoder().decode(key) }.getOrNull()
        if (keyBytes == null || keyBytes.size != 32) throw Refused("This build has no channel key")
        val ok = runCatching {
            Ed25519Signer().apply {
                init(false, Ed25519PublicKeyParameters(keyBytes, 0))
                val signed = (PREFIX + parts[1]).toByteArray(Charsets.US_ASCII)
                update(signed, 0, signed.size)
            }.verifySignature(sig)
        }.getOrDefault(false)
        if (!ok) throw Refused("The signature does not match the channel key")
        val p = runCatching { JSONObject(String(payloadBytes, Charsets.UTF_8)) }.getOrElse { throw Refused("The payload is not JSON") }
        if (p.optInt("v") != 1) throw Refused("Unknown channel version")
        if (p.optString("id") != CHANNEL_ID) throw Refused("The payload belongs to another channel")
        val seq = p.optLong("seq", -1L)
        val iat = p.optLong("iat", 0L)
        val exp = p.optLong("exp", 0L)
        val configs = p.optString("configs")
        if (seq < 0) throw Refused("The payload has no sequence")
        if (seq < minSequence) throw Refused("Older than the copy already accepted (sequence $seq < $minSequence)")
        if (iat <= 0 || iat > now + MAX_FUTURE_MS) throw Refused("The payload is dated in the future")
        if (exp <= now) throw Refused("The signed config has expired")
        if (configs.isBlank()) throw Refused("The signed config carries no configs")
        return Verified(configs, seq, iat, exp)
    }

    /**
     * The envelope from the TXT strings of one name: one record holding the whole envelope, or `mxc1:<i>/<n>:<chunk>`
     * records (any order, duplicates ignored) that join into one. Null when no complete envelope is there.
     */
    fun fromTxt(records: List<String>): String? {
        val whole = records.map { it.trim() }.firstOrNull { it.startsWith(PREFIX) }
        if (whole != null) return whole
        val chunks = HashMap<Int, String>()
        var total = -1
        val re = Regex("^mxc1:(\\d{1,3})/(\\d{1,3}):(.*)$", RegexOption.DOT_MATCHES_ALL)
        for (r in records) {
            val m = re.find(r.trim()) ?: continue
            val i = m.groupValues[1].toInt(); val n = m.groupValues[2].toInt()
            if (n < 1 || n > 200 || i < 1 || i > n) continue
            if (total == -1) total = n else if (total != n) return null
            chunks.putIfAbsent(i, m.groupValues[3])
        }
        if (total < 1 || chunks.size != total) return null
        return (1..total).joinToString("") { chunks.getValue(it) }.takeIf { it.startsWith(PREFIX) }
    }

    /** Download addresses for a Google Drive file id (the usercontent host first, then the classic one). */
    fun driveUrls(fileId: String): List<String> {
        require(validDriveId(fileId)) { "Invalid Google Drive file id" }
        return listOf(
            "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t",
            "https://drive.google.com/uc?export=download&id=$fileId"
        )
    }

    fun validDriveId(id: String): Boolean = Regex("^[A-Za-z0-9_-]{10,128}$").matches(id)

    /** A DNS name the channel may be read from: letters, digits, hyphens, underscores (for `_mxc`), dots. */
    fun validDnsName(name: String): Boolean =
        Regex("^(?=.{4,253}$)([A-Za-z0-9_]([A-Za-z0-9_-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}\\.?$").matches(name.trim())

    /** A Drive file id from a share link (`/file/d/<id>/`, `?id=<id>`) or the bare id; null when none. */
    fun driveIdFrom(input: String): String? {
        val s = input.trim()
        Regex("/d/([A-Za-z0-9_-]{10,128})").find(s)?.let { return it.groupValues[1] }
        Regex("[?&]id=([A-Za-z0-9_-]{10,128})").find(s)?.let { return it.groupValues[1] }
        return s.takeIf(::validDriveId)
    }

    private fun b64url(s: String): ByteArray? = runCatching { Base64.getUrlDecoder().decode(s.trimEnd('=')) }.getOrNull()
}
