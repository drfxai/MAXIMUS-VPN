package com.example.vpn.connections

/**
 * The one-tap "Connect with … over Lantern" offer after the user's own direct Psiphon or Shir o Khorshid pick failed.
 *
 * 2026-12-03 one-by-one test on a filtered mobile network: direct Psiphon and Shir o Khorshid failed every time while
 * Psiphon over Lantern and Shir o Khorshid over Lantern connected (Windows 2/2 each, Android 1/2 and 1/1). Before this,
 * only a direct Psiphon pick whose *start* failed got the offer: a Psiphon tunnel that came up and then carried no
 * traffic (PROXY_HANDSHAKE_FAILED), and every failed Shir o Khorshid pick, ended with no way forward but the engine list.
 *
 * A manual pick is still exact ([com.example.vpn.ManualEnginePick]): nothing here starts another connection. The chain
 * is only offered, and only runs if the user taps it. Pure.
 */
object LanternChainOffer {
    enum class Chain { PSIPHON_OVER_LANTERN, SHIROKHORSHID_OVER_LANTERN }

    fun offer(
        /** The Connect was the user's own exact pick. */
        exact: Boolean,
        /** The failed pick is public direct Psiphon ([PsiphonChainMemory.isDirect]). */
        directPsiphon: Boolean,
        /** The failed pick is plain Shir o Khorshid (not already a chain). */
        plainShirokhorshid: Boolean,
        /** Shir o Khorshid runs with a personal pairing: in-proxy (WebRTC) only, which cannot ride a SOCKS hop. */
        personalPairing: Boolean = false,
        /** Another one-tap offer (a path verified on this network) already fills the card. */
        otherOffer: Boolean,
        chainAvailable: (Chain) -> Boolean,
        chainTried: (Chain) -> Boolean,
    ): Chain? {
        if (!exact || otherOffer) return null
        val chain = when {
            directPsiphon -> Chain.PSIPHON_OVER_LANTERN
            plainShirokhorshid && !personalPairing -> Chain.SHIROKHORSHID_OVER_LANTERN
            else -> return null
        }
        return chain.takeIf { chainAvailable(it) && !chainTried(it) }
    }
}
