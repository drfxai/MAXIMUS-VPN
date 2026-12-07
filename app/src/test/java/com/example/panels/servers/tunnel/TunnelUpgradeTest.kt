package com.example.panels.servers.tunnel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** REALITY Mux, link tuning, the watchdog, forwarded ports and per-path traffic (Maximus Tunnel upgrade). */
class TunnelUpgradeTest {
    private val cert = "-----BEGIN CERTIFICATE-----\n" + "A".repeat(64) + "\n" + "B".repeat(40) + "==\n-----END CERTIFICATE-----"

    private fun spec(transports: Set<TunnelTransport> = TunnelTransport.entries.toSet(), tuning: Boolean = true, watchdog: Boolean = true,
                     forwards: List<PortForward> = emptyList()) = TunnelSpec(
        iranId = "ir", abroadId = "ab", transports = transports, rotationHours = 24,
        seed = "00112233445566778899aabbccddeeff", avoidPorts = setOf(22, 443),
        fixedPorts = mapOf(TunnelTransport.REALITY to 31001, TunnelTransport.XHTTP to 31002, TunnelTransport.MUX to 31003),
        entryPort = 42001, entryUuid = "11111111-2222-4333-8444-555555555555", entrySni = "www.digikala.com",
        entryPublicKey = "Qjpp4Zp0kE1cvofhWqu_QoqZ_f_bhszCleWdklJqU3I", entryShortId = "a1b2c3d4",
        linkUuid = "66666666-7777-4888-9999-000000000000", exitSni = "www.microsoft.com",
        exitPublicKey = "l1IYwESWpLc7k1N7CzQ9a6gW_amt-Q8nNOXWZLDXT3Y", exitShortId = "0f0e0d0c",
        xhttpPath = "/a1b2c3d4e5f6", hyPort = 45000, hyAuth = "A".repeat(24), hyObfs = "b".repeat(24),
        hyCertPem = cert, hyLocalPort = 15000, reverseUuid = "77777777-8888-4999-aaaa-bbbbbbbbbbbb",
        rvProbePort = 15001, apiPort = 15002, tuning = tuning, watchdog = watchdog, watchPort = if (watchdog) 15003 else 0,
        forwards = forwards
    )

    private fun fill(t: String, port: Int = 30000, tag: String = "t-x-1") = JSONObject(t.replace(TunnelConfigs.PORT, "$port").replace(TunnelConfigs.TAG, tag))

    @Test fun forwardsParseLikeBackhaulPorts() {
        assertEquals(PortForward(8443, 8443, "tcp", "203.0.113.7", 443), PortForward.parse("8443=203.0.113.7:443"))
        assertEquals(PortForward(2000, 2010, "udp", "1.2.3.4", 53), PortForward.parse(" udp:2000-2010=1.2.3.4:53 "))
        assertEquals(PortForward(9000, 9000, "both", "2001:db8::1", 9000), PortForward.parse("both:9000=[2001:db8::1]:9000"))
        assertEquals("both:9000=[2001:db8::1]:9000", PortForward.parse("both:9000=[2001:db8::1]:9000").toString())
        assertEquals("fw-tcp-8443", PortForward.parse("8443=a.example.com:443")!!.tag)
        listOf("", "8443", "8443=host", "70000=1.2.3.4:1", "10-5=1.2.3.4:1", "1-500=1.2.3.4:1", "sctp:1=1.2.3.4:1",
            "8443=1.2.3.4:0", "8443=a b:1", "8443=\$(reboot):1").forEach { assertNull(it, PortForward.parse(it)) }
        val list = PortForward.parseUser("8443=203.0.113.7:443\nudp:2000-2010=1.2.3.4:53, 9000=b.example.com:80")
        assertEquals(3, list.size)
        assertEquals(list, PortForward.parseList(PortForward.format(list)))
        assertTrue(runCatching { PortForward.parseUser("8443=") }.isFailure)
    }

