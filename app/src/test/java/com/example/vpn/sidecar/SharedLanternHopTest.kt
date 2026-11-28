package com.example.vpn.sidecar

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Build 183 (Build 182 device test): Serverless + Lantern started a new Lantern hop per carrier and died at 45 s. */
class SharedLanternHopTest {
    private class Fake : RunningEngine {
        var alive = true
        override val isAlive get() = alive
        override fun awaitReady(timeoutMs: Long) = true
        override fun stop() { alive = false }
    }

    @After fun tearDown() = SharedLanternHop.stopAll()

    @Test fun carriersShareOneHop() {
        var starts = 0
        val make = { starts++; BuiltinExitNode.Started(Fake(), "socks5://a:b@127.0.0.1:4000") }
        val first = SharedLanternHop.acquire(make)
        SharedLanternHop.release(first, lingerMs = 60_000)
        val second = SharedLanternHop.acquire(make)
        assertSame(first, second)
        assertEquals(1, starts)
        assertTrue(first.running.isAlive)
        SharedLanternHop.release(second, lingerMs = 0)
        assertFalse(first.running.isAlive)
    }

    @Test fun aDeadHopIsReplaced() {
        val first = SharedLanternHop.acquire { BuiltinExitNode.Started(Fake(), "u") }
        first.running.stop()
        val second = SharedLanternHop.acquire { BuiltinExitNode.Started(Fake(), "u") }
        assertTrue(first !== second)
    }

    @Test fun theMaskedTryWaitsLessWhenLanternIsBehindIt() {
        val root = JSONObject().put("outbounds", JSONArray()
            .put(JSONObject().put("tag", "tcp-fragment-tls-try").put("protocol", "direct").put("streamSettings",
                JSONObject().put("sockopt", JSONObject().put("fallback", JSONObject()
                    .put("noResponseFallbackDialerProxy", "tcp-fragment-tls").put("waitMs", 2000)))))
            .put(JSONObject().put("tag", "tcp-fragment-tls").put("protocol", "direct")))
        ServerlessSidecar.withLanternFallback(root, 4000, "a", "b")
        val o = root.getJSONArray("outbounds")
        val tryFb = o.getJSONObject(0).getJSONObject("streamSettings").getJSONObject("sockopt").getJSONObject("fallback")
        assertEquals(ServerlessSidecar.LANTERN_TRY_WAIT_MS, tryFb.getInt("waitMs"))
        val maskFb = o.getJSONObject(1).getJSONObject("streamSettings").getJSONObject("sockopt").getJSONObject("fallback")
        assertEquals(ServerlessSidecar.LANTERN_TAG, maskFb.getString("noResponseFallbackDialerProxy"))
        assertTrue(ServerlessSidecar.LANTERN_TRY_WAIT_MS + ServerlessSidecar.NO_RESPONSE_WAIT_MS <= 4_000)
    }
}
