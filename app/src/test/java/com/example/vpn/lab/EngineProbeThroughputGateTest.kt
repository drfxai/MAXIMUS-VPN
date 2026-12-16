package com.example.vpn.lab

import com.example.data.model.ProtocolType
import com.example.data.model.VlessProfile
import com.example.vpn.smart.ThroughputBook
import com.example.vpn.smart.ThroughputVerdict
import com.example.vpn.smart.ThroughputVerdict.Read
import com.example.vpn.smart.ThroughputVerdict.Verdict
import com.example.vpn.verify.EngineThroughput
import com.example.vpn.verify.Socks5
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EngineProbeThroughputGateTest {
    private val endpoint = Socks5.Endpoint("127.0.0.1", 1080, "u", "p")
    private val passed = EngineProbe.Result("radiance", ConnectionStage.APPLICATION_REQUEST_PASSED, 420, null, false)
    private val profile = VlessProfile(id = "builtin-radiance", name = "Lantern", address = "radiance", port = 0, uuid = "",
        protocolType = ProtocolType.MIXED, extraSettings = JSONObject().put("engine", "radiance").toString())
    private var verdict: Pair<Verdict, Read?> = Verdict.NOT_TESTED to null
    private var checks = 0
    private val originalNetwork = EngineProbe.throughputNetwork
    private val originalCheck = EngineProbe.throughputCheck

    @Before fun setUp() {
        ThroughputBook.shared.clear()
        EngineThroughput.enabled = true
        EngineProbe.throughputNetwork = { "net-a" }
        EngineProbe.throughputCheck = { checks++; verdict }
    }

    @After fun tearDown() {
        EngineProbe.throughputNetwork = originalNetwork
        EngineProbe.throughputCheck = originalCheck
        ThroughputBook.shared.clear()
        EngineThroughput.enabled = true
    }

    private fun read(bytes: Long, quiet: Long) = Read(true, bytes, 7_000, quiet, false)

    @Test fun aSilentTunnelFailsSoTheNextEngineIsTried() {
        verdict = Verdict.SILENT to read(0, 7_000)
        val r = EngineProbe.throughputGate("radiance", profile, passed, endpoint)
        assertFalse(r.stage.carriesTraffic)
        assertEquals(listOf(false), r.outcomes)
        assertNull(r.latencyMs)
        assertTrue(r.failure!!, r.failure!!.contains("connected but carried no data"))
        assertEquals(1, ThroughputBook.shared.counts("net-a").silent)
    }

    @Test fun theTenPacketCutoffFailsToo() {
        verdict = Verdict.EARLY_CUTOFF to read(14_000, 5_000)
        val r = EngineProbe.throughputGate("psiphon", profile, passed, endpoint)
        assertEquals(listOf(false), r.outcomes)
        assertEquals(1, ThroughputBook.shared.counts("net-a").earlyCutoff)
    }

    @Test fun aStallIsKeptAsDegraded() {
        verdict = Verdict.STALLED to read(40_000, 4_000)
        val r = EngineProbe.throughputGate("radiance", profile, passed, endpoint)
        assertTrue(r.stage.carriesTraffic)
        assertEquals(listOf(true, false), r.outcomes)
    }

    @Test fun slowEnginesFailOnlyWhenNothingMoved() {
        verdict = Verdict.EARLY_CUTOFF to read(9_000, 4_000)
        assertSame(passed, EngineProbe.throughputGate("dns-tunnel", profile, passed, endpoint))
        verdict = Verdict.SILENT to read(0, 7_000)
        assertEquals(listOf(false), EngineProbe.throughputGate("dns-tunnel", profile, passed, endpoint).outcomes)
    }

    @Test fun passingNotTestedOffOrUnmeasurableKeepsTheAnswer() {
        verdict = Verdict.PASSED to Read(true, ThroughputVerdict.PAYLOAD_BYTES.toLong(), 900, 0, true)
        assertSame(passed, EngineProbe.throughputGate("radiance", profile, passed, endpoint))
        verdict = Verdict.NOT_TESTED to Read.notReached("SOCKS reply 4")
        assertSame(passed, EngineProbe.throughputGate("radiance", profile, passed, endpoint))
        // No SOCKS endpoint, ByeDPI, the setting off, or a failed small request: no check at all.
        val before = checks
        assertSame(passed, EngineProbe.throughputGate("radiance", profile, passed, null))
        assertSame(passed, EngineProbe.throughputGate("byedpi", profile, passed, endpoint))
        EngineThroughput.enabled = false
        assertSame(passed, EngineProbe.throughputGate("radiance", profile, passed, endpoint))
        EngineThroughput.enabled = true
        val failed = passed.copy(stage = ConnectionStage.LOCAL_PROXY_READY)
        assertSame(failed, EngineProbe.throughputGate("radiance", profile, failed, endpoint))
        assertEquals(before, checks)
    }

    @Test fun aCheckThatThrowsIsNotTested() {
        EngineProbe.throughputCheck = { throw java.io.IOException("boom") }
        assertSame(passed, EngineProbe.throughputGate("radiance", profile, passed, endpoint))
    }
}
