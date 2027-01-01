package com.example.panels.servers.tunnel

import com.example.panels.servers.InstalledTool
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BackPack failover, the BackPack exit and its phone profile, PROXY protocol v2 and the TCP + PCK transport. */
class TunnelFailoverTest {
    private val iran = ManagedServer(name = "Tehran", host = "198.51.100.20", location = ServerLocation.IRAN,
        hostKeySha256 = "SHA256:abc", password = "pw")
    private val abroad = ManagedServer(name = "Frankfurt", host = "203.0.113.7", location = ServerLocation.ABROAD,
        hostKeySha256 = "SHA256:def", password = "pw")
    private val cert = "-----BEGIN CERTIFICATE-----\n" + "A".repeat(64) + "\n" + "B".repeat(40) + "==\n-----END CERTIFICATE-----"
    private val token = "0123456789abcdef0123456789abcdef"

    private fun spec() = TunnelSpec(
        iranId = iran.id, abroadId = abroad.id, transports = TunnelTransport.entries.toSet(), rotationHours = 24,
        seed = "00112233445566778899aabbccddeeff", avoidPorts = setOf(22, 443, 25366),
        fixedPorts = mapOf(TunnelTransport.REALITY to 31001, TunnelTransport.XHTTP to 31002, TunnelTransport.MUX to 31003),
        entryPort = 42001, entryUuid = "11111111-2222-4333-8444-555555555555", entrySni = "www.digikala.com",
        entryPublicKey = "Qjpp4Zp0kE1cvofhWqu_QoqZ_f_bhszCleWdklJqU3I", entryShortId = "a1b2c3d4",
        linkUuid = "66666666-7777-4888-9999-000000000000", exitSni = "www.microsoft.com",
        exitPublicKey = "l1IYwESWpLc7k1N7CzQ9a6gW_amt-Q8nNOXWZLDXT3Y", exitShortId = "0f0e0d0c",
        xhttpPath = "/a1b2c3d4e5f6", hyPort = 45000, hyAuth = "A".repeat(24), hyObfs = "b".repeat(24),
        hyCertPem = cert, hyLocalPort = 15000, reverseUuid = "77777777-8888-4999-aaaa-bbbbbbbbbbbb",
        bpFailover = true, bpExitPort = 17011
    )

    private fun bp(role: BackPackRole = BackPackRole.BACKUP, transport: BackPackTransport = BackPackTransport.TCPMUX,
                   exitPort: Int = 34100, proxy: Boolean = false) =
        BackPackSpec(iran.id, abroad.id, role, transport, BackPackPreset.TURBO, token, 34093,
            listOf(BackPackPort(35207, 39449)), createdAt = 1L, exitPort = exitPort, exitTarget = 17011, proxyProtocol = proxy)

    private fun sh(name: String, script: String) {
        val p = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
        p.outputStream.bufferedWriter().use { it.write(script); it.newLine() }
        val out = p.inputStream.bufferedReader().readText()
        assertEquals("$name: $out", 0, p.waitFor())
    }

    // ------------------------------------------------------------ failover

    @Test fun failoverIsOnlyActiveOnceTheBackupLinkCarriesTheExit() {
        assertFalse(spec().failoverActive)
        assertTrue(spec().copy(bpFailoverPort = 34100).failoverActive)
        assertFalse(spec().copy(bpFailoverPort = 34100, bpFailover = false).failoverActive)
        assertFalse(spec().copy(bpFailoverPort = 34100, bpExitPort = 0).failoverActive)
    }

