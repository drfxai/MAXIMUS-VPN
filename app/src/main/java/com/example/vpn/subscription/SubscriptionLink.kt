package com.example.vpn.subscription

import java.net.URI

/**
 * What a pasted text is, and what a subscription's answer says about itself. Pure (no android.*, no org.json): the
 * Windows app compiles this same file into its core (core/build.gradle.kts), so both apps decide the same way.
 *
 * - [detect]: a subscription address (http/https, optionally with mirror addresses after it) or configuration text
 *   (share links, base64, JSON, YAML) that is imported as nodes. An address on a loopback, private or link-local host is
 *   refused here, the same policy the Android download enforces again on every lookup and redirect.
 * - [meta]: the headers panels (3X-UI, Marzban, Hiddify, Remnawave, X-UI forks) send with the list: `profile-title`
 *   (plain or `base64:`), `subscription-userinfo` (upload, download, total, expire), `profile-update-interval` (hours) and
 *   `support-url`.
 * - [userAgent]: the User-Agent a subscription is fetched with. Panels pick the format by it; the default is
 *   v2rayN-compatible, so they answer with the share-link list every importer reads.
 * - [deviceHeaders]: the device headers panels limit a subscription's devices by (Remnawave's HWID device limit,
 *   https://docs.rw/features/hwid-device-limit, read by Marzban forks too): `x-hwid` plus `x-device-os`, `x-ver-os`
 *   and `x-device-model`. The id is not a hardware id: it is an HMAC of the panel's host keyed by a random id made
 *   once per install ([newInstallId], idea from hiddify-app eca8150, no code copied), so each panel sees the same id
 *   on every update while two panels cannot tell they see the same device.
 */
object SubscriptionLink {
    /** v2rayN-compatible: 3X-UI, Marzban, Hiddify and Remnawave answer it with a base64 share-link list. */
    const val DEFAULT_USER_AGENT = "v2rayN/7.10"
    const val MAX_USER_AGENT = 160
    const val MAX_TITLE = 80

    sealed class Detected {
        /** A subscription address; [mirrors] are further addresses pasted after it (one per line, space or comma). */
        data class Subscription(val url: String, val mirrors: List<String> = emptyList()) : Detected()
        /** Configuration text: one or more share links, base64, JSON or YAML. */
        data class Configs(val text: String) : Detected()
        /** An address that may not be fetched ([reason] says why). */
        data class Refused(val reason: String) : Detected()
        object Empty : Detected()
    }

    private val SPLIT = Regex("[\\s,]+")

    fun detect(raw: String): Detected {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return Detected.Empty
        val tokens = text.split(SPLIT).filter { it.isNotEmpty() }
        if (tokens.isEmpty() || !tokens.all(::isHttpUrl)) return Detected.Configs(text)
        val primary = tokens.first()
        hostRefusal(primary)?.let { return Detected.Refused(it) }
        val mirrors = tokens.drop(1).filter { hostRefusal(it) == null }.distinct().filter { it != primary }
        return Detected.Subscription(primary, mirrors)
    }

    /** An http(s) address with a host and no user info. */
    fun isHttpUrl(token: String): Boolean {
        val t = token.trim()
        if (!t.startsWith("https://", ignoreCase = true) && !t.startsWith("http://", ignoreCase = true)) return false
        if (t.length > 8192 || t.any { it.isWhitespace() || it.isISOControl() }) return false
        val uri = runCatching { URI(t) }.getOrNull() ?: return false
        return !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.port != 0 && uri.port in -1..65535
    }

    /** Why [url] may not be fetched as a subscription, or null when it may. */
    fun hostRefusal(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return "not a valid address"
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return "subscription addresses start with https:// or http://"
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return "the address has no host"
        if (uri.rawUserInfo != null) return "the address carries a user name or password"
        return if (isRestrictedHost(host)) "the address points to this device or a local network ($host)" else null
    }

    private val BLOCKED_NAMES = setOf("localhost", "localhost.localdomain", "ip6-localhost", "ip6-loopback",
        "metadata.google.internal", "metadata", "instance-data")

    /**
     * A loopback, unspecified, private (RFC 1918, IPv6 unique-local), carrier-grade NAT, link-local (cloud metadata)
     * or multicast/reserved literal, or a local-only name. Names are not looked up here; the download checks every
     * address a name resolves to.
     */
    fun isRestrictedHost(rawHost: String): Boolean {
        val host = rawHost.trim().trim('[', ']').trimEnd('.').lowercase()
        if (host.isEmpty()) return true
        if (host in BLOCKED_NAMES || host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) return true
        ipv4(host)?.let { return restrictedV4(it) }
        if (host.contains(':')) {
            val v6 = ipv6(host) ?: return true
            return restrictedV6(v6)
        }
        // Integer or hex forms some resolvers accept as addresses (2130706433, 0x7f000001, 0177.0.0.1).
        if (host.all { it.isDigit() || it == '.' || it == 'x' || it in 'a'..'f' } && host.any { it.isDigit() } &&
            (host.startsWith("0x") || host.all { it.isDigit() || it == '.' })) return true
        return false
    }

