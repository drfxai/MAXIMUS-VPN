package com.drfxai.maximus.core.link

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** What an import produced: the nodes, and one line per entry that could not be used (no credentials in it). */
data class ImportResult(val nodes: List<ParsedNode>, val errors: List<String>) {
    val isEmpty: Boolean get() = nodes.isEmpty()
}

/**
 * Turns whatever the user pasted, imported from a file or a subscription returned into nodes:
 *  - one or many share links (one per line, or separated by spaces),
 *  - a base64 (standard or URL-safe, padded or not) list of share links, as most subscriptions serve,
 *  - a sing-box JSON config (its "outbounds" and "endpoints") or a single sing-box outbound object or an array of them,
 *  - a Shadowsocks SIP008 JSON document (`{"version": 1, "servers": [...]}`),
 *  - a Clash / Mihomo YAML config (its `proxies:` list, see [ClashYaml]).
 */
object SubscriptionDecoder {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    const val MAX_BYTES = 4 * 1024 * 1024
    const val MAX_NODES = 2000
    /** Splits a line only where another link starts, so a name with spaces in it ("#My node") stays whole. */
    private val LINK_START = Regex("\\s+(?=[A-Za-z][A-Za-z0-9+.-]*://)")

    fun decode(input: String): ImportResult {
        if (input.length > MAX_BYTES) return ImportResult(emptyList(), listOf("input is larger than 4 MiB"))
        val text = input.removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return ImportResult(emptyList(), listOf("nothing to import"))
        if (text.startsWith("{") || text.startsWith("[")) return SingBoxJsonImporter.import(text)
        if (ClashYaml.looksLike(text)) return clash(text)
        val lines = if (looksLikeLinks(text)) text else {
            val decoded = decodeBase64TextLenient(text)
            when {
                decoded == null -> text
                decoded.trimStart().startsWith("{") || decoded.trimStart().startsWith("[") -> return SingBoxJsonImporter.import(decoded)
                ClashYaml.looksLike(decoded) -> return clash(decoded)
                looksLikeLinks(decoded) -> decoded
                else -> text
            }
        }
        return decodeLines(lines)
    }

    private fun clash(text: String): ImportResult {
        val converted = ClashYaml.toLinks(text)
        if (converted.links.isEmpty()) return ImportResult(emptyList(), converted.errors)
        val r = decodeLines(converted.links.joinToString("\n"))
        return ImportResult(r.nodes, converted.errors + r.errors)
    }

    private fun looksLikeLinks(text: String) = text.lineSequence().any { line ->
        val t = line.trim(); t.contains("://") && ShareLinkParser.isShareLink(t)
    } || text.lineSequence().any { it.trim().contains("://") && it.trim().substringBefore("://").all { c -> c.isLetterOrDigit() } }

    private fun decodeLines(text: String): ImportResult {
        val nodes = ArrayList<ParsedNode>()
        val errors = ArrayList<String>()
        val entries = text.lineSequence().flatMap { it.trim().split(LINK_START).asSequence() }
            .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }.toList()
        entries.forEachIndexed { index, entry ->
            if (nodes.size >= MAX_NODES) { errors += "more than $MAX_NODES nodes; the rest were skipped"; return ImportResult(nodes, errors) }
            val scheme = entry.substringBefore("://", "").lowercase()
            if (scheme.isEmpty()) {
                // A nested base64 block (some subscriptions wrap again).
                val inner = decodeBase64TextLenient(entry)?.takeIf { looksLikeLinks(it) }
                if (inner != null) { val r = decodeLines(inner); nodes += r.nodes; errors += r.errors }
                else errors += "entry ${index + 1}: not a share link"
                return@forEachIndexed
            }
            when (val r = ShareLinkParser.parse(entry)) {
                is ParseResult.Ok -> nodes += r.node
                is ParseResult.Error -> errors += "entry ${index + 1} ($scheme): ${r.reason}"
            }
        }
        return ImportResult(nodes, errors)
    }

    internal fun parseJson(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()
}

