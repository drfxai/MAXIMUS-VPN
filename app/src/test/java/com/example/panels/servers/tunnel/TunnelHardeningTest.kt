package com.example.panels.servers.tunnel

import com.example.panels.servers.ServerBinaries
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The hardened link (2026-12): 10 s health probes with Hysteria2 as the fallback, recycled XHTTP links,
 * rotating camouflage sites computed the same way by the app and both servers, the data-checking
 * watchdog and the Xray version both servers run.
 */
class TunnelHardeningTest {
    private val cert = "-----BEGIN CERTIFICATE-----\n" + "A".repeat(64) + "\n" + "B".repeat(40) + "==\n-----END CERTIFICATE-----"
    private val sites = listOf("www.microsoft.com", "www.apple.com", "dl.google.com", "www.samsung.com")

    private fun spec(hardened: Boolean = true, snis: List<String> = sites, rotation: Int = 24,
                     transports: Set<TunnelTransport> = TunnelTransport.entries.toSet()) = TunnelSpec(
        iranId = "ir", abroadId = "ab", transports = transports, rotationHours = rotation,
        seed = "00112233445566778899aabbccddeeff", avoidPorts = setOf(22, 443),
        fixedPorts = mapOf(TunnelTransport.REALITY to 31001, TunnelTransport.XHTTP to 31002, TunnelTransport.MUX to 31003),
        entryPort = 42001, entryUuid = "11111111-2222-4333-8444-555555555555", entrySni = "www.digikala.com",
        entryPublicKey = "Qjpp4Zp0kE1cvofhWqu_QoqZ_f_bhszCleWdklJqU3I", entryShortId = "a1b2c3d4",
        linkUuid = "66666666-7777-4888-9999-000000000000", exitSni = "www.microsoft.com",
        exitPublicKey = "l1IYwESWpLc7k1N7CzQ9a6gW_amt-Q8nNOXWZLDXT3Y", exitShortId = "0f0e0d0c",
        xhttpPath = "/a1b2c3d4e5f6", hyPort = 45000, hyAuth = "A".repeat(24), hyObfs = "b".repeat(24),
        hyCertPem = cert, hyLocalPort = 15000, reverseUuid = "77777777-8888-4999-aaaa-bbbbbbbbbbbb",
        rvProbePort = 15001, apiPort = 15002, tuning = true, watchdog = true, watchPort = 15003,
        exitSnis = snis, hardened = hardened
    )

    private fun fill(t: String, sni: String = "www.apple.com") =
        JSONObject(t.replace(TunnelConfigs.PORT, "30000").replace(TunnelConfigs.TAG, "t-x-1").replace(TunnelConfigs.SNI, sni))

