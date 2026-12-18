package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.NodeSummary
import com.drfxai.maximus.core.engine.SmartConnectPlanner
import com.drfxai.maximus.core.failure.FailureClassifier
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.IpcClient
import com.drfxai.maximus.core.ipc.IpcCodec
import com.drfxai.maximus.core.ipc.IpcOp
import com.drfxai.maximus.core.ipc.IpcResponse
import com.drfxai.maximus.core.ipc.IpcServer
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.verify.CloudflareProbe
import com.drfxai.maximus.core.verify.MiniHttps
import com.drfxai.maximus.core.verify.Socks5
import com.drfxai.maximus.core.verify.TraceParser
import com.drfxai.maximus.core.verify.TrafficVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class EngineIpcVerifyTest {
    // Everything but the downloaded Aether (its place after the built-ins: AetherLaunchTest).
    private val all = EngineId.entries.toSet() - EngineId.AETHER
    private val cfOk = CloudflareState(3, 3)
    private val cfZero = CloudflareState(0, 3)

    // ---- engine selection ----

    @Test fun smartDefaultOrderIsLanternThenChainThenPsiphon() {
        val plan = SmartConnectPlanner.plan(true, null, all, emptyList(), includeNodes = true, verifiedHere = null, cloudflare = cfZero)
        assertEquals(listOf("lantern", "psiphon-lantern", "psiphon"), plan.map { it.key })
    }

    @Test fun verifiedHereGoesFirstOnce() {
        val plan = SmartConnectPlanner.plan(true, null, all, emptyList(), true, verifiedHere = "psiphon-lantern", cloudflare = cfOk)
        assertEquals(listOf("psiphon-lantern", "lantern", "psiphon"), plan.map { it.key })
    }

    @Test fun nodesHealthyFirstUntestedAfterBuiltInsCloudflareNodesLastUnderCfZero() {
        val nodes = listOf(
            NodeSummary("slow", true, 900, false), NodeSummary("fast", true, 80, false),
            NodeSummary("new", null, null, false), NodeSummary("bad", false, null, false), NodeSummary("cdn", true, 10, true),
        )
        val zero = SmartConnectPlanner.plan(true, null, all, nodes, true, null, cfZero).map { it.key }
        assertEquals(listOf("node:fast", "node:slow", "lantern", "psiphon-lantern", "psiphon", "node:new", "node:bad", "node:cdn"), zero)
        val ok = SmartConnectPlanner.plan(true, null, all, nodes, true, null, cfOk).map { it.key }
        assertEquals("node:cdn", ok.first())
        val off = SmartConnectPlanner.plan(true, null, all, nodes, includeNodes = false, verifiedHere = null, cloudflare = cfOk).map { it.key }
        assertEquals(listOf("lantern", "psiphon-lantern", "psiphon"), off)
    }

    @Test fun manualPickIsExactAndNeverFallsBack() {
        val pick = Candidate(EngineId.PSIPHON)
        assertEquals(listOf(pick), SmartConnectPlanner.plan(false, pick, all, emptyList(), true, "lantern", cfZero))
        assertNull(SmartConnectPlanner.fallbackAfter(pick, smart = false, tried = setOf("psiphon"), available = all, chainVerifiedHere = false))
        assertEquals(emptyList<Candidate>(), SmartConnectPlanner.plan(false, Candidate(EngineId.NODE, "gone"), all, emptyList(), true, null, cfOk))
        assertEquals(emptyList<Candidate>(), SmartConnectPlanner.plan(false, Candidate(EngineId.LANTERN), setOf(EngineId.PSIPHON), emptyList(), true, null, cfOk))
    }

    @Test fun smartPsiphonFailureFallsBackToChainOnce() {
        val f = SmartConnectPlanner.fallbackAfter(Candidate(EngineId.PSIPHON), true, setOf("psiphon"), all, false)
        assertEquals(Candidate(EngineId.PSIPHON_OVER_LANTERN), f)
        assertNull(SmartConnectPlanner.fallbackAfter(Candidate(EngineId.PSIPHON), true, setOf("psiphon", "psiphon-lantern"), all, false))
        assertNull(SmartConnectPlanner.fallbackAfter(Candidate(EngineId.LANTERN), true, setOf("lantern"), all, false))
        assertNull(SmartConnectPlanner.fallbackAfter(Candidate(EngineId.PSIPHON), true, setOf("psiphon"), setOf(EngineId.PSIPHON), false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun nodeCandidateNeedsId() { Candidate(EngineId.NODE) }

    @Test fun sidecarsPerEngine() {
        assertEquals(listOf("radiance.exe", "psiphon.exe"), EngineId.PSIPHON_OVER_LANTERN.sidecars)
        assertTrue(EngineId.NODE.sidecars.isEmpty())
        assertEquals(EngineId.PSIPHON, EngineId.fromKey("psiphon"))
    }

    // ---- cf=0 detection ----

    @Test fun cloudflareProbeCounts() {
        assertTrue(CloudflareProbe(handshake = { _, _, _ -> false }).probe().cfZero)
        val partial = CloudflareProbe(handshake = { ip, _, _ -> ip == "1.1.1.1" }).probe()
        assertFalse(partial.cfZero); assertEquals("cf=1/3", partial.label)
        assertFalse(CloudflareState(0, 0).cfZero)
    }

    /** 2026-12-03: a lossy link read as cf=1/3 while curl reached 3/3; a second try per edge and parallel probing. */
    @Test fun cloudflareProbeRetriesEachEdgeOnce() {
        val calls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val flaky = CloudflareProbe(handshake = { ip, _, _ ->
            calls.computeIfAbsent(ip) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet() >= 2 || ip == "1.1.1.1"
        }).probe(timeoutMs = 100)
        assertEquals("cf=3/3", flaky.label)
        assertEquals(1, calls.getValue("1.1.1.1").get())
        // One attempt keeps the old behaviour; a throwing handshake is a miss, never a crash.
        assertEquals("cf=1/3", CloudflareProbe(handshake = { ip, _, _ -> ip == "1.1.1.1" }).probe(timeoutMs = 100, attempts = 1).label)
        assertEquals("cf=0/3", CloudflareProbe(handshake = { _, _, _ -> error("boom") }).probe(timeoutMs = 100).label)
    }

    @Test fun cloudflareProbeRunsEdgesInParallel() {
        val start = System.currentTimeMillis()
        val slow = CloudflareProbe(handshake = { _, _, _ -> Thread.sleep(300); true }).probe(timeoutMs = 1000)
        assertEquals("cf=3/3", slow.label)
        assertTrue(System.currentTimeMillis() - start < 800)
    }

    // ---- failure reasons ----

    @Test fun failureClassification() {
        assertEquals(FailureCode.WINTUN_MISSING, FailureClassifier.classify("sing-box.exe", 1, listOf("FATAL[0000] start service: start inbound/tun[tun-in]: load wintun: cannot find wintun.dll"), false).code)
        assertEquals(FailureCode.TUN_ACCESS_DENIED, FailureClassifier.classify("sing-box.exe", 1, listOf("FATAL configure tun interface: Access is denied."), false).code)
        assertEquals(FailureCode.LANTERN_NO_ROUTE, FailureClassifier.classify("radiance.exe", 1, listOf("Radiance could not start a Lantern route"), false).code)
        assertEquals(FailureCode.PORT_IN_USE, FailureClassifier.classify("radiance.exe", 1, listOf("Radiance loopback port is already in use"), false).code)
        assertEquals(FailureCode.PSIPHON_NO_TUNNEL, FailureClassifier.classify("psiphon.exe", null, emptyList(), true).code)
        val crash = FailureClassifier.classify("psiphon.exe", 2, listOf("x", "panic: boom"), false)
        assertEquals(FailureCode.ENGINE_CRASHED, crash.code); assertTrue(crash.detail.contains("panic: boom"))
        assertEquals(FailureCode.TLS_FAILED, FailureClassifier.fromVerification(javax.net.ssl.SSLHandshakeException("x")).code)
        assertEquals(FailureCode.NO_TRAFFIC, FailureClassifier.fromVerification(IOException("SOCKS: connect failed")).code)
    }

    // ---- traffic verification ----

    @Test fun traceParsing() {
        val t = TraceParser.parse("fl=1\nh=www.cloudflare.com\nip=203.0.113.9\nts=1\nloc=DE\ncolo=FRA\n")!!
        assertEquals("203.0.113.9", t.ip); assertEquals("DE", t.country); assertEquals("FRA", t.colo)
        assertNull(TraceParser.parse("<html>blocked</html>"))
        assertNull(TraceParser.parse("ip=<script>"))
        assertNull(TraceParser.parse("ip=1.2.3.4\nloc=Germany").let { it?.country })
    }

    @Test fun verifierTriesEachTargetAndNeedsAnAddress() {
        var calls = 0
        val v = TrafficVerifier(listOf("a" to "/t", "b" to "/t"))
        val r = v.attempt("socks") { host, _ -> calls++; if (host == "a") throw IOException("reset") else "ip=198.51.100.1\nloc=NL" }
        assertTrue(r.isSuccess); assertEquals(2, calls); assertEquals("NL", r.getOrThrow().country); assertEquals("socks", r.getOrThrow().via)
        assertTrue(v.attempt("x") { _, _ -> "no address" }.isFailure)
    }

    @Test fun dechunk() {
        assertEquals("ip=1.2.3.4\nloc=DE", MiniHttps.dechunk("a\r\nip=1.2.3.4\r\n7\r\n\nloc=DE\r\n0\r\n\r\n"))
    }

    @Test fun socks5HandshakeWithPasswordAgainstAFakeProxy() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val seen = StringBuilder()
        val t = thread {
            server.accept().use { s ->
                val i = s.getInputStream(); val o = s.getOutputStream()
                val greet = Socks5.readN(i, 2); Socks5.readN(i, greet[1].toInt())
                o.write(byteArrayOf(5, 2))
                Socks5.readN(i, 1); val ul = Socks5.readN(i, 1)[0].toInt(); val u = String(Socks5.readN(i, ul))
                val pl = Socks5.readN(i, 1)[0].toInt(); val p = String(Socks5.readN(i, pl))
                seen.append("$u:$p")
                o.write(byteArrayOf(1, 0))
                val head = Socks5.readN(i, 4); val hl = Socks5.readN(i, 1)[0].toInt(); val host = String(Socks5.readN(i, hl)); Socks5.readN(i, 2)
                seen.append("|${head[1]}|$host")
                o.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                o.write("pong".toByteArray()); o.flush()
            }
        }
        Socks5.connect(server.localPort, "example.com", 443, "user", "pass", 5000).use { s ->
            assertEquals("pong", String(Socks5.readN(s.getInputStream(), 4)))
        }
        t.join(5000); server.close()
        assertEquals("user:pass|1|example.com", seen.toString())
    }

    // ---- helper IPC ----

    @Test fun ipcRoundTripAndTokenCheck() {
        val token = IpcCodec.newToken()
        assertEquals(64, token.length)
        var lastConnect: ConnectRequest? = null
        val server = IpcServer(token, { req ->
            if (req.op == IpcOp.CONNECT) lastConnect = req.connect
            IpcResponse(true, status = HelperStatus(state = if (req.op == IpcOp.CONNECT) TunnelState.CONNECTING else TunnelState.IDLE, helperVersion = "t"))
        }).start()
        server.use {
            val client = IpcClient(server.port, token)
            assertEquals(TunnelState.IDLE, client.call(IpcOp.STATUS).status!!.state)
            val r = client.call(IpcOp.CONNECT, ConnectRequest(smart = false, pick = Candidate(EngineId.LANTERN), killSwitch = true))
            assertEquals(TunnelState.CONNECTING, r.status!!.state)
            assertEquals(Candidate(EngineId.LANTERN), lastConnect!!.pick); assertTrue(lastConnect!!.killSwitch)
            val bad = IpcClient(server.port, "0".repeat(64)).call(IpcOp.STATUS)
            assertFalse(bad.ok); assertEquals("unauthorized", bad.error); assertNull(bad.status)
        }
    }

    @Test fun ipcRejectsGarbageAndShortTokens() {
        val token = IpcCodec.newToken()
        IpcServer(token, { IpcResponse(true) }).start().use { server ->
            Socket(InetAddress.getLoopbackAddress(), server.port).use { s ->
                s.getOutputStream().write("not json\n".toByteArray())
                val line = s.getInputStream().bufferedReader().readLine()
                assertTrue(line.contains("bad request"))
            }
        }
        assertTrue(runCatching { IpcServer("short", { IpcResponse(true) }) }.isFailure)
        assertTrue(IpcCodec.tokenMatches("abc", "abc")); assertFalse(IpcCodec.tokenMatches("abc", "abd"))
    }
}
