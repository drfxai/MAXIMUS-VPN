package com.example.vpn.netaware

import com.example.data.model.VlessProfile
import com.example.vpn.connectivity.TransportCapabilityEngine

/**
 * The family of path a config is, for the network-aware engine (issue #463):
 *
 * - [Family.UDP]: Hysteria2, TUIC, WireGuard over UDP, QUIC/HTTP-3 transports, MASQUE over HTTP/3. Never picked
 *   automatically on a network whose profile says UDP is filtered, and never placed in a backup plan there. The user
 *   may still pick one by hand (with a warning).
 * - [Family.DNS_TUNNEL]: DNSTT and the other DNS tunnels (slow, but they survive heavy filtering).
 * - [Family.TCP]: everything else carried over TCP (REALITY, XHTTP, WebSocket, gRPC, plain TLS, ...).
 *
 * The UDP decision reuses [TransportCapabilityEngine.transportOf], so one table decides what "UDP" means everywhere.
 */
object PathFamily {
    enum class Family { TCP, UDP, DNS_TUNNEL }

    fun of(profile: VlessProfile): Family = when {
        runCatching { com.example.vpn.ServerTester.isDnsTunnel(profile) }.getOrDefault(false) -> Family.DNS_TUNNEL
        isUdp(profile) -> Family.UDP
        else -> Family.TCP
    }

    /** True when the config only works where UDP passes (Hysteria2, TUIC, WireGuard, QUIC, HTTP/3, MASQUE). */
    fun isUdp(profile: VlessProfile): Boolean =
        runCatching { TransportCapabilityEngine.transportOf(profile) == TransportCapabilityEngine.Transport.UDP }
            .getOrDefault(false)

    /** A short protocol label for the UI reason ("Hysteria2", "TUIC", "WireGuard", "QUIC"). */
    fun udpLabel(profile: VlessProfile): String = when (profile.protocolType) {
        com.example.data.model.ProtocolType.HYSTERIA2 -> "Hysteria2"
        com.example.data.model.ProtocolType.TUIC -> "TUIC"
        com.example.data.model.ProtocolType.WIREGUARD -> "WireGuard"
        else -> "QUIC"
    }
}