    internal fun ipv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
            if (p.length > 1 && p.startsWith('0')) return null
            out[i] = p.toInt().takeIf { it in 0..255 } ?: return null
        }
        return out
    }

    internal fun restrictedV4(b: IntArray): Boolean = when {
        b[0] == 0 || b[0] == 10 || b[0] == 127 -> true
        b[0] == 100 && b[1] in 64..127 -> true
        b[0] == 169 && b[1] == 254 -> true
        b[0] == 172 && b[1] in 16..31 -> true
        b[0] == 192 && b[1] == 168 -> true
        b[0] == 192 && b[1] == 0 && b[2] == 0 -> true
        b[0] == 198 && b[1] in 18..19 -> true
        b[0] >= 224 -> true
        else -> false
    }

    /** Sixteen bytes of an IPv6 literal (with an optional embedded IPv4 tail and zone), or null. */
    internal fun ipv6(host: String): IntArray? {
        val text = host.substringBefore('%')
        if (text.count { it == ':' } < 2) return null
        var groups = text
        val tail = IntArray(0).toMutableList()
        if (groups.contains('.')) {
            val v4 = ipv4(groups.substringAfterLast(':')) ?: return null
            groups = groups.substringBeforeLast(':') + ":0:0"
            tail += v4.toList()
        }
        val halves = groups.split("::")
        if (halves.size > 2) return null
        fun parse(s: String): List<Int>? = if (s.isEmpty()) emptyList() else s.split(':').map { g ->
            if (g.isEmpty() || g.length > 4) return null
            g.toIntOrNull(16) ?: return null
        }
        val head = parse(halves[0]) ?: return null
        val rest = if (halves.size == 2) parse(halves[1]) ?: return null else emptyList()
        val words = if (halves.size == 2) {
            val fill = 8 - head.size - rest.size
            if (fill < 1) return null
            head + List(fill) { 0 } + rest
        } else head
        if (words.size != 8) return null
        val bytes = IntArray(16)
        words.forEachIndexed { i, w -> bytes[2 * i] = w shr 8; bytes[2 * i + 1] = w and 0xFF }
        if (tail.isNotEmpty()) for (i in 0..3) bytes[12 + i] = tail[i]
        return bytes
    }

    internal fun restrictedV6(b: IntArray): Boolean {
        if (b.all { it == 0 }) return true // ::
        if ((0..14).all { b[it] == 0 } && b[15] == 1) return true // ::1
        if ((b[0] and 0xFE) == 0xFC) return true // fc00::/7
        if (b[0] == 0xFE && (b[1] and 0xC0) == 0x80) return true // fe80::/10
        if (b[0] == 0xFF) return true // multicast
        val v4 = when {
            (0..9).all { b[it] == 0 } && b[10] == 0xFF && b[11] == 0xFF -> intArrayOf(b[12], b[13], b[14], b[15]) // ::ffff:a.b.c.d
            (0..11).all { b[it] == 0 } -> intArrayOf(b[12], b[13], b[14], b[15]) // ::a.b.c.d
            b[0] == 0 && b[1] == 0x64 && b[2] == 0xFF && b[3] == 0x9B && (4..11).all { b[it] == 0 } -> intArrayOf(b[12], b[13], b[14], b[15])
            b[0] == 0x20 && b[1] == 0x02 -> intArrayOf(b[2], b[3], b[4], b[5]) // 6to4
            else -> null
        }
        return v4 != null && restrictedV4(v4)
    }

    /** 24 random letters and digits, made once per install; no hardware id goes into it. */
    fun newInstallId(random: java.util.Random = java.security.SecureRandom()): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return String(CharArray(INSTALL_ID_LENGTH) { alphabet[random.nextInt(alphabet.length)] })
    }

    const val INSTALL_ID_LENGTH = 24

    /** A stored install id the app made ([newInstallId]); anything else is replaced by a new one. */
    fun isValidInstallId(id: String?): Boolean =
        id != null && id.length == INSTALL_ID_LENGTH && id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }

    /**
     * The `x-hwid` sent to [host]: the first 32 hex digits of HMAC-SHA256(key = [installId], host in lower case).
     * 32 hex digits fit the pattern Remnawave accepts (`[a-zA-Z0-9=-]{10,64}`).
     */
    fun hwidForHost(installId: String, host: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(installId.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(host.trim().lowercase().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }.take(32)
    }

    /**
     * The device headers of a subscription request to [url]: `x-hwid` ([hwidForHost] of the URL's host), and
     * `x-device-os`, `x-ver-os`, `x-device-model` when known (printable ASCII, one line, at most 64 characters; blank
     * ones are left out). Empty when [installId] is not one the app made or the URL has no host.
     */
    fun deviceHeaders(url: String, installId: String?, os: String, osVersion: String?, model: String?): Map<String, String> {
        if (!isValidInstallId(installId)) return emptyMap()
        val host = runCatching { URI(url.trim()).host }.getOrNull()?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        fun clean(v: String?) = v.orEmpty().filter { it.code in 0x20..0x7E }.trim().take(64).takeIf { it.isNotEmpty() }
        return buildMap {
            put("x-hwid", hwidForHost(installId!!, host))
            clean(os)?.let { put("x-device-os", it) }
            clean(osVersion)?.let { put("x-ver-os", it) }
            clean(model)?.let { put("x-device-model", it) }
        }
    }

    /** The User-Agent to fetch with: the subscription's own (printable ASCII, one line) or [DEFAULT_USER_AGENT]. */
    fun userAgent(custom: String?): String {
        val clean = custom.orEmpty().filter { it.code in 0x20..0x7E }.trim().take(MAX_USER_AGENT)
        return clean.ifEmpty { DEFAULT_USER_AGENT }
    }

    data class Usage(val upload: Long?, val download: Long?, val total: Long?, val expire: Long?) {
        val used: Long? get() = if (upload == null && download == null) null else (upload ?: 0L) + (download ?: 0L)
        /** Expiry in epoch milliseconds; null when there is none (0 means never). */
        val expiresAtMs: Long? get() = expire?.takeIf { it > 0 }?.let { if (it < 100_000_000_000L) it * 1000 else it }
    }

    data class Meta(
        val title: String? = null,
        val usage: Usage? = null,
        val updateIntervalHours: Int? = null,
        val supportUrl: String? = null,
    ) {
        val isEmpty: Boolean get() = title == null && usage == null && updateIntervalHours == null && supportUrl == null
    }

    /** Reads the subscription headers through [header] (case-insensitive name lookup). */
    fun meta(header: (String) -> String?): Meta = Meta(
        title = title(header("profile-title")),
        usage = usage(header("subscription-userinfo")),
        updateIntervalHours = updateIntervalHours(header("profile-update-interval")),
        supportUrl = supportUrl(header("support-url") ?: header("profile-web-page-url")),
    )

    /** `profile-title`: plain text or `base64:<utf-8>`; one line, no control characters, at most [MAX_TITLE]. */
    fun title(header: String?): String? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val text = if (raw.startsWith("base64:", ignoreCase = true)) base64Utf8(raw.substring(7)) ?: return null else raw
        val clean = text.filterNot { it.isISOControl() || it == '\u200E' || it == '\u200F' || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }
            .replace(Regex("\\s+"), " ").trim().take(MAX_TITLE).trim()
        return clean.ifEmpty { null }
    }

    /** `support-url`: an http(s) address only (no javascript:, tg: is allowed as Telegram's own scheme). */
    fun supportUrl(header: String?): String? {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        return when (uri.scheme?.lowercase()) {
            "https", "http" -> raw.takeIf { !uri.host.isNullOrBlank() }
            "tg" -> raw
            else -> null
        }
    }

    /** `upload=1; download=2; total=3; expire=4` (any order, spaces, missing fields). Null when nothing is there. */
    fun usage(header: String?): Usage? {
        if (header.isNullOrBlank()) return null
        val fields = header.split(';', ',').mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size != 2) null else kv[0].trim().lowercase() to kv[1].trim()
        }.toMap()
        fun num(k: String) = fields[k]?.let { v -> v.toLongOrNull() ?: v.toDoubleOrNull()?.toLong() }?.takeIf { it >= 0 }
        val u = Usage(num("upload"), num("download"), num("total"), num("expire"))
        return if (u.upload == null && u.download == null && u.total == null && u.expire == null) null else u
    }

    /** `profile-update-interval` in hours, 1..168. */
    fun updateIntervalHours(header: String?): Int? = header?.trim()?.toDoubleOrNull()?.toInt()?.takeIf { it in 1..168 }

    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** Standard or URL-safe base64, padded or not, to UTF-8; null when it is not base64. */
    internal fun base64Utf8(input: String): String? {
        val s = input.trim().replace('-', '+').replace('_', '/').trimEnd('=').filterNot { it.isWhitespace() }
        if (s.isEmpty() || s.length % 4 == 1) return null
        val out = java.io.ByteArrayOutputStream(s.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (c in s) {
            val v = B64.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xFF)
            }
        }
        return runCatching {
            java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(out.toByteArray())).toString()
        }.getOrNull()
    }
}
