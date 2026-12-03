package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.PsiphonConfig
import com.drfxai.maximus.core.engine.PsiphonNotices
import com.drfxai.maximus.core.engine.PsiphonRegionBook
import com.drfxai.maximus.core.engine.PsiphonRegionPlan
import com.drfxai.maximus.core.engine.PsiphonRegionRun
import com.drfxai.maximus.core.smart.NetworkKey
import com.drfxai.maximus.core.smart.NetworkMemory
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Windows port of Android's Psiphon ladder (regions, CDN-fronted step, TCP-only steps) and its memory. */
class PsiphonLadderTest {
    private val settings = buildJsonObject {
        put("PropagationChannelId", "x"); put("SponsorId", "y")
        put("LimitTunnelProtocols", JsonArray(listOf("OSSH", "FRONTED-MEEK-OSSH", "QUIC-OSSH").map(::JsonPrimitive)))
        put("InitialLimitTunnelProtocols", JsonArray(listOf(JsonPrimitive("OSSH"))))
    }

    @Test fun automaticStartsWithRememberedThenAny() {
        val steps = PsiphonRegionPlan.initial("", listOf("NL", "de", "FR"))
        assertEquals(listOf("NL", "DE", ""), steps.map { it.region })
        assertEquals(PsiphonRegionPlan.TOTAL_AUTO_MS, steps.sumOf { it.budgetMs })
        assertEquals(listOf(""), PsiphonRegionPlan.initial("", emptyList()).map { it.region })
    }

    @Test fun fixedRegionIsOneStepForTheWholeBudget() {
        val steps = PsiphonRegionPlan.initial("de", listOf("NL"), 95_000)
        assertEquals(1, steps.size); assertEquals("DE", steps[0].region); assertEquals(95_000, steps[0].budgetMs)
    }

    @Test fun frontedLeadsWhereDirectFailedRecently() {
        val steps = PsiphonRegionPlan.initial("", emptyList(), frontedFirst = true)
        assertTrue(steps[0].fronted); assertEquals(PsiphonRegionPlan.FRONTED_FIRST_MS, steps[0].budgetMs)
        assertEquals(PsiphonRegionPlan.TOTAL_AUTO_MS, steps.sumOf { it.budgetMs })
    }

    @Test fun silentAnyRegionRotatesToFrontedThenTcpRegion() {
        val r = PsiphonRegionPlan.rotation(listOf("US", "DE", "NL"), setOf(""), emptyList(), 50_000)
        assertTrue(r[0].fronted && r[0].any)
        assertEquals("DE", r[1].region); assertTrue(r[1].tcpOnly)
    }

    private class FakeStart(val readyAfter: Long?, val avail: List<String>?, val stageValue: Int, val clock: LongArray) : PsiphonRegionRun.Start {
        var stopped = false
        override fun await(timeoutMs: Long, giveUp: () -> Boolean): Boolean {
            val start = clock[0]
            while (clock[0] - start < timeoutMs) {
                if (readyAfter != null && clock[0] - start >= readyAfter) return true
                if (giveUp()) return false
                clock[0] += 1000
            }
            return false
        }
        override fun available() = avail
        override fun stage() = stageValue
        override fun connectedRegion(): String? = null
        override fun stop() { stopped = true }
    }

    @Test fun runRotatesAndDialsSeveralStarts() {
        val clock = longArrayOf(0)
        val launched = ArrayList<PsiphonRegionPlan.Step>()
        val out = PsiphonRegionRun { clock[0] }.run("", emptyList(), 95_000, launch = { step ->
            launched += step
            // Any region lists regions but never dials; the fronted step comes up after 5 s.
            if (step.fronted) FakeStart(5_000, listOf("DE"), 2, clock) else FakeStart(null, listOf("DE", "NL"), 1, clock)
        })
        assertTrue(out.ready != null)
        assertEquals(2, launched.size)
        assertTrue(launched[1].fronted)
        // The silent any-region start was cut at the stall time, not at its whole budget.
        assertEquals(PsiphonRegionPlan.ANY_STALL_MS, out.attempts[0].elapsedMs)
    }

    @Test fun fixedRegionUnavailableStopsWithMessage() {
        val clock = longArrayOf(0)
        val out = PsiphonRegionRun { clock[0] }.run("JP", emptyList(), 95_000, launch = { FakeStart(null, listOf("DE", "NL"), 1, clock) })
        assertNull(out.ready)
        assertTrue(out.failure!!.contains("region JP"))
        assertEquals(1, out.attempts.size)
    }

