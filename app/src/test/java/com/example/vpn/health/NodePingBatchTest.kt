package com.example.vpn.health

import com.example.data.model.ServerTestStatus
import com.example.data.model.VlessProfile
import com.example.vpn.ServerTester
import com.example.xray.RealDelayProbe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * "Ping all" runs the per-node test (ServerTester.ping, the long-press "TCP ping" / "Real delay") for every node of the
 * list, a bounded number at a time, each row updating as its own test ends.
 */
class NodePingBatchTest {
    private val originalInvoker = RealDelayProbe.invoker

    @After fun restore() { RealDelayProbe.invoker = originalInvoker }

    @Test fun everyNodeGetsItsResultAndNoMoreThanTheLimitRunAtOnce() = runTest {
        val running = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val results = Collections.synchronizedMap(mutableMapOf<Int, Int>())
        val started = Collections.synchronizedList(mutableListOf<Int>())
        NodePingBatch.run(
            items = (1..30).toList(),
            parallel = 8,
            ping = { n ->
                val now = running.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                delay(10L * (n % 4 + 1))
                running.decrementAndGet()
                n * 10
            },
            onError = { _, _ -> -1 },
            onStart = { started += it },
            onResult = { n, r -> results[n] = r },
        )
        assertEquals((1..30).associateWith { it * 10 }, results.toMap())
        assertEquals(8, peak.get())
        assertEquals("nodes start in list order", (1..30).toList(), started.toList())
    }

    @Test fun oneFailingNodeDoesNotEndTheRun() = runTest {
        val results = Collections.synchronizedMap(mutableMapOf<Int, String>())
        NodePingBatch.run(
            items = listOf(1, 2, 3),
            ping = { n -> if (n == 2) error("boom") else "ok$n" },
            onError = { _, e -> "failed: ${e.message}" },
            onResult = { n, r -> results[n] = r },
        )
        assertEquals(mapOf(1 to "ok1", 2 to "failed: boom", 3 to "ok3"), results.toMap())
    }

    @Test fun stoppingTheRunStartsNothingMoreAndReturnsAtOnce() = runTest {
        val started = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val job = launch {
            NodePingBatch.run(
                items = (1..20).toList(),
                parallel = 4,
                ping = { _ -> started.incrementAndGet(); firstStarted.complete(Unit); awaitCancellation() },
                onError = { _, _ -> Unit },
                onResult = { _, _ -> error("a stopped test reports nothing") },
            )
        }
        firstStarted.await()
        delay(50)
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(4, started.get())
    }

    @Test fun parallelLimitIsKeptSane() = runTest {
        var peak = 0
        var running = 0
        NodePingBatch.run(listOf(1, 2, 3), parallel = 0, ping = { running++; peak = maxOf(peak, running); delay(5); running--; it },
            onError = { _, _ -> 0 }, onResult = { _, _ -> })
        assertEquals(1, peak)
    }

    private fun node(id: String, address: String, port: Int) = VlessProfile(
        id = id, name = id, address = address, port = port, uuid = "8b0e2c4a-9f6d-4c1e-a7b3-2d5f8e1c0a9b",
        transport = "tcp", security = "none"
    )

    @Test fun tcpPingIsAHandshakeTimeLabelledTcpAndNeverStored() = runBlocking {
        ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val accepter = Thread { runCatching { while (true) server.accept().close() } }.apply { isDaemon = true; start() }
            val result = withTimeout(10_000) { ServerTester.ping(node("t1", "127.0.0.1", server.localPort), ServerTester.PingMethod.TCP) }
            val status = result.status
            assertTrue("$status", (status is ServerTestStatus.Available && status.viaTcp) || (status is ServerTestStatus.Slow && status.viaTcp))
            assertFalse("a TCP time is never stored as latency", NodeHealth.latencyUpdate(status).write)
            accepter.interrupt()
        }
    }

    @Test fun tcpPingOfAClosedPortIsAFailure() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val status = withTimeout(15_000) { ServerTester.ping(node("t2", "127.0.0.1", port), ServerTester.PingMethod.TCP) }.status
        assertTrue("$status", status is ServerTestStatus.Unavailable)
    }

    private fun ok(delay: Long) = JSONObject().put("success", true)
        .put("data", JSONObject().put("results", JSONArray(listOf(JSONObject().put("success", true).put("delay", delay))))).toString()

    private fun bpb(i: Int) = VlessProfile(
        id = "b$i", name = "BPB $i", address = "maximus-bpb-$i.acme.workers.dev", port = 443, uuid = "8b0e2c4a-9f6d-4c1e-a7b3-2d5f8e1c0a9b",
        transport = "ws", security = "tls", sni = "maximus-bpb-$i.acme.workers.dev", host = "maximus-bpb-$i.acme.workers.dev",
        path = "/vl/abc?ed=2560", fingerprint = "chrome"
    )

    @Test fun realDelayIsOneRealRequestPerNodeAndPingAllUsesTheSameCall() = runBlocking {
        val configsPerCall = Collections.synchronizedList(mutableListOf<Int>())
        RealDelayProbe.invoker = { request ->
            configsPerCall += JSONObject(request).getJSONObject("payload").getJSONArray("configs").length()
            ok(240)
        }
        val single = ServerTester.ping(bpb(0), ServerTester.PingMethod.REAL_DELAY)
        assertEquals(ServerTestStatus.Available(240), single.status)
        val results = Collections.synchronizedMap(mutableMapOf<String, ServerTestStatus>())
        NodePingBatch.run(
            items = (1..6).map(::bpb),
            ping = { p -> ServerTester.ping(p, ServerTester.PingMethod.REAL_DELAY) },
            onError = { p, e -> com.example.data.model.ServerTestResult(p.id, ServerTestStatus.Unavailable(e.message ?: "")) },
            onResult = { p, r -> results[p.id] = r.status },
        )
        assertEquals((1..6).associate { "b$it" to (ServerTestStatus.Available(240) as ServerTestStatus) }, results.toMap())
        assertTrue("every real-delay request carries exactly one node, like the per-node action: $configsPerCall", configsPerCall.all { it == 1 })
        assertEquals(7, configsPerCall.size)
    }

    @Test fun aRealDelayFailureIsShownAsAFailure() = runBlocking {
        RealDelayProbe.invoker = { JSONObject().put("success", true).put("data", JSONObject().put("results",
            JSONArray(listOf(JSONObject().put("success", false).put("error", "i/o timeout"))))).toString() }
        val status = ServerTester.ping(bpb(9), ServerTester.PingMethod.REAL_DELAY).status
        assertTrue("$status", status is ServerTestStatus.Unavailable)
    }

    @Test fun latencySortPutsRealLatencyFirstThenTcpTimesThenTheRest() {
        val a = node("a", "1.1.1.1", 443).copy(lastLatencyMs = 300)
        val b = node("b", "1.1.1.2", 443).copy(lastLatencyMs = 120)
        val c = node("c", "1.1.1.3", 443)
        val d = node("d", "1.1.1.4", 443)
        val e = node("e", "1.1.1.5", 443)
        val sorted = NodeHealth.byLatency(listOf(c, a, e, d, b), mapOf("d" to 15L, "c" to 40L))
        assertEquals(listOf("b", "a", "d", "c", "e"), sorted.map { it.id })
    }
}
