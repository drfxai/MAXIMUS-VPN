package com.example.vpn.netaware

import com.example.vpn.automation.AutomationEnv
import com.example.vpn.automation.AutomationPolicy
import com.example.vpn.automation.AutomationTask
import com.example.vpn.automation.AutomationTrigger
import com.example.vpn.automation.SkipReason
import com.example.vpn.netaware.NetAwareFixtures.IRANCELL
import com.example.vpn.smart.RouteRecipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #463, section 3.4: the DNS ladder, the verified-address cache and need-driven clean-IP scans. */
class ResolveLadderTest {
    private var now = 1_800_000_000_000L
    private val store = NetAwareFixtures.MemoryStore()

    @Test fun ladderOrderIsSystemThenDohThenCacheThenCleanIp() {
        val asked = mutableListOf<String>()
        val answer = ResolveLadder.resolve("xhttp.example.org",
            system = { asked += "system"; null },
            doh = { asked += "doh"; throw java.io.IOException("DoH blocked") },
            cache = { asked += "cache"; null },
            cleanIp = { asked += "clean"; "203.0.113.7" })
        assertEquals(listOf("system", "doh", "cache", "clean"), asked)
        assertEquals(ResolveLadder.Step.CLEAN_IP, answer?.step)
    }

    @Test fun firstAnsweringStepWins() {
        assertEquals(ResolveLadder.Step.SYSTEM, ResolveLadder.resolve("h", system = { "203.0.113.1" }, cache = { "203.0.113.2" })?.step)
        assertEquals(ResolveLadder.Step.CACHE, ResolveLadder.fallback("h", cache = { "203.0.113.2" }, cleanIp = { "203.0.113.3" })?.step)
        assertNull(ResolveLadder.fallback("h", cache = { null }, cleanIp = { " " }))
    }

    @Test fun cachedAddressIsUsedWhenSystemDnsAndDohFail() {
        val book = ResolvedAddressBook(store.load, store.save, clock = { now })
        book.recordVerified(IRANCELL, "XHTTP.example.org", "203.0.113.9")
        val reloaded = ResolvedAddressBook(store.load, store.save, clock = { now })
        val answer = ResolveLadder.resolve("xhttp.example.org", system = { null }, doh = { null },
            cache = { reloaded.lookup(IRANCELL, it) })
        assertEquals(ResolveLadder.Answer("203.0.113.9", ResolveLadder.Step.CACHE), answer)
        assertNull("per network", reloaded.lookup("wifi:other", "xhttp.example.org"))
        now += ResolvedAddressBook.TTL_MS
        assertNull("expires after its TTL", reloaded.lookup(IRANCELL, "xhttp.example.org"))
    }

    @Test fun cleanIpKeepsTheServerNameForSniAndHost() {
        val ws = NetAwareFixtures.ws().copy(sni = "", host = "")
        val pinned = RouteRecipe.pinEndpoint(ws, "203.0.113.20")
        assertEquals("203.0.113.20", pinned.address)
        assertEquals("TLS still validates the real name", "ws.example.org", pinned.sni)
        assertEquals("ws.example.org", pinned.host)
        assertEquals("evidence stays with the saved config", ws.effectiveFingerprint, pinned.effectiveFingerprint)
    }

    @Test fun needDrivenScanOverridesFreshWhenNoPathWorks() {
        val hour = 60 * 60_000L
        val lastOk = { _: AutomationTask, _: String -> now - 10 * 60_000L }     // a scan 10 minutes ago
        val failed = AutomationEnv(IRANCELL, vpnActive = false, tunnelUp = false, metered = true, now = now, hasFronted = true,
            pathWorking = false)
        val plan = AutomationPolicy.plan(AutomationTrigger.NETWORK_CHANGED, failed, lastOk).associate { it.task to it.skip }
        assertNull("no working path: the clean-IP scan runs even on a metered link", plan[AutomationTask.CLEAN_IP_SCAN])
        assertNull(plan[AutomationTask.RESOLVER_SCAN])
        assertTrue(CleanScanNeed.overridesFresh(10 * 60_000L, 12 * hour, pathWorking = false, heavy = false))
    }

    @Test fun freshnessStillSkipsWhenAPathWorks() {
        val lastOk = { _: AutomationTask, _: String -> now - 10 * 60_000L }
        val healthy = AutomationEnv(IRANCELL, vpnActive = false, tunnelUp = false, metered = true, now = now, hasFronted = true)
        val plan = AutomationPolicy.plan(AutomationTrigger.NETWORK_CHANGED, healthy, lastOk).associate { it.task to it.skip }
        assertEquals(SkipReason.FRESH, plan[AutomationTask.CLEAN_IP_SCAN])
    }

    @Test fun heavyNetworkShortensTheFreshWindowEvenWhileConnected() {
        val lastOk = { _: AutomationTask, _: String -> now - 45 * 60_000L }
        val heavy = AutomationEnv(IRANCELL, vpnActive = false, tunnelUp = false, metered = true, now = now, hasFronted = true,
            heavyNetwork = true)
        val plan = AutomationPolicy.plan(AutomationTrigger.NETWORK_CHANGED, heavy, lastOk).associate { it.task to it.skip }
        assertNull(plan[AutomationTask.CLEAN_IP_SCAN])
        val notHeavy = heavy.copy(heavyNetwork = false)
        assertEquals(SkipReason.FRESH,
            AutomationPolicy.plan(AutomationTrigger.NETWORK_CHANGED, notHeavy, lastOk).associate { it.task to it.skip }[AutomationTask.CLEAN_IP_SCAN])
    }

    @Test fun needDrivenScansKeepAShortGapSoAFailingLoopDoesNotHammer() {
        val lastOk = { _: AutomationTask, _: String -> now - 60_000L }
        val failed = AutomationEnv(IRANCELL, vpnActive = false, tunnelUp = false, metered = true, now = now, hasFronted = true)
        val plan = AutomationPolicy.plan(AutomationTrigger.CONNECT_FAILED, failed, lastOk).associate { it.task to it.skip }
        assertEquals(SkipReason.FRESH, plan[AutomationTask.CLEAN_IP_SCAN])
    }
}
