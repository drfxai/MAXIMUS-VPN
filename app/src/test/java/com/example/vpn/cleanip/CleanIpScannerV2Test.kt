package com.example.vpn.cleanip

import com.example.data.model.VlessProfile
import com.example.vpn.cleanip.CdnEdgeScanner.Edge
import com.example.vpn.cleanip.CdnEdgeScanner.Handshake
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.random.Random

/** Clean-IP scanner v2: IPv6 ranges, adaptive narrowing, jitter, the HTTP/colo stage, deadlines, apply and export. */
class CleanIpScannerV2Test {
    private fun ok(tcp: Long, tls: Long) = Handshake(tcp, tls, true)

    private fun cfg(id: String, transport: String = "ws", address: String = "edge.example.com", sni: String = "edge.example.com",
                    host: String = sni, port: Int = 443) = VlessProfile(
        id = id, name = id, address = address, port = port, uuid = "11111111-1111-1111-1111-11111111111" + id.last(),
        transport = transport, security = "tls", sni = sni, host = host, path = "/$id"
    )

    @Test fun ipv6ParsingFormattingAndRanges() {
        val n = CdnRanges.ipv6("2606:4700:0:0:0:0:6810:85e5")
        assertNotNull(n)
        assertEquals("2606:4700::6810:85e5", CdnRanges.format6(n!!))
        assertEquals(n, CdnRanges.ipv6("[2606:4700::6810:85e5]"))
        assertEquals("::1", CdnRanges.format6(CdnRanges.ipv6("::1")!!))
        assertNull(CdnRanges.ipv6("104.16.0.1"))
        assertNull(CdnRanges.ipv6("2606:4700::1::2"))
        assertNull(CdnRanges.ipv6("example.com"))
        assertNull(CdnRanges.ipv6("2606:47000::1"))
        assertTrue(CdnRanges.isIp("2606:4700::1"))
        assertTrue(CdnRanges.isIp("104.16.0.1"))
        assertFalse(CdnRanges.isIp("edge.example.com"))
        Cdn.CLOUDFLARE.ranges6.forEach { assertNotNull(it, CdnRanges.parse6(it)) }
        assertEquals(Cdn.CLOUDFLARE, CdnRanges.cdnOf("2606:4700:3030::ac43:a1b2"))
        assertEquals(Cdn.CLOUDFLARE, CdnRanges.cdnOf("2a06:98c7::1"))
        assertNull(CdnRanges.cdnOf("2001:4860:4860::8888"))
        // IPv4 classification is unchanged.
        assertEquals(Cdn.CLOUDFLARE, CdnRanges.cdnOf("104.18.0.8"))
    }

    @Test fun ipv6SamplesStayInsideCloudflareAndSpreadOverRanges() {
        val s = CdnRanges.sample6(Cdn.CLOUDFLARE, 14, Random(11))
        assertEquals(14, s.size)
        assertEquals(s.size, s.distinct().size)
        s.forEach { assertEquals(it, Cdn.CLOUDFLARE, CdnRanges.cdnOf(it)) }
        val ranges = s.map { ip -> Cdn.CLOUDFLARE.ranges6.first { CdnRanges.contains6(it, CdnRanges.ipv6(ip)!!) } }.distinct()
        assertEquals(Cdn.CLOUDFLARE.ranges6.size, ranges.size)
        assertTrue(CdnRanges.sample6(Cdn.FASTLY, 5).isEmpty())
        // IPv6 addresses are grouped by /48 when spreading.
        val d = CdnRanges.diverse(listOf("2606:4700:1::1", "2606:4700:1::2", "2606:4700:2::1"))
        assertEquals(listOf("2606:4700:1::1", "2606:4700:2::1", "2606:4700:1::2"), d)
    }

    @Test fun interleaveSpreadsTheSecondListThroughTheFirst() {
        val a = (1..8).map { "a$it" }
        val b = listOf("b1", "b2")
        val out = CdnRanges.interleave(a, b)
        assertEquals(10, out.size)
        assertEquals((a + b).toSet(), out.toSet())
        assertTrue("b1 early: $out", out.indexOf("b1") in 1..4)
        assertTrue("b2 later: $out", out.indexOf("b2") in 5..9)
        assertEquals(a, CdnRanges.interleave(a, emptyList()))
        assertEquals(b, CdnRanges.interleave(emptyList(), b))
    }

