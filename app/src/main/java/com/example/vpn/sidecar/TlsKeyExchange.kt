package com.example.vpn.sidecar

/**
 * 2026-12-07: the TLS key exchange (IANA "NamedGroup") a MASQUE handshake negotiated, as the engines report it. Pure, and
 * shared with the Windows app (core/build.gradle.kts), so both apps read the engines' lines and name the groups alike.
 *
 * - Aether (Android): `MAXIMUS_AETHER_TLS_GROUP:<h2|h3>:<id>` (harden-aether.py; parsed by [PostQuantumStatus.parse]).
 * - usque, the MASQUE engine of both apps: `MAXIMUS_USQUE_TLS_GROUP:<h2|h3>:<id>` (scripts/engines/usque-pq.py). The
 *   patched usque offers the hybrid X25519MLKEM768 first with X25519 as the fallback, over HTTP/3 and HTTP/2, and prints
 *   the group Go's crypto/tls negotiated after every MASQUE handshake. An id of 0 means the TLS stack reported none; it
 *   counts as classical (no badge).
 *
 * The post-quantum badge follows only these reports: never the configuration, never a classical group.
 */
object TlsKeyExchange {
    /** IANA TLS group ids of the hybrid post-quantum key exchanges (classical + ML-KEM). */
    const val X25519_MLKEM768 = 0x11EC
    const val SECP256R1_MLKEM768 = 0x11EB
    const val SECP384R1_MLKEM1024 = 0x11ED
    const val X25519 = 0x001D
    val HYBRID_GROUPS = setOf(X25519_MLKEM768, SECP256R1_MLKEM768, SECP384R1_MLKEM1024)

    /** A negotiated group report: the MASQUE carrier (h2 or h3) and the TLS group id. */
    data class Report(val carrier: String, val group: Int)

    private val USQUE_LINE = Regex("^MAXIMUS_USQUE_TLS_GROUP:(h2|h3):(\\d{1,5})$")

    /** usque's fixed group line, or null for any other line. Pure. */
    fun parseUsque(line: String): Report? = USQUE_LINE.matchEntire(line.trim())?.let { m ->
        m.groupValues[2].toIntOrNull()?.takeIf { it in 0..0xFFFF }?.let { Report(m.groupValues[1], it) }
    }

    /** True for a hybrid classical + post-quantum group. Pure. */
    fun isHybrid(group: Int?): Boolean = group != null && group in HYBRID_GROUPS

    /** True when every report in [groups] is hybrid (and there is at least one). Pure. */
    fun allHybrid(groups: Collection<Int>): Boolean = groups.isNotEmpty() && groups.all(::isHybrid)

    /** Group name for logs. Pure. */
    fun name(group: Int): String = when (group) {
        X25519_MLKEM768 -> "X25519MLKEM768"
        SECP256R1_MLKEM768 -> "SecP256r1MLKEM768"
        SECP384R1_MLKEM1024 -> "SecP384r1MLKEM1024"
        X25519 -> "X25519"
        0x0017 -> "P-256"
        0x0018 -> "P-384"
        0x0019 -> "P-521"
        0 -> "not reported"
        else -> "0x%04x".format(group)
    }

    /**
     * Whether a report keyed [next] ("h2:23") is logged, given the key logged last by the same engine program ([last]):
     * once per program, and again only when the carrier or group changes (build 196: one line per scan probe). Pure.
     */
    fun logOnce(last: String?, next: String): Boolean = last != next

    /** The log line for one report ("h3 · key exchange X25519MLKEM768 (post-quantum hybrid)"). Pure. */
    fun describe(r: Report): String = "${r.carrier} · key exchange ${name(r.group)}" + if (isHybrid(r.group)) " (post-quantum hybrid)" else ""
}