    @Test fun balancerFallsBackToBackPackWithoutRacingIt() {
        val off = JSONObject(TunnelConfigs.iranBase(spec())).getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertTrue(off.getString("fallbackTag").startsWith("t-"))
        val on = spec().copy(bpFailoverPort = 34100)
        val bal = JSONObject(TunnelConfigs.iranBase(on)).getJSONObject("routing").getJSONArray("balancers").getJSONObject(0)
        assertEquals(TunnelConfigs.BP_TAG, bal.getString("fallbackTag"))
        // The observatory and the leastPing race only see "t-" outbounds; the BackPack link is not one.
        assertFalse(TunnelConfigs.BP_TAG.startsWith("t-"))
        val out = JSONObject(TunnelConfigs.iranBpFailover(on)).getJSONArray("outbounds").getJSONObject(0)
        assertEquals(TunnelConfigs.BP_TAG, out.getString("tag"))
        val vnext = out.getJSONObject("settings")  // flat form (Xray 26.12.x refuses settings.vnext)
        assertFalse(vnext.has("vnext"))
        assertEquals("127.0.0.1", vnext.getString("address")); assertEquals(34100, vnext.getInt("port"))
        val reality = out.getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals(on.exitPublicKey, reality.getString("publicKey")); assertEquals(on.exitSni, reality.getString("serverName"))
    }

    @Test fun exitAbroadIsLoopbackRealityWithTheTunnelsKey() {
        val inbound = JSONObject(TunnelConfigs.abroadBpExit(spec())).getJSONArray("inbounds").getJSONObject(0)
        assertEquals("127.0.0.1", inbound.getString("listen")); assertEquals(17011, inbound.getInt("port"))
        assertEquals("reality", inbound.getJSONObject("streamSettings").getString("security"))
        assertEquals(TunnelScripts.KEY_PLACEHOLDER, inbound.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("privateKey"))
        val script = TunnelScripts.abroadInstall(spec(), "amd64", abroad.host, renewKeys = false).text
        assertTrue(script.contains(TunnelConfigs.BP_EXIT_FILE))
        assertTrue(script.contains("conf.d/${TunnelConfigs.BP_EXIT_FILE}; do") || script.contains("conf.d/${TunnelConfigs.BP_EXIT_FILE}"))
        sh("abroad", script)
    }

    @Test fun iranInstallAndLinkScriptsParse() {
        val on = spec().copy(bpFailoverPort = 34100)
        val install = TunnelScripts.iranInstall(on, "amd64", abroad.host, renewKeys = false, oldEntryPort = null).text
        assertTrue(install.contains(TunnelConfigs.BP_FAILOVER_FILE))
        assertTrue(install.contains("\"fallbackTag\": \"${TunnelConfigs.BP_TAG}\""))
        sh("iran-on", install)
        sh("iran-off", TunnelScripts.iranInstall(spec(), "amd64", abroad.host, renewKeys = false, oldEntryPort = null).text)
        val link = TunnelScripts.bpLink(on).text
        assertTrue(link.contains("\"fallbackTag\": \"${TunnelConfigs.BP_TAG}\""))
        sh("link", link)
        val unlink = TunnelScripts.bpLink(spec()).text
        assertTrue(unlink.contains("rm -f /etc/maximus/tunnel/conf.d/${TunnelConfigs.BP_FAILOVER_FILE}"))
        sh("unlink", unlink)
    }

