package com.example.vpn.verify

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * TLS_FAILING: a session must not read "verified" when plain HTTP through the TUN passes while every HTTPS request from
 * other apps fails (Serverless Direct, 2026-12-03).
 */
class TunTlsFailingTest {
    private val closeables = mutableListOf<AutoCloseable>()
    @After fun stop() { closeables.forEach { runCatching { it.close() } } }

    private fun ends(kind: TunForwardMeter.FlowKind, ok: Boolean, destinations: Int, count: Int, from: Long = 1) =
        (0 until count).map { TunForwardMeter.FlowEnd(from + it, kind, ok, it % destinations) }

    private fun window(ended: List<TunForwardMeter.FlowEnd>, windowMs: Long = 40_000, down: Long = 64 * 1024, flows: Int = 10) =
        TunForwardMeter.Snapshot(at = windowMs, startedAt = 0, downBytes = down, upBytes = flows * 300L + 8_192, flows = flows,
            activeFlows = 0, dataFlows = 2, engineUnreachable = 0, resets = 0, ended = ended)

    @Test fun failingHttpsWinsOverThe32KbOfPlainHttp() {
        val w = window(ends(TunForwardMeter.FlowKind.TLS, ok = false, destinations = 3, count = 5))
        assertEquals(TunForwarded.State.TLS_FAILING, TunForwarded.verdict(w))
        assertTrue(TunForwarded.deviceRouteDead(TunForwarded.State.TLS_FAILING))
        assertTrue(TunForwarded.describe(w).contains("HTTPS 0/5 answered"))
        assertEquals("5", TunForwarded.attributes(w)["tls.ended"])
    }

    @Test fun oneAnsweredHttpsFlowOrTooFewDestinationsIsNotFailing() {
        val failed = ends(TunForwardMeter.FlowKind.TLS, ok = false, destinations = 3, count = 5)
        val oneOk = failed + TunForwardMeter.FlowEnd(99, TunForwardMeter.FlowKind.TLS, true, 7)
        assertEquals(TunForwarded.State.VERIFIED, TunForwarded.verdict(window(oneOk)))
        // Retries to one or two sites: one broken site, not a broken path.
        assertEquals(TunForwarded.State.VERIFIED,
            TunForwarded.verdict(window(ends(TunForwardMeter.FlowKind.TLS, ok = false, destinations = 2, count = 6))))
        // Too early to judge.
        assertEquals(TunForwarded.State.VERIFIED, TunForwarded.verdict(window(failed, windowMs = 20_000)))
    }

    @Test fun dnsOverTcpThatNeverAnswersWithNoHttpsAnswerIsFailing() {
        val w = window(ends(TunForwardMeter.FlowKind.DNS, ok = false, destinations = 1, count = 3))
        assertEquals(TunForwarded.State.TLS_FAILING, TunForwarded.verdict(w))
    }

    @Test fun verifiedIsFinalOnlyAfterAnHttpsAnswerOrTheHttpsWindow() {
        val early = window(emptyList(), windowMs = 10_000)
        assertEquals(TunForwarded.State.VERIFIED, TunForwarded.verdict(early))
        assertFalse(TunForwarded.verifiedSettled(early))
        assertTrue(TunForwarded.verifiedSettled(window(emptyList(), windowMs = TunForwarded.TLS_FAILING_MIN_WINDOW_MS)))
        assertTrue(TunForwarded.verifiedSettled(window(listOf(TunForwardMeter.FlowEnd(1, TunForwardMeter.FlowKind.TLS, true, 1)),
            windowMs = 5_000)))
    }

    @Test fun aWindowKeepsOnlyTheFlowsThatEndedInIt() {
        val before = window(ends(TunForwardMeter.FlowKind.TLS, ok = true, destinations = 1, count = 2), windowMs = 1_000)
        val later = window(before.ended + ends(TunForwardMeter.FlowKind.TLS, ok = false, destinations = 3, count = 4, from = 3))
        val w = later - before
        assertEquals(4, w.tlsEnded)
        assertEquals(0, w.tlsOk)
        assertEquals(3, w.tlsFailedDestinations)
    }

