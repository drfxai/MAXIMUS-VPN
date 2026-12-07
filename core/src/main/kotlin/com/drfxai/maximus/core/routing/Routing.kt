package com.drfxai.maximus.core.routing

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

@Serializable
enum class RouteAction { DIRECT, PROXY, BLOCK }

/** One user rule: a domain, domain suffix, keyword, IP or CIDR, and where its traffic goes. */
@Serializable
data class RouteRule(val match: String, val action: RouteAction)

/**
 * What goes where. Default is Global: everything goes through the tunnel except LAN and ping (ICMP). Iran mode
 * ([iranDirect]) sends Iranian sites and IPs direct (they are often unreachable or slow through foreign exits, and
 * banking sites refuse foreign IPs), as Iran-focused clients do. Nothing is blocked by default.
 */
@Serializable
data class RoutingSettings(
    /** Iran mode: Iranian sites and IPs go direct. Off by default (Global: everything through the tunnel). */
    val iranDirect: Boolean = false,
    val rules: List<RouteRule> = emptyList(),
    /** Executable names (e.g. "steam.exe") whose traffic bypasses the tunnel (TUN mode, sing-box process rules). */
    val appBypass: List<String> = emptyList(),
    val pingDirect: Boolean = true,
)

/** A parsed rule target. */
sealed class Matcher {
    data class Domain(val name: String) : Matcher()
    data class Suffix(val suffix: String) : Matcher()
    data class Keyword(val word: String) : Matcher()
    data class Cidr(val cidr: String) : Matcher()
}

object RoutingRules {
    /** sing-box rule-set tags and files (local binary .srs, bundled by scripts/windows/fetch-rulesets.sh). */
    const val GEOIP_IR = "geoip-ir"
    const val GEOSITE_IR = "geosite-category-ir"
    val RULE_SET_FILES = mapOf(GEOIP_IR to "geoip-ir.srs", GEOSITE_IR to "geosite-category-ir.srs")

    private val label = Regex("^(?!-)[a-z0-9_-]{1,63}(?<!-)$")

    private fun hostname(s: String): String? {
        val h = s.trim().trimEnd('.').lowercase()
        if (h.isEmpty() || h.length > 253) return null
        val ascii = runCatching { java.net.IDN.toASCII(h, java.net.IDN.ALLOW_UNASSIGNED).lowercase() }.getOrNull() ?: return null
        return ascii.takeIf { a -> a.split('.').all { label.matches(it) } }
    }

