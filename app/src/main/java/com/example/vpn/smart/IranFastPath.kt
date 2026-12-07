package com.example.vpn.smart

import com.example.vpn.connectivity.NetworkFirewalls
import com.example.vpn.lab.NetworkState

/**
 * 2026-12-07 test on a real Iranian link (emulator behind an Iranian VPS): the first Smart Connect spent more than
 * 270 s on the saved servers (stages B-D, "Stage C of G, 0 tested", then "none of 5 servers carried traffic") and never
 * reached Lantern, while Lantern alone connected in 25 s and Psiphon over Lantern in 24 s. A later Smart Connect on the
 * same link went straight to Lantern (verified there by then) and connected in 13 s.
 *
 * So on a link that looks like Iran's filter, Smart Connect races Lantern first, for a short window, before the saved
 * servers; on any other link nothing changes. A link counts when a measured or known fact says so: an Iranian mobile
 * operator, Cloudflare measured blocked (cf=0), the environment report heavy, or a fresh network reading with a filtered
 * TLS path / SNI interference / near-shutdown. Pure.
 */
object IranFastPath {
    /** How long the Lantern-first race may take before the normal search goes on (Lantern needed 13-25 s in the test). */
    const val LANTERN_FIRST_MS = 40_000L

    /**
     * Stage C (the selected server's disguises and other kinds) gets at most this long. In the test it showed "0 tested"
     * for minutes: its counter only moves when a whole probe batch returns, and the batches wait on the test core.
     */
    const val STAGE_C_CAP_MS = 75_000L

    /**
     * How long Smart Connect waits for Lantern's download (an in-app download since the smaller APK) before it goes
     * on without it; the download keeps running, so later stages can still use it.
     */
    const val LANTERN_FETCH_MS = 60_000L

    /** Readings that mean international TLS is filtered or nearly shut down here. */
    private val FILTERED = setOf(
        NetworkState.TLS_PATH_FAILURE, NetworkState.SNI_INTERFERENCE_SUSPECTED, NetworkState.SEVERE_FILTERING,
        NetworkState.DOMESTIC_ONLY, NetworkState.NIN_WITH_DNS_EGRESS, NetworkState.CDN_PATH_DEGRADED,
        NetworkState.NO_VERIFIED_EGRESS
    )

    /** The link looks like Iran's filter (see the class comment). Pure. */
    fun filteredLikeIran(
        firewall: NetworkFirewalls.Firewall,
        cloudflareBlocked: Boolean,
        level: NetworkEnvironment.Level?,
        states: Set<NetworkState>
    ): Boolean = firewall != NetworkFirewalls.Firewall.OTHER || cloudflareBlocked ||
        level == NetworkEnvironment.Level.HEAVY || level == NetworkEnvironment.Level.NO_VERIFIED_EGRESS ||
        states.any { it in FILTERED }

    /**
     * Smart Connect races Lantern before the saved servers: an automatic search the user started (or failover) that may
     * move to another path, Lantern is on this phone, and the link looks like Iran's filter. Pure.
     */
    fun lanternFirst(
        smartSearch: Boolean,
        lockExit: Boolean,
        force: Boolean,
        lanternInstalled: Boolean,
        firewall: NetworkFirewalls.Firewall,
        cloudflareBlocked: Boolean,
        level: NetworkEnvironment.Level?,
        states: Set<NetworkState>
    ): Boolean = smartSearch && !lockExit && !force && lanternInstalled &&
        filteredLikeIran(firewall, cloudflareBlocked, level, states)

    /**
     * 2026-12-07: the first Smart Connect failed because Lantern was not downloaded yet; the retry after the download
     * connected through Lantern in ~22 s. On a link that looks like Iran's filter, a Smart search downloads Lantern
     * first when this phone does not have it and can get it. Pure.
     */
    fun fetchLantern(
        smartSearch: Boolean,
        lockExit: Boolean,
        force: Boolean,
        lanternInstalled: Boolean,
        lanternDownloadable: Boolean,
        iranLike: Boolean
    ): Boolean = smartSearch && !lockExit && !force && !lanternInstalled && lanternDownloadable && iranLike
}
