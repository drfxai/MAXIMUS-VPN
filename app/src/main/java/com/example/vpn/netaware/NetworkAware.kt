package com.example.vpn.netaware

import com.example.data.model.VlessProfile

/**
 * The network-aware connection engine (issue #463): the decisions the connect path, the failover watchdog and upkeep
 * take from the per-network profile. It extends the existing pieces rather than replacing them:
 *
 * - [NetworkProfileBook] lives in [com.example.vpn.smart.NetworkMemory] (cleared with it in Settings);
 * - the first wave reuses the service's parallel real-request probe (RealDelayProbe batches) and its DNS resolution;
 * - the backup plan stays [com.example.vpn.connectivity.SmartFailoverPolicy.plan], fed without doomed UDP paths;
 * - the watchdog stays [com.example.vpn.smart.FailoverManager] with the faster [com.example.vpn.smart.WatchPolicy].
 *
 * The pure parts ([firstWave], [withoutUdpWhereFiltered], [decision]) are unit-tested; [key] and [label] read Android.
 */
object NetworkAware {
    /** The profile key of the network the phone uses outside the VPN: carrier code, or the salted Wi-Fi fingerprint. */
    fun key(context: android.content.Context): String =
        runCatching { com.example.vpn.smart.NetworkIdentity.current(context) }
            .getOrElse { runCatching { com.example.vpn.smart.NetworkKey.current(context) }.getOrDefault("other") }

    /** "Irancell", "Wi-Fi", "Mobile data": what the UI reason names the network by (never an SSID). */
    fun label(networkKey: String): String = com.example.vpn.smart.NetworkNames.short(networkKey) ?: "This network"

    /** The book in the app's [com.example.vpn.smart.NetworkMemory], or null in a context without the app (JVM tests). */
    fun book(): NetworkProfileBook? = runCatching { com.example.RayApplication.instance.networkMemory.profiles }.getOrNull()

    fun addresses(): ResolvedAddressBook? = runCatching { com.example.RayApplication.instance.networkMemory.addresses }.getOrNull()

    /** True when UDP is filtered on [network] by the stored profile. */
    fun udpFiltered(network: String, now: Long = System.currentTimeMillis()): Boolean =
        book()?.profile(network)?.udpFiltered(now) == true

    data class Wave(
        /** Candidates to race now, best first (the last good path first when it is among them). */
        val racers: List<VlessProfile>,
        val ranking: PathScorer.Ranking<VlessProfile>
    )

    /**
     * The first wave on [profile]: [saved] configs (already filtered for visibility by the caller: VIP / free / group
     * rules are untouched) without [exclude], scored, UDP ones left out on a UDP-filtered network, the top [width].
     * Only TCP and DNS-tunnel configs whose family can be raced by the probe are kept. Pure apart from the family lookup.
     */
    fun firstWave(saved: List<VlessProfile>, profile: NetworkProfileBook.Profile, now: Long, exclude: Set<String> = emptySet(),
                  width: Int = ConnectBudget.RACE_WIDTH, family: (VlessProfile) -> PathFamily.Family = PathFamily::of,
                  label: (VlessProfile) -> String = { com.example.core.SecretRedactor.redact(it.name) },
                  /** Autopilot v2: score points per config ([com.example.vpn.autopilot.AutopilotScore]); 0 = off. */
                  bonus: (VlessProfile) -> Double = { 0.0 }): Wave {
        val candidates = saved.filter { it.id !in exclude }
            .map { PathScorer.Candidate(it, it.effectiveFingerprint, family(it), label(it)) }
            .filter { it.family != PathFamily.Family.DNS_TUNNEL }
        val ranking = PathScorer.rank(candidates, profile, now) { bonus(it.item) }
        return Wave(ranking.top(ConnectBudget.width(ranking.eligible.size, width)).map { it.item }, ranking)
    }

    /**
     * [candidates] without UDP configs when [network]'s profile says UDP is filtered (automatic picks and backup plans
     * only); the second list holds what was left out. Never empties the pool for a manual pick: callers use it only for
     * automatic decisions.
     */
    fun withoutUdpWhereFiltered(candidates: List<VlessProfile>, udpFiltered: Boolean,
                                family: (VlessProfile) -> PathFamily.Family = PathFamily::of): Pair<List<VlessProfile>, List<VlessProfile>> {
        if (!udpFiltered) return candidates to emptyList()
        val (udp, rest) = candidates.partition { family(it) == PathFamily.Family.UDP }
        return rest to udp
    }

    /** The reason shown on Home and in the report for an automatic pick of [chosen] on [profile]. */
    fun decision(networkLabel: String, profile: NetworkProfileBook.Profile, now: Long, chosen: VlessProfile?,
                 skipped: List<PathScorer.Scored<VlessProfile>>, why: DecisionReason.Why,
                 dnsStep: ResolveLadder.Step? = null,
                 name: (VlessProfile) -> String = { com.example.core.SecretRedactor.redact(it.name) }): DecisionReason =
        DecisionReason(
            network = networkLabel,
            udpFiltered = profile.udpFiltered(now),
            heavy = profile.heavyNow(now),
            skipped = skipped.mapNotNull { s -> s.skip?.let { DecisionReason.Skipped(name(s.candidate.item), it) } },
            chosen = chosen?.let(name),
            why = why,
            dnsStep = dnsStep
        )
}
