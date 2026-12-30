package com.example.vpn.autopilot

import com.example.data.model.ProfileType
import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile

/**
 * Autopilot v2: the kind of path a config is, coarser than a config and finer than [com.example.vpn.netaware.PathFamily].
 * Two configs of one kind tend to live and die together on a network (the filter judges the shape of the traffic, not
 * the UUID), so the network profile learns per kind as well as per config: a config never tried on this network
 * inherits what its kind did here ([AutopilotScore]). Pure: decided from the profile's own fields only.
 *
 * Order of the checks matters: an ECH config over a CDN transport is [ECH_CDN] even though it is TLS; a Maximus tunnel
 * is [RELAY_TUNNEL] whatever its transport (it enters through the user's Iran server, so the international filter is
 * crossed server to server, not by the phone).
 */
enum class PathKind(val code: String, val label: String) {
    /** TLS + ECH over WebSocket / XHTTP / gRPC / HTTPUpgrade: the real name is hidden, a CDN carries it. */
    ECH_CDN("ech-cdn", "ECH over CDN"),
    /** XHTTP with downloadSettings: upload and download on different paths (edge → cloud split). */
    XHTTP_SPLIT("xhttp-split", "XHTTP split"),
    /** VLESS REALITY (borrowed certificate, no CDN). */
    REALITY("reality", "REALITY"),
    /** The user's Maximus tunnel through their own Iran server (app-made config). */
    RELAY_TUNNEL("relay", "Maximus tunnel"),
    /** The reverse link of a Maximus tunnel (the server abroad dials in). */
    REVERSE_TUNNEL("reverse", "Reverse tunnel"),
    /** TLS over a CDN-capable transport without ECH (SNI visible). */
    CDN_TLS("cdn-tls", "CDN (TLS)"),
    /** TLS straight over TCP (Trojan, VLESS TLS, Vision). */
    TLS_DIRECT("tls", "TLS"),
    /** Hysteria2, TUIC, WireGuard, QUIC / mKCP transports: only where UDP passes. */
    UDP("udp", "UDP"),
    /** DNSTT and the other DNS tunnels: slow last resort. */
    DNS_TUNNEL("dns", "DNS tunnel"),
    /** Engine programs and config-free methods (Serverless, Psiphon, Lantern, Tor, WARP...). */
    ENGINE("engine", "No-config engine"),
    /** No transport security (plain VMess/VLESS/Shadowsocks). */
    PLAIN("plain", "Plain"),
    /** A raw Xray JSON or anything not told apart above. */
    OTHER("other", "Other");

    companion object {
        private val CDN_TRANSPORTS = setOf("ws", "xhttp", "splithttp", "grpc", "httpupgrade", "h2", "http")
        private val UDP_TRANSPORTS = setOf("quic", "kcp", "mkcp", "h3")
        private val UDP_PROTOCOLS = setOf(ProtocolType.HYSTERIA2, ProtocolType.TUIC, ProtocolType.WIREGUARD)

        /** Names the app gives the configs it makes for the user's own tunnel servers (TunnelConfigs). */
        const val TUNNEL_PREFIX = "Maximus Tunnel"
        const val BACKPACK_PREFIX = "BackPack"

        fun byCode(code: String?): PathKind? = values().firstOrNull { it.code == code }

        /**
         * The kind of [profile]. [engineProfile] is true when it runs on an engine program (the caller asks
         * [com.example.vpn.sidecar.Sidecars.isEngineProfile]); [dnsTunnel] when it is a DNS tunnel.
         */
        fun of(profile: VlessProfile, engineProfile: Boolean = false, dnsTunnel: Boolean = false): PathKind {
            val transport = profile.transport.lowercase().trim()
            val security = profile.security.lowercase().trim()
            val name = profile.name.trim()
            return when {
                dnsTunnel -> DNS_TUNNEL
                engineProfile -> ENGINE
                name.startsWith(TUNNEL_PREFIX, ignoreCase = true) || name.startsWith(BACKPACK_PREFIX, ignoreCase = true) ->
                    if (name.contains("reverse", ignoreCase = true)) REVERSE_TUNNEL else RELAY_TUNNEL
                profile.protocolType in UDP_PROTOCOLS || transport in UDP_TRANSPORTS -> UDP
                profile.profileType == ProfileType.XRAY_JSON || profile.profileType == ProfileType.MIHOMO_YAML -> OTHER
                (transport == "xhttp" || transport == "splithttp") &&
                    profile.extraSettings.contains(com.example.xray.XhttpSplit.KEY) -> XHTTP_SPLIT
                security == "tls" && profile.echConfigList.isNotBlank() && transport in CDN_TRANSPORTS -> ECH_CDN
                security == "reality" -> REALITY
                security == "tls" && transport in CDN_TRANSPORTS -> CDN_TLS
                security == "tls" -> TLS_DIRECT
                security.isBlank() || security == "none" -> PLAIN
                else -> OTHER
            }
        }
    }
}
