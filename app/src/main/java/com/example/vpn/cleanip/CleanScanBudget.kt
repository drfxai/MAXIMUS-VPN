package com.example.vpn.cleanip

/**
 * How much the background clean-IP scan (upkeep CLEAN_IP_SCAN) may do on this run. The user's own scan (the Clean IP
 * screen, or upkeep started by hand) always gets [FULL]. Automatic runs:
 *
 * - beside a connected tunnel the app is left out of: [BESIDE_TUNNEL], a handshake sample for one config and no
 *   downloads or real requests, so the scan never competes with the traffic the VPN carries;
 * - on a metered network: [METERED], a smaller sample, no speed downloads, two real requests per config;
 * - on a low battery (under [LOW_BATTERY] % and not charging): nothing;
 * - otherwise [FULL]: the handshake scan, a small download from the best two, and a real request through the config at
 *   the best four, which then lead the cache.
 *
 * Scanner v2: [FULL] and [METERED] also narrow around the best edges' /24s and send one small HTTP request through the
 * best few (data flow + colo); beside the tunnel neither runs.
 *
 * Pure.
 */
object CleanScanBudget {
    data class Budget(
        val label: String,
        /** Fronted configs scanned (one per CDN and TLS name). */
        val configs: Int,
        /** Fresh addresses sampled per scan. */
        val samples: Int,
        /** Edges that get a small speed download. */
        val speedTop: Int,
        /** Edges that get a real request through the config with the address swapped. */
        val verifyTop: Int,
        /** The idle Smart IP / SNI / ECH refresh may run. */
        val smartScan: Boolean,
        /** Scanner v2: extra addresses drawn around the best edges' /24s (adaptive narrowing). */
        val narrow: Int = 0,
        /** Scanner v2: best edges that get one HTTP request for data flow and colo ([EdgeTrace]). */
        val traceTop: Int = 0
    )

    const val LOW_BATTERY = 20

    val FULL = Budget("full", configs = 3, samples = 48, speedTop = 2, verifyTop = 4, smartScan = true, narrow = 12, traceTop = 4)
    val METERED = Budget("metered: lighter", configs = 2, samples = 24, speedTop = 0, verifyTop = 2, smartScan = false, narrow = 6, traceTop = 2)
    val BESIDE_TUNNEL = Budget("beside the tunnel: light", configs = 1, samples = 16, speedTop = 0, verifyTop = 0, smartScan = false)

    /** The budget, or null when this run should not scan at all (low battery). */
    fun of(manual: Boolean, besideTunnel: Boolean, metered: Boolean, batteryPercent: Int?, charging: Boolean?): Budget? = when {
        manual -> FULL
        charging != true && batteryPercent != null && batteryPercent < LOW_BATTERY -> null
        besideTunnel -> BESIDE_TUNNEL
        metered -> METERED
        else -> FULL
    }

    /**
     * The scanned [ips] (best first) reordered by the real requests: those that carried one first, fastest first, then
     * the ones not verified in their order; those whose real request failed are dropped. Pure.
     */
    fun verifiedFirst(ips: List<String>, verified: Map<String, Long?>): List<String> {
        val passed = ips.filter { verified[it] != null }.sortedBy { verified[it] }
        val untested = ips.filter { it !in verified }
        return passed + untested
    }
}