    @Test fun neighboursStayInTheWinnersBlockAndCdn() {
        val n = CdnRanges.neighbours(Cdn.CLOUDFLARE, listOf("104.16.5.10"), 10, Random(2), exclude = setOf("104.16.5.11"))
        assertEquals(10, n.size)
        n.forEach { assertEquals("104.16.5", CdnRanges.prefix24(it)); assertEquals(Cdn.CLOUDFLARE, CdnRanges.cdnOf(it)) }
        assertFalse("104.16.5.10" in n)
        assertFalse("104.16.5.11" in n)
        // Single-address lists have no known neighbours.
        assertTrue(CdnRanges.neighbours(Cdn.GCORE, listOf("92.223.124.10"), 5, Random(1)).isEmpty())
        // An address outside the CDN gives nothing.
        assertTrue(CdnRanges.neighbours(Cdn.CLOUDFLARE, listOf("8.8.8.8"), 5, Random(1)).isEmpty())
        // IPv6 neighbours share the winner's /112.
        val v6 = CdnRanges.neighbours(Cdn.CLOUDFLARE, listOf("2606:4700:3030::ac43:1"), 4, Random(3))
        assertEquals(4, v6.size)
        v6.forEach { assertTrue(it, it.startsWith("2606:4700:3030::ac43:")) }
    }

    @Test fun jitterAndLossCountInTheScore() {
        val steady = Edge("104.16.0.1", Cdn.CLOUDFLARE, listOf(ok(40, 60), ok(41, 60), ok(40, 61)))
        val jumpy = Edge("104.16.0.2", Cdn.CLOUDFLARE, listOf(ok(10, 30), ok(40, 61), ok(150, 200)))
        assertEquals(101L, steady.medianMs)
        assertEquals(101L, jumpy.medianMs)
        assertEquals(1L, steady.jitterMs)
        assertEquals(310L, jumpy.jitterMs)
        assertEquals(listOf("104.16.0.1", "104.16.0.2"), CdnEdgeScanner.rank(listOf(jumpy, steady)).map { it.ip })
        val lossy = Edge("104.16.0.3", Cdn.CLOUDFLARE, listOf(ok(40, 60), Handshake(40, null)))
        assertEquals(50, lossy.lossPercent)
        assertNull(lossy.jitterMs)
    }

    @Test fun adaptiveNarrowingFindsMoreCleanNeighbours() = runBlocking {
        val tried = Collections.synchronizedList(mutableListOf<String>())
        val scanner = CdnEdgeScanner(handshake = { ip, _, _, _ ->
            tried += ip
            if (CdnRanges.prefix24(ip) == "104.16.5") ok(10, 20) else Handshake(null, null)
        }, download = { _, _, _, _ -> null }, random = Random(4), concurrency = 2, trace = { _, _, _, _, _, _ -> null })
        val plain = scanner.scan(Cdn.CLOUDFLARE, "a.example.com", preferred = listOf("104.16.5.10"), samples = 10, enough = 100)
        assertEquals(1, plain.size)
        val narrowed = scanner.scan(Cdn.CLOUDFLARE, "a.example.com", preferred = listOf("104.16.5.10"), samples = 10, enough = 100, narrow = 6)
        assertEquals(7, narrowed.size)
        assertTrue(narrowed.all { CdnRanges.prefix24(it.ip) == "104.16.5" })
    }

    @Test fun httpStageSinksEdgesThatCarryNoDataAndReadsTheColo() = runBlocking {
        val scanner = CdnEdgeScanner(
            handshake = { ip, _, _, _ -> when (ip) { "104.16.0.1" -> ok(5, 10); "104.16.0.2" -> ok(20, 30); else -> Handshake(null, null) } },
            download = { _, _, _, _ -> null }, random = Random(1), concurrency = 1,
            trace = { ip, _, _, host, _, _ ->
                assertEquals("cdn.example.com", host)
                if (ip == "104.16.0.1") EdgeTrace.Trace(40, null, null, false) else EdgeTrace.Trace(60, 200, "FRA", true)
            })
        val stages = Collections.synchronizedSet(mutableSetOf<CdnEdgeScanner.Stage>())
        val edges = scanner.scan(Cdn.CLOUDFLARE, "a.example.com", preferred = listOf("104.16.0.1", "104.16.0.2"), samples = 0,
            enough = 100, host = "cdn.example.com", traceTop = 2, onProgress = { stages += it.stage })
        assertEquals(listOf("104.16.0.2", "104.16.0.1"), edges.map { it.ip })
        assertEquals("FRA", edges.first().colo)
        assertEquals(false, edges.last().dataOk)
        assertTrue(CdnEdgeScanner.Stage.HANDSHAKE in stages)
        assertTrue(CdnEdgeScanner.Stage.TRACE in stages)
    }

