package com.example.vpn.smart

/**
 * How the filter on the current network blocks, classified from what the phone itself measured, so Smart Connect can
 * order its engines for it ([BlockAwareOrder]) instead of trying them in a fixed order.
 *
 * The patterns follow MahsaNet's IRGFW monthly report for November 2026 (net4people/bbs#692) and the UDP finding behind
 * Aether's STUN opener (CluvexStudio/Aether 925c4a3, 12 Dec 2026):
 * - a ClientHello to a blocked name is answered with a TCP reset on Hamrah-e-Aval (MCI), TCI and Shatel
 *   ([Pattern.TCP_RST]); with a non-TLS reply (a block page) on Irancell (MTN) and Asiatech ([Pattern.NON_TLS_REPLY]);
 *   silently dropped on Rightel and on Irancell over IPv6 ([Pattern.SILENT_DROP]);
 * - flows to "graylisted" hosting addresses die after about ten packets ([Pattern.EARLY_FLOW_CUTOFF]);
 * - an unknown UDP flow is dropped after 13-19 packets, or UDP does not pass at all ([Pattern.UDP_CUTOFF]);
 * - the tunnel comes up and answers a tiny request but carries no data ([Pattern.SILENT_TUNNEL]; HopFox: ~70 % of
 *   failures in Iran, Oct-Nov 2026).
 *
 * What is observed on this network always wins; the operator's pattern from the report is only an expectation used
 * while nothing was measured yet ([Classification.expected]). The operator comes from the mobile network code or, on
 * Wi-Fi and fixed lines, from the phone's own public address matched against the ISPs' announced ranges ([OperatorTable]);
 * nothing names the user or leaves the phone. Pure.
 */
object BlockSignature {

    enum class Operator(val key: String, val title: String, val asn: Int?) {
        MCI("mci", "Hamrah-e-Aval (MCI)", 197207),
        IRANCELL("irancell", "Irancell (MTN)", 44244),
        TCI("tci", "TCI", 58224),
        SHATEL("shatel", "Shatel", 31549),
        ASIATECH("asiatech", "Asiatech", 43754),
        RIGHTEL("rightel", "Rightel", 57218),
        OTHER("other", "Other network", null);

        companion object {
            fun of(key: String?): Operator = entries.firstOrNull { it.key == key } ?: OTHER
        }
    }

    enum class Pattern(val key: String, val title: String) {
        TCP_RST("tcp_rst", "TCP reset after the ClientHello"),
        NON_TLS_REPLY("non_tls_reply", "non-TLS reply (block page) to the ClientHello"),
        SILENT_DROP("silent_drop", "ClientHello silently dropped"),
        EARLY_FLOW_CUTOFF("early_flow_cutoff", "flows die after ~10 packets"),
        UDP_CUTOFF("udp_cutoff", "UDP flows dropped"),
        SILENT_TUNNEL("silent_tunnel", "tunnel up but no data");

        /** The three ways a blocked ClientHello is answered; a network shows one of them. */
        val handshake: Boolean get() = this == TCP_RST || this == NON_TLS_REPLY || this == SILENT_DROP
    }

    /** How one blocked handshake ended (from a probe that opened TCP and sent a ClientHello). */
    enum class CutStyle(val key: String) {
        RST("rst"), NON_TLS("non_tls"), SILENT("silent");

        val pattern: Pattern get() = when (this) {
            RST -> Pattern.TCP_RST
            NON_TLS -> Pattern.NON_TLS_REPLY
            SILENT -> Pattern.SILENT_DROP
        }

        companion object {
            fun of(key: String?): CutStyle? = entries.firstOrNull { it.key == key }
        }
    }

    /** Where the operator came from, for the log line. */
    enum class OperatorSource(val key: String) { NETWORK_CODE("mcc-mnc"), ADDRESS("asn"), NONE("none") }

    private val MOBILE_CODES = mapOf("43211" to Operator.MCI, "43235" to Operator.IRANCELL, "43220" to Operator.RIGHTEL)

    /** The operator a network key such as "cell:43235" names, or [Operator.OTHER]. */
    fun operatorForNetworkKey(networkKey: String?): Operator =
        networkKey?.takeIf { it.startsWith("cell:") }?.let { MOBILE_CODES[it.removePrefix("cell:")] } ?: Operator.OTHER

