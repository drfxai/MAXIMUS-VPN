package com.example.vpn.smart

import com.example.vpn.connections.BuiltinConnections.ConfigFreeMethod
import com.example.vpn.connectivity.NetworkFirewalls

/**
 * Build 181 (3.6): which built-in connections Smart Connect hands over to after a deadline, by how hard the network is
 * filtered. Only Smart Connect uses it: a manual pick runs only its own engine ([com.example.vpn.ManualEnginePick]), and
 * the Lantern-carried variants run only as their own labelled picks or here, inside Smart Connect.
 *
 * Basis: Build 180 device test (files/engine-test-b180) and the serverless research (Build 181):
 *  - HEAVY (Irancell-type: Cloudflare SNI filtered, UDP data filtered): Lantern worked in 11 s, Psiphon over Lantern too;
 *    WARP only through Lantern; Snowflake connected (slowly); Serverless only partly (and it exits at the ISP address).
 *  - WHITELIST (only domestic sites answer): Snowflake through the Google-fronted AMP cache, then Psiphon's in-proxy
 *    conduits (Shir o Khorshid, Iranian conduits allowed in this tier), then Lantern.
 *  - NEAR_SHUTDOWN (nothing answers, not even domestic): the same short list, tried slowly, with a clear status.
 *  - Tor WebTunnel (Phase 3): right after Snowflake in HEAVY (both Tor; WebTunnel needs no UDP and no broker). Not in
 *    WHITELIST: its bridges are abroad, which a whitelist does not let through.
 *  - Personal server (ECH) (Build 181 Phase 6): first in HEAVY, after Lantern in WHITELIST; only when a server has ECH.
 *  - Cloudflare relay (Build 181 Phase 7): the user's own Worker, only when connected, left on for Smart Connect and
 *    below 95 % of the free daily quota ([candidates] `relay`): first on a NORMAL network (own, unshared, fast), after
 *    the Lantern group in HEAVY (it rides Cloudflare edges, which that tier finds filtered unless a clean edge passes),
 *    not in WHITELIST (Cloudflare abroad is not on a whitelist).
 *
 * Demoted (moved to the end, never removed): WARP WireGuard / Gool / MASQUE-in-MASQUE / Aether → Tor when Cloudflare is
 * filtered; MASQUE HTTP/3 when UDP is filtered; direct Psiphon on Irancell (every direct and fronted dial failed in b180).
 * The IPv6 lane without IPv6 is dropped inside the Aether runner (Build 181 A2). Pure, so the rules are unit-tested.
 */
object SmartTiers {
    enum class Tier(val title: String) {
        NORMAL("normal"),
        HEAVY("heavy filtering"),
        WHITELIST("whitelist (only domestic sites answer)"),
        NEAR_SHUTDOWN("near shutdown (nothing answers)"),
        /**
         * 2027-01-01: UDP to servers abroad is disrupted (Irancell, Asiatech, Pishgaman, Sabanet since 2026-12-31 ~19:10
         * Tehran; net4people/bbs#692): WireGuard, Hysteria2, QUIC and MASQUE over HTTP/3 stall, TCP still works. TCP
         * transports go first ([UDP_DISRUPTED]) and the UDP-only carriers are left out.
         */
        UDP_DISRUPTED("UDP disrupted (TCP transports first)"),
        /**
         * 2027-01-02: the world answers, but only partly: some international TLS references completed and some did not
         * within the check, or the upload was measured constrained. That is what a throttled international link looks
         * like (long handshakes time out, short ones pass). Engines that keep few, long-lived, multiplexed connections go
         * first ([THROTTLED]); Tor (three hops, a new circuit per stream) goes last. Only when nothing marks the network
         * HEAVY or UDP_DISRUPTED, which already order for this.
         */
        THROTTLED("international throttled (few long-lived connections first)")
    }