    @Test fun cancelledLaunchEndsTheRun() {
        val out = PsiphonRegionRun().run<FakeStart>("", emptyList(), 95_000, launch = { null })
        assertTrue(out.cancelled)
    }

    @Test fun configFrontedAndTcpOnly() {
        val fronted = PsiphonConfig.build(settings, 1080, "d", region = "DE", fronted = true)
        assertNull(fronted["EgressRegion"])
        assertEquals(listOf("FRONTED-MEEK-OSSH"), (fronted["LimitTunnelProtocols"] as JsonArray).map { (it as JsonPrimitive).content })
        assertNull(fronted["InitialLimitTunnelProtocols"])
        assertEquals("true", (fronted["DisableTactics"] as JsonPrimitive).content)
        val tcp = PsiphonConfig.build(settings, 1080, "d", region = "NL", tcpOnly = true)
        assertEquals("NL", (tcp["EgressRegion"] as JsonPrimitive).content)
        assertEquals(listOf("OSSH", "FRONTED-MEEK-OSSH"), (tcp["LimitTunnelProtocols"] as JsonArray).map { (it as JsonPrimitive).content })
        val plain = PsiphonConfig.build(settings, 1080, "d")
        assertEquals(3, (plain["LimitTunnelProtocols"] as JsonArray).size)
        assertNull(plain["DisableTactics"])
    }

    @Test fun noticesCountEveryDialAndRegions() {
        val n = PsiphonNotices()
        n.observe("""{"data":{"regions":["DE","nl","x"]},"noticeType":"AvailableEgressRegions"}""")
        assertEquals(listOf("DE", "NL"), n.available); assertEquals(1, n.stage)
        repeat(30) { n.observe("""{"data":{"protocol":"OSSH","region":"DE"},"noticeType":"ConnectingServer"}""") }
        repeat(5) { n.observe("""{"data":{"protocol":"FRONTED-MEEK-OSSH"},"noticeType":"ConnectingServer"}""") }
        n.observe("""{"data":{"serverRegion":"de"},"noticeType":"ConnectedServerRegion"}""")
        n.observe("""{"data":{"ID":"x"},"noticeType":"NetworkID"}""")
        assertEquals(35, n.dials); assertEquals(2, n.stage); assertEquals("DE", n.connectedRegion)
        assertEquals("dialed 35 server(s) (OSSH×30, FRONTED-MEEK-OSSH×5), none answered in time; last notice: ConnectedServerRegion", n.summary())
    }

    @Test fun regionBookRanksAndRemembersDirectFailure() {
        val now = 10_000_000L
        var b = PsiphonRegionBook()
        b = b.recordReady("net1", "NL", 9_000, now).recordReady("net1", "DE", 4_000, now)
        assertEquals(listOf("DE", "NL"), b.ranked("net1", now))
        b = b.recordRegionFailure("net1", "DE", now + 1)
        assertEquals(listOf("NL"), b.ranked("net1", now + 2))
        assertFalse(b.directFailedRecently("net1", now))
        b = b.recordDirectFailure("net2", now)
        assertTrue(b.directFailedRecently("net2", now + 1000))
        assertFalse(b.directFailedRecently("net2", now + PsiphonRegionBook.FRONTED_FIRST_TTL_MS + 1))
        assertTrue(b.ranked("other", now).isEmpty())
    }

    @Test fun networkKeyIsSaltedAndShort() {
        val a = NetworkKey.of("s1", listOf("aa:bb", "192.168.1.0/24", "Home"))!!
        assertEquals(12, a.length)
        assertNotEquals(a, NetworkKey.of("s2", listOf("aa:bb", "192.168.1.0/24", "Home")))
        assertNull(NetworkKey.of("s1", listOf(null, " ")))
        val m = NetworkMemory().salted()
        assertEquals(32, m.salt.length)
        val text = NetworkMemory.render(m.copy(psiphon = m.psiphon.recordReady(a, "DE", 1, 1)))
        assertFalse(text.contains("192.168") || text.contains("Home"))
        assertEquals(listOf("DE"), NetworkMemory.parse(text).psiphon.ranked(a, 2))
    }
}
