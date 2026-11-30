package com.drfxai.maximus.core.link

import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * A share link split into its parts without java.net.URI, which rejects many real links (unencoded '+', '/' and '='
 * in Shadowsocks 2022 keys, '|' in paths, IPv6 zone ids) and turns '+' into a space in some decoders.
 * Percent-escapes are decoded; '+' is always kept as '+', because base64 keys and passwords use it.
 */
internal class LinkUrl private constructor(
    val scheme: String,
    /** Raw (still percent-encoded) user info before the last '@' of the authority, or null. */
    val rawUserInfo: String?,
    val host: String,
    /** The port text after the host, which may be a range list such as "443,20000-30000" for Hysteria2. */
    val portText: String?,
    val path: String,
    val query: Map<String, String>,
    val fragment: String?,
) {
    val userInfo: String? get() = rawUserInfo?.let(::percentDecode)

    fun q(vararg keys: String): String? = keys.firstNotNullOfOrNull { key -> query[key.lowercase()]?.takeIf { it.isNotEmpty() } }

    fun port(): Int {
        val text = portText ?: throw LinkParseException("missing port")
        val first = text.substringBefore(',').substringBefore('-')
        val port = first.toIntOrNull() ?: throw LinkParseException("invalid port")
        if (port !in 1..65535) throw LinkParseException("port out of range")
        return port
    }

    companion object {
        fun parse(link: String): LinkUrl {
            val text = link.trim()
            val schemeEnd = text.indexOf("://")
            if (schemeEnd <= 0) throw LinkParseException("not a share link")
            val scheme = text.substring(0, schemeEnd).lowercase()
            var rest = text.substring(schemeEnd + 3)
            val fragment = rest.indexOf('#').takeIf { it >= 0 }?.let { i ->
                val f = rest.substring(i + 1); rest = rest.substring(0, i); percentDecode(f).trim()
            }
            val query = rest.indexOf('?').takeIf { it >= 0 }?.let { i ->
                val q = rest.substring(i + 1); rest = rest.substring(0, i); parseQuery(q)
            } ?: emptyMap()
            val at = rest.lastIndexOf('@')
            val userInfo = if (at >= 0) rest.substring(0, at) else null
            var hostPort = if (at >= 0) rest.substring(at + 1) else rest
            var path = ""
            val slash = hostPort.indexOf('/')
            if (slash >= 0) { path = percentDecode(hostPort.substring(slash)); hostPort = hostPort.substring(0, slash) }
            val host: String
            val portText: String?
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close < 0) throw LinkParseException("unterminated IPv6 address")
                host = hostPort.substring(1, close)
                portText = hostPort.substring(close + 1).removePrefix(":").ifEmpty { null }
            } else {
                val colon = hostPort.indexOf(':')
                host = if (colon >= 0) hostPort.substring(0, colon) else hostPort
                portText = if (colon >= 0) hostPort.substring(colon + 1).ifEmpty { null } else null
            }
            return LinkUrl(scheme, userInfo, percentDecode(host).trim(), portText, path, query, fragment?.ifEmpty { null })
        }

        fun parseQuery(q: String): Map<String, String> = q.split('&').filter { it.isNotEmpty() }.associate { part ->
            val eq = part.indexOf('=')
            if (eq < 0) percentDecode(part).lowercase() to ""
            else percentDecode(part.substring(0, eq)).lowercase() to percentDecode(part.substring(eq + 1))
        }

        /** Decodes %XX escapes as UTF-8; leaves '+' and malformed escapes as they are. */
        fun percentDecode(s: String): String {
            if ('%' !in s) return s
            val out = ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length && s[i + 1].isHex() && s[i + 2].isHex()) {
                    out.write(s.substring(i + 1, i + 3).toInt(16)); i += 3
                } else {
                    // Copy the run up to the next '%' at once, so surrogate pairs stay intact.
                    val next = s.indexOf('%', i + 1).let { if (it < 0) s.length else it }
                    out.write(s.substring(i, next).toByteArray(Charsets.UTF_8)); i = next
                }
            }
            return out.toString(Charsets.UTF_8)
        }

        private fun Char.isHex() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}

/** Lenient base64: standard or URL-safe alphabet, with or without padding, ignoring whitespace. Null when invalid. */
fun decodeBase64Lenient(text: String): ByteArray? {
    val clean = text.filterNot { it.isWhitespace() }
    if (clean.isEmpty()) return null
    if (!clean.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' || it == '=' }) return null
    val normalized = clean.replace('-', '+').replace('_', '/').trimEnd('=')
    if (normalized.length % 4 == 1) return null
    val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
    return runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
}

fun decodeBase64TextLenient(text: String): String? = decodeBase64Lenient(text)?.let { bytes ->
    val s = String(bytes, Charsets.UTF_8)
    // Reject binary data that happened to be valid base64.
    if (s.any { it == '\uFFFD' || (it.isISOControl() && it != '\n' && it != '\r' && it != '\t') }) null else s
}