    data class Signals(
        val cloudflareFiltered: Boolean = false,
        val udpFiltered: Boolean = false,
        val ipv6: Boolean? = null,
        val irancell: Boolean = false,
        val sniFiltered: Boolean = false,
        val internationalReachable: Boolean? = null,
        val domesticReachable: Boolean? = null,
        val dnsWorking: Boolean? = null,
        /** UDP abroad measured dead (every UDP resolver silent, no QUIC answer): UDP-only engines are left out. */
        val udpBlocked: Boolean = false,
        /**
         * UDP abroad is disrupted: measured dead, or QUIC got no answer while DNS over UDP did (the censor answers or
         * passes port 53 and drops the rest), or a UDP carrier carried nothing on this network recently
         * ([UdpDisruptionBook]). Puts the network in [Tier.UDP_DISRUPTED].
         */
        val udpDisrupted: Boolean = false,
        /**
         * International answers only partly: at least one international reference passed and at least one did not
         * (of two or more tried), or the upload was measured constrained. Puts an otherwise normal network in
         * [Tier.THROTTLED].
         */
        val internationalPartial: Boolean = false
    )

    /** Between two rounds on a near-shutdown network: slow, so the phone is not kept busy on a dead link. */
    const val NEAR_SHUTDOWN_RETRY_MS = 5 * 60_000L

    fun signals(measured: NetworkCapabilityProfile?, networkKey: String?, cloudflareFiltered: Boolean): Signals = Signals(
        cloudflareFiltered = cloudflareFiltered,
        udpFiltered = measured?.udpAvailable == false || measured?.quicAvailable == false,
        ipv6 = measured?.ipv6Available,
        irancell = NetworkFirewalls.detect(networkKey) == NetworkFirewalls.Firewall.IRANCELL,
        sniFiltered = measured?.sniFiltered == true,
        internationalReachable = measured?.internationalReachable,
        domesticReachable = measured?.domesticReachable,
        dnsWorking = measured?.dnsWorking,
        udpBlocked = com.example.vpn.lab.ExperimentPlanner.udpDead(measured),
        udpDisrupted = udpDisrupted(measured) || UdpDisruptionBook.disrupted(networkKey),
        internationalPartial = internationalPartial(measured)
    )

    /** Some international references passed and some did not, or the upload was constrained (pure). */
    fun internationalPartial(measured: NetworkCapabilityProfile?): Boolean {
        if (measured == null) return false
        val ok = measured.internationalOk
        val tried = measured.internationalTried
        val partial = ok != null && tried != null && tried >= 2 && ok in 1 until tried
        return partial || measured.uploadConstrained == true
    }

    /**
     * What the measurement says about UDP abroad (pure): dead, or QUIC silent toward every reference while UDP DNS was
     * answered (QUIC_BLOCKED_SUSPECTED / QUIC_UNRESPONSIVE): the 2026-12-31 Iranian UDP disruption looks exactly so.
     */
    fun udpDisrupted(measured: NetworkCapabilityProfile?): Boolean = measured != null && (
        com.example.vpn.lab.ExperimentPlanner.udpDead(measured) ||
            measured.quicStatus == "QUIC_BLOCKED_SUSPECTED" || measured.quicStatus == "QUIC_UNRESPONSIVE")

    fun tier(s: Signals): Tier = when {
        s.internationalReachable == false && (s.domesticReachable == false || s.dnsWorking == false) -> Tier.NEAR_SHUTDOWN
        s.internationalReachable == false && s.domesticReachable == true -> Tier.WHITELIST
        s.udpDisrupted -> Tier.UDP_DISRUPTED
        s.cloudflareFiltered || s.sniFiltered || s.irancell -> Tier.HEAVY
        s.internationalPartial -> Tier.THROTTLED
        else -> Tier.NORMAL
    }

