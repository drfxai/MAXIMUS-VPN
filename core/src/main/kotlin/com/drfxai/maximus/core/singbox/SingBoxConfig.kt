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
    /** Kill switch: nothing leaves; DNS and every connection are refused until the user disconnects. */
    data object Block : Upstream()
}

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
    ): JsonObject = buildJsonObject {
        putJsonObject("log") { put("level", logLevel); put("timestamp", true) }
        put("dns", dns(upstream, remoteDns))
        putJsonArray("inbounds") {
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
        outboundsAndEndpoints(upstream)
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
                    if (upstream is Upstream.Socks && !upstream.udp) {
                        // The engine's SOCKS has no UDP: refuse QUIC at once so browsers fall back to TCP.
                        add(buildJsonObject { put("network", "udp"); put("port", 443); put("action", "reject") })
                    }
                }
            }
            if (upstream !is Upstream.Block) put("final", PROXY_TAG)
            put("auto_detect_interface", true)
            put("default_domain_resolver", "local")
        }
    }

    /** A loopback mixed (SOCKS5/HTTP) proxy through one node, for latency and connect tests without TUN or admin. */
    fun proxy(upstream: Upstream, listenPort: Int, username: String, password: String, logLevel: String = "warn"): JsonObject {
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

    private fun dns(upstream: Upstream, remoteDns: String): JsonObject = buildJsonObject {
        putJsonArray("servers") {
            if (upstream !is Upstream.Block) add(buildJsonObject {
                put("type", "https"); put("tag", "remote"); put("server", remoteDns); put("detour", PROXY_TAG)
            })
            // Resolves node server names (default_domain_resolver) outside the tunnel; never used for app queries.
            add(buildJsonObject { put("type", "local"); put("tag", "local") })
        }
        put("final", if (upstream is Upstream.Block) "local" else "remote")
        put("strategy", "prefer_ipv4")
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
                Upstream.Block -> Unit
            }
            add(buildJsonObject { put("type", "direct"); put("tag", DIRECT_TAG) })
        }
        put("outbounds", outbounds)
        if (upstream is Upstream.Node && upstream.endpoint) put("endpoints", JsonArray(listOf(tagged(upstream.outbound, PROXY_TAG))))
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
