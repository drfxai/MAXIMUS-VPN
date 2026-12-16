package com.drfxai.maximus.core.singbox

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Where the tunnel sends traffic. */
sealed class Upstream {
    /** A local engine (Lantern/Radiance, Psiphon) listening on an authenticated or open loopback SOCKS5 port. */
    data class Socks(val port: Int, val username: String? = null, val password: String? = null, val udp: Boolean = false) : Upstream() {
        init { require(port in 1..65535) }
    }
    /** A personal config: a sing-box outbound, or an endpoint (WireGuard) when [endpoint]. */
    data class Node(val outbound: JsonObject, val endpoint: Boolean = false) : Upstream()
    /**
     * A chain: the personal config [node] is reached THROUGH a local engine's SOCKS port [via] (Psiphon → config,
     * Lantern → config). The node's own server sees the engine's exit, not the user's address.
     */
    data class Chain(val node: JsonObject, val via: Socks) : Upstream()
    /** Kill switch: nothing leaves; DNS and every connection are refused until the user disconnects. */
    data object Block : Upstream()
}

/** Share the connection with devices on the same LAN: a mixed (SOCKS5/HTTP) proxy on [listen]:[port]. Off by default. */
data class Gateway(val port: Int = 10808, val listen: String = "0.0.0.0", val username: String? = null, val password: String? = null) {
    init { require(port in 1..65535) }
}

/** sing-box's Clash API on loopback, for live up/down totals and connection counts (secret required). */
data class StatsApi(val port: Int, val secret: String) {
    init { require(port in 1..65535); require(secret.length >= 16) }
}

/**
 * sing-box 1.14's `tls.spoof` (common/tlsspoof): before a personal config's TLS ClientHello a forged one with the allowed
 * name [sni] is injected, which the real server rejects ([method]: wrong TCP sequence by default) while an SNI filter
 * lets the connection through. Needs administrator rights on Windows (WinDivert, embedded in the official build), so
 * only TUN mode, run by the elevated helper, uses it. Off unless the user turns it on.
 */
data class TlsSpoof(val sni: String = DEFAULT_SNI, val method: String = DEFAULT_METHOD) {
    init {
        require(SNIS.contains(sni)) { "unsupported spoof SNI" }
        require(method in METHODS) { "unsupported spoof method" }
    }
    companion object {
        /** Names that stay reachable inside Iran, so the firewall lets a hello that names them through. */
        val SNIS = listOf("chatgpt.com", "auth.vercel.com", "www.chess.com", "www.google.com")
        const val DEFAULT_SNI = "chatgpt.com"
        val METHODS = listOf("wrong-sequence", "wrong-checksum", "wrong-ack", "wrong-md5", "wrong-timestamp")
        const val DEFAULT_METHOD = "wrong-sequence"
    }
}

/** Routing extras for [SingBoxConfig.tun] / [SingBoxConfig.systemProxy]: rules plus where the bundled rule-sets are. */
data class RoutingInput(val settings: com.drfxai.maximus.core.routing.RoutingSettings, val ruleSetDir: String? = null)

data class TunOptions(
    val interfaceName: String = "MAXIMUS",
    val address4: String = "172.19.0.1/30",
    val address6: String = "fdfe:dcba:9876::1/126",
    val mtu: Int = 9000,
    /** gvisor + system; the official Windows release includes gvisor. */
    val stack: String = "mixed",
    /** Blocks traffic that would leave outside the tunnel while it is up (Windows: also DNS on other adapters). */
    val strictRoute: Boolean = true,
)

/**
 * sing-box 1.14 configs for the Windows tunnel (TUN over wintun) and for node tests (a local mixed proxy, no TUN).
 * Pure: the same inputs give byte-identical JSON, which the tests and `sing-box check` in CI rely on.
 */
object SingBoxConfig {
    const val PROXY_TAG = "proxy"
    const val DIRECT_TAG = "direct"
    const val CHAIN_HOP_TAG = "chain-hop"
    val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    /** DoH resolver used through the tunnel. An IP literal, so no bootstrap lookup leaves outside the tunnel. */
    const val REMOTE_DNS = "1.1.1.1"