    /** What MahsaNet's November report saw this operator do with a blocked ClientHello; null when it does not say. */
    fun expected(op: Operator, ipv6: Boolean = false): Pattern? = when (op) {
        Operator.MCI, Operator.TCI, Operator.SHATEL -> Pattern.TCP_RST
        Operator.IRANCELL -> if (ipv6) Pattern.SILENT_DROP else Pattern.NON_TLS_REPLY
        Operator.ASIATECH -> Pattern.NON_TLS_REPLY
        Operator.RIGHTEL -> Pattern.SILENT_DROP
        Operator.OTHER -> null
    }

    /** Everything the phone measured on this network that says how it blocks. */
    data class Evidence(
        val operator: Operator = Operator.OTHER,
        val operatorSource: OperatorSource = OperatorSource.NONE,
        /** How the handshakes that were cut ended (the firewall behaviour probe, newest first). */
        val handshakeCuts: List<CutStyle> = emptyList(),
        /** The capability probe found no UDP (and no QUIC) on this network; null when not measured. */
        val udpBlocked: Boolean? = null,
        /** UDP-carried engines that answered a small request and then carried nothing (13-19 packet cutoff). */
        val udpFlowCutoffs: Int = 0,
        /** Throughput checks that stopped within the first ~20 KB (the ~10 packet cutoff), on any engine or server. */
        val earlyCutoffs: Int = 0,
        /** Throughput checks that moved no data at all after the tunnel answered (silent tunnel). */
        val silentTunnels: Int = 0,
        /** The link has a global IPv6 address and the probes ran over it as well. */
        val ipv6: Boolean = false,
        /** The network already looks like Iran's filter by other signals ([IranFastPath.filteredLikeIran]). */
        val iranLike: Boolean = false
    )

    data class Classification(
        val operator: Operator,
        val operatorSource: OperatorSource,
        /** Patterns measured on this network. */
        val observed: Set<Pattern>,
        /** The operator's handshake pattern from the report, used only while no handshake pattern was observed. */
        val expected: Pattern?,
        /** Whether the network is treated as Iran's filter (an Iranian operator, a block pattern, or other signals). */
        val iranian: Boolean
    ) {
        /** Observed patterns, plus the expected handshake pattern when none was observed. */
        val patterns: Set<Pattern> get() =
            if (expected != null && observed.none { it.handshake }) observed + expected else observed

        fun has(p: Pattern): Boolean = p in patterns

        /** True when an observed handshake pattern disagrees with the report's pattern for this operator. */
        val mismatch: Boolean get() = expected != null && observed.any { it.handshake } && expected !in observed

        /** One line for the app log (no address, no name, no network identity). */
        fun line(): String = buildString {
            append("block-signature · operator=").append(operator.key)
            if (operator.asn != null) append(" (AS").append(operator.asn).append(')')
            append(" via ").append(operatorSource.key)
            append(" · observed=").append(observed.sortedBy { it.ordinal }.joinToString(",") { it.key }.ifEmpty { "none" })
            expected?.let { append(" · expected=").append(it.key) }
            if (mismatch) append(" (differs from the report)")
            append(" · iran=").append(iranian)
        }
    }

    /** At least this many silent or early-cut checks (or UDP-flow cutoffs) on a network make the pattern observed. */
    const val MIN_REPEATS = 1

    fun classify(e: Evidence): Classification {
        val observed = linkedSetOf<Pattern>()
        // The most common cut style wins; a tie goes to the newest.
        e.handshakeCuts.groupingBy { it }.eachCount().maxWithOrNull(
            compareBy<Map.Entry<CutStyle, Int>> { it.value }.thenByDescending { e.handshakeCuts.indexOf(it.key) }
        )?.let { observed += it.key.pattern }
        if (e.udpBlocked == true || e.udpFlowCutoffs >= MIN_REPEATS) observed += Pattern.UDP_CUTOFF
        if (e.earlyCutoffs >= MIN_REPEATS) observed += Pattern.EARLY_FLOW_CUTOFF
        if (e.silentTunnels >= MIN_REPEATS) observed += Pattern.SILENT_TUNNEL
        val expected = expected(e.operator, e.ipv6)
        val iranian = e.operator != Operator.OTHER || e.iranLike || observed.any { it.handshake }
        return Classification(e.operator, e.operatorSource, observed, expected, iranian)
    }

