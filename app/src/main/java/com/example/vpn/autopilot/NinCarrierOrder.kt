package com.example.vpn.autopilot

import com.example.vpn.tunnels.CarrierType

/**
 * Build 229: NIN-aware carrier order for the Smart race. When the connect-time check finds the international link cut
 * (the National Information Network: [NetworkConditions.whitelist], only domestic references answer), the carriers
 * that enter through something domestic go first, in this order: the user's own Iran relay with the exit dialling in
 * (reverse), the relay's forward tunnel, XDRIVE (Google Drive storage; only while XDRIVE direct mode is on), then DNS
 * tunnels. Everything else keeps its order behind them (never dropped: a whitelist can open up between checks).
 *
 * On any network, [CarrierRanker] first moves paths quarantined on this network to the back (ladder 3 → 6 → 15 →
 * 30 min) and lossy ones (loss EWMA above [CarrierRanker.LOSSY]) behind clean ones; the race's own ranking (kind
 * spreading, speeds, LAB results) decides the rest. The existing fragment policy is untouched: REALITY is never given a tlshello split here or
 * anywhere (BpbFix / IranHelloSplit apply only to TLS / CDN configs). Pure apart from the ranker's book.
 */
object NinCarrierOrder {
    /** Lower goes first under NIN; carriers not listed keep their place after these. */
    private val NIN_RANK = mapOf(CarrierType.REVERSE to 0, CarrierType.RELAY to 1, CarrierType.XDRIVE to 2,
        CarrierType.SOAR to 3, CarrierType.DNS to 3)

    /** True when [conditions] say the international link is cut (NIN). Null or stale conditions: false. */
    fun ninActive(conditions: NetworkConditions?): Boolean = conditions?.whitelist == true

    /**
     * [items] ordered for [network]: NIN carriers first when [conditions] say NIN, then [ranker]'s quarantine and score
     * buckets. [carrierOf] names each item's carrier; [xdriveDirect] allows XDRIVE forward under NIN (experimental).
     */
    fun <T> apply(
        items: List<T>,
        network: String,
        conditions: NetworkConditions?,
        carrierOf: (T) -> CarrierType,
        key: (T) -> String,
        xdriveDirect: Boolean,
        ranker: CarrierRanker? = CarrierRanker.shared
    ): List<T> {
        // The race keeps its own ranking (kind spreading, speeds, LAB): the ranker only rests quarantined and lossy paths.
        val ranked = ranker?.order(network, items, key, scoreOrder = false) ?: items
        if (!ninActive(conditions)) return ranked
        return ninFirst(ranked, carrierOf, xdriveDirect)
    }

    /** The NIN part alone: domestic carriers first in [NIN_RANK] order, stable otherwise. */
    fun <T> ninFirst(items: List<T>, carrierOf: (T) -> CarrierType, xdriveDirect: Boolean): List<T> =
        items.withIndex().sortedWith(compareBy<IndexedValue<T>> {
            val c = carrierOf(it.value)
            if (c == CarrierType.XDRIVE && !xdriveDirect) Int.MAX_VALUE else NIN_RANK[c] ?: Int.MAX_VALUE
        }.thenBy { it.index }).map { it.value }
}
