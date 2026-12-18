package com.drfxai.maximus.desktop.helper

import com.drfxai.maximus.core.engine.EngineId

/**
 * "Connected via" on Windows (the Android ConnectedVia): which variant of a connection reached verified, and the exit
 * country it claims. Windows personal configs run as saved; the variants are the Psiphon ladder's rungs (region, TCP
 * only, CDN-fronted meek) and engine chains. Pure.
 */
object ConnectedViaText {
    const val AS_SAVED = "As saved"

    /** "Psiphon region any (CDN-fronted meek), connected in DE". */
    fun psiphonRung(stepLabel: String, connectedRegion: String?): String =
        "Psiphon region $stepLabel" + (connectedRegion?.takeIf { it.isNotBlank() }?.let { ", connected in $it" } ?: "")

    /** A Psiphon-family start's variant, as a chain over Lantern when it dialed through the Lantern hop. */
    fun psiphon(variant: String?, overLantern: Boolean): String? = when {
        overLantern -> chain(listOf("Lantern", "Psiphon"), variant)
        else -> variant
    }

    /** "Chain: Lantern › Psiphon · Psiphon region any". */
    fun chain(hops: List<String>, detail: String? = null): String =
        "Chain: " + hops.joinToString(" › ") + (detail?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")

    /**
     * The exit country [engine] claims: the personal config's name for connections that exit through it, the Psiphon
     * region chosen in settings for connections that exit through Psiphon; Lantern claims none.
     */
    fun claimedCountry(engine: EngineId, nodeName: String?, psiphonRegion: String?): String? = when (engine) {
        EngineId.NODE, EngineId.CHAIN_PSIPHON_NODE, EngineId.CHAIN_LANTERN_NODE ->
            com.example.vpn.verify.ExitTruth.claimedCountry(nodeName)
        EngineId.PSIPHON, EngineId.PSIPHON_OVER_LANTERN, EngineId.SHIROKHORSHID, EngineId.SHIROKHORSHID_OVER_LANTERN,
        EngineId.CHAIN_NODE_PSIPHON -> com.example.vpn.verify.ExitTruth.normalize(psiphonRegion)
        // Lantern, Tor and WARP (usque or Aether) choose their own exit; none is claimed.
        EngineId.LANTERN, EngineId.TOR, EngineId.MASQUE, EngineId.AETHER -> null
    }
}