    /**
     * The address ranges each Iranian ISP announces (assets/iran/operators.txt, from the IPtoASN database, PDDL; see
     * scripts/data/iran-operators.py): "operator cidr" per line, `#` comments. Matching is longest-prefix.
     */
    class OperatorTable private constructor(private val v4: List<Range>, private val v6: List<Range>) {
        private class Range(val net: ByteArray, val bits: Int, val op: Operator)

        val size: Int get() = v4.size + v6.size

        /** The operator whose range holds [address] (dotted IPv4 or IPv6 text), or [Operator.OTHER]. */
        fun lookup(address: String?): Operator {
            val bytes = address?.let { parseAddress(it.trim()) } ?: return Operator.OTHER
            val ranges = if (bytes.size == 4) v4 else v6
            return ranges.filter { matches(it.net, it.bits, bytes) }.maxByOrNull { it.bits }?.op ?: Operator.OTHER
        }

        companion object {
            val EMPTY = OperatorTable(emptyList(), emptyList())

            fun parse(text: String): OperatorTable {
                val v4 = mutableListOf<Range>()
                val v6 = mutableListOf<Range>()
                text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size < 2) return@forEach
                    val op = Operator.of(parts[0]).takeIf { it != Operator.OTHER } ?: return@forEach
                    val slash = parts[1].indexOf('/')
                    if (slash <= 0) return@forEach
                    val net = parseAddress(parts[1].substring(0, slash)) ?: return@forEach
                    val bits = parts[1].substring(slash + 1).toIntOrNull()?.takeIf { it in 0..net.size * 8 } ?: return@forEach
                    (if (net.size == 4) v4 else v6) += Range(net, bits, op)
                }
                return OperatorTable(v4, v6)
            }

            private fun matches(net: ByteArray, bits: Int, a: ByteArray): Boolean {
                if (net.size != a.size) return false
                var left = bits
                var i = 0
                while (left > 0) {
                    val mask = if (left >= 8) 0xff else (0xff shl (8 - left)) and 0xff
                    if ((net[i].toInt() and mask) != (a[i].toInt() and mask)) return false
                    left -= 8
                    i++
                }
                return true
            }

            /** Literal IPv4 or IPv6 text to bytes, without any name lookup; null when it is not a literal. */
            fun parseAddress(s: String): ByteArray? {
                if (s.isEmpty()) return null
                if (':' !in s) {
                    val parts = s.split('.')
                    if (parts.size != 4) return null
                    val out = ByteArray(4)
                    parts.forEachIndexed { i, p ->
                        val v = p.toIntOrNull()?.takeIf { it in 0..255 && p.length in 1..3 } ?: return null
                        out[i] = v.toByte()
                    }
                    return out
                }
                val text = s.removePrefix("[").removeSuffix("]").substringBefore('%')
                // An embedded IPv4 tail (::ffff:1.2.3.4) is converted to two groups first.
                val normalized = text.lastIndexOf(':').let { idx ->
                    val tail = text.substring(idx + 1)
                    if ('.' in tail) {
                        val v4 = parseAddress(tail) ?: return null
                        text.substring(0, idx + 1) + "%x:%x".format(
                            ((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff),
                            ((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff))
                    } else text
                }
                val halves = normalized.split("::")
                if (halves.size > 2) return null
                fun groups(h: String) = if (h.isEmpty()) emptyList() else h.split(':')
                val head = groups(halves[0])
                val tail = if (halves.size == 2) groups(halves[1]) else emptyList()
                val missing = 8 - head.size - tail.size
                if ((halves.size == 1 && missing != 0) || missing < 0) return null
                val all = head + List(if (halves.size == 2) missing else 0) { "0" } + tail
                if (all.size != 8) return null
                val out = ByteArray(16)
                all.forEachIndexed { i, g ->
                    val v = g.takeIf { it.length in 1..4 }?.toIntOrNull(16) ?: return null
                    out[2 * i] = (v shr 8).toByte()
                    out[2 * i + 1] = v.toByte()
                }
                return out
            }
        }
    }

    /** The `ip=` field of a Cloudflare `/cdn-cgi/trace` body, or null. */
    fun traceAddress(body: String): String? =
        body.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("ip=") }?.removePrefix("ip=")?.takeIf { it.isNotBlank() }
}
