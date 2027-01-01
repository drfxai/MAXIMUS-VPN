package com.example.vpn.autopilot

/**
 * Autopilot v2: what the phone's own network looked like in the first seconds of a Connect, in the terms the path choice
 * needs. Built from the existing quick measurement ([com.example.vpn.smart.NetworkCapabilityDetector] through
 * [com.example.vpn.smart.NetworkClassifier], ~10 small probes) plus [LinkTiming] (DoH per resolver, domestic vs
 * international round trip, link MTU), both run in parallel inside the classifier's bounded wait. Pure: no probe runs here.
 *
 * Every field is a measurement or UNKNOWN; nothing is guessed, and nothing names the user, the SIM or the Wi-Fi.
 */
data class NetworkConditions(
    /** wifi / cellular / ethernet / other. */
    val transport: String = "other",
    val udp: Tri = Tri.UNKNOWN,
    /** At least one Cloudflare edge completed a verified TLS handshake (YES), all failed (NO). */
    val cloudflare: Tri = Tri.UNKNOWN,
    /** TLS was cut for a commonly filtered name while a neutral name on the same address passed. */
    val sniFiltered: Tri = Tri.UNKNOWN,
    /** The network's resolver answered a foreign name with a block page / private address. */
    val dnsPoisoned: Tri = Tri.UNKNOWN,
    /** International TLS references (1.1.1.1, 8.8.8.8, 9.9.9.9 by IP literal): how many of how many completed. */
    val internationalOk: Int? = null,
    val internationalTried: Int? = null,
    val domesticReachable: Tri = Tri.UNKNOWN,
    /** DoH resolvers (IP literal) that answered a real query, fastest first. Empty with [dohMeasured]: none answered. */
    val dohReachable: List<String> = emptyList(),
    val dohMeasured: Boolean = false,
    val domesticRttMs: Long? = null,
    val internationalRttMs: Long? = null,
    /** MTU of the physical link as Android reports it (null when it does not). */
    val linkMtu: Int? = null,
    val measuredAt: Long = 0L
) {
    enum class Tri { YES, NO, UNKNOWN }

    enum class Severity(val word: String) {
        /** The usual: the world answers, nothing striking was cut. */
        OPEN("open"),
        /** Something is filtered (SNI, UDP, DNS, Cloudflare) but the world answers. */
        FILTERED("filtered"),
        /** Several signals together, or the world answers only partly. */
        HEAVY("heavy"),
        /** Domestic sites answer and no international reference does: only domestic entry points can work. */
        WHITELIST("whitelist"),
        UNKNOWN("not measured")
    }

    /** Every international reference failed while a domestic site answered. */
    val whitelist: Boolean
        get() = internationalTried != null && internationalTried > 0 && internationalOk == 0 && domesticReachable == Tri.YES

    /**
     * International traffic suspected throttled: the round trip abroad is both slow in absolute terms and many times the
     * domestic one ([THROTTLE_MIN_INTL_MS], [THROTTLE_RATIO]). Null when either side was not measured.
     */
    val throttled: Boolean?
        get() {
            val d = domesticRttMs ?: return null
            val i = internationalRttMs ?: return null
            if (d <= 0) return null
            return i >= THROTTLE_MIN_INTL_MS && i >= d * THROTTLE_RATIO
        }

    val severity: Severity
        get() {
            if (measuredAt <= 0L) return Severity.UNKNOWN
            if (whitelist) return Severity.WHITELIST
            val partial = internationalTried != null && internationalOk != null && internationalOk < internationalTried
            val signals = listOf(sniFiltered == Tri.YES, udp == Tri.NO, dnsPoisoned == Tri.YES, cloudflare == Tri.NO,
                throttled == true).count { it }
            return when {
                signals >= 3 || (partial && signals >= 1) -> Severity.HEAVY
                signals >= 1 || partial -> Severity.FILTERED
                else -> Severity.OPEN
            }
        }

    /**
     * TUN MTU worth trying on this link: the link's own MTU less the tunnel overhead, never under 1280 (IPv6 minimum) and
     * never over 1500. Null when the link did not report one or it is the usual 1500 (the existing default then holds).
     */
    val tunMtuHint: Int?
        get() = linkMtu?.takeIf { it in 576 until 1500 }?.let { (it - TUNNEL_OVERHEAD).coerceIn(1280, 1500) }

    /**
     * The preferred DoH resolver for ECH on this network: the fastest one that answered, or null (not measured, or the
     * configured one may be kept). [EchDoh] uses it only to replace a resolver that did not answer.
     */
    val preferredDoh: String? get() = dohReachable.firstOrNull()

    /**
     * How well a path of [kind] suits these conditions, in score points added to [com.example.vpn.netaware.PathScorer]
     * (whose base is 50 and whose learned credit reaches about +30). Negative: likely to fail here. Unknown measurements
     * add nothing. Pure.
     */
    fun preference(kind: PathKind): Double {
        if (measuredAt <= 0L) return 0.0
        var s = 0.0
        val cfDown = cloudflare == Tri.NO
        val sni = sniFiltered == Tri.YES
        val heavy = severity == Severity.HEAVY
        when (kind) {
            PathKind.UDP -> s += when (udp) { Tri.NO -> -40.0; Tri.YES -> 0.0; Tri.UNKNOWN -> -5.0 }
            PathKind.ECH_CDN -> {
                if (cfDown) s -= 30.0 else if (cloudflare == Tri.YES) s += 8.0
                if (sni) s += 12.0
                // ECH needs its key from DNS: with no DoH resolver answering, only a pasted ECHConfigList still works.
                if (dohMeasured && dohReachable.isEmpty()) s -= 10.0
            }
            PathKind.CDN_TLS -> {
                if (cfDown) s -= 25.0
                if (sni) s -= 4.0
            }
            PathKind.XHTTP_SPLIT -> {
                if (cfDown) s -= 15.0
                if (sni) s += 4.0
                if (throttled == true) s += 3.0
            }
            PathKind.REALITY -> if (sni) s += 6.0
            PathKind.TLS_DIRECT -> {
                if (sni) s -= 6.0
                if (heavy) s -= 5.0
            }
            PathKind.RELAY_TUNNEL, PathKind.REVERSE_TUNNEL -> {
                if (heavy) s += 10.0
                if (whitelist) s += 30.0
            }
            // Whitelist (national-network-only): DNS tunnels through domestic resolvers were the path that kept working
            // in the Feb-May 2026 Iranian blackout (net4people/bbs#586), so they rank right after the user's own relay.
            PathKind.DNS_TUNNEL -> s += if (whitelist) WHITELIST_DNS_BONUS else -10.0
            PathKind.ENGINE -> if (heavy) s += 4.0
            PathKind.PLAIN -> if (heavy || sni) s -= 15.0
            PathKind.OTHER -> Unit
        }
        // UDP measured dead (2026-12-31 Iranian UDP disruption): the TCP carriers move up a little against everything that
        // might need UDP somewhere (QUIC fallbacks, WebRTC); the UDP kind itself is already pushed down above.
        if (udp == Tri.NO && kind in TCP_CARRIERS) s += UDP_DEAD_TCP_BONUS
        // International link throttled: a domestic entry (the user's Iran relay, reverse tunnel) pools and multiplexes the
        // one border crossing server-side, so the phone's own short connections never cross the throttled link.
        if (throttled == true && (kind == PathKind.RELAY_TUNNEL || kind == PathKind.REVERSE_TUNNEL)) s += THROTTLED_RELAY_BONUS
        // Under a whitelist the phone cannot reach a foreign address at all: only domestic entries (the user's Iran
        // relay), DNS tunnels and engines that bring their own domestic paths remain.
        if (whitelist && kind !in WHITELIST_SAFE) s -= 20.0
        return s
    }

    /** One log line, capabilities only: "cellular · filtered · SNI filter · UDP blocked · DoH 1.1.1.1 · intl 420 ms / dom 35 ms". */
    fun line(): String {
        if (measuredAt <= 0L) return "network not measured"
        return listOfNotNull(
            transport,
            severity.word,
            "whitelist (no international reference answered)".takeIf { whitelist },
            when (sniFiltered) { Tri.YES -> "SNI filter"; Tri.NO -> "no SNI filter seen"; else -> null },
            when (udp) { Tri.YES -> "UDP answers"; Tri.NO -> "UDP blocked"; else -> null },
            when (cloudflare) { Tri.YES -> "Cloudflare reachable"; Tri.NO -> "Cloudflare filtered"; else -> null },
            when (dnsPoisoned) { Tri.YES -> "DNS tampered"; Tri.NO -> "DNS clean"; else -> null },
            if (dohMeasured) (if (dohReachable.isEmpty()) "no DoH answered" else "DoH ${dohReachable.joinToString("/")}") else null,
            "throttling suspected".takeIf { throttled == true },
            if (internationalRttMs != null || domesticRttMs != null)
                "intl ${internationalRttMs?.let { "$it ms" } ?: "-"} / dom ${domesticRttMs?.let { "$it ms" } ?: "-"}" else null,
            tunMtuHint?.let { "link MTU $linkMtu → TUN $it" }
        ).joinToString(" · ")
    }

    companion object {
        const val THROTTLE_MIN_INTL_MS = 600L
        const val THROTTLE_RATIO = 6L
        const val WHITELIST_DNS_BONUS = 20.0
        const val UDP_DEAD_TCP_BONUS = 3.0
        const val THROTTLED_RELAY_BONUS = 6.0
        /** Kinds whose data rides TCP only (no UDP leg). */
        val TCP_CARRIERS: Set<PathKind> = setOf(PathKind.REALITY, PathKind.XHTTP_SPLIT, PathKind.RELAY_TUNNEL,
            PathKind.REVERSE_TUNNEL, PathKind.TLS_DIRECT, PathKind.CDN_TLS, PathKind.ECH_CDN)
        /** IPv4 + TCP + TLS + a tunnel header, rounded up; the same margin the TUN MTU defaults use. */
        const val TUNNEL_OVERHEAD = 80
        private val WHITELIST_SAFE = setOf(PathKind.RELAY_TUNNEL, PathKind.REVERSE_TUNNEL, PathKind.DNS_TUNNEL, PathKind.ENGINE)

        private fun tri(b: Boolean?): Tri = when (b) { true -> Tri.YES; false -> Tri.NO; null -> Tri.UNKNOWN }

        /**
         * Conditions from the quick capability reading (null: not measured in time) and [timing] (null: not measured).
         * [udpBlocked] / [udpOpen] come from [com.example.vpn.smart.NetworkClassifier.summarize], so "UDP blocked" means
         * exactly what it means everywhere else in the app.
         */
        fun from(reading: Reading?, timing: LinkTiming?, now: Long): NetworkConditions {
            if (reading == null && timing == null) return NetworkConditions()
            val doh = timing?.doh.orEmpty()
            return NetworkConditions(
                transport = reading?.transport ?: "other",
                udp = when { reading?.udpBlocked == true -> Tri.NO; reading?.udpOpen == true -> Tri.YES; else -> Tri.UNKNOWN },
                cloudflare = tri(reading?.cloudflareReachable),
                sniFiltered = tri(reading?.sniFiltered),
                dnsPoisoned = tri(reading?.dnsManipulated),
                internationalOk = reading?.internationalOk,
                internationalTried = reading?.internationalTried,
                domesticReachable = tri(reading?.domesticReachable),
                dohReachable = doh.filterValues { it != null }.entries.sortedBy { it.value }.map { it.key },
                dohMeasured = doh.isNotEmpty(),
                domesticRttMs = timing?.domesticMs,
                internationalRttMs = timing?.internationalMs ?: doh.values.filterNotNull().minOrNull(),
                linkMtu = timing?.linkMtu,
                measuredAt = now
            )
        }
    }

    /** The fields of [com.example.vpn.smart.NetworkCapabilityProfile] the Autopilot reads (kept apart so tests stay pure). */
    data class Reading(
        val transport: String = "other",
        val udpBlocked: Boolean = false,
        val udpOpen: Boolean = false,
        val cloudflareReachable: Boolean? = null,
        val sniFiltered: Boolean? = null,
        val dnsManipulated: Boolean? = null,
        val internationalOk: Int? = null,
        val internationalTried: Int? = null,
        val domesticReachable: Boolean? = null
    )

    /** What [LinkTimingProbe] measured: DoH resolver (IP) → round trip in ms (null: no answer), and the rest. */
    data class LinkTiming(
        val doh: Map<String, Long?> = emptyMap(),
        val domesticMs: Long? = null,
        val internationalMs: Long? = null,
        val linkMtu: Int? = null
    )
}
