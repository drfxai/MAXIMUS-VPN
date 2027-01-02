package com.example.vpn.engine

import java.net.URI
import java.net.URLDecoder
import java.util.Base64
import java.util.Locale

/**
 * One-tap import links, read on Android (an intent filter on MainActivity) and on Windows (the `maximus:` URL
 * protocol) by this same file (core/build.gradle.kts shares it copy-free). Nothing is added from a link by itself:
 * every [Request] is shown to the user on a confirm sheet first, with [Request.host] or [Request.count] so they can
 * see what they are adding.
 *
 * Accepted forms (written from each client's public link format; no client code is copied):
 * - `maximus://import?url=<url-encoded subscription or share link>[&name=…]`, and `maximus://import/<url-or-link>`
 * - `maximus://add/<base64 share link(s)>` (standard or URL-safe Base64, padded or not)
 * - `hiddify://import/<url>[#name]`
 * - `v2rayng://install-config?url=…` and `v2rayng://install-sub?url=…`
 * - `clash://install-config?url=…[&name=…]` (also `clashmeta://`)
 * - `sing-box://import-remote-profile?url=…[#name]`
 *
 * Refused: any other scheme or path, a URL that is not http(s) (file:, content:, javascript:, data:…), a URL without
 * a host or with user info (`https://user:pass@…` hides where it really goes), a URL whose host is this device or the
 * local network ([isLocalHost]), a payload with no share link in it, and anything longer than [MAX_LINK] /
 * [MAX_PAYLOAD]. An unencoded `url=` value keeps its own '&' parameters ([query]). Pure (java.net/java.util only).
 */
object DeepLinkImport {
    const val MAX_LINK = 16 * 1024
    const val MAX_PAYLOAD = 64 * 1024
    const val MAX_NAME = 80

    val SCHEMES = setOf("maximus", "hiddify", "v2rayng", "clash", "clashmeta", "sing-box")

    /** Share-link schemes a config payload may carry (the importer checks each one fully later). */
    private val LINK_SCHEMES = setOf("vless", "vmess", "trojan", "ss", "ssr", "hysteria2", "hy2", "hysteria", "tuic",
        "wireguard", "wg", "socks", "socks5", "anytls", "mieru", "naive+https", "dnstt", "slipstream", "cottendns", "soar", "unbar", "vaydns")

    sealed class Request {
        abstract val source: String
        /** The name the link gives (may be empty). */
        abstract val name: String
        /** A subscription (or remote profile) to add and refresh. */
        data class Subscription(val url: String, override val name: String, override val source: String) : Request() {
            val host: String get() = runCatching { URI(url).host.orEmpty() }.getOrDefault("")
            val insecure: Boolean get() = url.lowercase(Locale.ROOT).startsWith("http://")
        }
        /** One or more share links to add as saved configs. */
        data class Config(val text: String, override val name: String, override val source: String) : Request() {
            val count: Int get() = text.lineSequence().count { isShareLink(it.trim()) }
            /** Where each config sends traffic (protocol and host:port), in order, for the confirm sheet. */
            val endpoints: List<Endpoint> get() = text.lineSequence().map { it.trim() }.filter { isShareLink(it) }.map { endpoint(it) }.toList()
        }
    }

    /**
     * Where one share link sends traffic: its protocol ("VLESS") and server ("example.com:443"); [server] is null when
     * the link does not say in a form this summary reads (the importer still checks the link fully).
     */
    data class Endpoint(val protocol: String, val server: String?) {
        override fun toString(): String = protocol + " \u00B7 " + (server ?: "?")
    }

