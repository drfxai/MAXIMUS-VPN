package com.example.panels.servers.tunnel

import com.example.panels.servers.InstalledTool
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerFacts
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackPackTest {
    private val token = "0123456789abcdef0123456789abcdef"

    private fun spec(
        transport: BackPackTransport = BackPackTransport.TCPMUX,
        preset: BackPackPreset = BackPackPreset.TURBO,
        role: BackPackRole = BackPackRole.MAIN,
        ports: List<BackPackPort> = listOf(BackPackPort(443, 443), BackPackPort(8443, 2096))
    ) = BackPackSpec("iran-1", "abroad-1", role, transport, preset, token, 3080, ports, createdAt = 1L)

    private fun sh(name: String, script: String) {
        val p = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
        p.outputStream.bufferedWriter().use { it.write(script); it.newLine() }
        val out = p.inputStream.bufferedReader().readText()
        assertEquals("$name: $out", 0, p.waitFor())
    }

    // ------------------------------------------------------------ presets (BackPack v2.2.0 tunnelspec/preset.go)

    @Test fun turboOnThePlainEngineIsBackPacksPlainDefault() {
        val t = BackPackTuning.of(BackPackTransport.TCPMUX, BackPackPreset.TURBO)
        assertEquals(2048, t.channelSize); assertEquals(8, t.pool); assertEquals(75, t.keepAlive); assertEquals(40, t.heartbeat)
        assertEquals(0, t.sockBuf); assertEquals(8, t.muxCon); assertEquals(2, t.muxVersion)
        assertEquals(32768, t.muxFrame); assertEquals(2 * 1024 * 1024, t.muxStream); assertEquals(16 * 1024 * 1024, t.muxRecv)
        assertEquals(10, t.dialTimeout); assertEquals(3, t.retryInterval)
        // Plain tcp keeps the plain engine's pool of 8 (applyPlainDefaults runs after the non-mux bump).
        assertEquals(8, BackPackTuning.of(BackPackTransport.TCP, BackPackPreset.TURBO).pool)
        assertEquals(4, BackPackTuning.of(BackPackTransport.TCP, BackPackPreset.BALANCE).pool)
        assertEquals(1024, BackPackTuning.of(BackPackTransport.WSMUX, BackPackPreset.BALANCE).channelSize)
        val aggressive = BackPackTuning.of(BackPackTransport.TCPMUX, BackPackPreset.AGGRESSIVE)
        assertEquals(32, aggressive.pool); assertTrue(aggressive.aggressivePool); assertEquals(20, aggressive.heartbeat); assertEquals(4, aggressive.muxCon)
    }

    @Test fun kcpAndStealthTakeThePresetTable() {
        val kcp = BackPackTuning.of(BackPackTransport.KCP, BackPackPreset.TURBO)
        assertEquals(4096, kcp.channelSize); assertEquals(8, kcp.pool); assertEquals(8 * 1024 * 1024, kcp.sockBuf)
        assertEquals(1024, kcp.kcpWindow); assertEquals(10, kcp.kcpData); assertEquals(3, kcp.kcpParity)
        assertEquals(2048, BackPackTuning.of(BackPackTransport.KCP, BackPackPreset.AGGRESSIVE).kcpWindow)
        assertEquals(2, BackPackTuning.of(BackPackTransport.KCP, BackPackPreset.BALANCE).kcpParity)
        assertEquals(16, BackPackTuning.of(BackPackTransport.STEALTH, BackPackPreset.TURBO).pool)
        assertEquals(32, BackPackTuning.of(BackPackTransport.STEALTH, BackPackPreset.AGGRESSIVE).pool)
        assertEquals(0, BackPackTuning.of(BackPackTransport.STEALTH, BackPackPreset.TURBO).kcpWindow)
    }

    // ------------------------------------------------------------ config files

    @Test fun serverFileListensAndExposesTheForwardedPorts() {
        val toml = BackPackConfigs.server(spec())
        assertTrue(toml.contains("[server]\n"))
        assertTrue(toml.contains("bind_addr = \"0.0.0.0:3080\"\n"))
        assertTrue(toml.contains("transport = \"tcpmux\"\n"))
        assertTrue(toml.contains("preset = \"turbo\"\n"))
        assertTrue(toml.contains("token = \"$token\"\n"))
        assertTrue(toml.contains("peer_auth = \"required\"\n"))
        assertTrue(toml.contains("mux_con = 8\n"))
        assertTrue(toml.contains("proxy_protocol = false\n"))
        assertTrue(toml.contains("accept_udp = false\n"))
        assertTrue(toml.contains("log_level = \"info\"\nskip_optz = true\n"))
        assertTrue(toml.contains("ports = [\n    \"443=127.0.0.1:443\",\n    \"8443=127.0.0.1:2096\",\n]\n"))
        assertFalse(toml.contains("kcp_"))
        assertFalse(toml.contains("[client]"))
    }

    @Test fun clientFileDialsTheIranServer() {
        val toml = BackPackConfigs.client(spec(BackPackTransport.KCP), "198.51.100.20")
        assertTrue(toml.contains("[client]\n"))
        assertTrue(toml.contains("remote_addr = \"198.51.100.20:3080\"\n"))
        assertTrue(toml.contains("transport = \"kcp\"\n"))
        assertTrue(toml.contains("kcp_datashards = 10\nkcp_parityshards = 3\n"))
        assertTrue(toml.contains("mux_session = 8\n"))
        assertTrue(toml.contains("skip_optz = true\n"))
        // peer_auth is for the plain engine's transports only (BackPack's SupportsPeerAuth).
        assertFalse(toml.contains("peer_auth"))
        assertFalse(toml.contains("ports = "))
        assertTrue(BackPackConfigs.client(spec(), "2001:db8::1").contains("remote_addr = \"[2001:db8::1]:3080\"\n"))
        val stealth = BackPackConfigs.client(spec(BackPackTransport.STEALTH), "198.51.100.20")
        assertTrue(stealth.contains("transport = \"stealth\"\n"))
        assertFalse(stealth.contains("mux_session"))
    }

    @Test fun unitIsBackPacksOwn() {
        val unit = BackPackConfigs.unit("maximus-bp")
        assertTrue(unit.contains("Description=Backpack Tunnel (maximus-bp)\n"))
        assertTrue(unit.contains("ExecStart=/usr/local/bin/backpack -c /etc/backpack/maximus-bp.toml\n"))
        assertTrue(unit.contains("Restart=always\n"))
        assertTrue(unit.endsWith("WantedBy=multi-user.target\n"))
    }

    @Test fun settingsRoundTrip() {
        val s = spec(BackPackTransport.WSMUX, BackPackPreset.AGGRESSIVE, BackPackRole.BACKUP)
        val back = BackPackSpec.fromSettings(s.toSettings(TunnelSpec.ROLE_IRAN))
        assertEquals(s, back)
        assertNull(BackPackSpec.fromSettings(mapOf("iranId" to "x")))
    }

    @Test fun portsParse() {
        assertEquals(BackPackPort(443, 443), BackPackPort.parse("443"))
        assertEquals(BackPackPort(8443, 443), BackPackPort.parse(" 8443=443 "))
        assertNull(BackPackPort.parse("70000"))
        assertNull(BackPackPort.parse("abc"))
        assertEquals(listOf(BackPackPort(443, 443), BackPackPort(2053, 2053), BackPackPort(8443, 443)), BackPackPort.parseUser("443, 2053\n8443=443"))
        try { BackPackPort.parseUser("443, nope"); fail("should not read") } catch (e: IllegalArgumentException) { assertTrue(e.message!!.contains("nope")) }
    }

    // ------------------------------------------------------------ validation

    @Test fun validationRefusesUnsafeValues() {
        fun refused(s: BackPackSpec) = runCatching { BackPackScripts.validate(s) }.isFailure
        assertFalse(refused(spec()))
        assertTrue(refused(spec().copy(token = "short")))
        assertTrue(refused(spec().copy(token = "\"; rm -rf / #" + "a".repeat(32))))
        assertTrue(refused(spec().copy(tunnelPort = 22)))
        assertTrue(refused(spec(ports = emptyList())))
        assertTrue(refused(spec(ports = listOf(BackPackPort(22, 22)))))
        assertTrue(refused(spec(ports = listOf(BackPackPort(443, 443), BackPackPort(443, 2096)))))
        assertTrue(refused(spec(ports = (1..17).map { BackPackPort(10000 + it, 443) })))
        assertTrue(refused(spec(ports = listOf(BackPackPort(3080, 443)))))
        // A UDP tunnel port may share its number with a TCP forward.
        assertFalse(refused(spec(BackPackTransport.KCP, ports = listOf(BackPackPort(3080, 443)))))
    }

    // ------------------------------------------------------------ scripts

    @Test fun iranInstallIsPinnedVerifiedAndOpensItsPorts() {
        val text = BackPackScripts.iranInstall(spec(), "amd64").text
        assertTrue(text.contains("https://github.com/AminMGMT/BackPack/releases/download/v2.2.0/"))
        assertTrue(text.contains("name=backpack_linux_amd64.tar.gz"))
        assertTrue(text.contains(BackPackScripts.SHA256.getValue("backpack_linux_amd64.tar.gz")))
        assertTrue(text.contains("Checksum mismatch"))
        assertTrue(text.contains("/tmp/maximus-stage/"))
        assertTrue(text.contains("/usr/local/bin/backpack check -c /etc/backpack/maximus-bp.toml"))
        assertTrue(text.contains("write_file /etc/backpack/maximus-bp.toml 0600 <<'EOF_BPCONF'\n# Written by MAXIMUS VPN"))
        assertTrue(text.contains("\nEOF_BPCONF\n"))
        assertTrue(text.contains("\nEOF_BPUNIT\n"))
        assertTrue(text.contains("bp_fw allow 3080 tcp\nbp_fw allow 443 tcp\nbp_fw allow 8443 tcp\n"))
        assertTrue(text.contains("--comment maximus-backpack -j ACCEPT"))
        assertTrue(text.contains("fw_allow \"\$2\" \"\$3\""))
        assertTrue(text.contains("systemctl enable \"backpack-maximus-bp\""))
        assertTrue(text.contains("trap on_fail EXIT"))
        assertFalse(text.contains('§'))
        // The KCP tunnel port is opened as UDP.
        assertTrue(BackPackScripts.iranInstall(spec(BackPackTransport.KCP), "arm64").text.contains("bp_fw allow 3080 udp\n"))
    }

    @Test fun abroadInstallDialsAndOpensNothing() {
        val text = BackPackScripts.abroadInstall(spec(role = BackPackRole.BACKUP), "arm64", "198.51.100.20").text
        assertTrue(text.contains(BackPackScripts.SHA256.getValue("backpack_linux_arm64.tar.gz")))
        assertTrue(text.contains("remote_addr = \"198.51.100.20:3080\""))
        assertTrue(text.contains("/etc/backpack/maximus-bp-backup.toml"))
        assertFalse(text.contains("bp_fw allow"))
        assertTrue(runCatching { BackPackScripts.abroadInstall(spec(), "amd64", "1.2.3.4; reboot") }.isFailure)
        assertTrue(runCatching { BackPackScripts.iranInstall(spec(), "mips") }.isFailure)
    }

    @Test fun uninstallCleansEverythingItAdded() {
        val text = BackPackScripts.uninstall(BackPackRole.MAIN).text
        assertTrue(text.contains("systemctl disable --now \"\$u\""))
        assertTrue(text.contains("rm -f \"/etc/systemd/system/\$u.service\""))
        assertTrue(text.contains("bp_fw close \"\$port\" \"\$proto\""))
        assertTrue(text.contains("rm -f /etc/backpack/maximus-bp.toml /etc/backpack/maximus-bp.* /etc/backpack/.maximus-bp.*"))
        // The binary goes only when this app installed it and no tunnel file is left.
        assertTrue(text.contains("test -f /etc/backpack/.maximus-installed-bin && !"))
        assertTrue(text.contains("rm -f /usr/local/bin/backpack /etc/backpack/.maximus-installed-bin"))
    }

    @Test fun everyScriptParses() {
        val all = mapOf(
            "iran" to BackPackScripts.iranInstall(spec(), "amd64").text,
            "iran-kcp" to BackPackScripts.iranInstall(spec(BackPackTransport.KCP, role = BackPackRole.BACKUP), "arm64").text,
            "abroad" to BackPackScripts.abroadInstall(spec(BackPackTransport.STEALTH), "amd64", "198.51.100.20").text,
            "status" to BackPackScripts.status(BackPackRole.MAIN).text,
            "uninstall" to BackPackScripts.uninstall(BackPackRole.BACKUP).text,
            "stage" to BackPackScripts.stage("arm64").text,
            "logs" to BackPackScripts.logs(BackPackRole.MAIN).text
        )
        all.forEach { (name, text) -> sh(name, text) }
    }

    @Test fun statusReadsBackPacksVerdict() {
        val s = BackPackStatus.fromResults(mapOf("ACTIVE" to "yes", "STATE" to "online", "PEER" to "203.0.113.7:51234"))
        assertTrue(s.online); assertEquals("203.0.113.7:51234", s.peer)
        assertFalse(BackPackStatus.fromResults(mapOf("ACTIVE" to "yes", "STATE" to "offline")).online)
        assertFalse(BackPackStatus.fromResults(mapOf("ACTIVE" to "no", "STATE" to "online")).online)
        assertEquals("unknown", BackPackStatus.fromResults(emptyMap()).state)
    }

    // ------------------------------------------------------------ planning

    private val iran = ManagedServer(name = "Tehran", host = "198.51.100.20", location = ServerLocation.IRAN,
        facts = ServerFacts(tcpPorts = setOf(22, 443, 2053)))
    private val abroad = ManagedServer(name = "Frankfurt", host = "203.0.113.7", location = ServerLocation.ABROAD,
        facts = ServerFacts(tcpPorts = setOf(22, 53, 443, 2053, 2096, 10085, 54321), publicTcpPorts = setOf(22, 53, 443, 2053, 2096, 54321)),
        tools = listOf(InstalledTool(ServerToolCatalog.XUI, port = 54321)))

    @Test fun defaultPortsAreTheServicesAbroad() {
        val m = BackPackManager(connect = { error("no SSH in tests") })
        // Public listeners only, without SSH, DNS and the panel's admin port.
        assertEquals(listOf(443, 2053, 2096), m.defaultTargets(abroad))
        val ports = m.defaultPorts(iran, abroad, BackPackRole.MAIN, null, 3080)
        assertEquals(listOf(443, 2053, 2096), ports.map { it.target })
        // 443 and 2053 are taken on the Iran server, so they move to free ports; 2096 keeps its number.
        assertEquals(2096, ports.first { it.target == 2096 }.listen)
        assertTrue(ports.filter { it.target != 2096 }.all { it.listen !in setOf(22, 443, 2053, 3080) })
    }

    @Test fun planMakesATokenAndRefusesBusyPorts() {
        val m = BackPackManager(connect = { error("no SSH in tests") })
        val s = m.plan(iran, abroad, BackPackRole.MAIN, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 3080, listOf(BackPackPort(8443, 443)))
        assertEquals(32, s.token.length)
        assertEquals(3080, s.tunnelPort)
        assertTrue(runCatching { m.plan(iran, abroad, BackPackRole.MAIN, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 443, listOf(BackPackPort(8443, 443))) }.isFailure)
        assertTrue(runCatching { m.plan(iran, abroad, BackPackRole.MAIN, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 3080, listOf(BackPackPort(443, 443))) }.isFailure)
        // An update keeps the token and may reuse its own ports.
        val withMain = iran.withTool(InstalledTool(BackPackRole.MAIN.toolId, port = 3080, settings = s.toSettings(TunnelSpec.ROLE_IRAN)))
        val again = m.plan(withMain, abroad, BackPackRole.MAIN, BackPackTransport.KCP, BackPackPreset.BALANCE, 3080, listOf(BackPackPort(8443, 443)), s)
        assertEquals(s.token, again.token)
        // A backup link next to it cannot take the main link's ports.
        assertTrue(runCatching { m.plan(withMain, abroad, BackPackRole.BACKUP, BackPackTransport.TCPMUX, BackPackPreset.TURBO, 3080, listOf(BackPackPort(9443, 443))) }.isFailure)
        val backup = m.plan(withMain, abroad, BackPackRole.BACKUP, BackPackTransport.TCPMUX, BackPackPreset.TURBO, null, emptyList())
        assertNotNull(backup)
        assertTrue(backup.tunnelPort != 3080 && backup.ports.none { it.listen == 8443 || it.listen == 3080 })
    }
}
