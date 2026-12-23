package com.example.vpn.subscription

import com.example.vpn.engine.DeepLinkImport

/**
 * The subscription in a pasted text that [SubscriptionLink.detect] reads as configuration text, for Nodes > Add on
 * Android and Add subscription on Windows (core/build.gradle.kts shares this file). Pure (java.* only).
 *
 * [SubscriptionLink.detect] takes a text as a subscription only when every word in it is an http(s) address. Panels and
 * sellers usually send more than that, and those pastes used to be imported as configs and fail ("no valid config"):
 * - an app import link (`clash://install-config?url=…`, `sing-box://import-remote-profile?url=…#name`,
 *   `hiddify://import/<url>`, `v2rayng://install-config?url=…`, `maximus://import?url=…`), read by [DeepLinkImport];
 * - the address inside a message ("Your link: https://panel.example/sub/abc (valid 30 days)"), with any further
 *   addresses after it kept as mirrors.
 *
 * Configurations always win: text holding a share link, JSON, Clash/Mihomo YAML, or no address at all is left to the
 * config importer ([find] answers null). An address on this device or the local network is never returned
 * ([SubscriptionLink.hostRefusal]), the same rule the download enforces again on every lookup and redirect.
 */
object PastedSubscription {
    const val MAX_TEXT = 64 * 1024
    const val MAX_URLS = 8

    /**
     * [url] the subscription, [mirrors] further addresses, [name] what an import link called it (null: the panel's
     * `profile-title` names it), [embedded] true when the address was picked out of other text (shown to the user).
     */
    data class Found(val url: String, val mirrors: List<String> = emptyList(), val name: String? = null, val embedded: Boolean = false)

    private val HTTP_URL = Regex("(?i)https?://[^\\s\"'<>`]+")
    private val YAML_PROXIES = Regex("(?m)^\\s*(proxies|proxy-providers|outbounds)\\s*:")

    fun find(raw: String): Found? {
        val text = raw.removePrefix("\uFEFF").trim()
        if (text.isEmpty() || text.length > MAX_TEXT) return null
        when (val d = SubscriptionLink.detect(text)) {
            is SubscriptionLink.Detected.Subscription -> return Found(d.url, d.mirrors)
            is SubscriptionLink.Detected.Refused, SubscriptionLink.Detected.Empty -> return null
            is SubscriptionLink.Detected.Configs -> Unit
        }
        val tokens = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
        // One app import link (the form a "Copy link" or "Add to app" button gives).
        if (tokens.size == 1) {
            val request = DeepLinkImport.parse(tokens[0], allowHttp = true)
            if (request is DeepLinkImport.Request.Subscription) {
                return if (SubscriptionLink.hostRefusal(request.url) == null) Found(request.url, name = request.name.trim().ifEmpty { null }) else null
            }
            if (request != null) return null // an import link carrying configs: the config importer reads it
        }
        if (looksLikeConfigs(text, tokens)) return null
        val urls = HTTP_URL.findAll(text).map { trimUrl(it.value) }
            .filter { SubscriptionLink.isHttpUrl(it) && SubscriptionLink.hostRefusal(it) == null }
            .distinct().take(MAX_URLS).toList()
        if (urls.isEmpty()) return null
        return Found(urls.first(), urls.drop(1), embedded = true)
    }

    /** Share links, JSON, YAML proxies, or a text with no address in it: left to the config importer. */
    internal fun looksLikeConfigs(text: String, tokens: List<String>): Boolean {
        if (text.startsWith("{") || text.startsWith("[")) return true
        if (YAML_PROXIES.containsMatchIn(text)) return true
        if (tokens.any { t -> DeepLinkImport.isShareLink(t.trim().trimStart('(', '[', '<', '"', '\'')) }) return true
        // A share link written mid-sentence ("config:vless://…") still makes the text configs.
        if (Regex("(?i)(?<![a-z0-9+.-])(vless|vmess|trojan|ss|ssr|hysteria2?|hy2|tuic|wireguard|wg|anytls|socks5?)://").containsMatchIn(text)) return true
        return !text.contains("://")
    }

    /** Drops punctuation that ends a sentence or wraps a link: "(https://a/b)." -> https://a/b. */
    internal fun trimUrl(u: String): String {
        var s = u.trim()
        while (s.isNotEmpty() && s.last() in ".,;:!?)]}>»”’'\"،") {
            if (s.last() == ')' && s.count { it == '(' } >= s.count { it == ')' }) break
            s = s.dropLast(1)
        }
        return s
    }
}
