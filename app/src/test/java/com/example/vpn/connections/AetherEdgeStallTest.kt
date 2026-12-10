package com.example.vpn.connections

import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.AetherEdgeStall
import com.example.vpn.sidecar.AetherSidecar
import com.example.vpn.sidecar.RunningEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Iran VPS test 2026-12-10: "tunnel validated", then "no PING response from edge … connection is stalled" = the name failed. */
class AetherEdgeStallTest {
    private val validated = "[Thu 2026-12-10 8:56 AM PST INFO  aether::masque_h2] [h2] tunnel validated (end-to-end data confirmed); exposing socks5"
    private val noPing = "[Thu 2026-12-10 8:56 AM PST WARN  aether::masque_h2] [h2] no PING response from edge within 20s; connection is stalled"
    private val keepalive = "[Thu 2026-12-10 8:56 AM PST WARN  aether] [-] MASQUE tunnel ended: other: tunnel exited: masque: h2 keepalive timeout; reconnecting"

    private class Fake(override val edgeStalled: Boolean) : RunningEngine {
        override val isAlive = true
        override fun awaitReady(timeoutMs: Long) = true
        override fun stop() {}
    }

    @Test fun matchesAethersOwnLines() {
        assertTrue(AetherEdgeStall.validated(validated))
        assertFalse(AetherEdgeStall.stalled(validated))
        assertTrue(AetherEdgeStall.stalled(noPing))
        assertTrue(AetherEdgeStall.stalled(keepalive))
        assertFalse(AetherEdgeStall.validated(noPing))
        assertFalse(AetherEdgeStall.stalled("[h2] best gateway 162.159.198.1:443 rtt=961ms"))
    }

    @Test fun aStalledEdgeEndsTheCheckAtOnce() {
        val started = System.currentTimeMillis()
        val r = ConnectionEngineRunner.boundedCheck(30_000L, giveUp = { AetherEdgeStall.REASON }) {
            Thread.sleep(20_000); AccessProbe.Result(traffic = true)
        }
        assertFalse(r.traffic)
        assertEquals(AetherEdgeStall.REASON, r.failure)
        assertTrue(System.currentTimeMillis() - started < 5_000)
        // No budget, but a give-up check: still bounded by it.
        val unbounded = ConnectionEngineRunner.boundedCheck(null, giveUp = { "stalled" }) { Thread.sleep(20_000); AccessProbe.Result(traffic = true) }
        assertEquals("stalled", unbounded.failure)
        // Not stalled: the check's own answer and the window stay as before.
        assertTrue(ConnectionEngineRunner.boundedCheck(2_000L, giveUp = { null }) { AccessProbe.Result(traffic = true) }.traffic)
        val slow = ConnectionEngineRunner.boundedCheck(300L, giveUp = { null }) { Thread.sleep(5_000); AccessProbe.Result(traffic = true) }
        assertTrue(slow.failure!!.startsWith("HTTPS check did not finish"))
    }

    @Test fun theStallIsTheFailureAndBlamesTheName() {
        assertEquals(AetherEdgeStall.REASON, ConnectionEngineRunner.edgeStall(Fake(true)))
        assertNull(ConnectionEngineRunner.edgeStall(Fake(false)))
        val failed = AccessProbe.Result(failure = "HTTPS timeout")
        assertEquals(AetherEdgeStall.REASON, ConnectionEngineRunner.withEdgeStall(failed, Fake(true)).failure)
        assertEquals("HTTPS timeout", ConnectionEngineRunner.withEdgeStall(failed, Fake(false)).failure)
        val ok = AccessProbe.Result(traffic = true)
        assertEquals(ok, ConnectionEngineRunner.withEdgeStall(ok, Fake(true)))
        // A remembered gateway is blamed only when the edge stalled; WARP through Lantern never blames the name.
        val clean = ConnectionEngineRunner.CLEAN_METHODS.first()
        assertFalse(ConnectionEngineRunner.blameSniOnFailure(clean))
        assertTrue(ConnectionEngineRunner.blameSniOnFailure(clean, edgeStalled = true))
        assertFalse(ConnectionEngineRunner.blameSniOnFailure(ConnectionEngineRunner.H2_LANTERN, edgeStalled = true))
    }

    @Test fun queuedAttemptsMoveToTheNextName() {
        val h2 = ConnectionEngineRunner.withMasqueSni(AetherSidecar.profile(transport = "h2"), "hcaptcha.com")
        val other = ConnectionEngineRunner.withMasqueSni(AetherSidecar.profile(transport = "h3"), "webiran.ir")
        val wg = AetherSidecar.profile(transport = "wireguard")
        val out = ConnectionEngineRunner.renameMasqueSni(listOf(h2, other, wg), "hcaptcha.com", "chatgpt.com")
        assertEquals("chatgpt.com", ProfileExtras.read(out[0]).optString(AetherSidecar.MASQUE_SNI))
        assertEquals("webiran.ir", ProfileExtras.read(out[1]).optString(AetherSidecar.MASQUE_SNI))
        assertEquals(wg, out[2])
    }
}