    @Test fun newSettingsRoundTripAndOldTunnelsReadAsBefore() {
        val s = spec(forwards = listOf(PortForward(8443, 8443, "tcp", "203.0.113.7", 443)))
        assertEquals(s, TunnelSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN)))
        val old = TunnelSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN) - "tuning" - "watchdog" - "watchPort" - "forwards")!!
        assertFalse(old.tuning); assertFalse(old.watchdog); assertEquals(0, old.watchPort); assertTrue(old.forwards.isEmpty())
    }

    @Test fun muxAddsAPortWithoutMovingTheOthers() {
        val e = 20_000L
        val before = TunnelPorts.portsAt(spec(setOf(TunnelTransport.REALITY, TunnelTransport.XHTTP)), e)
        val after = TunnelPorts.portsAt(spec(), e)
        assertEquals(before[TunnelTransport.REALITY], after[TunnelTransport.REALITY])
        assertEquals(before[TunnelTransport.XHTTP], after[TunnelTransport.XHTTP])
        assertNotNull(after[TunnelTransport.MUX])
        assertEquals(3, after.values.toSet().size)
        assertTrue(TunnelTransport.MUX in TunnelTransport.recommended(true, false))
    }

    @Test fun muxPoolsConnectionsWithoutVision() {
        val s = spec()
        val out = fill(TunnelConfigs.iranTemplate(s, "203.0.113.7", TunnelTransport.MUX)).getJSONArray("outbounds").getJSONObject(0)
        val mux = out.getJSONObject("mux")
        assertTrue(mux.getBoolean("enabled"))
        assertEquals(TunnelConfigs.MUX_CONCURRENCY, mux.getInt("concurrency"))
        val user = out.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertFalse(user.has("flow"))
        assertEquals("raw", out.getJSONObject("streamSettings").getString("network"))
        val inbound = fill(TunnelConfigs.abroadTemplate(s, TunnelTransport.MUX)).getJSONArray("inbounds").getJSONObject(0)
        assertFalse(inbound.getJSONObject("settings").getJSONArray("clients").getJSONObject(0).has("flow"))
        // REALITY keeps Vision and never muxes.
        val reality = fill(TunnelConfigs.iranTemplate(s, "203.0.113.7", TunnelTransport.REALITY)).getJSONArray("outbounds").getJSONObject(0)
        assertFalse(reality.has("mux"))
    }

    @Test fun tuningSetsSocketOptionsBuffersAndCounters() {
        val tuned = spec()
        val plain = spec(tuning = false, watchdog = false)
        for (t in TunnelTransport.ROTATING) {
            val so = fill(TunnelConfigs.iranTemplate(tuned, "203.0.113.7", t)).getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings").getJSONObject("sockopt")
            assertEquals(TunnelConfigs.USER_TIMEOUT_MS, so.getInt("tcpUserTimeout"))
            assertEquals("bbr", so.getString("tcpcongestion"))
            assertFalse(fill(TunnelConfigs.iranTemplate(plain, "203.0.113.7", t)).getJSONArray("outbounds").getJSONObject(0)
                .getJSONObject("streamSettings").has("sockopt"))
            assertTrue(fill(TunnelConfigs.abroadTemplate(tuned, t)).getJSONArray("inbounds").getJSONObject(0)
                .getJSONObject("streamSettings").getJSONObject("sockopt").has("tcpKeepAliveIdle"))
        }
        val base = JSONObject(TunnelConfigs.iranBase(tuned))
        assertEquals(TunnelConfigs.BUFFER_KB, base.getJSONObject("policy").getJSONObject("levels").getJSONObject("0").getInt("bufferSize"))
        assertTrue(base.getJSONObject("policy").getJSONObject("system").getBoolean("statsOutboundDownlink"))
        assertTrue(base.has("stats"))
        assertTrue(JSONObject(TunnelConfigs.abroadBase(tuned)).has("policy"))
        assertTrue(TunnelConfigs.api(tuned).contains("StatsService"))
        // A tunnel without tuning writes exactly what it wrote before.
        assertFalse(JSONObject(TunnelConfigs.iranBase(plain)).has("policy"))
        assertEquals(TunnelConfigs.abroadBase(), TunnelConfigs.abroadBase(plain))
        assertFalse(TunnelConfigs.api(plain).contains("StatsService"))
        val rv = JSONObject(TunnelConfigs.abroadReverse(tuned, "198.51.100.20")).getJSONArray("outbounds").getJSONObject(0)
        assertTrue(rv.getJSONObject("streamSettings").has("sockopt"))
    }

    @Test fun watchdogAndForwardsGoThroughTheBalancer() {
        val s = spec(forwards = listOf(PortForward(8443, 8443, "tcp", "203.0.113.7", 443), PortForward(2000, 2010, "both", "198.51.100.9", 53)))
        val base = JSONObject(TunnelConfigs.iranBase(s))
        val inbounds = base.getJSONArray("inbounds")
        val byTag = (0 until inbounds.length()).map { inbounds.getJSONObject(it) }.associateBy { it.getString("tag") }
        assertEquals("127.0.0.1", byTag.getValue(TunnelConfigs.WATCH_IN).getString("listen"))
        assertEquals("2000-2010", byTag.getValue("fw-both-2000").get("port").toString())
        assertEquals("tcp,udp", byTag.getValue("fw-both-2000").getJSONObject("settings").getString("network"))
        assertEquals("dokodemo-door", byTag.getValue("fw-tcp-8443").getString("protocol"))
        val rules = base.getJSONObject("routing").getJSONArray("rules")
        val balancerRule = (0 until rules.length()).map { rules.getJSONObject(it) }.single { it.optString("balancerTag") == "abroad" }
        val tags = balancerRule.getJSONArray("inboundTag").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(listOf("entry", TunnelConfigs.WATCH_IN, "fw-tcp-8443", "fw-both-2000"), tags)
        // Private targets are still dropped before the balancer.
        assertEquals("block", rules.getJSONObject(0).getString("outboundTag"))
    }

    @Test fun badForwardsAndWatchPortsAreRefused() {
        val bad = listOf(
            spec(forwards = listOf(PortForward(42001, 42001, "tcp", "1.2.3.4", 1))), // the phone's port
            spec(forwards = listOf(PortForward(15003, 15003, "tcp", "1.2.3.4", 1))), // the watchdog's port
            spec(forwards = listOf(PortForward(39500, 39500, "tcp", "1.2.3.4", 1))), // status test ports
            spec(forwards = listOf(PortForward(8000, 8010, "tcp", "1.2.3.4", 1), PortForward(8010, 8020, "udp", "1.2.3.4", 1))),
            spec(forwards = listOf(PortForward(8000, 8000, "sctp", "1.2.3.4", 1))),
            spec(forwards = listOf(PortForward(8000, 8000, "tcp", "-oProxy", 1))),
            spec(forwards = (1..17).map { PortForward(8000 + it, 8000 + it, "tcp", "1.2.3.4", 1) }),
            spec().copy(watchPort = 0)
        )
        bad.forEachIndexed { i, s -> assertTrue("case $i", runCatching { TunnelScripts.validate(s) }.isFailure) }
        TunnelScripts.validate(spec(forwards = listOf(PortForward(8443, 8443, "tcp", "203.0.113.7", 443))))
        TunnelScripts.validate(spec(tuning = false, watchdog = false))
    }

    @Test fun scriptsTuneTheIranServerOnlyAndInstallTheWatchdog() {
        val s = spec(forwards = listOf(PortForward(2000, 2010, "tcp", "198.51.100.9", 53)))
        val iran = TunnelScripts.iranInstall(s, "amd64", "203.0.113.7", false, null).text
        assertTrue(iran.contains(TunnelScripts.SYSCTL_FILE) && iran.contains("net.ipv4.tcp_congestion_control=bbr") && iran.contains("modprobe tcp_bbr"))
        assertTrue(iran.contains("MODE=iran\nPORT=15003\n"))
        assertTrue(iran.contains("systemctl restart maximus-tunnel-watch.timer"))
        assertTrue(iran.contains("systemctl restart maximus-tunnel-rotate.timer"))
        assertTrue(iran.contains("fw_now=\"2000:2010/tcp\""))
        assertTrue(iran.lines().any { it == "EOF_WATCH" })
        val abroad = TunnelScripts.abroadInstall(s, "amd64", "203.0.113.7", false).text
        // The server abroad never gets system tuning: it may run other services (a panel).
        assertFalse(abroad.contains("modprobe tcp_bbr") || abroad.contains("install -m 0644 \"\$tune\""))
        assertTrue(TunnelScripts.abroadReverse(s, "198.51.100.20").text.contains("MODE=abroad\nRV_PORT=42001\n"))
        // Without reverse the server abroad has nothing to watch.
        val noRv = TunnelScripts.abroadInstall(spec(setOf(TunnelTransport.REALITY)), "amd64", "203.0.113.7", false).text
        assertTrue(noRv.contains("disable --now maximus-tunnel-watch.timer"))
        // Turning tuning off puts the old congestion control back.
        val untuned = TunnelScripts.iranInstall(spec(tuning = false, watchdog = false), "amd64", "203.0.113.7", false, null).text
        assertTrue(untuned.contains("sysctl -q -p ${TunnelScripts.SYSCTL_PREV}") && untuned.contains("disable --now maximus-tunnel-watch.timer"))
        val remove = TunnelScripts.uninstall(TunnelSpec.ROLE_IRAN, 42001, null).text
        assertTrue(remove.contains(TunnelScripts.WATCH) && remove.contains("rm -f ${TunnelScripts.SYSCTL_FILE}") && remove.contains("forwards.fw"))
        // Updates save and restore the files outside the tunnel folder too.
        assertTrue(iran.contains("tunnel-backup/extra"))
    }

    @Test fun statusReadsTrafficAndWatchdog() {
        val st = TunnelStatus.fromResults(mapOf(
            "SVC_maximus-tunnel" to "active", "SVC_maximus-tunnel-hy" to "off", "TIME" to "1",
            "PATH_t-mux-30000" to "ok:120:203.0.113.7",
            "TRAFFIC_t-mux-30000" to "1024:2048", "TRAFFIC_fw-tcp-8443" to "5:6", "TRAFFIC_bad" to "x",
            "WATCH" to "fail 1700000000 2", "WATCH_RESTARTS" to "1"
        ), "198.51.100.20")
        assertEquals(TunnelStatus.Traffic(1024, 2048), st.traffic["t-mux-30000"])
        assertEquals(11L, st.traffic.getValue("fw-tcp-8443").total)
        assertFalse("bad" in st.traffic)
        assertEquals(TunnelStatus.WatchState(false, 1700000000, 2, 1), st.watch)
        assertEquals(true, TunnelStatus.WatchState.parse("ok 5", "0").ok)
        assertNull(TunnelStatus.WatchState.parse("waiting", null).ok)
        assertNull(TunnelStatus.fromResults(mapOf("SVC_maximus-tunnel" to "active"), "h").watch)
        val script = TunnelScripts.iranStatus().text
        assertTrue(script.contains("statsquery") && script.contains("TRAFFIC_") && script.contains("WATCH_RESTARTS"))
    }

    @Test fun updatesAvoidPortsTakenSinceSetupButNotTheirOwn() {
        val s = spec()
        val own = ownPorts(s, 20_000L * 86_400_000L)
        assertTrue(s.entryPort in own && s.hyPort in own && s.watchPort in own)
        TunnelPorts.portsAt(s, 20_000L).values.forEach { assertTrue(it in own) }
    }

    /** Xray 26.5+ freedom blackholes every target of reverse-link traffic unless finalRules allow it. */
    @Test fun exitAllowsReverseTrafficToThePublicInternetOnly() {
        val direct = JSONObject(TunnelConfigs.abroadBase()).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("direct", direct.getString("tag"))
        val rules = direct.getJSONObject("settings").getJSONArray("finalRules")
        assertEquals("block", rules.getJSONObject(0).getString("action"))
        val blocked = rules.getJSONObject(0).getJSONArray("ip").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertTrue("127.0.0.0/8" in blocked && "10.0.0.0/8" in blocked && "fc00::/7" in blocked)
        assertEquals("allow", rules.getJSONObject(1).getString("action"))
        assertFalse(rules.getJSONObject(1).has("ip"))
    }
}
