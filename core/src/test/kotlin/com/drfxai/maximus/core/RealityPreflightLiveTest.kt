package com.drfxai.maximus.core

import com.drfxai.maximus.core.link.ParseResult
import com.drfxai.maximus.core.link.ShareLinkParser
import com.drfxai.maximus.core.quality.RealPathProber
import com.drfxai.maximus.core.quality.Via
import com.drfxai.maximus.core.singbox.SingBoxConfig
import com.drfxai.maximus.core.singbox.Upstream
import com.drfxai.maximus.core.verify.TrafficVerifier
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket

/**
 * Live: a VLESS REALITY (xtls-rprx-vision) share link, parsed and rendered by core exactly as the app does, run by a
 * real sing-box against a local REALITY server (scripts/windows/reality-preflight-live.sh, CI), then the real-path
 * preflight and the IPv6 guard through it. Skipped unless MAXIMUS_SINGBOX and MAXIMUS_LIVE_REALITY_LINK are set.
 */
class RealityPreflightLiveTest {
    @Test fun realityNodePassesPreflightAndIpv6IsRefusedAtOnce() {
        val sb = System.getenv("MAXIMUS_SINGBOX"); val link = System.getenv("MAXIMUS_LIVE_REALITY_LINK")
        assumeTrue(!sb.isNullOrEmpty() && !link.isNullOrEmpty())
        val node = (ShareLinkParser.parse(link!!) as ParseResult.Ok).node
        val port = ServerSocket(0).use { it.localPort }
        val base = SingBoxConfig.systemProxy(Upstream.Node(node.outbound), port)
        // The TUN's guards on the proxy inbound (a TUN needs admin): IPv6 refused, QUIC refused.
        val route = base["route"]!!.jsonObject
        val rules = JsonArray(route["rules"]!!.jsonArray + SingBoxConfig.tunGuards(ipv6 = false))
        val cfg = JsonObject(base + ("route" to JsonObject(route + ("rules" to rules))))
        val dir = File(System.getProperty("java.io.tmpdir"), "reality-live-${System.nanoTime()}").apply { mkdirs() }
        val f = File(dir, "client.json").apply { writeText(SingBoxConfig.render(cfg)) }
        val p = ProcessBuilder(sb, "run", "-c", f.absolutePath, "-D", dir.absolutePath, "--disable-color").redirectErrorStream(true)
            .redirectOutput(File(dir, "client.log")).start()
        try {
            Thread.sleep(2500)
            assertTrue("sing-box client exited: " + File(dir, "client.log").readText().takeLast(800), p.isAlive)
            assertTrue(TrafficVerifier().viaSocks(port, null, null).isSuccess)
            assertNull(RealPathProber().preflightDetailed(Via.Socks(port)))
            // An IPv6 destination (Google DNS's IPv6 literal) is refused within a moment, not left to hang.
            val t0 = System.currentTimeMillis()
            val r = runCatching { RealPathProber.realFetch(Via.Socks(port), "2001:4860:4860::8888", "/", null, 10_000) }
            val dt = System.currentTimeMillis() - t0
            assertTrue("IPv6 should be refused", r.isFailure)
            assertTrue("IPv6 refusal took $dt ms", dt < 3000)
        } finally {
            p.destroy()
        }
    }
}