    private val HEAVY = listOf(
        // Build 181 Phase 6: the user's own server with its own ECH key, outer name chosen by Smart SNI for this network
        // (built for exactly this filter). Runnable only once a server has ECH; plain TLS after ECH failed here.
        ConfigFreeMethod.PERSONAL_ECH,
        ConfigFreeMethod.RADIANCE,                // Lantern
        // Build 181 Phase 7: the user's own Cloudflare relay through a scanned clean edge (only when [candidates] relay).
        // Build 183 (Build 182 device test): it sat sixth, past where a Smart search on cf=0 ever got, so it never ran. It
        // now follows Lantern: on cf=0 the relay is built for exactly this (clean edge, ClientHello split, other ports).
        ConfigFreeMethod.CLOUDFLARE_RELAY,
        ConfigFreeMethod.PSIPHON_RADIANCE,        // over-Lantern chains
        ConfigFreeMethod.AETHER_LANTERN,
        ConfigFreeMethod.SHIROKHORSHID_RADIANCE,
        // Build 200 Iran rig: MASQUE HTTP/3 connected in 43 s while HTTP/2 failed 0/4; HTTP/3 goes first (left out
        // without UDP), HTTP/2 after it.
        ConfigFreeMethod.AETHER_H3,
        ConfigFreeMethod.AETHER_H2,               // short WARP MASQUE HTTP/2 with the SNI pre-check's name
        ConfigFreeMethod.TOR_SNOWFLAKE,           // AMP / SQS / Netlify / CDN77 rendezvous ladder
        // Phase 3: then Tor over the public WebTunnel bridges (TCP + HTTPS, no UDP, no broker); runnable only when bundled.
        ConfigFreeMethod.TOR_WEBTUNNEL,
        ConfigFreeMethod.SHIROKHORSHID,
        ConfigFreeMethod.PSIPHON,
        ConfigFreeMethod.AETHER_WARP
    )

    /**
     * UDP disrupted (2027-01-01): TCP transports only, best evidence first. Psiphon over Lantern was the one fast engine
     * on Iranian LTE (2026-11-25 device test), then the user's own TCP routes, WARP over MASQUE HTTP/2 (TLS over TCP),
     * Psiphon / Shir o Khorshid with their meek / CDN-fronted (TCP) protocols, and Tor over WebTunnel (HTTPS). Snowflake
     * is last: its rendezvous uses the AMP cache, but its data is WebRTC over UDP. No WireGuard, Hysteria, QUIC or H3.
     */
    private val UDP_DISRUPTED = listOf(
        ConfigFreeMethod.PERSONAL_ECH,
        ConfigFreeMethod.PSIPHON_RADIANCE,
        ConfigFreeMethod.RADIANCE,
        ConfigFreeMethod.CLOUDFLARE_RELAY,
        ConfigFreeMethod.AETHER_H2,
        ConfigFreeMethod.SHIROKHORSHID,
        ConfigFreeMethod.PSIPHON,
        ConfigFreeMethod.TOR_WEBTUNNEL,
        ConfigFreeMethod.AETHER_LANTERN,
        ConfigFreeMethod.SHIROKHORSHID_RADIANCE,
        ConfigFreeMethod.TOR_SNOWFLAKE
    )

    /**
     * International throttled (2027-01-02): engines that hold few long-lived, multiplexed connections first (the user's
     * own ECH server, Lantern and Psiphon over Lantern, the user's Cloudflare relay, WARP over MASQUE HTTP/2), then the
     * Psiphon family, then Tor (WebTunnel before Snowflake), whose three-hop circuits suffer most from a throttled link.
     * UDP carriers stay in (UDP is not known to be cut here) but after the TCP ones of the same kind.
     */
    private val THROTTLED = listOf(
        ConfigFreeMethod.PERSONAL_ECH,
        ConfigFreeMethod.RADIANCE,
        ConfigFreeMethod.PSIPHON_RADIANCE,
        ConfigFreeMethod.CLOUDFLARE_RELAY,
        ConfigFreeMethod.AETHER_H2,
        ConfigFreeMethod.AETHER_H3,
        ConfigFreeMethod.SHIROKHORSHID,
        ConfigFreeMethod.PSIPHON,
        ConfigFreeMethod.AETHER_LANTERN,
        ConfigFreeMethod.SHIROKHORSHID_RADIANCE,
        ConfigFreeMethod.AETHER_WARP,
        ConfigFreeMethod.TOR_WEBTUNNEL,
        ConfigFreeMethod.TOR_SNOWFLAKE
    )