    /**
     * The request [link] asks for, or null when it is not an import link this app accepts. [allowHttp] false refuses a
     * plain-HTTP subscription URL outright: the Android app fetches subscriptions over HTTPS only
     * (SubscriptionManager.isValidSubscriptionUrl, network_security_config), so a confirm sheet for one could never succeed.
     */
    fun parse(link: String, allowHttp: Boolean = true): Request? {
        val raw = link.trim()
        if (raw.isEmpty() || raw.length > MAX_LINK) return null
        val scheme = raw.substringBefore(':', "").lowercase(Locale.ROOT)
        if (scheme !in SCHEMES || !raw.substring(scheme.length).startsWith("://")) return null
        val rest = raw.substring(scheme.length + 3)
        val fragment = rest.substringAfter('#', "").let(::decode)
        val noFragment = rest.substringBefore('#')
        val action = noFragment.substringBefore('?').substringBefore('/').lowercase(Locale.ROOT)
        val afterAction = noFragment.substring(minOf(noFragment.length, noFragment.substringBefore('?').substringBefore('/').length))
        // The path form ("import/<url>") has no query of its own: a '?' after the slash belongs to the embedded URL, so its
        // parameters (an imported URL's own ?name=…) are never read as the link's name.
        val query = when {
            afterAction.startsWith("?") -> query(afterAction.substring(1))
            afterAction.startsWith("/?") -> query(afterAction.substring(2)) // "install-sub/?url=…"
            else -> emptyMap()
        }
        val pathValue = if (afterAction.startsWith("/") && !afterAction.startsWith("/?")) afterAction.substring(1).let { p ->
            // A path value may carry its own query (an imported https URL with ?token=…): keep the whole rest.
            if (p.isEmpty()) null else p
        } else null
        val name = clean(query["name"] ?: query["remarks"] ?: fragment)
        return when (scheme) {
            "maximus" -> when (action) {
                "import" -> target(query["url"] ?: pathValue?.let { decodeOnce(it) }, name, raw, allowHttp)
                "add" -> pathValue?.let { decodeBase64(it.substringBefore('?')) }?.let { config(it, name, raw) }
                else -> null
            }
            "hiddify" -> if (action == "import") target(pathValue?.let { decodeOnce(it) } ?: query["url"], name, raw, allowHttp) else null
            "v2rayng" -> if (action == "install-config" || action == "install-sub") target(query["url"], name, raw, allowHttp) else null
            "clash", "clashmeta" -> if (action == "install-config") target(query["url"], name, raw, allowHttp) else null
            "sing-box" -> if (action == "import-remote-profile") target(query["url"], name, raw, allowHttp) else null
            else -> null
        }
    }

    /** A subscription when [value] is an http(s) URL, a config when it holds share links, else null. */
    private fun target(value: String?, name: String, source: String, allowHttp: Boolean): Request? {
        val v = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val lower = v.lowercase(Locale.ROOT)
        if (lower.startsWith("https://") || lower.startsWith("http://")) {
            if (!allowHttp && lower.startsWith("http://")) return null
            val uri = runCatching { URI(v) }.getOrNull() ?: return null
            if (uri.host.isNullOrBlank() || uri.rawUserInfo != null) return null
            if (v.any { it.isWhitespace() || it.code < 0x20 }) return null
            // A link must not make the app fetch from this device or the local network (router pages, local ports).
            if (isLocalHost(uri.host)) return null
            return Request.Subscription(v, name, source)
        }
        return config(v, name, source)
    }

    private fun config(text: String, name: String, source: String): Request? {
        if (text.length > MAX_PAYLOAD) return null
        val links = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (links.isEmpty() || links.none { isShareLink(it) }) return null
        return Request.Config(links.filter { isShareLink(it) }.joinToString("\n"), name, source)
    }

    /** True for a `scheme://…` share link of a protocol this app imports. */
    fun isShareLink(line: String): Boolean {
        val s = line.substringBefore("://", "").lowercase(Locale.ROOT)
        return s in LINK_SCHEMES && line.length > s.length + 3
    }

    /**
     * The link's query parameters. `url=` normally comes URL-encoded; when it does not (`url=https://x/sub?token=a&b=c`,
     * common in shared links), every '&' after it belongs to that URL, so its value is the whole rest of the query and
     * no later parameter is read (the name then comes from the fragment only).
     */
    internal fun query(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        var rest = q
        while (rest.isNotEmpty()) {
            val part = rest.substringBefore('&')
            val key = part.substringBefore('=').lowercase(Locale.ROOT)
            val raw = part.substringAfter('=', "")
            if (key == "url" && RAW_URL.containsMatchIn(raw)) {
                out.putIfAbsent(key, rest.substringAfter('=', "")) // written out as is: not decoded again
                break
            }
            if (key.isNotEmpty()) out.putIfAbsent(key, decode(raw))
            rest = rest.substringAfter('&', "")
        }
        return out
    }

