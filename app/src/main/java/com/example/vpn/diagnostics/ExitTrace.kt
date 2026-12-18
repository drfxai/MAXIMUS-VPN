package com.example.vpn.diagnostics

/**
 * When the tunnel checks read the exit (Cloudflare's trace through the engine), and what the Home card then shows.
 *
 * Build 177 (Lantern / Radiance, manual pick): the card said "Netherlands" for the whole session while every trace
 * made through the tunnel, by the app's Smart Connect runs and by the phone, said ip=198.51.100.23 loc=DE. The exit was
 * read once, right at connect (an engine like Radiance can still be settling on its proxy then), and the next read was
 * ten checks later. The country and the address could also come from two different reads.
 *
 *  - The exit is read until one read succeeds (at most [FIRST_TRIES] misses in a row), then again on the [EARLY_RECHECKS]
 *    healthy checks right after connect, then every [EVERY] checks.
 *  - The card's country and address always come from the same trace ([next]); a read without a country clears it
 *    rather than leaving an older read's country next to a new address.
 *
 * Pure, so the rule is unit-tested.
 */
object ExitTrace {
    const val FIRST_TRIES = 3
    val EARLY_RECHECKS = setOf(2, 5)
    const val EVERY = 10

    /** Whether this check reads the exit: [knownIp] null until one read succeeded, [okStreak] healthy checks so far. */
    fun due(knownIp: String?, misses: Int, okStreak: Int): Boolean =
        (knownIp == null && misses < FIRST_TRIES) || okStreak in EARLY_RECHECKS || okStreak % EVERY == EVERY - 1

    /** The (country, ip) the card shows after a check: from [fresh] when a trace was read, else the previous pair. */
    fun next(previousCountry: String?, previousIp: String?, fresh: LiveTunnelProbe.Exit?): Pair<String?, String?> =
        if (fresh == null || (fresh.country == null && fresh.ip == null)) previousCountry to previousIp
        else fresh.country to fresh.ip

    /** A log line when a later read found another exit than the one shown; null otherwise. */
    fun changed(previousCountry: String?, previousIp: String?, fresh: LiveTunnelProbe.Exit?): String? {
        if (fresh?.country == null || previousCountry == null || fresh.country == previousCountry) return null
        return "Exit changed: $previousCountry → ${fresh.country} (the engine moved to another exit); the card shows the latest trace."
    }

    /** The two trace pages the reads alternate between (both Cloudflare, same `loc=`/`ip=` format). */
    val TARGETS = listOf(
        com.example.vpn.verify.TrafficCheck.Target("www.cloudflare.com", 443, "/cdn-cgi/trace", cloudflare = true),
        com.example.vpn.verify.TrafficCheck.Target("cloudflare.com", 443, "/cdn-cgi/trace", cloudflare = true)
    )

    /** The trace page of read number [read] (0-based). Pure. */
    fun target(read: Int): com.example.vpn.verify.TrafficCheck.Target = TARGETS[Math.floorMod(read, TARGETS.size)]

    /** At most this many distinct exit countries are kept per attempt. */
    const val MAX_SEEN = 3

    /** [seen] after a read that found [country] (distinct, newest kept, at most [MAX_SEEN]). Pure. */
    fun seen(seen: List<String>, country: String?): List<String> {
        val c = country?.trim()?.uppercase(java.util.Locale.US)?.takeIf { it.length == 2 } ?: return seen
        return (seen.filter { it != c } + c).takeLast(MAX_SEEN)
    }

    /** How long after connect a missing exit still reads as "checking" rather than unknown. */
    const val PENDING_MS = 60_000L

    /** Whether the exit is still being read: connected less than [PENDING_MS] ago. Pure. */
    fun pending(connectedAt: Long?, now: Long): Boolean = connectedAt != null && now - connectedAt in 0 until PENDING_MS
}