    fun tun(
        upstream: Upstream,
        tun: TunOptions = TunOptions(),
        /** Executables whose own connections must not loop into the tunnel (the engines, e.g. "radiance.exe"). */
        bypassProcesses: List<String> = emptyList(),
        logLevel: String = "info",
        remoteDns: String = REMOTE_DNS,
        routing: RoutingInput? = null,
        gateway: Gateway? = null,
        stats: StatsApi? = null,
        /**
         * Whether the upstream carries IPv6 destinations. Off by default: Lantern's and Psiphon's local SOCKS and most
         * personal configs reach IPv4 only, and a browser that is handed AAAA answers and an IPv6 route into the TUN
         * opens IPv6 connections that hang inside the proxy (YouTube in Chrome never loads). Off = DNS answers IPv4
         * only and IPv6 connections into the TUN are refused at once, so every app falls back to IPv4. IPv6 still
         * enters the TUN (it never leaves beside it), as on Android (VpnRoutePolicy).
         */
        ipv6: Boolean = false,
        /** sing-box `tls.spoof` on a directly dialled personal config ([withTlsSpoof]); null (the default) leaves it off. */
        tlsSpoof: TlsSpoof? = null,
    ): JsonObject = buildJsonObject {
        putJsonObject("log") { put("level", logLevel); put("timestamp", true) }
        put("dns", dns(upstream, remoteDns, ipv6, routing))
        putJsonArray("inbounds") {
            if (gateway != null && upstream !is Upstream.Block) add(gatewayInbound(gateway))
            add(buildJsonObject {
                put("type", "tun"); put("tag", "tun-in")
                put("interface_name", tun.interfaceName)
                putJsonArray("address") { add(JsonPrimitive(tun.address4)); add(JsonPrimitive(tun.address6)) }
                put("mtu", tun.mtu)
                put("auto_route", true)
                put("strict_route", tun.strictRoute)
                put("stack", tun.stack)
            })
        }
        outboundsAndEndpoints(if (tlsSpoof != null && upstream is Upstream.Node && !upstream.endpoint)
            upstream.copy(outbound = withTlsSpoof(upstream.outbound, tlsSpoof)) else upstream)
        putJsonObject("route") {
            putJsonArray("rules") {
                if (upstream is Upstream.Block) {
                    // Loopback and LAN keep working so the app and the helper can still talk; everything else stops.
                    add(buildJsonObject { put("ip_is_private", true); put("outbound", DIRECT_TAG) })
                    add(buildJsonObject { put("action", "reject") })
                } else {
                    add(buildJsonObject { put("action", "sniff") })
                    add(buildJsonObject { put("protocol", "dns"); put("action", "hijack-dns") })
                    if (bypassProcesses.isNotEmpty()) add(buildJsonObject {
                        putJsonArray("process_name") { bypassProcesses.distinct().forEach { add(JsonPrimitive(it)) } }
                        put("outbound", DIRECT_TAG)
                    })
                    add(buildJsonObject { put("ip_is_private", true); put("outbound", DIRECT_TAG) })
                    tunGuards(ipv6).forEach { add(it) }
                    routing?.let { r -> routingRules(r, tunMode = true).forEach { add(it) } }
                }
            }
            if (upstream !is Upstream.Block) routing?.let { r -> ruleSetsFor(r)?.let { put("rule_set", it) } }
            if (upstream !is Upstream.Block) put("final", PROXY_TAG)
            put("auto_detect_interface", true)
            put("default_domain_resolver", "local")
        }
        stats?.let { experimental(it) }
    }

    /**
     * Windows System Proxy mode (no TUN, no admin): a loopback mixed proxy that Windows' proxy settings point at, with
     * the same routing. Apps that ignore the system proxy go direct. sing-box does not touch the system settings
     * itself (the app saves and restores them, also after a crash).
     */
    fun systemProxy(
        upstream: Upstream,
        listenPort: Int,
        routing: RoutingInput? = null,
        gateway: Gateway? = null,
        stats: StatsApi? = null,
        logLevel: String = "info",
        remoteDns: String = REMOTE_DNS,
        ipv6: Boolean = false,
    ): JsonObject {
        require(listenPort in 1..65535)
        require(upstream !is Upstream.Block)
        return buildJsonObject {
            putJsonObject("log") { put("level", logLevel); put("timestamp", true) }
            put("dns", dns(upstream, remoteDns, ipv6, routing))
            putJsonArray("inbounds") {
                add(buildJsonObject {
                    put("type", "mixed"); put("tag", "system-proxy-in")
                    put("listen", "127.0.0.1"); put("listen_port", listenPort)
                })
                if (gateway != null) add(gatewayInbound(gateway))
            }
            outboundsAndEndpoints(upstream)
            putJsonObject("route") {
                putJsonArray("rules") {
                    add(buildJsonObject { put("action", "sniff") })
                    add(buildJsonObject { put("ip_is_private", true); put("outbound", DIRECT_TAG) })
                    routing?.let { r -> routingRules(r, tunMode = false).forEach { add(it) } }
                }
                routing?.let { r -> ruleSetsFor(r)?.let { put("rule_set", it) } }
                put("final", PROXY_TAG)
                put("auto_detect_interface", true)
                put("default_domain_resolver", "local")
            }
            stats?.let { experimental(it) }
        }
    }

