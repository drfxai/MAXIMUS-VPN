package com.example.vpn.netaware

/**
 * The strict rescue order of an automatic connect (issue #463, section 3.7), fastest first:
 *
 * 1. [Tier.SAVED_TCP]: the saved TCP configs, scored for this network and raced in parallel (last good path first);
 * 2. [Tier.CLEAN_IP]: the same configs through the DNS cache or a verified clean IP (correct SNI / Host kept);
 * 3. [Tier.DNS_TUNNEL]: DNSTT and the other DNS tunnels;
 * 4. [Tier.NO_CONFIG]: the no-config methods that need no server of the user's (Serverless, WARP, Aether...);
 * 5. [Tier.HEAVY_RECOVERY]: Psiphon, Tor, Lantern / Radiance and their chains, last, time-boxed
 *    ([ConnectBudget.RESCUE_MS] in all, [ConnectBudget.RESCUE_ENGINE_MS] per engine, see [RescueBox]) and never before
 *    the saved race ran.
 *
 * Smart-only: a manual pick tests only its own engine and fails clearly; it never walks this ladder. Pure.
 */
object RescuePlan {
    enum class Tier(val title: String) {
        SAVED_TCP("saved TCP configs"),
        CLEAN_IP("saved configs via DNS cache / clean IP"),
        DNS_TUNNEL("DNS tunnel"),
        NO_CONFIG("no-config methods"),
        HEAVY_RECOVERY("Psiphon / Tor / Lantern")
    }

    val ORDER: List<Tier> = Tier.entries.toList()

    private val HEAVY_ENGINES = setOf("psiphon", "tor", "radiance", "lantern", "shirokhorshid", "snowflake", "webtunnel")

    /** The tier an engine program id belongs to ("psiphon" → HEAVY_RECOVERY); null for a saved Xray config. */
    fun tierOfEngine(engineId: String?): Tier? {
        val id = engineId?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return when {
            HEAVY_ENGINES.any { id.contains(it) } -> Tier.HEAVY_RECOVERY
            id.contains("dnstt") || id.contains("slipstream") || id.contains("dns") -> Tier.DNS_TUNNEL
            else -> Tier.NO_CONFIG
        }
    }

    /**
     * The first rule [attempted] (tiers in the order they started) breaks, or null when it keeps the order: a tier may
     * only start after every earlier tier that [available] holds has started. In particular HEAVY_RECOVERY never runs
     * before SAVED_TCP when saved configs exist.
     */
    fun violation(attempted: List<Tier>, available: Set<Tier> = Tier.entries.toSet()): String? {
        val seen = mutableSetOf<Tier>()
        for (t in attempted) {
            val skippedEarlier = ORDER.takeWhile { it != t }.filter { it in available && it !in seen }
            if (skippedEarlier.isNotEmpty()) return "${t.title} started before ${skippedEarlier.first().title}"
            seen += t
        }
        return null
    }

    /** [tiers] in rescue order. */
    fun ordered(tiers: Collection<Tier>): List<Tier> = ORDER.filter { it in tiers }
}