    @Test fun settingsRoundTripAndOlderTunnelsStayAsTheyWere() {
        val s = spec()
        assertEquals(s, TunnelSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN)))
        val old = TunnelSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN) - "hardened" - "exitSnis")!!
        assertFalse(old.hardened); assertTrue(old.exitSnis.isEmpty()); assertFalse(old.rotatesSni)
        // An older tunnel writes the same base config as before: observatory + leastPing, one fixed site.
        val base = JSONObject(TunnelConfigs.iranBase(old))
        assertTrue(base.has("observatory")); assertFalse(base.has("burstObservatory"))
        assertEquals("leastPing", base.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0).getJSONObject("strategy").getString("type"))
        for (t in TunnelTransport.ROTATING) {
            assertFalse(TunnelConfigs.iranTemplate(old, "203.0.113.7", t).contains(TunnelConfigs.SNI))
            assertFalse(TunnelConfigs.abroadTemplate(old, t).contains(TunnelConfigs.SNI))
        }
        assertTrue(TunnelScripts.iranInstall(old, "amd64", "203.0.113.7", false, null).text.contains("SNIS=\"\""))
        // One site only: nothing to rotate.
        assertFalse(spec(snis = listOf("www.microsoft.com")).rotatesSni)
    }

    @Test fun fastProbesAndHysteriaOnlyAsTheFallback() {
        val base = JSONObject(TunnelConfigs.iranBase(spec()))
        val obs = base.getJSONObject("observatory")
        assertEquals("${TunnelConfigs.PROBE_INTERVAL_S}s", obs.getString("probeInterval"))
        assertEquals("t-", obs.getJSONArray("subjectSelector").getString(0))
        val balancer = base.getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals("leastPing", balancer.getJSONObject("strategy").getString("type"))
        val sel = balancer.getJSONArray("selector").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(listOf("t-reality", "t-xhttp", "t-mux", "t-rv"), sel)
        assertEquals("t-hy2", balancer.getString("fallbackTag"))
        // The rotate script must not move the fallback to a rotating port then.
        assertTrue(TunnelScripts.iranInstall(spec(), "amd64", "203.0.113.7", false, null).text.contains("FALLBACK=\n"))
        // Hysteria2 alone (spoof carrier) or no Hysteria2: everything races as before.
        val hyOnly = JSONObject(TunnelConfigs.iranBase(spec(transports = setOf(TunnelTransport.HYSTERIA2))))
            .getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals("t-", hyOnly.getJSONArray("selector").getString(0))
        val noHy = spec(transports = setOf(TunnelTransport.REALITY, TunnelTransport.MUX))
        assertEquals(TunnelTransport.REALITY, noHy.balancerFallback)
        assertEquals(listOf("t-"), TunnelConfigs.balancerSelector(noHy))
        assertEquals(TunnelTransport.REALITY, spec(hardened = false).balancerFallback)
    }

    @Test fun xhttpRecyclesItsLinksAndBothSidesAgreeOnPadding() {
        val s = spec()
        val out = fill(TunnelConfigs.iranTemplate(s, "203.0.113.7", TunnelTransport.XHTTP)).getJSONArray("outbounds").getJSONObject(0)
        val x = out.getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        val xmux = x.getJSONObject("xmux")
        assertEquals(TunnelConfigs.XHTTP_MAX_SECS, xmux.getString("hMaxReusableSecs"))
        assertEquals(TunnelConfigs.XHTTP_MAX_REQUESTS, xmux.getString("hMaxRequestTimes"))
        assertEquals(TunnelConfigs.XHTTP_KEEPALIVE_S, xmux.getInt("hKeepAlivePeriod"))
        // Xray refuses maxConnections together with maxConcurrency.
        assertFalse(xmux.has("maxConnections"))
        val inb = fill(TunnelConfigs.abroadTemplate(s, TunnelTransport.XHTTP)).getJSONArray("inbounds").getJSONObject(0)
        val sx = inb.getJSONObject("streamSettings").getJSONObject("xhttpSettings")
        assertEquals(x.getString("xPaddingBytes"), sx.getString("xPaddingBytes"))
        assertEquals(x.getString("path"), sx.getString("path"))
        assertFalse(sx.has("xmux"))
        // An older tunnel keeps Xray's defaults.
        assertFalse(TunnelConfigs.iranTemplate(spec(hardened = false), "203.0.113.7", TunnelTransport.XHTTP).contains("xmux"))
    }

    @Test fun eachWayUsesItsOwnSiteAndTheSitesMoveWithThePeriod() {
        val s = spec()
        for (t in TunnelTransport.ROTATING) {
            val out = fill(TunnelConfigs.iranTemplate(s, "203.0.113.7", t), "dl.google.com").getJSONArray("outbounds").getJSONObject(0)
            assertEquals("dl.google.com", out.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("serverName"))
            val rs = fill(TunnelConfigs.abroadTemplate(s, t), "dl.google.com").getJSONArray("inbounds").getJSONObject(0)
                .getJSONObject("streamSettings").getJSONObject("realitySettings")
            assertEquals("dl.google.com:443", rs.getString("target"))
            assertEquals("dl.google.com", rs.getJSONArray("serverNames").getString(0))
        }
        val iranText = TunnelScripts.iranInstall(s, "amd64", "203.0.113.7", false, null).text
        val abroadText = TunnelScripts.abroadInstall(s, "amd64", "203.0.113.7", false).text
        val env = "SNIS=\"${sites.joinToString(" ")}\""
        assertTrue(iranText.contains(env) && abroadText.contains(env))
        for (e in listOf(0L, 20_000L, 20_001L, 123_456L)) {
            val used = TunnelTransport.ROTATING.map { TunnelSni.at(s, it, e) }
            assertEquals("period $e", 3, used.toSet().size)
            assertTrue(used.all { it in sites })
        }
        assertTrue((20_000L..20_010L).map { TunnelSni.at(s, TunnelTransport.REALITY, it) }.toSet().size > 1)
        // Reverse and Hysteria2 never use these sites.
        assertEquals(s.exitSni, TunnelSni.at(s, TunnelTransport.HYSTERIA2, 20_000L))
        assertEquals(s.exitSni, TunnelSni.at(spec(hardened = false), TunnelTransport.XHTTP, 20_000L))
    }

    /** The rotate script on the servers picks exactly the site [TunnelSni] picks (run with sh and openssl). */
    @Test fun serversComputeTheSameSitesAsTheApp() {
        val ok = runCatching { ProcessBuilder("sh", "-c", "command -v openssl").start().waitFor() == 0 }.getOrDefault(false)
        assumeTrue("needs sh and openssl", ok)
        val s = spec()
        val rotate = TunnelScripts.iranInstall(s, "amd64", "203.0.113.7", false, null).text
            .substringAfter("<<'EOF_ROTATE'\n").substringBefore("\nEOF_ROTATE")
        val fn = rotate.substringAfter("\nsni_at() {").substringBefore("\n}\n")
        for (e in listOf(0L, 20_000L, 20_001L, 123_456L)) {
            for ((k, t) in TunnelTransport.ROTATING.withIndex()) {
                val script = "SEED=${s.seed}\nSNIS=\"${sites.joinToString(" ")}\"\nsni_at() {$fn\n}\nsni_at $k $e\n"
                val p = ProcessBuilder("sh").redirectErrorStream(true).start()
                p.outputStream.use { it.write(script.toByteArray()) }
                val got = p.inputStream.bufferedReader().readText().trim()
                assertEquals(0, p.waitFor())
                assertEquals("way $t period $e", TunnelSni.at(s, t, e), got)
            }
        }
    }

    /** Xray 26.11 reads freedom's domainStrategy from sockopt; private targets stay blocked either way. */
    @Test fun exitUsesTheCurrentFreedomFields() {
        val direct = JSONObject(TunnelConfigs.abroadBase(spec())).getJSONArray("outbounds").getJSONObject(0)
        assertFalse(direct.getJSONObject("settings").has("domainStrategy"))
        assertEquals("UseIP", direct.getJSONObject("streamSettings").getJSONObject("sockopt").getString("domainStrategy"))
        assertEquals("block", direct.getJSONObject("settings").getJSONArray("finalRules").getJSONObject(0).getString("action"))
        val old = JSONObject(TunnelConfigs.abroadBase(spec(hardened = false))).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("UseIP", old.getJSONObject("settings").getString("domainStrategy"))
    }

    @Test fun targetsXrayWarnsAboutComeLast() {
        assertTrue(TunnelScripts.discouragedTarget("www.microsoft.com") && TunnelScripts.discouragedTarget("www.Apple.com") &&
            TunnelScripts.discouragedTarget("www.divar.ir"))
        assertFalse(TunnelScripts.discouragedTarget("dl.google.com"))
        val first = TunnelScripts.ABROAD_SNI.indexOfFirst { TunnelScripts.discouragedTarget(it) }
        assertTrue(first >= 2 && TunnelScripts.ABROAD_SNI.drop(first).count { !TunnelScripts.discouragedTarget(it) } <= 1)
    }

    @Test fun badSiteListsAreRefused() {
        listOf(listOf("www.apple.com", "x.com; reboot"), listOf("www.apple.com", "www.apple.com"), (1..7).map { "s$it.example.com" })
            .forEach { l -> assertTrue(l.toString(), runCatching { TunnelScripts.validate(spec(snis = l)) }.isFailure) }
        TunnelScripts.validate(spec())
        TunnelScripts.validate(spec(snis = emptyList()))
    }

    @Test fun hardenedWatchdogAlsoPullsDataThroughTheTunnel() {
        val iran = TunnelScripts.iranInstall(spec(), "amd64", "203.0.113.7", false, null).text
        assertTrue(iran.contains("MODE=iran\nPORT=15003\n"))
        assertTrue(iran.contains("DATA_URL=${TunnelScripts.WATCH_DATA_URL}\nDATA_BYTES=${TunnelScripts.WATCH_DATA_BYTES}\nDATA_EVERY=${TunnelScripts.WATCH_DATA_EVERY}"))
        assertTrue(iran.contains("OnUnitActiveSec=${TunnelScripts.WATCH_INTERVAL_S}s"))
        assertTrue(iran.contains("why=\" stall\""))
        assertFalse(TunnelScripts.iranInstall(spec(hardened = false), "amd64", "203.0.113.7", false, null).text.contains("DATA_URL="))
        assertEquals(TunnelStatus.WatchState(false, 1700000000, 3, 0), TunnelStatus.WatchState.parse("fail 1700000000 3 stall", "0"))
    }

    @Test fun statusReportsTheServersXrayVersion() {
        assertTrue(TunnelScripts.iranStatus().text.contains("result XRAY "))
        val st = TunnelStatus.fromResults(mapOf("SVC_maximus-tunnel" to "active", "XRAY" to "26.11.9"), "h")
        assertEquals("26.11.9", st.xrayVersion)
        assertNull(TunnelStatus.fromResults(mapOf("XRAY" to "\$(reboot)"), "h").xrayVersion)
        assertEquals("t-mux-30001", TunnelStatus.fromResults(mapOf("BALANCER" to "t-mux-30001"), "h").balancerPick)
        assertNull(TunnelStatus.fromResults(mapOf("BALANCER" to "block"), "h").balancerPick)
        assertTrue(TunnelScripts.iranStatus().text.contains("xray api bi"))
        assertTrue(TunnelConfigs.api(spec()).contains("RoutingService"))
        assertFalse(TunnelConfigs.api(spec(hardened = false)).contains("RoutingService"))
    }

    /** The server Xray is the release in the app's libXray, so phone, Iran server and server abroad speak one version. */
    @Test fun serverXrayIsTheAppsXrayRelease() {
        assertEquals("server-tools-v5", ServerBinaries.RELEASE_TAG)
        assertNotEquals("21bcb66e8740022fb4e27d5a4fc0af95ee5462ce1cfb4637a5d1551b91772fdf", ServerBinaries.SHA256["xray-linux-amd64"])
    }
}
