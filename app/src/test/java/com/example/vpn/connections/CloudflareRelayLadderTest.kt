package com.example.vpn.connections

import com.example.data.model.VlessProfile
import com.example.vpn.connectivity.IranHelloSplit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 183 (Build 182 device test): the relay failed TLS to the clean edge the same way on every attempt. */
class CloudflareRelayLadderTest {
    @After fun tearDown() = CloudflareRelayRuntime.resetSteps()

    @Test fun eachFailureMovesToTheNextWay() {
        val net = "cell:43235"
        assertEquals(CloudflareRelayRuntime.Step(443, false), CloudflareRelayRuntime.step(net))
        assertFalse(CloudflareRelayRuntime.advance(net))
        assertEquals(CloudflareRelayRuntime.Step(443, true), CloudflareRelayRuntime.step(net))
        repeat(CloudflareRelayRuntime.STEPS.size - 2) { assertFalse(CloudflareRelayRuntime.advance(net)) }
        assertTrue(CloudflareRelayRuntime.advance(net))
        assertEquals(CloudflareRelayRuntime.STEPS.first(), CloudflareRelayRuntime.step(net))
        assertEquals(CloudflareRelayRuntime.STEPS.first(), CloudflareRelayRuntime.step("wifi:other"))
    }

    @Test fun aStepKeepsVerifiedTlsAndTheRelayName() {
        val p = VlessProfile(name = "Cloudflare relay", address = "104.16.0.1", port = 443, uuid = "00000000-0000-0000-0000-000000000000",
            transport = "ws", security = "tls", sni = "relay.example.workers.dev", host = "relay.example.workers.dev", allowInsecure = false)
        val s = CloudflareRelayRuntime.withStep(p, CloudflareRelayRuntime.Step(2053, true))
        assertEquals(2053, s.port)
        assertEquals(IranHelloSplit.DEEP_MASK, s.finalMask)
        assertEquals(p.sni, s.sni)
        assertFalse(s.allowInsecure)
        // Cloudflare's HTTPS ports only.
        assertTrue(CloudflareRelayRuntime.STEPS.all { it.port in setOf(443, 2053, 2083, 2087, 2096, 8443) })
    }

    @Test fun theFailureLeadsWithTheSmartConnectHint() {
        val m = CloudflareRelayRuntime.failureMessage("TLS_HANDSHAKE_FAILED", 23)
        val first = com.example.ui.home.HomeFailure.short(m)!!
        assertTrue(first.contains("Smart Connect"))
    }
}