    @Test fun specKeepsFailoverAcrossSettings() {
        val s = spec().copy(bpFailoverPort = 34100)
        assertEquals(s, TunnelSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN))!!.copy(createdAt = s.createdAt))
        // A tunnel saved before failover existed reads as off, with no exit.
        val old = s.toSettings(TunnelSpec.ROLE_IRAN) - setOf("bpFailover", "bpExitPort", "bpFailoverPort")
        val read = TunnelSpec.fromSettings(old)!!
        assertFalse(read.bpFailover); assertEquals(0, read.bpExitPort); assertFalse(read.failoverActive)
    }

    // ------------------------------------------------------------ BackPack exit, profile, PROXY protocol

    @Test fun backPackForwardsTheExitUnlessProxyProtocolIsOn() {
        val toml = BackPackConfigs.server(bp())
        assertTrue(toml.contains("\"34100=127.0.0.1:17011\""))
        assertTrue(toml.contains("proxy_protocol = false\n"))
        val proxied = BackPackConfigs.server(bp(proxy = true))
        assertTrue(proxied.contains("proxy_protocol = true\n"))
        assertFalse(proxied.contains("17011"))
        assertFalse(bp(proxy = true).hasExit)
        assertTrue(BackPackScripts.openings(bp()).contains("tcp 34100"))
        val back = BackPackSpec.fromSettings(bp(proxy = true).toSettings(TunnelSpec.ROLE_IRAN))!!
        assertTrue(back.proxyProtocol); assertEquals(34100, back.exitPort)
    }

    @Test fun phoneProfileEntersOnBackPacksPortWithTheExitKeys() {
        val link = TunnelConfigs.backPackLink(spec(), iran, 34100, BackPackRole.BACKUP)
        assertTrue(link.startsWith("vless://${spec().linkUuid}@198.51.100.20:34100?"))
        assertTrue(link.contains("security=reality")); assertTrue(link.contains("pbk=${spec().exitPublicKey}"))
        assertTrue(link.contains("sni=www.microsoft.com")); assertTrue(link.contains("flow=xtls-rprx-vision"))
    }

    @Test fun planPicksAnExitPortOnlyForAPairWithTheTunnelExit() {
        val withTunnel = iran.withTool(InstalledTool(ServerToolCatalog.MAXIMUS_TUNNEL, port = 42001, settings = spec().toSettings(TunnelSpec.ROLE_IRAN)))
        val m = BackPackManager()
        assertEquals(17011, m.exitTargetOf(withTunnel, abroad))
        assertEquals(0, m.exitTargetOf(iran, abroad))
        val planned = m.plan(withTunnel, abroad, BackPackRole.BACKUP, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 34093, listOf(BackPackPort(35207, 39449)))
        assertTrue(planned.hasExit); assertEquals(17011, planned.exitTarget)
        assertFalse(planned.exitPort in setOf(34093, 35207, 22))
        val proxied = m.plan(withTunnel, abroad, BackPackRole.BACKUP, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 34093,
            listOf(BackPackPort(35207, 39449)), proxyProtocol = true)
        assertFalse(proxied.hasExit); assertEquals(0, proxied.exitPort)
        val none = m.plan(iran, abroad, BackPackRole.MAIN, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 34093, listOf(BackPackPort(35207, 39449)))
        assertEquals(0, none.exitPort)
    }

    // ------------------------------------------------------------ TCP + PCK

    @Test fun pckIsAKcpCarrierThatNeedsIptables() {
        val t = BackPackTransport.PCK
        assertEquals("pck", t.id); assertTrue(t.mux); assertTrue(t.kcp); assertTrue(t.raw); assertFalse(t.udp); assertFalse(t.plain)
        assertEquals(BackPackTuning.of(BackPackTransport.KCP, BackPackPreset.TURBO).kcpWindow, BackPackTuning.of(t, BackPackPreset.TURBO).kcpWindow)
        val toml = BackPackConfigs.server(bp(transport = t))
        assertTrue(toml.contains("transport = \"pck\"\n")); assertTrue(toml.contains("kcp_sndwnd = 1024\n")); assertTrue(toml.contains("mux_con = "))
        assertFalse(toml.contains("peer_auth"))
        // The tunnel port is TCP (no kernel listener, but the firewall still sees TCP).
        assertTrue(BackPackScripts.openings(bp(transport = t)).first() == "tcp 34093")
        val iranScript = BackPackScripts.iranInstall(bp(transport = t), "amd64").text
        assertTrue(iranScript.contains("pkg_install iptables"))
        sh("pck-iran", iranScript)
        sh("pck-abroad", BackPackScripts.abroadInstall(bp(transport = t), "arm64", iran.host).text)
        assertFalse(BackPackScripts.iranInstall(bp(), "amd64").text.contains("pkg_install iptables"))
    }
}
