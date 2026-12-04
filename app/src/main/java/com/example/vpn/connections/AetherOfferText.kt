package com.example.vpn.connections

/**
 * The failure text after the user's own Aether pick names the same connection the one-tap button offers.
 *
 * 2026-12-03 test (Build 188): after Aether-family picks failed, the text said "for WARP pick Aether over Lantern …"
 * while the button under it offered "Psiphon over Lantern (46 KB/s)" (the path verified on this network). The hint now
 * leads with the offered connection; Aether over Lantern stays named as the WARP option only when it is not the offer.
 * Pure.
 */
object AetherOfferText {
    fun offerHint(offered: String): String =
        "Cloudflare TLS is filtered on this network: tap \u201CConnect with $offered\u201D below" +
            (if (offered.contains("Aether over Lantern", ignoreCase = true)) "" else "; for WARP you can also pick Aether over Lantern")

    /**
     * [message] with [ConnectionEngineRunner.CLOUDFLARE_FILTERED_HINT] replaced by [offerHint] for [offered]; unchanged
     * when nothing is offered or the hint is not in it.
     */
    fun matchOffer(message: String?, offered: String?): String? {
        if (message == null || offered.isNullOrBlank()) return message
        val hint = ConnectionEngineRunner.CLOUDFLARE_FILTERED_HINT
        return if (hint in message) message.replace(hint, offerHint(offered)) else message
    }
}
