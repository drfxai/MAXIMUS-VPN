package com.example.vpn.connections

import com.example.vpn.connections.LanternChainOffer.Chain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanternChainOfferTest {
    private fun offer(
        exact: Boolean = true, psiphon: Boolean = false, sok: Boolean = false, pairing: Boolean = false,
        other: Boolean = false, available: Set<Chain> = Chain.entries.toSet(), tried: Set<Chain> = emptySet(),
    ) = LanternChainOffer.offer(exact, psiphon, sok, pairing, other, { it in available }, { it in tried })

    @Test fun failedDirectPsiphonPickOffersPsiphonOverLantern() =
        assertEquals(Chain.PSIPHON_OVER_LANTERN, offer(psiphon = true))

    @Test fun failedShirokhorshidPickOffersShirokhorshidOverLantern() =
        assertEquals(Chain.SHIROKHORSHID_OVER_LANTERN, offer(sok = true))

    @Test fun nothingIsOfferedOutsideAnExactPick() {
        assertNull("Smart Connect / power button fallback runs its own ladder", offer(exact = false, psiphon = true))
        assertNull(offer(exact = false, sok = true))
    }

    @Test fun aVerifiedPathOfferWins() = assertNull(offer(psiphon = true, other = true))

    @Test fun personalPairingIsNeverOfferedOverLantern() = assertNull(offer(sok = true, pairing = true))

    @Test fun unavailableOrAlreadyTriedChainsAreNotOffered() {
        assertNull(offer(psiphon = true, available = setOf(Chain.SHIROKHORSHID_OVER_LANTERN)))
        assertNull(offer(sok = true, tried = setOf(Chain.SHIROKHORSHID_OVER_LANTERN)))
    }

    @Test fun otherEnginesGetNoLanternChainOffer() = assertNull(offer())
}