    @Test fun preferredColosRankFirst() {
        val fra = Edge("104.16.0.1", Cdn.CLOUDFLARE, listOf(ok(60, 60)), trace = EdgeTrace.Trace(100, 200, "FRA", true))
        val ist = Edge("104.16.0.2", Cdn.CLOUDFLARE, listOf(ok(20, 20)), trace = EdgeTrace.Trace(50, 200, "IST", true))
        assertEquals(listOf("104.16.0.2", "104.16.0.1"), CdnEdgeScanner.rank(listOf(fra, ist)).map { it.ip })
        assertEquals(listOf("104.16.0.1", "104.16.0.2"), CdnEdgeScanner.rank(listOf(ist, fra), setOf("fra")).map { it.ip })
    }

    @Test fun deadlineStopsStartingNewAddresses() = runBlocking {
        var now = 0L
        var calls = 0
        val scanner = CdnEdgeScanner(handshake = { _, _, _, _ -> calls++; now += 1_000; Handshake(null, null) },
            download = { _, _, _, _ -> null }, random = Random(6), concurrency = 1, clock = { now })
        scanner.scan(Cdn.CLOUDFLARE, "a.example.com", samples = 40, enough = 100, deadlineMs = 5_000)
        assertTrue("calls $calls", calls in 5..6)
    }

    @Test fun ipv6SamplesAreProbedWhenAskedFor() = runBlocking {
        val tried = Collections.synchronizedList(mutableListOf<String>())
        val scanner = CdnEdgeScanner(handshake = { ip, _, _, _ -> tried += ip; ok(10, 20) },
            download = { _, _, _, _ -> null }, random = Random(8), concurrency = 1)
        val edges = scanner.scan(Cdn.CLOUDFLARE, "a.example.com", samples = 6, enough = 100, ipv6Samples = 3)
        assertEquals(3, tried.filter { it.contains(':') }.distinct().size)
        assertTrue(edges.any { it.isIpv6 })
        assertEquals(0, CdnEdgeScanner(handshake = { ip, _, _, _ -> tried += ip; ok(1, 1) }, random = Random(1))
            .scan(Cdn.CLOUDFLARE, "a.example.com", samples = 4, enough = 100).count { it.isIpv6 })
    }

    @Test fun traceParsing() {
        assertEquals("FRA", EdgeTrace.coloFromTrace("fl=12f\nh=a.example.com\nip=1.2.3.4\ncolo=fra\nloc=IR\n"))
        assertNull(EdgeTrace.coloFromTrace("h=a\nloc=IR\n"))
        assertEquals("AMS", EdgeTrace.coloFromHeaders(mapOf("CF-RAY" to "8f1c2a3b4c5d6e7f-AMS")))
        assertEquals("FRA", EdgeTrace.coloFromHeaders(mapOf("x-amz-cf-pop" to "FRA56-P5")))
        assertEquals("IST", EdgeTrace.coloFromHeaders(mapOf("x-served-by" to "cache-fra-eddf8230045-FRA, cache-ist-1234-IST")))
        assertEquals("DE", EdgeTrace.coloFromHeaders(mapOf("server" to "BunnyCDN-DE1-1052")))
        assertEquals("DE", EdgeTrace.coloFromHeaders(mapOf("x-77-pop" to "frankfurtDE")))
        assertNull(EdgeTrace.coloFromHeaders(mapOf("server" to "nginx")))
        val ok = EdgeTrace.judge("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\ncf-ray: 1-DXB\r\n\r\nfl=1\ncolo=IST\n", 80)
        assertEquals(200, ok.status)
        assertEquals("IST", ok.colo)
        assertTrue(ok.dataOk)
        val none = EdgeTrace.judge("", 900)
        assertFalse(none.dataOk)
        assertNull(none.status)
        val forbidden = EdgeTrace.judge("HTTP/1.1 403 Forbidden\r\nserver: cloudflare\r\ncf-ray: 2-FRA\r\n\r\n", 50)
        assertTrue("any HTTP answer proves data flows", forbidden.dataOk)
        assertEquals("FRA", forbidden.colo)
        assertTrue(EdgeTrace.request(Cdn.CLOUDFLARE, "a.example.com\r\nX-Evil: 1").split("\r\n").none { it.startsWith("X-Evil") })
        assertTrue(EdgeTrace.request(Cdn.CLOUDFLARE, "a.example.com").startsWith("GET /cdn-cgi/trace HTTP/1.1\r\nHost: a.example.com\r\n"))
        assertTrue(EdgeTrace.request(Cdn.FASTLY, "a.example.com").startsWith("GET / HTTP/1.1"))
        assertEquals("🇩🇪", EdgeTrace.flag("FRA"))
        assertEquals("🌐", EdgeTrace.flag("ZZZ"))
        assertEquals("🌐", EdgeTrace.flag(null))
    }