    /** An http(s) URL written out without encoding ("https://…", not "https%3A%2F%2F…"). */
    private val RAW_URL = Regex("^https?://", RegexOption.IGNORE_CASE)

    /**
     * True when [host] (a URI host: a name, an IPv4 literal or a bracketed IPv6 literal) is this device or a local
     * network: localhost and *.localhost, *.local, *.lan, *.internal, *.home.arpa, loopback, private (10/8, 172.16/12,
     * 192.168/16, 100.64/10 CGNAT, fc00::/7), link-local (169.254/16, fe80::/10), unspecified, and numeric host forms
     * other than a plain dotted quad ("2130706433", "0x7f.1"), which resolvers read as addresses. A public name that
     * resolves to a local address is caught when the app resolves it ([isLocalAddress]).
     */
    fun isLocalHost(host: String?): Boolean {
        val h = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]") ?: return true
        if (h.isEmpty()) return true
        if (h == "localhost" || LOCAL_SUFFIXES.any { h.endsWith(it) }) return true
        if (h.contains(':')) return ipv6Bytes(h)?.let(::isLocalAddress) ?: true
        val labels = h.split('.')
        val looksNumeric = labels.last().let { it.isNotEmpty() && (it.all(Char::isDigit) || it.startsWith("0x")) }
        if (!looksNumeric) return false
        val quad = labels.takeIf { it.size == 4 && it.all { p -> p.isNotEmpty() && p.length <= 3 && p.all(Char::isDigit) && p.toInt() <= 255 } }
            ?: return true
        return isLocalAddress(ByteArray(4) { quad[it].toInt().toByte() })
    }

    private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa", ".localdomain")

    /** True for a loopback, private, CGNAT, link-local, multicast or unspecified address (4 or 16 bytes). */
    fun isLocalAddress(a: ByteArray): Boolean {
        fun u(i: Int) = a[i].toInt() and 0xff
        return when (a.size) {
            4 -> u(0) == 0 || u(0) == 127 || u(0) == 10 || (u(0) == 172 && u(1) in 16..31) || (u(0) == 192 && u(1) == 168) ||
                (u(0) == 169 && u(1) == 254) || (u(0) == 100 && u(1) in 64..127) || u(0) >= 224
            16 -> {
                val allZeroTo = { n: Int -> (0 until n).all { u(it) == 0 } }
                when {
                    allZeroTo(15) && (u(15) == 0 || u(15) == 1) -> true // :: and ::1
                    allZeroTo(10) && u(10) == 0xff && u(11) == 0xff -> isLocalAddress(a.copyOfRange(12, 16)) // ::ffff:a.b.c.d
                    (u(0) and 0xfe) == 0xfc -> true // fc00::/7
                    u(0) == 0xfe && (u(1) and 0xc0) == 0x80 -> true // fe80::/10
                    u(0) == 0xff -> true // multicast
                    else -> false
                }
            }
            else -> true
        }
    }

    private fun ipv6Bytes(h: String): ByteArray? = runCatching {
        if (!h.all { it.isLetterOrDigit() || it == ':' || it == '.' || it == '%' }) return null
        java.net.InetAddress.getByName("[" + h.substringBefore('%') + "]").address // a literal: never a DNS lookup
    }.getOrNull()

    /** The protocol and server [link] (a share link) names, for the confirm sheet. Best effort, never throws. */
    fun endpoint(link: String): Endpoint {
        val scheme = link.substringBefore("://").lowercase(Locale.ROOT)
        val protocol = PROTOCOL_LABELS[scheme] ?: scheme.uppercase(Locale.ROOT)
        val body = link.substringAfter("://").substringBefore('#')
        val server = runCatching {
            when (scheme) {
                "vmess" -> vmessServer(body) ?: authority(body)
                // Unbar links carry the zone inside Base64 JSON; the importer shows it on its own preview.
                "unbar" -> null
                // SIP002 "ss://<userinfo>@host:port", or the legacy "ss://<base64 of method:password@host:port>".
                "ss" -> if (body.contains('@')) authority(body)
                    else base64Text(body.substringBefore('?').trimEnd('/'))?.substringAfterLast('@')?.trim()?.takeIf { it.isNotEmpty() }
                "ssr" -> base64Text(body)?.let { t ->
                    val parts = t.substringBefore('/').split(':')
                    if (parts.size >= 6) hostPort(parts.dropLast(5).joinToString(":"), parts[parts.size - 5]) else null
                }
                else -> authority(body)
            }
        }.getOrNull()
        return Endpoint(protocol, server?.takeIf { it.isNotBlank() && it.length <= 300 })
    }

    private val PROTOCOL_LABELS = mapOf("vless" to "VLESS", "vmess" to "VMess", "trojan" to "Trojan", "ss" to "Shadowsocks",
        "ssr" to "ShadowsocksR", "hysteria2" to "Hysteria2", "hy2" to "Hysteria2", "hysteria" to "Hysteria", "tuic" to "TUIC",
        "wireguard" to "WireGuard", "wg" to "WireGuard", "socks" to "SOCKS", "socks5" to "SOCKS5", "anytls" to "AnyTLS",
        "mieru" to "Mieru", "naive+https" to "Naive", "dnstt" to "DNSTT", "slipstream" to "Slipstream", "cottendns" to "CottenDNS",
        "soar" to "SOAR", "unbar" to "Soar (Unbar)", "vaydns" to "VayDNS")

    /** host:port from "user@host:port/path?query" (IPv6 kept in brackets). */
    private fun authority(body: String): String? {
        val auth = body.substringBefore('/').substringBefore('?').substringAfterLast('@')
        if (auth.isEmpty()) return null
        return decode(auth).takeIf { it.none { c -> c.isWhitespace() || c.isISOControl() } }
    }

    private fun hostPort(host: String, port: String): String = (if (host.contains(':') && !host.startsWith("[")) "[$host]" else host) + ":" + port

    private fun vmessServer(body: String): String? {
        val json = base64Text(body.substringBefore('?')) ?: return null
        val host = Regex("\"add\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1) ?: return null
        val port = Regex("\"port\"\\s*:\\s*\"?(\\d{1,5})").find(json)?.groupValues?.get(1) ?: return host
        return hostPort(host, port)
    }

    private fun base64Text(s: String): String? {
        val t = decode(s).trim()
        if (t.isEmpty() || t.length > MAX_PAYLOAD) return null
        val padded = t.trimEnd('=').let { it.padEnd((it.length + 3) / 4 * 4, '=') }
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(padded) }.getOrNull() ?: return null
        return String(bytes, Charsets.UTF_8).takeIf { it.none { c -> c.code == 0 } }
    }

    /** Percent-decodes once; '+' stays '+' (a Base64 or share link may hold it). */
    private fun decode(s: String): String = runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** A path value is decoded only when it is still percent-encoded (`https%3A%2F%2F…`). */
    private fun decodeOnce(s: String): String = if (s.contains("://")) s else decode(s)

    private fun decodeBase64(s: String): String? {
        val t = decode(s).trim().replace("\n", "").replace("\r", "")
        if (t.isEmpty() || t.length > MAX_PAYLOAD * 4 / 3 + 4) return null
        val padded = t.trimEnd('=').let { it.padEnd((it.length + 3) / 4 * 4, '=') }
        val bytes = runCatching { Base64.getDecoder().decode(padded) }.getOrNull()
            ?: runCatching { Base64.getUrlDecoder().decode(padded) }.getOrNull() ?: return null
        val text = String(bytes, Charsets.UTF_8)
        return text.takeIf { it.none { c -> c.code == 0 } }
    }

    /**
     * The link's name as shown on the confirm sheet: no control characters and no invisible format characters
     * (bidi overrides such as U+202E, zero-width joiners), which could make a name read as something it is not.
     */
    private fun clean(name: String): String =
        name.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }.trim().take(MAX_NAME)
}