/** Imports proxy outbounds and WireGuard endpoints from sing-box JSON. */
object SingBoxJsonImporter {
    private val OUTBOUND_TYPES = mapOf(
        "vless" to NodeProtocol.VLESS, "vmess" to NodeProtocol.VMESS, "trojan" to NodeProtocol.TROJAN,
        "shadowsocks" to NodeProtocol.SHADOWSOCKS, "hysteria2" to NodeProtocol.HYSTERIA2, "tuic" to NodeProtocol.TUIC,
        "hysteria" to NodeProtocol.SINGBOX, "anytls" to NodeProtocol.SINGBOX, "ssh" to NodeProtocol.SINGBOX,
        "socks" to NodeProtocol.SINGBOX, "http" to NodeProtocol.SINGBOX,
    )
    private val IGNORED = setOf("direct", "block", "dns", "selector", "urltest")

    fun import(text: String): ImportResult {
        val root = SubscriptionDecoder.parseJson(text) ?: return ImportResult(emptyList(), listOf("not valid JSON"))
        val nodes = ArrayList<ParsedNode>()
        val errors = ArrayList<String>()
        val outbounds: List<JsonElement>
        val endpoints: List<JsonElement>
        when (root) {
            is JsonArray -> { outbounds = root; endpoints = emptyList() }
            is JsonObject -> if (root["outbounds"] == null && root["servers"] is JsonArray) {
                return sip008(root["servers"] as JsonArray)
            } else if (root["outbounds"] is JsonArray || root["endpoints"] is JsonArray) {
                outbounds = (root["outbounds"] as? JsonArray).orEmpty()
                endpoints = (root["endpoints"] as? JsonArray).orEmpty()
            } else if (root["type"] != null) {
                val isEndpoint = (root["type"] as? JsonPrimitive)?.content == "wireguard" && root["peers"] != null
                outbounds = if (isEndpoint) emptyList() else listOf(root)
                endpoints = if (isEndpoint) listOf(root) else emptyList()
            } else return ImportResult(emptyList(), listOf("JSON has no sing-box outbounds"))
            else -> return ImportResult(emptyList(), listOf("JSON has no sing-box outbounds"))
        }
        outbounds.forEachIndexed { i, el -> one(el, i, endpoint = false)?.let { r -> r.fold({ nodes += it }, { errors += it }) } }
        endpoints.forEachIndexed { i, el -> one(el, i, endpoint = true)?.let { r -> r.fold({ nodes += it }, { errors += it }) } }
        if (nodes.isEmpty() && errors.isEmpty()) errors += "JSON has no proxy outbounds"
        return ImportResult(nodes, errors)
    }