    @Test fun finderPassesV2OptionsAndKeepsEdgeDetails() = runBlocking {
        var saved: String? = null
        val cache = CleanIpCache({ saved }, { saved = it })
        val scanner = CdnEdgeScanner(handshake = { _, _, _, _ -> ok(10, 20) }, download = { _, _, _, _ -> null }, random = Random(9),
            concurrency = 1, trace = { _, _, _, _, _, _ -> EdgeTrace.Trace(30, 200, "AMS", true) })
        val finder = CdnCleanIpFinder(cache, scanner, detect = { SniProxyDetector.Verdict(false, true, emptyList()) })
        val p = cfg("a", transport = "xhttp", address = "104.16.1.1")
        val f = finder.find(p, "wifi:x", "IR", checkProxy = false, samples = 6, traceTop = 3, ipv6Samples = 2)
        assertTrue(f.ips.isNotEmpty())
        assertEquals(f.ips.toSet(), f.edges.map { it.ip }.toSet())
        assertTrue(f.edges.any { it.colo == "AMS" })
        // Cached IPv6 addresses survive the cache.
        assertTrue(cache.best("wifi:x", Cdn.CLOUDFLARE, "edge.example.com").containsAll(f.ips))
        // A fresh scan ignores the cache.
        assertFalse(finder.find(p, "wifi:x", "IR", checkProxy = false, samples = 2, fresh = true).fromCache)
        assertTrue(finder.find(p, "wifi:x", "IR", checkProxy = false).fromCache)
    }

    @Test fun matchingConfigsShareTheOriginAndGetDiverseEdges() {
        val scanned = cfg("a")
        val sameOrigin = cfg("b", transport = "xhttp", address = "104.16.9.9")
        val otherHost = cfg("c", host = "other.example.com")
        val otherPort = cfg("d", port = 8443)
        val reality = cfg("e").copy(security = "reality")
        val copy = cfg("f").copy(name = "⚡ [CF-Optimized] f")
        val all = listOf(scanned, sameOrigin, otherHost, otherPort, reality, copy)
        val m = CleanIpApply.matching(all, scanned, isCopy = { it.name.startsWith("⚡") })
        assertEquals(listOf("a", "b"), m.map { it.id })
        assertTrue(CleanIpApply.matching(all, null).isEmpty())
        val a = CleanIpApply.assign(m, listOf("104.16.1.1", "104.16.1.2", "104.17.2.2", "nope"))
        assertEquals(listOf("104.16.1.1", "104.17.2.2"), a.map { it.second })
        assertTrue(CleanIpApply.assign(m, emptyList()).isEmpty())
    }

    @Test fun exportFormats() {
        assertEquals("104.16.1.1\n2606:4700::1", CleanIpExport.plain(listOf(" 104.16.1.1", "2606:4700::1", "104.16.1.1", "")))
        val csv = CleanIpExport.csv(listOf(
            CleanIpExport.Row("104.16.1.1", 120, 8, 0.0, 2048, "FRA", "A", true),
            CleanIpExport.Row("2606:4700::1", 200, 0, 33.3, 0, null, "B", false)
        )).lines()
        assertEquals(CleanIpExport.CSV_HEADER, csv[0])
        assertEquals("104.16.1.1,120,8,0,2048,FRA,A,yes", csv[1])
        assertEquals("2606:4700::1,200,0,33,0,,B,no", csv[2])
    }
}