    private fun ipv4(s: String): Boolean {
        val p = s.split('.')
        return p.size == 4 && p.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) && it.toInt() <= 255 }
    }

    private fun ipv6(s: String): Boolean = s.contains(':') && s.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' } &&
        runCatching { java.net.InetAddress.getByName(s) is java.net.Inet6Address }.getOrDefault(false)

    /**
     * Reads one rule target as v2ray-style text: `domain:` / `full:` exact name, `*.x` / `.x` / `suffix:` suffix,
     * `keyword:`, an IPv4/IPv6 address or CIDR; a bare name means that domain and its subdomains. Null when invalid.
     */
    fun classify(text: String): Matcher? {
        val t = text.trim()
        if (t.isEmpty() || t.startsWith("#")) return null
        val (prefix, rest) = t.indexOf(':').let { i ->
            val p = if (i > 0) t.substring(0, i).lowercase() else ""
            if (p in setOf("domain", "full", "suffix", "keyword", "ip", "cidr")) p to t.substring(i + 1).trim() else "" to t
        }
        return when (prefix) {
            "full", "domain" -> hostname(rest)?.let { Matcher.Domain(it) }
            "suffix" -> hostname(rest.removePrefix("*.").removePrefix("."))?.let { Matcher.Suffix(it) }
            "keyword" -> rest.lowercase().takeIf { it.isNotEmpty() && it.length <= 64 && it.all { c -> c.isLetterOrDigit() || c in "-_." } }?.let { Matcher.Keyword(it) }
            else -> cidr(rest)?.let { Matcher.Cidr(it) }
                ?: if (rest.startsWith("*.") || rest.startsWith(".")) hostname(rest.removePrefix("*.").removePrefix("."))?.let { Matcher.Suffix(it) }
                else hostname(rest)?.let { Matcher.Suffix(it) }
        }
    }

    /** "1.2.3.4" -> "1.2.3.4/32", "10.0.0.0/8" kept; IPv6 likewise. Null when not an address. */
    fun cidr(text: String): String? {
        val parts = text.trim().split('/')
        if (parts.size > 2) return null
        val ip = parts[0]
        val v4 = ipv4(ip)
        if (!v4 && !ipv6(ip)) return null
        val max = if (v4) 32 else 128
        val bits = if (parts.size == 2) parts[1].toIntOrNull()?.takeIf { it in 0..max } ?: return null else max
        return "$ip/$bits"
    }

    /** One target per line (or comma/space separated); invalid lines are reported back, not silently kept. */
    fun parseLines(text: String, action: RouteAction): Pair<List<RouteRule>, List<String>> {
        val ok = ArrayList<RouteRule>(); val bad = ArrayList<String>()
        text.split('\n', ',', ';').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { item ->
            if (classify(item) != null) ok += RouteRule(item, action) else bad += item
        }
        return ok.distinct() to bad
    }

    /** Valid executable names for App Bypass ("chrome.exe"); paths are reduced to the file name. */
    fun appName(text: String): String? {
        val name = text.trim().replace('\\', '/').substringAfterLast('/').trim()
        return name.takeIf { Regex("^[A-Za-z0-9 ._()+-]{1,120}\\.exe$", RegexOption.IGNORE_CASE).matches(it) }
    }

    private fun outboundFor(a: RouteAction, proxyTag: String, directTag: String): Pair<String, String?> = when (a) {
        RouteAction.DIRECT -> "route" to directTag
        RouteAction.PROXY -> "route" to proxyTag
        RouteAction.BLOCK -> "reject" to null
    }

    /**
     * The sing-box route rules for [s], in order: user rules (first match wins, as written), App Bypass, ping, then
     * Iranian sites and IPs. [ruleSetsAvailable] says whether the bundled geoip/geosite files exist (a missing local
     * rule-set makes sing-box refuse the whole config); without them `.ir` domains still go direct.
     */
    fun singBoxRules(s: RoutingSettings, proxyTag: String, directTag: String, ruleSetsAvailable: Boolean, tunMode: Boolean): JsonArray = buildJsonArray {
        // Group consecutive rules with the same action and kind so the config stays short and ordered.
        s.rules.forEach { r ->
            val m = classify(r.match) ?: return@forEach
            val (action, out) = outboundFor(r.action, proxyTag, directTag)
            add(buildJsonObject {
                when (m) {
                    is Matcher.Domain -> putJsonArray("domain") { add(JsonPrimitive(m.name)) }
                    is Matcher.Suffix -> putJsonArray("domain_suffix") { add(JsonPrimitive(m.suffix)) }
                    is Matcher.Keyword -> putJsonArray("domain_keyword") { add(JsonPrimitive(m.word)) }
                    is Matcher.Cidr -> putJsonArray("ip_cidr") { add(JsonPrimitive(m.cidr)) }
                }
                put("action", action)
                if (out != null) put("outbound", out)
            })
        }
        val apps = s.appBypass.mapNotNull(::appName).distinctBy { it.lowercase() }
        if (tunMode && apps.isNotEmpty()) add(buildJsonObject {
            putJsonArray("process_name") { apps.forEach { add(JsonPrimitive(it)) } }
            put("outbound", directTag)
        })
        if (tunMode && s.pingDirect) add(buildJsonObject { putJsonArray("network") { add(JsonPrimitive("icmp")) }; put("outbound", directTag) })
        if (s.iranDirect) {
            add(buildJsonObject { putJsonArray("domain_suffix") { add(JsonPrimitive("ir")) }; put("outbound", directTag) })
            if (ruleSetsAvailable) add(buildJsonObject {
                putJsonArray("rule_set") { add(JsonPrimitive(GEOSITE_IR)); add(JsonPrimitive(GEOIP_IR)) }
                put("outbound", directTag)
            })
        }
    }

    /** Local rule-set definitions for the bundled files in [dir], or empty when not used. */
    fun ruleSets(s: RoutingSettings, dir: String?): JsonArray = buildJsonArray {
        if (!s.iranDirect || dir == null) return@buildJsonArray
        RULE_SET_FILES.forEach { (tag, file) ->
            add(buildJsonObject {
                put("type", "local"); put("tag", tag); put("format", "binary")
                put("path", dir.trimEnd('/', '\\') + java.io.File.separator + file)
            })
        }
    }

    fun ruleCount(s: RoutingSettings): Int = s.rules.count { classify(it.match) != null }
}
