package com.example.vpn.smart

/**
 * Orders Smart Connect's engines and configs for how this network blocks ([BlockSignature.Classification]).
 *
 * On a network treated as Iran's filter:
 * - **ECH-dependent** modes are left out: the outer name `cloudflare-ech.com` is blocked since 21 Oct 2026 and the DNS
 *   HTTPS-record lookups that fetch ECH keys since 10 Nov (RaazNet; net4people/bbs#692).
 * - **TLS-fragment presets** go last: ClientHello fragmentation is blocked again on every ISP since 2 Nov 2026 (#692).
 * - **UDP-heavy** engines (WireGuard, Hysteria2, TUIC, QUIC/H3, MASQUE H3, mKCP) are left out when UDP is cut
 *   ([BlockSignature.Pattern.UDP_CUTOFF]); unknown UDP flows die after 13-19 packets (Aether 925c4a3).
 * - A **fake-SNI** (decoy ClientHello) path goes earlier where the filter answers with a reset (a first-look DPI that a
 *   decoy fools) and later where it drops silently (stateful filtering that a decoy does not reach).
 * - When flows die after ~10 packets ([BlockSignature.Pattern.EARLY_FLOW_CUTOFF]) or tunnels come up silent, engines
 *   with many changing exits (Lantern, Psiphon, Tor) go earlier than single fixed servers, whose address is what got
 *   flagged.
 *
 * Nothing is ever left out when that would leave nothing to try: the order changes, the search still runs. On any other
 * network the order is untouched. Pure.
 */
object BlockAwareOrder {

    /** What a candidate is, as far as this ordering cares. */
    data class Traits(
        val udpHeavy: Boolean = false,
        val fragment: Boolean = false,
        val ech: Boolean = false,
        val fakeSni: Boolean = false,
        /** An engine with many, changing exits (Lantern, Psiphon, Shir o Khorshid, Tor). */
        val multiExit: Boolean = false
    )

    /** For one candidate: null to leave it out, else a factor for its score (1 = no change) and why. */
    data class Decision(val factor: Double?, val why: String?) {
        val dropped: Boolean get() = factor == null
    }

    const val FRAGMENT_FACTOR = 0.35
    const val UDP_DEMOTE_FACTOR = 0.4
    const val FAKE_SNI_UP = 1.3
    const val FAKE_SNI_DOWN = 0.6
    const val MULTI_EXIT_UP = 1.3

    private val KEEP = Decision(1.0, null)

    fun decide(t: Traits, c: BlockSignature.Classification): Decision {
        if (!c.iranian) return KEEP
        if (t.ech) return Decision(null, "ECH: outer name and HTTPS-record lookups blocked in Iran since Oct-Nov 2026")
        if (t.udpHeavy && c.has(BlockSignature.Pattern.UDP_CUTOFF))
            return Decision(null, "UDP flows are cut on this network")
        var f = 1.0
        val why = mutableListOf<String>()
        if (t.fragment) { f *= FRAGMENT_FACTOR; why += "TLS fragmentation blocked on every Iranian ISP since 2 Nov 2026" }
        if (t.fakeSni) {
            if (c.has(BlockSignature.Pattern.TCP_RST)) { f *= FAKE_SNI_UP; why += "resets are answered by a first-look filter a decoy fools" }
            else if (c.has(BlockSignature.Pattern.SILENT_DROP)) { f *= FAKE_SNI_DOWN; why += "silent drops: a decoy hello is unlikely to help" }
        }
        if (t.multiExit && (c.has(BlockSignature.Pattern.EARLY_FLOW_CUTOFF) || c.has(BlockSignature.Pattern.SILENT_TUNNEL))) {
            f *= MULTI_EXIT_UP; why += "flows to fixed servers die early here; many changing exits help"
        }
        return if (why.isEmpty()) KEEP else Decision(f, why.joinToString("; "))
    }

    data class Ordered<T>(val items: List<T>, val dropped: List<Pair<T, String>>, val moved: Int)

    /**
     * [items] in their new order: left-out ones removed (unless that would leave none, then they go last), the rest by
     * factor, ties in the given order.
     */
    fun <T> order(items: List<T>, c: BlockSignature.Classification, traits: (T) -> Traits): Ordered<T> {
        if (!c.iranian || items.isEmpty()) return Ordered(items, emptyList(), 0)
        val decided = items.mapIndexed { i, it -> Triple(i, it, decide(traits(it), c)) }
        val kept = decided.filter { !it.third.dropped }
        val dropped = decided.filter { it.third.dropped }
        val sorted = kept.sortedWith(compareByDescending<Triple<Int, T, Decision>> { it.third.factor!! }.thenBy { it.first })
        val result = if (sorted.isEmpty()) dropped.map { it.second } else sorted.map { it.second }
        val moved = sorted.withIndex().count { (pos, t) -> t.first != kept.getOrNull(pos)?.first }
        return Ordered(result, if (sorted.isEmpty()) emptyList() else dropped.map { it.second to it.third.why!! }, moved)
    }

    /** Traits from plain fields, so Android profiles and Windows nodes describe themselves the same way. Pure. */
    fun traitsOf(
        engineId: String?,
        protocol: String?,
        transport: String?,
        carrier: String? = null,
        finalMask: String? = null,
        echConfig: String? = null,
        fakeSni: Boolean = false
    ): Traits {
        val p = protocol.orEmpty().lowercase()
        val tr = transport.orEmpty().lowercase()
        val car = carrier.orEmpty().lowercase()
        val engine = engineId.orEmpty().lowercase()
        val udp = p in UDP_PROTOCOLS || tr in UDP_TRANSPORTS ||
            engine == "masque" || (engine == "aether" && car in AETHER_UDP_CARRIERS)
        val fragment = finalMask.orEmpty().contains("\"fragment\"") || finalMask.orEmpty().contains("tlshello")
        return Traits(
            udpHeavy = udp,
            fragment = fragment,
            ech = !echConfig.isNullOrBlank(),
            fakeSni = fakeSni,
            multiExit = engine in MULTI_EXIT_ENGINES
        )
    }

    private val UDP_PROTOCOLS = setOf("hysteria2", "hysteria", "tuic", "wireguard", "amneziawg")
    private val UDP_TRANSPORTS = setOf("quic", "kcp", "mkcp", "h3")
    private val AETHER_UDP_CARRIERS = setOf("h3", "wireguard", "wiw", "gool", "mim")
    private val MULTI_EXIT_ENGINES = setOf("radiance", "psiphon", "shirokhorshid", "tor", "lantern")
}