    private fun gatewayInbound(g: Gateway): JsonObject = buildJsonObject {
        put("type", "mixed"); put("tag", "lan-gateway-in")
        put("listen", g.listen); put("listen_port", g.port)
        if (g.username != null && g.password != null)
            putJsonArray("users") { add(buildJsonObject { put("username", g.username); put("password", g.password) }) }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.experimental(s: StatsApi) {
        putJsonObject("experimental") {
            putJsonObject("clash_api") { put("external_controller", "127.0.0.1:${s.port}"); put("secret", s.secret) }
        }
    }

    private fun routingRules(r: RoutingInput, tunMode: Boolean): JsonArray {
        val available = r.ruleSetDir != null
        return com.drfxai.maximus.core.routing.RoutingRules.singBoxRules(r.settings, PROXY_TAG, DIRECT_TAG, available, tunMode)
    }

    private fun ruleSetsFor(r: RoutingInput): JsonArray? =
        com.drfxai.maximus.core.routing.RoutingRules.ruleSets(r.settings, r.ruleSetDir).takeIf { it.isNotEmpty() }

    /**
     * A loopback mixed (SOCKS5/HTTP) proxy through one node, for latency and connect tests without TUN or admin.
     * Log level info: the desktop app waits for sing-box's "sing-box started" line, which sing-box prints at INFO, so a
     * quieter level (warn) printed nothing and every node test and chain start waited out its timeout.
     */
    fun proxy(upstream: Upstream, listenPort: Int, username: String, password: String, logLevel: String = "info"): JsonObject {
        require(listenPort in 1..65535)
        require(upstream !is Upstream.Block)
        return buildJsonObject {
            putJsonObject("log") { put("level", logLevel); put("timestamp", true) }
            putJsonObject("dns") {
                putJsonArray("servers") { add(buildJsonObject { put("type", "local"); put("tag", "local") }) }
                put("final", "local")
            }
            putJsonArray("inbounds") {
                add(buildJsonObject {
                    put("type", "mixed"); put("tag", "mixed-in")
                    put("listen", "127.0.0.1"); put("listen_port", listenPort)
                    putJsonArray("users") { add(buildJsonObject { put("username", username); put("password", password) }) }
                })
            }
            outboundsAndEndpoints(upstream)
            putJsonObject("route") {
                put("final", PROXY_TAG)
                put("auto_detect_interface", true)
                put("default_domain_resolver", "local")
            }
        }
    }

    /**
     * TUN rules before the user's routing: refuse IPv6 (unless the upstream carries it) and QUIC (UDP 443) with an
     * immediate reset / ICMP unreachable, so browsers fall back to IPv4 and TCP at once instead of hanging. QUIC over
     * a SOCKS engine has no UDP at all, and over a personal config it is often throttled; Chrome, Edge and the
     * YouTube app all retry over TCP (the v2rayN / sing-box "block QUIC" practice).
     */
    fun tunGuards(ipv6: Boolean): List<JsonObject> = buildList {
        if (!ipv6) add(buildJsonObject { putJsonArray("ip_cidr") { add(JsonPrimitive("::/0")) }; put("action", "reject") })
        add(buildJsonObject { put("network", "udp"); put("port", 443); put("action", "reject") })
    }

    private fun dns(upstream: Upstream, remoteDns: String, ipv6: Boolean = false, routing: RoutingInput? = null): JsonObject = buildJsonObject {
        putJsonArray("servers") {
            if (upstream !is Upstream.Block) add(buildJsonObject {
                put("type", "https"); put("tag", "remote"); put("server", remoteDns); put("detour", PROXY_TAG)
            })
            // Resolves node server names (default_domain_resolver) outside the tunnel; never used for app queries.
            add(buildJsonObject { put("type", "local"); put("tag", "local") })
        }
        // Iran mode: Iranian names are looked up with the network's own resolver, like the sites they lead to, so they
        // get the answers an Iranian user gets (in-country CDNs) and work when the tunnel's resolver is unreachable.
        if (upstream !is Upstream.Block && routing?.settings?.iranDirect == true) putJsonArray("rules") {
            add(buildJsonObject { putJsonArray("domain_suffix") { add(JsonPrimitive("ir")) }; put("server", "local") })
            if (routing.ruleSetDir != null) add(buildJsonObject {
                putJsonArray("rule_set") { add(JsonPrimitive(com.drfxai.maximus.core.routing.RoutingRules.GEOSITE_IR)) }
                put("server", "local")
            })
        }
        put("final", if (upstream is Upstream.Block) "local" else "remote")
        // ipv4_only: AAAA questions get an empty answer, so no app picks an IPv6 address the upstream cannot reach.
        put("strategy", if (ipv6) "prefer_ipv4" else "ipv4_only")
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.outboundsAndEndpoints(upstream: Upstream) {
        val outbounds = buildJsonArray {
            when (upstream) {
                is Upstream.Socks -> add(buildJsonObject {
                    put("type", "socks"); put("tag", PROXY_TAG)
                    put("server", "127.0.0.1"); put("server_port", upstream.port); put("version", "5")
                    if (upstream.username != null) put("username", upstream.username)
                    if (upstream.password != null) put("password", upstream.password)
                    if (!upstream.udp) put("network", "tcp")
                })
                is Upstream.Node -> if (!upstream.endpoint) add(tagged(upstream.outbound, PROXY_TAG))
                is Upstream.Chain -> {
                    add(buildJsonObject {
                        put("type", "socks"); put("tag", CHAIN_HOP_TAG)
                        put("server", "127.0.0.1"); put("server_port", upstream.via.port); put("version", "5")
                        if (upstream.via.username != null) put("username", upstream.via.username)
                        if (upstream.via.password != null) put("password", upstream.via.password)
                    })
                    add(JsonObject(tagged(upstream.node, PROXY_TAG) + ("detour" to JsonPrimitive(CHAIN_HOP_TAG))))
                }
                Upstream.Block -> Unit
            }
            add(buildJsonObject { put("type", "direct"); put("tag", DIRECT_TAG) })
        }
        put("outbounds", outbounds)
        if (upstream is Upstream.Node && upstream.endpoint) put("endpoints", JsonArray(listOf(tagged(upstream.outbound, PROXY_TAG))))
    }

    /** Outbound types whose TLS runs over a TCP connection sing-box dials itself (not QUIC, not WireGuard). */
    private val SPOOF_TYPES = setOf("vless", "vmess", "trojan", "http", "shadowtls", "anytls", "naive")

    /**
     * [outbound] with `tls.spoof` and `tls.spoof_method` set, when sing-box 1.14.7 accepts them there: a TCP protocol
     * with TLS on, a server name that is not the spoof name, no REALITY ("spoof is unsupported in reality"), no
     * TLS fragmentation (both would split or reorder the same hello). Anything else is returned unchanged. Pure.
     */
    fun withTlsSpoof(outbound: JsonObject, spoof: TlsSpoof): JsonObject {
        val type = (outbound["type"] as? JsonPrimitive)?.content ?: return outbound
        if (type !in SPOOF_TYPES) return outbound
        val tls = outbound["tls"] as? JsonObject ?: return outbound
        fun flag(key: String) = (tls[key] as? JsonPrimitive)?.content == "true"
        if (!flag("enabled") || flag("disable_sni") || flag("fragment") || flag("record_fragment")) return outbound
        if ((tls["reality"] as? JsonObject)?.let { (it["enabled"] as? JsonPrimitive)?.content == "true" } == true) return outbound
        val name = (tls["server_name"] as? JsonPrimitive)?.content?.trim().orEmpty()
        if (name.isEmpty() || name.equals(spoof.sni, ignoreCase = true) || name.all { it.isDigit() || it == '.' || it == ':' }) return outbound
        val newTls = JsonObject(tls + mapOf("spoof" to JsonPrimitive(spoof.sni), "spoof_method" to JsonPrimitive(spoof.method)))
        return JsonObject(outbound + ("tls" to newTls))
    }

    fun tagged(obj: JsonObject, tag: String): JsonObject {
        // "tag" first, then the rest in their own order: stable output for tests and diffs.
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        obj["type"]?.let { map["type"] = it }
        map["tag"] = JsonPrimitive(tag)
        obj.forEach { (k, v) -> if (k != "tag" && k != "type") map[k] = v }
        return JsonObject(map)
    }

    fun render(config: JsonObject): String = pretty.encodeToString(JsonObject.serializer(), config)
}