    @Test fun flowsAreClassifiedByTheirSocksPort() {
        val tls = SocksRequestSniffer.Destination(port = 443, key = 1, requestEnd = 20)
        assertNull("nothing sent past the request: not judged", TunForwardMeter.classify(tls, 20, 0))
        assertEquals(TunForwardMeter.FlowKind.TLS, TunForwardMeter.classify(tls, 600, 10)!!.first)
        assertFalse(TunForwardMeter.classify(tls, 600, 10)!!.second)
        assertTrue(TunForwardMeter.classify(tls, 600, 4_000)!!.second)
        assertEquals(TunForwardMeter.FlowKind.DNS, TunForwardMeter.classify(tls.copy(port = 53), 60, 200)!!.first)
        assertEquals(TunForwardMeter.FlowKind.OTHER, TunForwardMeter.classify(tls.copy(port = 80), 300, 1)!!.first)
        assertNull(TunForwardMeter.classify(null, 600, 4_000))
    }

    @Test fun theSnifferReadsTheConnectDestinationWithAndWithoutAuth() {
        val connect = byteArrayOf(5, 1, 0, 3, 11) + "example.com".toByteArray() + byteArrayOf(1, 0xbb.toByte())
        val plain = byteArrayOf(5, 1, 0) + connect
        val p = SocksRequestSniffer.parse(plain) as SocksRequestSniffer.Parse.Done
        assertEquals(443, p.destination.port)
        assertEquals(plain.size, p.destination.requestEnd)
        val auth = byteArrayOf(5, 1, 2, 1, 1, 'u'.code.toByte(), 1, 'p'.code.toByte()) + connect
        val a = SocksRequestSniffer.parse(auth) as SocksRequestSniffer.Parse.Done
        assertEquals(443, a.destination.port)
        assertEquals("the key does not depend on the credentials", p.destination.key, a.destination.key)
        assertEquals(SocksRequestSniffer.Parse.NeedMore, SocksRequestSniffer.parse(plain.copyOf(plain.size - 1)))
        assertEquals(SocksRequestSniffer.Parse.Invalid, SocksRequestSniffer.parse(byteArrayOf(4, 1)))
        // Fed in pieces.
        val s = SocksRequestSniffer()
        s.feed(plain, 0, 4)
        assertFalse(s.done)
        s.feed(plain, 4, plain.size - 4)
        assertEquals(443, s.result!!.port)
    }

    @Test fun theMeterRecordsAnHttpsFlowThatGotNoAnswer() {
        val engine = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { closeables += it }
        val greeting = byteArrayOf(5, 1, 0)
        val request = byteArrayOf(5, 1, 0, 1, 192.toByte(), 0, 2, 1, 1, 0xbb.toByte())
        val hello = ByteArray(300) { 0x16 }
        thread(isDaemon = true) {
            val c = runCatching { engine.accept() }.getOrNull() ?: return@thread
            c.use { s ->
                java.io.DataInputStream(s.getInputStream()).readFully(ByteArray(greeting.size + request.size + hello.size))
                // SOCKS replies only, then the far side closes: no TLS answer.
                s.getOutputStream().write(byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                s.getOutputStream().flush()
            }
        }
        val meter = TunForwardMeter.start(engine.localPort)!!
        closeables += meter
        Socket("127.0.0.1", meter.port).use { s ->
            s.soTimeout = 5_000
            s.getOutputStream().write(greeting + request + hello)
            s.getOutputStream().flush()
            s.getInputStream().readBytes()
        }
        val deadline = System.currentTimeMillis() + 5_000
        var snap = meter.snapshot()
        while (System.currentTimeMillis() < deadline && snap.tlsEnded < 1) {
            Thread.sleep(50)
            snap = meter.snapshot()
        }
        assertEquals(1, snap.tlsEnded)
        assertEquals(0, snap.tlsOk)
    }
}
