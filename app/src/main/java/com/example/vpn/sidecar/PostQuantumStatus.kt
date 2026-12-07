package com.example.vpn.sidecar

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 2026-12-07: the key exchange the running MASQUE (Aether HTTP/2 or HTTP/3) handshake actually negotiated.
 *
 * Aether's TLS profiles offer the hybrid group X25519MLKEM768 (classical X25519 + post-quantum ML-KEM-768) first, with
 * X25519 as the fallback ([AetherTlsProfiles]). The patched engine prints the group BoringSSL negotiated after each
 * MASQUE handshake (`MAXIMUS_AETHER_TLS_GROUP:h2:<id>` / `:h3:<id>`, harden-aether.py, `SSL_get_curve_id`). Home shows
 * "Protected by post-quantum encryption" only from that report: never from the configuration alone, and never for a
 * classical group (X25519 fallback), another engine, or a handshake that has not happened.
 *
 * Several Aether programs can run at once while candidates race; each reports under its own key and is removed when it
 * stops, so the badge follows the programs still running and every one of them must have negotiated a hybrid group.
 */
object PostQuantumStatus {
    /** IANA TLS group ids of the hybrid post-quantum key exchanges (classical + ML-KEM). */
    const val X25519_MLKEM768 = 0x11EC
    const val SECP256R1_MLKEM768 = 0x11EB
    const val SECP384R1_MLKEM1024 = 0x11ED
    val HYBRID_GROUPS = setOf(X25519_MLKEM768, SECP256R1_MLKEM768, SECP384R1_MLKEM1024)

    private val LINE = Regex("^MAXIMUS_AETHER_TLS_GROUP:(h2|h3):(\\d{1,5})$")

    /** A negotiated group report: the MASQUE carrier and the TLS group id. */
    data class Report(val carrier: String, val group: Int)

    /** The engine's fixed group line, or null for any other line. Pure. */
    fun parse(line: String): Report? = LINE.matchEntire(line.trim())?.let { m ->
        m.groupValues[2].toIntOrNull()?.takeIf { it in 1..0xFFFF }?.let { Report(m.groupValues[1], it) }
    }

    /** True for a hybrid classical + post-quantum group. Pure. */
    fun isHybrid(group: Int?): Boolean = group != null && group in HYBRID_GROUPS

    /** True when every report in [groups] is hybrid (and there is at least one). Pure. */
    fun allHybrid(groups: Collection<Int>): Boolean = groups.isNotEmpty() && groups.all(::isHybrid)

    /**
     * Whether Home shows the badge: a connected tunnel whose active engine is Aether and whose running Aether
     * handshakes all negotiated a hybrid group. Pure.
     */
    fun badgeVisible(connected: Boolean, activeEngineIsAether: Boolean, negotiatedHybrid: Boolean): Boolean =
        connected && activeEngineIsAether && negotiatedHybrid

    private val reports = java.util.concurrent.ConcurrentHashMap<Any, Int>()
    private val hybrid = MutableStateFlow(false)

    /** True while every running Aether program's last MASQUE handshake negotiated a hybrid group. */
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
    fun name(group: Int): String = when (group) {
        X25519_MLKEM768 -> "X25519MLKEM768"
        SECP256R1_MLKEM768 -> "SecP256r1MLKEM768"
        SECP384R1_MLKEM1024 -> "SecP384r1MLKEM1024"
        0x001D -> "X25519"
        0x0017 -> "P-256"
        0x0018 -> "P-384"
        0x0019 -> "P-521"
        else -> "0x%04x".format(group)
    }
}