    /** Shadowsocks SIP008: each server becomes an ss:// link for [ShareLinkParser]. */
    private fun sip008(servers: JsonArray): ImportResult {
        val nodes = ArrayList<ParsedNode>()
        val errors = ArrayList<String>()
        servers.forEachIndexed { i, el ->
            val o = el as? JsonObject ?: run { errors += "server ${i + 1}: not an object"; return@forEachIndexed }
            fun s(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content?.trim()?.ifEmpty { null }
            val server = s("server"); val port = s("server_port")?.toIntOrNull(); val method = s("method")
            if (server == null || port == null || method == null) { errors += "server ${i + 1}: needs server, server_port and method"; return@forEachIndexed }
            fun enc(v: String) = java.net.URLEncoder.encode(v, Charsets.UTF_8).replace("+", "%20")
            val host = if (server.contains(':') && !server.startsWith("[")) "[$server]" else server
            val plugin = s("plugin")?.let { p -> s("plugin_opts")?.let { "$p;$it" } ?: p }
            val link = "ss://" + enc("$method:${s("password") ?: ""}") + "@$host:$port" +
                (plugin?.let { "?plugin=" + enc(it) } ?: "") + "#" + enc(s("remarks") ?: "SS $server:$port")
            when (val r = ShareLinkParser.parse(link)) {
                is ParseResult.Ok -> nodes += r.node
                is ParseResult.Error -> errors += "server ${i + 1} (ss): ${r.reason}"
            }
        }
        if (nodes.isEmpty() && errors.isEmpty()) errors += "SIP008 document has no servers"
        return ImportResult(nodes, errors)
    }

    private sealed class R { data class N(val n: ParsedNode) : R(); data class E(val e: String) : R()
        fun fold(a: (ParsedNode) -> Unit, b: (String) -> Unit) = when (this) { is N -> a(n); is E -> b(e) } }

    private fun one(el: JsonElement, index: Int, endpoint: Boolean): R? {
        val obj = el as? JsonObject ?: return R.E("item ${index + 1}: not an object")
        val type = (obj["type"] as? JsonPrimitive)?.content ?: return R.E("item ${index + 1}: no type")
        if (type in IGNORED) return null
        val tag = (obj["tag"] as? JsonPrimitive)?.content
        if (obj["detour"] != null) return R.E("item ${index + 1} ($type): chained outbounds (detour) are not supported yet")
        val protocol = if (endpoint) {
            if (type != "wireguard") return R.E("item ${index + 1}: endpoint type '$type' is not supported")
            NodeProtocol.WIREGUARD
        } else {
            if (type == "wireguard") return R.E("item ${index + 1}: legacy WireGuard outbound; use a sing-box 1.11+ endpoint")
            OUTBOUND_TYPES[type] ?: return R.E("item ${index + 1}: outbound type '$type' is not supported")
        }
        val server: String
        val port: Int
        if (endpoint) {
            val peer = (obj["peers"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return R.E("item ${index + 1}: WireGuard endpoint has no peer")
            server = (peer["address"] as? JsonPrimitive)?.content ?: return R.E("item ${index + 1}: WireGuard peer has no address")
            port = (peer["port"] as? JsonPrimitive)?.intOrNull ?: return R.E("item ${index + 1}: WireGuard peer has no port")
        } else {
            server = (obj["server"] as? JsonPrimitive)?.content ?: return R.E("item ${index + 1} ($type): no server")
            port = (obj["server_port"] as? JsonPrimitive)?.intOrNull ?: return R.E("item ${index + 1} ($type): no server_port")
        }
        if (port !in 1..65535) return R.E("item ${index + 1} ($type): port out of range")
        val clean = JsonObject(obj.filterKeys { it != "tag" })
        val transportType = ((obj["transport"] as? JsonObject)?.get("type") as? JsonPrimitive)?.content
        val tls = obj["tls"] as? JsonObject
        val cdn = tls != null && tls["reality"] == null && transportType in setOf("ws", "grpc", "httpupgrade", "http")
        val name = tag?.trim()?.take(120)?.ifEmpty { null } ?: "${protocol.label} $server:$port"
        return R.N(ParsedNode(name, protocol, server, port, clean, endpoint = endpoint, cdnTransport = cdn))
    }
}

/**
 * Subscription URLs: http(s) only, with a host; no other schemes (file:, javascript:...), and never a loopback,
 * private or link-local host (the same policy as the Android app, [com.example.vpn.subscription.SubscriptionLink]).
 */
object SubscriptionUrl {
    fun validate(url: String): String? {
        val u = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return "not a valid URL"
        if (u.scheme?.lowercase() !in setOf("https", "http")) return "subscription URLs must start with https:// or http://"
        if (u.host.isNullOrBlank()) return "subscription URL has no host"
        return com.example.vpn.subscription.SubscriptionLink.hostRefusal(url)
    }

    fun looksLikeSubscription(text: String): Boolean {
        val t = text.trim()
        return !t.contains('\n') && (t.startsWith("https://", true) || t.startsWith("http://", true)) && validate(t) == null
    }
}
