package com.example.vpn.sidecar

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 2026-12-07: the key exchange the running MASQUE (Aether or usque, HTTP/2 or HTTP/3) handshake actually negotiated.
 *
 * Aether's TLS profiles offer the hybrid group X25519MLKEM768 (classical X25519 + post-quantum ML-KEM-768) first, with
 * X25519 as the fallback ([AetherTlsProfiles]). The patched engine prints the group BoringSSL negotiated after each
 * MASQUE handshake (`MAXIMUS_AETHER_TLS_GROUP:h2:<id>` / `:h3:<id>`, harden-aether.py, `SSL_get_curve_id`). Home shows
 * "Protected by post-quantum encryption" only from that report: never from the configuration alone, and never for a
 * classical group (X25519 fallback), another engine, or a handshake that has not happened.
 *
 * The MASQUE engine usque (Cloudflare WARP over MASQUE, [MasqueSidecar]) is patched the same way
 * (scripts/engines/usque-pq.py): X25519MLKEM768 first, X25519 fallback, and `MAXIMUS_USQUE_TLS_GROUP:h2|h3:<id>` after
 * every handshake ([TlsKeyExchange.parseUsque]).
 *
 * Several Aether / usque programs can run at once while candidates race; each reports under its own key and is removed
 * when it stops, so the badge follows the programs still running and every one of them must have negotiated a hybrid
 * group.
 */
object PostQuantumStatus {
    /** IANA TLS group ids of the hybrid post-quantum key exchanges (classical + ML-KEM). */
    const val X25519_MLKEM768 = TlsKeyExchange.X25519_MLKEM768
    const val SECP256R1_MLKEM768 = TlsKeyExchange.SECP256R1_MLKEM768
    const val SECP384R1_MLKEM1024 = TlsKeyExchange.SECP384R1_MLKEM1024
    val HYBRID_GROUPS = TlsKeyExchange.HYBRID_GROUPS

    private val LINE = Regex("^MAXIMUS_AETHER_TLS_GROUP:(h2|h3):(\\d{1,5})$")

    /** A negotiated group report: the MASQUE carrier and the TLS group id. */
    data class Report(val carrier: String, val group: Int)

    /** The engine's fixed group line, or null for any other line. Pure. */
    fun parse(line: String): Report? = LINE.matchEntire(line.trim())?.let { m ->
        m.groupValues[2].toIntOrNull()?.takeIf { it in 1..0xFFFF }?.let { Report(m.groupValues[1], it) }
    }

    /** True for a hybrid classical + post-quantum group. Pure. */
    fun isHybrid(group: Int?): Boolean = TlsKeyExchange.isHybrid(group)

    /** True when every report in [groups] is hybrid (and there is at least one). Pure. */
    fun allHybrid(groups: Collection<Int>): Boolean = TlsKeyExchange.allHybrid(groups)

    /**
     * Whether Home shows the badge: a connected tunnel whose active engine reports its key exchange (Aether or usque
     * MASQUE, [reportsKeyExchange]) and whose running handshakes all negotiated a hybrid group. Pure.
     */
    fun badgeVisible(connected: Boolean, activeEngineReportsKeyExchange: Boolean, negotiatedHybrid: Boolean): Boolean =
        connected && activeEngineReportsKeyExchange && negotiatedHybrid

    /** The profile runs an engine that reports its negotiated key exchange: Aether or the usque MASQUE engine. */
    fun reportsKeyExchange(profile: com.example.data.model.VlessProfile): Boolean =
        AetherSidecar.handles(profile) || MasqueSidecar.handles(profile)

    private val reports = java.util.concurrent.ConcurrentHashMap<Any, Int>()
    private val hybrid = MutableStateFlow(false)

    /** True while every running Aether / usque program's last MASQUE handshake negotiated a hybrid group. */
    val negotiatedHybrid: StateFlow<Boolean> = hybrid.asStateFlow()

    /** [owner] (one engine program) negotiated [group] on its latest handshake. */
    fun report(owner: Any, group: Int) {
        reports[owner] = group
        hybrid.value = allHybrid(reports.values.toList())
    }

    /** [owner] stopped: its report no longer counts. */
    fun clear(owner: Any) {
        reports.remove(owner)
        hybrid.value = allHybrid(reports.values.toList())
    }

    /** Group name for logs. Pure. */
    fun name(group: Int): String = TlsKeyExchange.name(group)
}
