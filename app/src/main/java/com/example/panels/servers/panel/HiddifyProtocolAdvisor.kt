package com.example.panels.servers.panel

/**
 * "Fewer ports, less fingerprint": reads Hiddify's global protocol switches (`protocols/`) and
 * suggests a minimal set: one REALITY path, one CDN path (XHTTP, else WebSocket) and one UDP path
 * for unstable networks (Hysteria2, else TUIC). Everything else that opens its own port or adds
 * another protocol fingerprint is offered to be turned off. Options that are not protocols (TLS
 * tricks, mux, subscriptions, the DNS tunnel kept as a last resort, Telegram proxy) and switches the
 * app does not know are never touched.
 */
object HiddifyProtocolAdvisor {
    enum class Role { BASE, REALITY, CDN, UDP }

    data class Advice(
        /** What the minimal set keeps, by role; a missing role has no key. */
        val keep: Map<Role, String>,
        /** Switches that are on now and would be turned off. */
        val turnOff: List<HiddifyAdminApi.ProtocolSwitch>,
        /** Roles the panel has no switch on for (only a note: the advisor never turns things on). */
        val missing: Set<Role>,
        /** The keys that are on now. */
        val onNow: List<HiddifyAdminApi.ProtocolSwitch>
    ) {
        val edits: Map<String, Boolean> get() = turnOff.associate { it.key to false }
        val minimal: Boolean get() = turnOff.isEmpty()
    }

    /** Base protocol, in preference order. */
    private val BASE = listOf("vless_enable", "trojan_enable")
    private val CDN = listOf("xhttp_enable", "ws_enable", "httpupgrade_enable", "grpc_enable")
    private val UDP = listOf("hysteria_enable", "tuic_enable")

    /** Switches that add a protocol, transport or port, and may go when the minimal set covers their job. */
    val REDUNDANT = setOf(
        "vless_enable", "trojan_enable", "vmess_enable",
        "tcp_enable", "xhttp_enable", "ws_enable", "httpupgrade_enable", "grpc_enable", "h2_enable", "quic_enable",
        "hysteria_enable", "tuic_enable",
        "shadowsocks2022_enable", "ssfaketls_enable", "shadowtls_enable", "naive_enable", "mieru_enable",
        "anytls_enable", "snell_enable", "openvpn_enable", "socks_enable", "http_proxy_enable",
        "wireguard_enable", "ssh_server_enable"
    )

    fun advise(switches: List<HiddifyAdminApi.ProtocolSwitch>): Advice {
        val on = switches.filter { it.enabled }
        val onKeys = on.mapTo(HashSet()) { it.key }
        val keep = linkedMapOf<Role, String>()
        BASE.firstOrNull { it in onKeys }?.let { keep[Role.BASE] = it }
        // REALITY rides on VLESS over TCP (Vision); without a base protocol it carries nothing.
        if ("reality_enable" in onKeys && keep[Role.BASE] == "vless_enable") keep[Role.REALITY] = "reality_enable"
        if (keep[Role.BASE] != null) CDN.firstOrNull { it in onKeys }?.let { keep[Role.CDN] = it }
        UDP.firstOrNull { it in onKeys }?.let { keep[Role.UDP] = it }

        val kept = keep.values.toHashSet()
        if (Role.REALITY in keep && "tcp_enable" in onKeys) kept += "tcp_enable"
        // Nothing to fall back on: keep everything that is on rather than leave the panel without a working path.
        val safe = keep.containsKey(Role.BASE) && (keep.containsKey(Role.REALITY) || keep.containsKey(Role.CDN))
        val off = if (!safe) emptyList() else on.filter { it.key in REDUNDANT && it.key !in kept }
        val missing = Role.entries.filter { it !in keep }.toSet()
        return Advice(keep, off, missing, on)
    }
}
