package com.example.vpn.tunnels

import com.example.vpn.autopilot.PathKind

/**
 * Build 229 (Tunnels tab): what carries a tunnel between the relay (or the phone) and the exit, coarse enough for a chip
 * and for the NIN ordering ([com.example.vpn.autopilot.NinCarrierOrder]). [domestic] carriers enter through something the
 * National Information Network still lets through when the international link is cut: the user's own Iran relay (the
 * exit dials in, or the relay forwards), Google Drive storage (XDRIVE) and DNS through domestic resolvers. Pure.
 */
enum class CarrierType(val code: String, val label: String, val domestic: Boolean) {
    REVERSE("reverse", "Reverse", true),
    RELAY("relay", "Relay", true),
    XDRIVE("xdrive", "XDRIVE", true),
    SOAR("soar", "Soar", true),
    DNS("dns", "DNS", true),
    FRP("frp", "frp", false),
    REALITY("reality", "REALITY", false),
    CDN("cdn", "CDN", false),
    TLS("tls", "TLS", false),
    UDP("udp", "UDP", false),
    ENGINE("engine", "Engine", false),
    OTHER("other", "Other", false);

    companion object {
        fun byCode(code: String?): CarrierType? = entries.firstOrNull { it.code == code }

        /**
         * The carrier of one relay path of maximus-autopilot ([tag] like `m-rv`, [family] from its state file):
         * reverse, xray-tcp (REALITY/XHTTP balancer), frp-*, quic / kcp-raw, dns, and `m-xdrive` (no family of its own).
         */
        fun ofRelay(tag: String, family: String?): CarrierType {
            val t = tag.lowercase()
            val f = family.orEmpty().lowercase()
            return when {
                "xdrive" in t || f == "xdrive" -> XDRIVE
                "soar" in t || "unbar" in t || f == "soar" -> SOAR
                f == "dns" || t == "m-dns" || "vaydns" in t || "dnstt" in t -> DNS
                f == "reverse" || t == "m-rv" || t.startsWith("m-rv") -> REVERSE
                f == "quic" || f == "kcp-raw" || f == "frp-quic" -> UDP
                f.startsWith("frp") -> FRP
                f == "xray-tcp" -> REALITY
                else -> OTHER
            }
        }

        /** The carrier of a config on the phone, from its [PathKind] and what the caller knows about it. */
        fun ofLocal(kind: PathKind, xdrive: Boolean = false, soar: Boolean = false): CarrierType = when {
            xdrive -> XDRIVE
            soar -> SOAR
            else -> when (kind) {
                PathKind.REVERSE_TUNNEL -> REVERSE
                PathKind.RELAY_TUNNEL -> RELAY
                PathKind.DNS_TUNNEL -> DNS
                PathKind.REALITY -> REALITY
                PathKind.ECH_CDN, PathKind.CDN_TLS, PathKind.XHTTP_SPLIT -> CDN
                PathKind.TLS_DIRECT -> TLS
                PathKind.UDP -> UDP
                PathKind.ENGINE -> ENGINE
                PathKind.PLAIN, PathKind.OTHER -> OTHER
            }
        }
    }
}
