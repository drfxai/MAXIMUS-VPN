package com.example.vpn.connections

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 183 (Build 182 device test): Smart Connect ran Aether for 15 s before measuring the network. */
class SmartMeasuresFirstTest {
    private fun m(known: Boolean = false, fresh: Boolean = false, smart: Boolean = true, aether: Boolean = true,
                  lock: Boolean = false, force: Boolean = false, verified: Boolean = false) =
        CloudflareFilterMemory.measureFirst(known, fresh, smart, aether, lock, force, verified)

    @Test fun smartMeasuresBeforeAnUnknownAetherLead() = assertTrue(m())
    @Test fun aManualPickNeverMeasures() = assertFalse(m(smart = false))
    @Test fun aKnownOrFreshNetworkIsNotMeasuredAgain() { assertFalse(m(known = true)); assertFalse(m(fresh = true)) }
    @Test fun lockedForcedOrProvenStartsSkip() { assertFalse(m(lock = true)); assertFalse(m(force = true)); assertFalse(m(verified = true)) }
    @Test fun onlyAetherLeads() = assertFalse(m(aether = false))
}
