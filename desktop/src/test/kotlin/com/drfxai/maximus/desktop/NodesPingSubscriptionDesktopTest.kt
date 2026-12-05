package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.desktop.ui.S
import com.drfxai.maximus.desktop.ui.nodeTestText
import com.drfxai.maximus.desktop.ui.subscriptionUsageLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

/** Nodes: "Test all" results never wipe an edit, failures carry no latency, and subscription links are checked. */
class NodesPingSubscriptionDesktopTest {
    private val node = Node("n1", "Frankfurt", NodeProtocol.VLESS, "x.example.com", 443, """{"type":"vless","server":"x.example.com"}""")

    @Test fun aResultLandsOnTheConfigAsItIsNow() {
        val renamed = node.copy(name = "Renamed during the test")
        val r = NodeTestResults.apply(renamed, node, ok = true, latencyMs = 420, error = null, now = 5)!!
        assertEquals("Renamed during the test", r.name)
        assertEquals(420L, r.lastLatencyMs)
        assertEquals(true, r.lastTestOk)
    }

    @Test fun aResultForAReplacedOutboundIsDropped() {
        val edited = node.copy(outbound = """{"type":"vless","server":"y.example.com"}""")
        assertNull(NodeTestResults.apply(edited, node, ok = true, latencyMs = 15, error = null, now = 5))
    }

    @Test fun aFailureNeverShowsALatency() {
        val r = NodeTestResults.apply(node.copy(lastLatencyMs = 15, lastTestOk = true), node, ok = false, latencyMs = 15, error = "Read timed out", now = 5)!!
        assertEquals(false, r.lastTestOk)
        assertNull(r.lastLatencyMs)
        assertEquals(S.TEST_TIMEOUT.t("en"), nodeTestText(r, "en"))
        val failed = NodeTestResults.apply(node, node, ok = false, latencyMs = null, error = "EOF", now = 5)!!
        assertEquals(S.TEST_FAILED.t("en"), nodeTestText(failed, "en"))
        // ok without a latency is not a pass
        assertEquals(false, NodeTestResults.apply(node, node, ok = true, latencyMs = null, error = null, now = 5)!!.lastTestOk)
    }

    @Test fun pingAllIsBounded() {
        assertTrue(PING_ALL_THREADS in 2..8)
        assertTrue(PING_ALL_TIMEOUT_S in 5..15)
    }

    @Test fun subscriptionFetchRefusesLocalHostsAndNamesThatResolveThere() {
        fun refused(url: String, addr: String) = runCatching {
            SubscriptionFetcher.check(url) { listOf(InetAddress.getByName(addr)) }
        }.exceptionOrNull() is IOException
        assertTrue(refused("http://127.0.0.1:2096/sub", "127.0.0.1"))
        assertTrue(refused("http://10.1.2.3/sub", "10.1.2.3"))
        assertTrue(refused("https://rebind.example.com/sub", "192.168.1.1"))
        assertTrue(refused("https://meta.example.com/sub", "169.254.169.254"))
        assertTrue(refused("https://v6.example.com/sub", "::1"))
        assertTrue(!refused("https://panel.example.com/sub", "93.184.216.34"))
    }

    @Test fun usageAndExpiryLine() {
        val now = 1_700_000_000_000L
        val sub = Subscription("s", "VIP", "https://p.example.com/s", uploadBytes = 500_000_000L, downloadBytes = 1_000_000_000L,
            totalBytes = 10_000_000_000L, expire = (now + 3 * 86_400_000L + 1000) / 1000)
        val line = subscriptionUsageLine(sub, "en", now)!!
        assertTrue(line, line.contains("1.50 GB") && line.contains("10.00 GB") && line.contains("3 days"))
        assertNull(subscriptionUsageLine(Subscription("s", "x", "https://p.example.com/s"), "en", now))
        assertTrue(subscriptionUsageLine(sub.copy(expire = 1), "en", now)!!.contains(S.SUBS_EXPIRED.t("en")))
    }
}
