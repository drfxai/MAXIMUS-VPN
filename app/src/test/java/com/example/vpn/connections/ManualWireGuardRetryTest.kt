package com.example.vpn.connections

import com.example.vpn.connections.ConnectionEngineRunner.ManualWireGuardRetry
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherSettings
import com.example.vpn.sidecar.AetherSidecar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManualWireGuardRetryTest {
    private fun next(carrier: String = "wireguard", mtu: String = "", noize: String = "auto", mtuQueued: Boolean = false,
                     noizeQueued: Boolean = false, reverse: Boolean = false, engine: String = AetherSidecar.ID) =
        ConnectionEngineRunner.manualWireGuardRetry(engine, carrier, mtu, noize, mtuQueued, noizeQueued, reverse)

    @Test fun reducedMtuFirstThenJunkPacketObfuscation() {
        assertEquals(ManualWireGuardRetry.MTU, next())
        assertEquals(ManualWireGuardRetry.NOIZE, next(mtuQueued = true))
        assertNull("each retry once", next(mtuQueued = true, noizeQueued = true))
    }

    @Test fun aUserSetMtuStillGetsTheObfuscatedRetry() = assertEquals(ManualWireGuardRetry.NOIZE, next(mtu = "1280"))

    @Test fun neverForTheUsersOwnObfuscationAnotherCarrierOrAReverseRelay() {
        assertNull(next(mtuQueued = true, noize = "light"))
        assertNull(next(mtuQueued = true, noize = "gfw"))
        for (carrier in listOf("h2", "h3", "gool", "wiw", "mim")) assertNull(carrier, next(carrier = carrier))
        assertNull(next(reverse = true))
        assertNull(next(engine = "serverless"))
    }

    @Test fun theObfuscatedRetryStaysWireGuardKeepsTheReducedMtuAndRescans() {
        val mtuRetry = ConnectionEngineRunner.reducedMtuWireGuard(AetherSidecar.profile("wireguard", "ipv4"))
        val retry = ConnectionEngineRunner.manualObfuscatedWireGuard(mtuRetry)
        val extras = ProfileExtras.read(retry)
        assertEquals("wireguard", extras.optString("carrier"))
        assertEquals(ConnectionEngineRunner.WIREGUARD_NOIZE_PROFILE, extras.optString("noize"))
        assertEquals(AetherSettings.MTU_RETRY.toString(), extras.optString("mtu"))
        assertTrue(extras.optBoolean("rescan"))
        assertTrue(extras.optBoolean("noizeFollowUp"))
        assertFalse(extras.has("mtuFollowUp"))
        assertNull(AetherSidecar.problem(retry))
    }
}
