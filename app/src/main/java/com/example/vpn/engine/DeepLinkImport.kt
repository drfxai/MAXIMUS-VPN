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
 * a host or with user info (`https://user:pass@…` hides where it really goes), a payload with no share link in it,
 * and anything longer than [MAX_LINK] / [MAX_PAYLOAD]. Pure.
 */
object DeepLinkImport {
    const val MAX_LINK = 16 * 1024
    const val MAX_PAYLOAD = 64 * 1024
    const val MAX_NAME = 80

    val SCHEMES = setOf("maximus", "hiddify", "v2rayng", "clash", "clashmeta", "sing-box")

    /** Share-link schemes a config payload may carry (the importer checks each one fully later). */
    private val LINK_SCHEMES = setOf("vless", "vmess", "trojan", "ss", "ssr", "hysteria2", "hy2", "hysteria", "tuic",
        "wireguard", "wg", "socks", "socks5", "anytls", "mieru", "naive+https", "dnstt", "slipstream", "cottendns", "soar")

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
        }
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
        val query = query(noFragment.substringAfter('?', ""))
        val pathValue = if (afterAction.startsWith("/")) afterAction.substring(1).let { p ->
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

    private fun query(q: String): Map<String, String> = if (q.isEmpty()) emptyMap() else q.split('&').mapNotNull { part ->
        val key = part.substringBefore('=').lowercase(Locale.ROOT).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        key to decode(part.substringAfter('=', ""))
    }.toMap()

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