    private val WHITELIST = listOf(
        ConfigFreeMethod.TOR_SNOWFLAKE,           // AMP cache (Google-fronted) first
        ConfigFreeMethod.SHIROKHORSHID,           // Psiphon in-proxy conduits, Iranian conduits allowed in this tier
        ConfigFreeMethod.RADIANCE,
        // A server abroad is rarely on a whitelist: after the relays that are built for one, before the Psiphon tail.
        ConfigFreeMethod.PERSONAL_ECH,
        ConfigFreeMethod.PSIPHON_RADIANCE,
        ConfigFreeMethod.PSIPHON
    )

    /**
     * The ordered built-in ids for [s]; [normal] is the pre-Build-181 order, kept for unfiltered networks. [relay]: the
     * user's Cloudflare relay may be used by Smart Connect now (connected, "Used by Smart Connect" on, quota left);
     * without it the relay is never a candidate. Pure.
     */
    fun candidates(s: Signals, normal: List<String>, relay: Boolean = false): List<String> {
        val relayId = ConfigFreeMethod.CLOUDFLARE_RELAY.id
        val base = when (tier(s)) {
            Tier.NORMAL -> if (relay) listOf(relayId) + normal.filter { it != relayId } else normal
            Tier.HEAVY -> HEAVY.map { it.id }
            Tier.WHITELIST, Tier.NEAR_SHUTDOWN -> WHITELIST.map { it.id }
            Tier.UDP_DISRUPTED -> UDP_DISRUPTED.map { it.id }
            Tier.THROTTLED -> THROTTLED.map { it.id }
        }
        return demote(if (relay) base else base.filter { it != relayId }, s)
            .filterNot { (s.udpBlocked || s.udpDisrupted) && it in UDP_ONLY }
    }

    /** Built-ins that cannot carry anything without UDP abroad (2026-12-03 roadmap: Smart skips them when UDP is blocked). */
    val UDP_ONLY: Set<String> = setOf(ConfigFreeMethod.AETHER_H3.id, ConfigFreeMethod.AETHER_WG.id, ConfigFreeMethod.AETHER_GOOL_CLASSIC.id)

    /** Carriers whose data rides UDP (WireGuard, QUIC / HTTP/3, WebRTC): demoted when UDP is disrupted. */
    val UDP_CARRIERS: Set<String> = UDP_ONLY + setOf(ConfigFreeMethod.AETHER_WARP.id, ConfigFreeMethod.AETHER_GOOL.id,
        ConfigFreeMethod.AETHER_MIM.id, ConfigFreeMethod.TOR_SNOWFLAKE.id)

    /** Ids that go last on this network (kept, in their order). Pure. */
    fun demoted(id: String, s: Signals): Boolean = (s.udpDisrupted && id in UDP_CARRIERS) || when (id) {
        ConfigFreeMethod.AETHER_WG.id, ConfigFreeMethod.AETHER_GOOL.id, ConfigFreeMethod.AETHER_GOOL_CLASSIC.id,
        ConfigFreeMethod.AETHER_MIM.id, ConfigFreeMethod.AETHER_TOR.id -> s.cloudflareFiltered
        ConfigFreeMethod.AETHER_H3.id -> s.udpFiltered
        ConfigFreeMethod.PSIPHON.id -> s.irancell
        else -> false
    }

    fun demote(ids: List<String>, s: Signals): List<String> = ids.filterNot { demoted(it, s) } + ids.filter { demoted(it, s) }

    /** Iranian in-proxy conduits are allowed only on whitelist / near-shutdown networks (Build 181 3.3). Pure. */
    fun allowIranianConduits(tier: Tier): Boolean = tier == Tier.WHITELIST || tier == Tier.NEAR_SHUTDOWN

    /** The status line for a near-shutdown network after a round failed. Pure. */
    fun nearShutdownStatus(retryMs: Long = NEAR_SHUTDOWN_RETRY_MS): String =
        "This network answers almost nothing (international and domestic checks failed). " +
            "Smart Connect keeps trying Snowflake and Psiphon conduits slowly, about every ${retryMs / 60_000} min."
}
