package com.drfxai.maximus.core

import com.drfxai.maximus.core.quality.RealPathProber
import com.drfxai.maximus.core.quality.Via
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress

class PreflightAndIpv6Test {
    private fun rules(c: JsonObject) = c["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
    private fun indexOf(c: JsonObject, pred: (JsonObject) -> Boolean) = rules(c).indexOfFirst(pred)
    private val isV6Reject: (JsonObject) -> Boolean = { it["ip_cidr"]?.jsonArray?.map { e -> e.jsonPrimitive.content } == listOf("::/0") && it["action"]?.jsonPrimitive?.content == "reject" }
    private val isQuicReject: (JsonObject) -> Boolean = { it["network"]?.jsonPrimitive?.content == "udp" && it["port"]?.jsonPrimitive?.content == "443" && it["action"]?.jsonPrimitive?.content == "reject" }
    private val node = buildJsonObject { put("type", "vless"); put("server", "203.0.113.7"); put("server_port", 443); put("uuid", "00000000-0000-4000-8000-000000000000") }

    private fun fixture(name: String, c: JsonObject) {
        val dir = System.getProperty("maximus.singboxFixtures") ?: return
        File(dir).mkdirs(); File(dir, "$name.json").writeText(SingBoxConfig.render(c))
    }

    @Test fun lanternTunRefusesIpv6AndQuicBeforeRoutingAndAnswersIpv4Only() {
        val c = SingBoxConfig.tun(Upstream.Socks(1080, "u", "p"), bypassProcesses = listOf("radiance.exe"))
        fixture("tun-lantern-ipv4-guards", c)
        assertEquals("ipv4_only", c["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
        val private = indexOf(c) { it["ip_is_private"] != null }
        val v6 = indexOf(c, isV6Reject); val quic = indexOf(c, isQuicReject)
        assertTrue(private >= 0 && v6 > private && quic > v6)
        // The TUN still takes IPv6 (nothing leaves beside it), it is refused inside.
        val addr = c["inbounds"]!!.jsonArray.first { it.jsonObject["type"]!!.jsonPrimitive.content == "tun" }.jsonObject["address"]!!.jsonArray
        assertTrue(addr.any { ':' in it.jsonPrimitive.content })
    }

    @Test fun personalConfigTunRefusesQuicAndIpv6Too() {
        val c = SingBoxConfig.tun(Upstream.Node(node))
        fixture("tun-node-ipv4-guards", c)
        assertTrue(indexOf(c, isV6Reject) >= 0); assertTrue(indexOf(c, isQuicReject) >= 0)
        assertEquals("ipv4_only", c["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
    }

    @Test fun ipv6CapableUpstreamKeepsIpv6() {
        val c = SingBoxConfig.tun(Upstream.Node(node), ipv6 = true)
        assertEquals(-1, indexOf(c, isV6Reject)); assertTrue(indexOf(c, isQuicReject) >= 0)
        assertEquals("prefer_ipv4", c["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
    }

    @Test fun systemProxyAnswersIpv4Only() {
        val c = SingBoxConfig.systemProxy(Upstream.Socks(1080), 20808)
        assertEquals("ipv4_only", c["dns"]!!.jsonObject["strategy"]!!.jsonPrimitive.content)
    }

    @Test fun killSwitchHasNoGuardsButRejectsAll() {
        val c = SingBoxConfig.tun(Upstream.Block)
        assertEquals(-1, indexOf(c, isV6Reject))
        assertEquals("reject", rules(c).last()["action"]!!.jsonPrimitive.content)
    }

    // ---- preflight ----

    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun staleBlockPageAnswerFlushesDnsAndRetries() {
        var flushed = 0; var calls = 0; val fetched = ArrayList<String>()
        val answers = ArrayDeque(listOf(listOf(ip("10.10.34.35")), listOf(ip("142.250.1.1")), listOf(ip("142.250.1.2"))))
        val p = RealPathProber(resolve = { calls++; answers.removeFirst() }, fetch = { _, h, _, a, _ -> fetched += "$h@${a!!.hostAddress}" },
            sleep = {}, onStaleDns = { flushed++ })
        assertNull(p.preflightDetailed(Via.System))
        assertEquals(1, flushed)
        assertEquals(listOf("www.youtube.com@142.250.1.1", "www.gstatic.com@142.250.1.2"), fetched)
    }

    @Test fun persistentPrivateAnswerIsReportedWithReason() {
        val p = RealPathProber(resolve = { listOf(ip("10.10.34.36")) }, fetch = { _, _, _, _, _ -> }, sleep = {})
        val f = p.preflightDetailed(Via.System)
        assertNotNull(f); assertEquals("www.youtube.com", f!!.host); assertEquals(RealPathProber.STALE, f.reason)
    }

    @Test fun ipv6AnswerIsLoadedFirstLikeABrowser() {
        val order = ArrayList<String>()
        val p = RealPathProber(resolve = { listOf(ip("142.250.1.1"), ip("2607:f8b0:4005:80c::200e")) },
            fetch = { _, _, _, a, _ -> order += if (a is java.net.Inet6Address) "v6" else "v4"; if (a is java.net.Inet6Address) throw java.net.SocketTimeoutException("Read timed out") },
            sleep = {})
        val f = p.preflightDetailed(Via.System, attempts = 1)
        assertEquals("IPv6 timeout", f!!.reason)
        assertEquals(listOf("v6"), order)
    }

    @Test fun settlingTunnelIsNotAFailure() {
        var n = 0
        val p = RealPathProber(resolve = { listOf(ip("142.250.1.1")) }, fetch = { _, _, _, _, _ -> if (n++ == 0) throw IOException("Connection reset") }, sleep = {})
        assertNull(p.preflightDetailed(Via.System))
        assertEquals(3, n)
    }

    @Test fun socksPathLetsTheProxyResolve() {
        val seen = ArrayList<InetAddress?>()
        val p = RealPathProber(resolve = { error("must not resolve locally through SOCKS") }, fetch = { _, _, _, a, _ -> seen += a }, sleep = {})
        assertNull(p.preflightDetailed(Via.Socks(1080)))
        assertEquals(listOf<InetAddress?>(null, null), seen)
    }

    @Test fun bogusAddresses() {
        listOf("10.10.34.35", "192.168.1.1", "127.0.0.1", "0.0.0.0", "100.64.0.1", "169.254.1.1", "fd00::1", "fe80::1", "::1")
            .forEach { assertTrue(it, RealPathProber.isBogus(ip(it))) }
        listOf("142.250.1.1", "2607:f8b0:4005:80c::200e", "1.1.1.1").forEach { assertFalse(it, RealPathProber.isBogus(ip(it))) }
    }

    @Test fun reasons() {
        assertEquals("timeout", RealPathProber.reason(java.net.SocketTimeoutException("Read timed out")))
        assertEquals("connection reset", RealPathProber.reason(java.net.SocketException("Connection reset")))
        assertEquals("HTTP 403", RealPathProber.reason(IOException("HTTP: HTTP/1.1 403 Forbidden")))
    }
}
