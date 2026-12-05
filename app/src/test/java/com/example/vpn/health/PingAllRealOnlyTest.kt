package com.example.vpn.health

import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.vpn.ServerTester
import com.example.vpn.ServerTester.NotRunAction
import com.example.xray.RealDelayProbe
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Ping all" shows only real requests through each config. Root cause of the wrong pings: when libXray refused a
 * batch (or did not run), every config fell back to a TCP handshake to its address, usually a Cloudflare edge that
 * answers in a few ms, so dead configs read as a green 15 ms and were stored as their latency.
 */
class PingAllRealOnlyTest {
    private val original = RealDelayProbe.invoker

    @After fun restore() { RealDelayProbe.invoker = original }

    private fun bpb(i: Int) = VlessProfile(
        id = "n$i", name = "BPB $i", address = "maximus-bpb-$i.acme.workers.dev", port = 443, uuid = "8b0e2c4a-9f6d-4c1e-a7b3-2d5f8e1c0a9b",
        transport = "ws", security = "tls", sni = "maximus-bpb-$i.acme.workers.dev", host = "maximus-bpb-$i.acme.workers.dev",
        path = "/vl/abc?ed=2560", fingerprint = "chrome"
    )

    private fun ok(vararg delays: Long) = JSONObject().put("success", true)
        .put("data", JSONObject().put("results", JSONArray(delays.map { JSONObject().put("success", true).put("delay", it) }))).toString()

    private fun configs(request: String) = JSONObject(request).getJSONObject("payload").getJSONArray("configs").length()

    @Test fun aRefusedBatchIsAFailureNeverAHandshakeTime() = runBlocking {
        RealDelayProbe.invoker = { """{"success":false,"error":"pingBatch: invalid config"}""" }
        val results = ServerTester.testServers(listOf(bpb(1)), timeoutMs = 1000, realOnly = true)
        val status = results.single().status
        assertTrue("$status", status is ServerTestStatus.Unavailable)
        assertTrue((status as ServerTestStatus.Unavailable).reason.startsWith(ServerTester.REAL_TEST_FAILED))
        assertNull(ServerHealthBook.entryOf(status, 1))
        assertTrue(NodeHealth.notProven(status))
    }

    @Test fun oneBadConfigNoLongerSinksItsWholeBatch() = runBlocking {
        val calls = mutableListOf<Int>()
        RealDelayProbe.invoker = { request ->
            val n = configs(request)
            calls += n
            if (n > 1) """{"success":false,"error":"pingBatch: invalid config"}""" else ok(321)
        }
        val profiles = (1..4).map(::bpb)
        val results = ServerTester.testServers(profiles, timeoutMs = 1000, realOnly = true)
        assertEquals(List(4) { ServerTestStatus.Available(321) }, results.map { it.status })
        assertEquals(listOf(4, 1, 1, 1, 1), calls)
    }

    @Test fun realDelaysAreKeptAsTheyAre() = runBlocking {
        RealDelayProbe.invoker = { ok(*LongArray(configs(it)) { 250L + it }) }
        val results = ServerTester.testServers(listOf(bpb(1), bpb(2)), timeoutMs = 1000, realOnly = true)
        assertEquals(listOf(ServerTestStatus.Available(250), ServerTestStatus.Available(251)), results.map { it.status })
    }

    @Test fun whatEachNotRunReasonBecomes() {
        assertEquals(NotRunAction.TUNNEL_RUNS, ServerTester.notRunAction(RealDelayProbe.CORE_RUNNING, realOnly = true, protectedSocket = false))
        assertEquals(NotRunAction.FAILED, ServerTester.notRunAction(RealDelayProbe.CORE_RUNNING, realOnly = true, protectedSocket = true))
        assertEquals(NotRunAction.NOT_MEASURED, ServerTester.notRunAction(RealDelayProbe.STOPPED, realOnly = true, protectedSocket = false))
        assertEquals(NotRunAction.FAILED, ServerTester.notRunAction("libXray returned no result", realOnly = true, protectedSocket = false))
        assertEquals(NotRunAction.FAILED, ServerTester.notRunAction("no gojni in java.library.path", realOnly = true, protectedSocket = false))
        // Configs Xray cannot carry get the handshake, labelled TCP.
        assertEquals(NotRunAction.TCP_LABELED, ServerTester.notRunAction(RealDelayProbe.ENGINE_CARRIED, realOnly = true, protectedSocket = false))
        assertEquals(NotRunAction.TCP_LABELED, ServerTester.notRunAction(null, realOnly = true, protectedSocket = false))
        // A single test keeps the reachability check, now labelled TCP.
        assertEquals(NotRunAction.TCP_LABELED, ServerTester.notRunAction("libXray returned no result", realOnly = false, protectedSocket = false))
        assertTrue(ServerTester.retryAlone(RealDelayProbe.Outcome.NotRun("pingBatch failed")))
        assertFalse(ServerTester.retryAlone(RealDelayProbe.Outcome.NotRun(RealDelayProbe.CORE_RUNNING)))
        assertFalse(ServerTester.retryAlone(RealDelayProbe.Outcome.Failed("EOF")))
    }

    @Test fun aTcpTimeIsNeverStoredOrTakenAsEvidence() {
        val tcp = ServerTestStatus.Available(15, viaTcp = true)
        assertFalse(NodeHealth.latencyUpdate(tcp).write)
        assertFalse(NodeHealth.latencyUpdate(ServerTestStatus.Slow(900, viaTcp = true)).write)
        assertNull(ServerHealthBook.entryOf(tcp, 1))
        assertEquals(NodeHealth.LatencyUpdate(true, 640), NodeHealth.latencyUpdate(ServerTestStatus.Available(640)))
        assertEquals(NodeHealth.LatencyUpdate(true, null), NodeHealth.latencyUpdate(ServerTestStatus.Unavailable("No traffic through the proxy: EOF")))
        assertFalse(NodeHealth.latencyUpdate(ServerTestStatus.Idle).write)
    }

    @Test fun aResultForAServerEditedDuringTheTestIsDropped() {
        val tested = bpb(1)
        assertTrue(NodeHealth.sameConfig(tested, tested.copy(name = "Renamed", isFavorite = true, lastLatencyMs = 5)))
        assertFalse(NodeHealth.sameConfig(tested, tested.copy(address = "other.acme.workers.dev")))
        assertFalse(NodeHealth.sameConfig(tested, tested.copy(uuid = "11111111-1111-1111-1111-111111111111")))
        assertFalse(NodeHealth.sameConfig(tested, null))
    }

    @Test fun onlyProvenDeadSubscriptionNodesAreOfferedForCleanUp() {
        val sub = bpb(1).copy(sourceSubscription = "https://sub.example.org/s")
        val broken = bpb(2).copy(sourceSubscription = "https://sub.example.org/s")
        val results = mapOf(
            sub.id to ServerTestStatus.Unavailable("No traffic through the proxy: EOF"),
            broken.id to ServerTestStatus.Unavailable("${ServerTester.REAL_TEST_FAILED}: libXray returned no result"),
        )
        assertEquals(listOf(sub), NodeHealth.unreachable(listOf(sub, broken), results, selectedId = null))
    }

    @Test fun timeoutsAreNamed() {
        assertTrue(NodeHealth.timedOut(ServerTestStatus.Unavailable("No traffic through the proxy: context deadline exceeded")))
        assertTrue(NodeHealth.timedOut(ServerTestStatus.Unavailable("Connection timed out (3000ms)")))
        assertFalse(NodeHealth.timedOut(ServerTestStatus.Unavailable("No traffic through the proxy: EOF")))
    }
}
