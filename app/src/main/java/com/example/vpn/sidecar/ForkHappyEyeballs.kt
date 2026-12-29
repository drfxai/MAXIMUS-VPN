package com.example.vpn.sidecar

import com.example.data.model.VlessProfile
import org.json.JSONArray
import org.json.JSONObject

/**
 * TLS-complete Happy Eyeballs for CDN/Worker servers on the patterniha fork path only ([ForkXraySidecar]).
 *
 * A Cloudflare-fronted name (a Worker, Pages or any proxied domain) answers with several edge addresses, and on a
 * filtered network some of them complete TCP but stall or reset during TLS. Stock Xray's Happy Eyeballs (and the
 * app's single pinned address) keep the first address whose TCP connects. patterniha/Xray-core (>= v26.11.x, pinned
 * v26.12.1) can race the addresses to the first *finished TLS handshake* instead:
 * `sockopt.happyEyeballs.successDefinition = "tlsHandshakeComplete"`, with `tlsSettings.tlsHandshakeTimeout` (ms)
 * bounding each try. Upstream XTLS/Xray-core v26.11.9 (the bundled libXray) has neither name, so this is only
 * written into configs the fork runs, never into the app's own libXray config.
 *
 * Gate ([eligible]): TLS (not REALITY: one fixed origin, nothing to race), a CDN transport (WebSocket, HTTPUpgrade,
 * XHTTP/SplitHTTP or gRPC), and a host name rather than an address. The addresses come from DNS-over-HTTPS outside
 * the VPN ([com.example.vpn.EndpointResolver.resolveAll]) and are written into the fork's `dns.hosts`, so the fork
 * sends no DNS query of its own; with fewer than [MIN_ADDRESSES] addresses the old single pinned address is kept.
 *
 * Names checked in infra/conf/transport_sockopt.go (HappyEyeballsConfig) and transport_security.go (TLSConfig) of
 * patterniha/Xray-core 15494e0 (v26.12.1), unchanged in be084ad (v26.12.15) and ee532fc (v26.12.20, where it moved from happy_eyeballs.go into dialer.go); no code is copied.
 */
object ForkHappyEyeballs {
    const val MIN_ADDRESSES = 2
    const val TLS_HANDSHAKE_TIMEOUT_MS = 6_000
    const val TRY_DELAY_MS = 250
    const val MAX_CONCURRENT_TRY = 4
    const val SUCCESS_DEFINITION = "tlsHandshakeComplete"

    private val CDN_TRANSPORTS = setOf("ws", "websocket", "httpupgrade", "xhttp", "splithttp", "grpc")

    /** True for a TLS CDN/Worker server dialled by name: the only shape the race helps. Pure. */
    fun eligible(profile: VlessProfile): Boolean {
        if (!profile.security.equals("tls", ignoreCase = true)) return false
        if (profile.transport.trim().lowercase() !in CDN_TRANSPORTS) return false
        val host = profile.address.trim().removePrefix("[").removeSuffix("]")
        return host.isNotEmpty() && !com.example.vpn.tunnel.ProxyDnsTransport.isLiteralAddress(host) && host.contains('.')
    }

    /** True when [outbound] (Xray JSON) is a TLS outbound over a CDN transport. Pure. */
    fun cdnOutbound(outbound: JSONObject): Boolean {
        val stream = outbound.optJSONObject("streamSettings") ?: return false
        if (!stream.optString("security").equals("tls", ignoreCase = true)) return false
        return stream.optString("network").lowercase() in CDN_TRANSPORTS
    }

    /** The outbound's server name: flat `settings.address` or the nested `vnext` / `servers` form. Pure. */
    fun outboundAddress(outbound: JSONObject): String? {
        val settings = outbound.optJSONObject("settings") ?: return null
        settings.optString("address").takeIf { it.isNotBlank() }?.let { return it }
        for (key in listOf("vnext", "servers")) {
            settings.optJSONArray(key)?.optJSONObject(0)?.optString("address")?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /**
     * For every CDN outbound of [root] whose server name has at least [MIN_ADDRESSES] entries in the fork's
     * `dns.hosts`: `domainStrategy` UseIP (so the fork resolves the name to the whole list), the TLS-complete race,
     * and a TLS handshake timeout unless the config set one. Anything else is left alone. Returns [root].
     */
    fun apply(root: JSONObject): JSONObject {
        val hosts = root.optJSONObject("dns")?.optJSONObject("hosts") ?: return root
        val outbounds = root.optJSONArray("outbounds") ?: return root
        for (i in 0 until outbounds.length()) {
            val outbound = outbounds.optJSONObject(i) ?: continue
            if (!cdnOutbound(outbound)) continue
            val name = outboundAddress(outbound) ?: continue
            val addresses = hosts.optJSONArray(name) ?: continue
            if (addresses.length() < MIN_ADDRESSES) continue
            val stream = outbound.getJSONObject("streamSettings")
            val sockopt = stream.optJSONObject("sockopt") ?: JSONObject().also { stream.put("sockopt", it) }
            sockopt.put("domainStrategy", "UseIP")
            sockopt.put("happyEyeballs", JSONObject()
                .put("tryDelayMs", TRY_DELAY_MS)
                .put("prioritizeIPv6", false)
                .put("interleave", 1)
                .put("maxConcurrentTry", MAX_CONCURRENT_TRY)
                .put("successDefinition", SUCCESS_DEFINITION))
            val tls = stream.optJSONObject("tlsSettings") ?: JSONObject().also { stream.put("tlsSettings", it) }
            if (!tls.has("tlsHandshakeTimeout")) tls.put("tlsHandshakeTimeout", TLS_HANDSHAKE_TIMEOUT_MS)
        }
        return root
    }

    /** Puts [name] in place of the outbound's server address (flat, `vnext` or `servers` form), in place. */
    fun setAddress(outbound: JSONObject, name: String): JSONObject {
        val settings = outbound.optJSONObject("settings") ?: return outbound
        if (settings.has("address")) settings.put("address", name)
        for (key in listOf("vnext", "servers")) settings.optJSONArray(key)?.optJSONObject(0)?.put("address", name)
        return outbound
    }

    /** `dns.hosts` entry for [host]: the addresses as a JSON list. Pure. */
    fun hosts(host: String, addresses: List<String>): JSONObject =
        JSONObject().put(host, JSONArray(addresses.distinct()))
}
