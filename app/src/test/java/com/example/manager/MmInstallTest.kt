package com.example.manager

import com.example.manager.core.MmFacts
import com.example.manager.core.MmParsers
import com.example.manager.core.MmServer
import com.example.manager.install.MmCheck
import com.example.manager.install.MmClientLinks
import com.example.manager.install.MmInstallOptions
import com.example.manager.install.MmInstallParser
import com.example.manager.install.MmInstallPlans
import com.example.manager.install.MmInstallScripts
import com.example.manager.install.MmPreflight
import com.example.manager.install.MmRecipe
import com.example.manager.install.MmSecrets
import com.example.manager.install.MmServerConfigs
import com.example.manager.install.MmSingBoxSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit

class MmInstallTest {

    private fun spec(hy2: Int? = 31000, tuic: Int? = 31001, trojan: Int? = 8443) = MmSingBoxSpec(
        realityPort = 443, hysteria2Port = hy2, tuicPort = tuic, trojanPort = trojan,
        uuid = MmSecrets.uuid(), reality = MmSecrets.realityKeys(), shortId = MmSecrets.hex(8),
        hy2Password = MmSecrets.token(), hy2Obfs = MmSecrets.token(16), tuicPassword = MmSecrets.token(), trojanPassword = MmSecrets.token()
    )

    private fun facts(extra: String = "", os: String = "ID=ubuntu\nVERSION_ID=\"24.04\"\nPRETTY_NAME=\"Ubuntu 24.04 LTS\"", sudo: String = "root",
                      memKb: Long = 2_000_000, freeBytes: Long = 20_000_000_000): MmFacts = MmParsers.facts(
        listOf("@@OS", os, "@@UNAME", "Linux 6.8.0 x86_64", "@@MEM", "MemTotal: $memKb kB", "MemAvailable: ${memKb / 2} kB",
            "@@DISK", "Filesystem 1-blocks Used Available Capacity Mounted on", "/dev/vda1 40000000000 1 $freeBytes 1% /",
            "@@PORTS", "tcp LISTEN 0 128 0.0.0.0:22 0.0.0.0:* users:((\"sshd\",pid=1,fd=3))", extra,
            "@@UFW", "Status: inactive", "@@SWAP", "Filename", "@@SUDO", sudo, "@@END").joinToString("\n")
    )

    // ------------------------------------------------------------ secrets

    @Test
    fun realityKeysAreX25519Base64Url() {
        val k = MmSecrets.realityKeys()
        assertEquals(43, k.privateKey.length)
        assertEquals(43, k.publicKey.length)
        assertEquals(32, Base64.getUrlDecoder().decode(k.publicKey).size)
        assertEquals(k.publicKey, MmSecrets.realityPublicOf(k.privateKey))
        assertFalse(k.toString().contains(k.privateKey))
        assertTrue(MmSecrets.token(30).all { it.isLetterOrDigit() })
        assertEquals(16, MmSecrets.hex(8).length)
        val p = MmSecrets.port(1000..1001, setOf(1000))
        assertEquals(1001, p)
    }

    // ------------------------------------------------------------ links

    private fun query(link: String): Map<String, String> = URI(link).rawQuery.split('&').associate {
        val (k, v) = it.split('=', limit = 2); k to java.net.URLDecoder.decode(v, "UTF-8")
    }

    @Test
    fun linksCarryEverythingTheImporterNeeds() {
        val s = spec()
        val links = MmServerConfigs.singBoxLinks("203.0.113.9", s, "ab".repeat(32), "VPS")
        assertEquals(4, links.size)
        val vless = links[0]
        assertTrue(vless.startsWith("vless://${s.uuid}@203.0.113.9:443?"))
        val q = query(vless)
        assertEquals("reality", q["security"]); assertEquals(s.reality.publicKey, q["pbk"]); assertEquals(s.shortId, q["sid"])
        assertEquals("xtls-rprx-vision", q["flow"]); assertEquals("www.microsoft.com", q["sni"]); assertEquals("tcp", q["type"])
        assertEquals("VPS · REALITY", java.net.URLDecoder.decode(vless.substringAfter('#'), "UTF-8"))
        val hy2 = query(links[1])
        assertEquals("salamander", hy2["obfs"]); assertEquals(s.hy2Obfs, hy2["obfs-password"]); assertEquals("ab".repeat(32), hy2["pinSHA256"])
        assertTrue(links[1].startsWith("hysteria2://${s.hy2Password}@203.0.113.9:31000?"))
        assertEquals("ab".repeat(32), query(links[2])["pinsha256"])
        assertTrue(links[2].startsWith("tuic://${s.uuid}:${s.tuicPassword}@"))
        assertEquals("ab".repeat(32), query(links[3])["pcs"])
        assertTrue(MmClientLinks.vlessReality("2001:db8::5", 443, "u", "p", "s", "a.com", "n").contains("@[2001:db8::5]:443?"))
        assertTrue(MmClientLinks.dnstt("aa".repeat(32), "t.example.com", "x").startsWith("dnstt://${"aa".repeat(32)}@t.example.com?doh="))
        assertEquals("a\nb", String(Base64.getDecoder().decode(MmClientLinks.subscription(listOf("a", "b")))))
    }

    // ------------------------------------------------------------ server configs

    @Test
    fun singBoxServerConfig() {
        val s = spec()
        val c = MmServerConfigs.singBox(s)
        val inbounds = c.getJSONArray("inbounds")
        assertEquals(listOf("vless", "hysteria2", "tuic", "trojan"), (0 until inbounds.length()).map { inbounds.getJSONObject(it).getString("type") })
        val reality = inbounds.getJSONObject(0).getJSONObject("tls").getJSONObject("reality")
        assertEquals(s.reality.privateKey, reality.getString("private_key"))
        assertEquals("www.microsoft.com", reality.getJSONObject("handshake").getString("server"))
        assertEquals(s.hy2Obfs, inbounds.getJSONObject(1).getJSONObject("obfs").getString("password"))
        assertEquals("${MmServerConfigs.SINGBOX_DIR}/cert.pem", inbounds.getJSONObject(3).getJSONObject("tls").getString("certificate_path"))
        assertEquals("direct", c.getJSONObject("route").getString("final"))
        assertThrows(IllegalArgumentException::class.java) { spec(hy2 = 31000, tuic = 31000) }
        assertThrows(IllegalArgumentException::class.java) { MmSingBoxSpec(realityPort = null, uuid = "u", reality = MmSecrets.realityKeys(), shortId = "", hy2Password = "", hy2Obfs = "", tuicPassword = "", trojanPassword = "") }
        // Only REALITY needs no certificate.
        assertFalse(spec(hy2 = null, tuic = null, trojan = null).needsCert)
    }

    @Test
    fun xrayAndPanelConfigs() {
        val k = MmSecrets.realityKeys()
        val x = MmServerConfigs.xrayReality(443, "uuid-1", k, "abcd", "www.microsoft.com")
        val ib = x.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("vless", ib.getString("protocol"))
        assertEquals("www.microsoft.com:443", ib.getJSONObject("streamSettings").getJSONObject("realitySettings").getString("target"))
        assertEquals("xtls-rprx-vision", ib.getJSONObject("settings").getJSONArray("clients").getJSONObject(0).getString("flow"))
        assertFalse("no geo files on the server", x.toString().contains("geoip:"))
        val (settings, stream, _) = MmServerConfigs.xuiRealityInbound("uuid-2", k, "abcd", "www.microsoft.com")
        assertEquals(k.publicKey, stream.getJSONObject("realitySettings").getJSONObject("settings").getString("publicKey"))
        assertEquals("uuid-2", settings.getJSONArray("clients").getJSONObject(0).getString("id"))
        val m = MmServerConfigs.marzbanXray(8443, k, "abcd", "www.microsoft.com")
        assertEquals(MmServerConfigs.MARZBAN_INBOUND, m.getJSONArray("inbounds").getJSONObject(0).getString("tag"))
        assertThrows(IllegalArgumentException::class.java) { MmServerConfigs.xrayReality(443, "u", k, "s", "bad sni") }
    }

    // ------------------------------------------------------------ scripts

    private val server = MmServer(name = "VPS", host = "203.0.113.9", hostKeySha256 = "SHA256:x", password = "pw")

    private fun allScripts(): Map<String, String> {
        val f = facts()
        val o = MmInstallOptions(domain = "t.example.com", hysteria2Port = 31000, tuicPort = 31001, trojanPort = 8443)
        return MmRecipe.values().associate { r -> r.name to MmInstallPlans.plan(r, server, f, o).script } +
            MmRecipe.values().associate { r ->
                "${r.name}-uninstall" to MmInstallPlans.uninstall(com.example.manager.core.MmInstall(kind = r.name, title = r.title, ports = listOf("443/tcp", "31000/udp")))!!
            }
    }

    @Test
    fun everyScriptIsValidShell() {
        val sh = listOf("/bin/sh", "/usr/bin/sh").firstOrNull { File(it).canExecute() }
        assumeTrue("needs a POSIX sh", sh != null)
        allScripts().forEach { (name, script) ->
            val p = ProcessBuilder(sh, "-n").redirectErrorStream(true).start()
            p.outputStream.use { it.write(script.toByteArray()) }
            val out = p.inputStream.bufferedReader().readText()
            assertTrue("timeout $name", p.waitFor(20, TimeUnit.SECONDS))
            assertEquals("$name is not valid sh: $out", 0, p.exitValue())
        }
    }

    @Test
    fun scriptsPinDownloadsAndNeverPipeToAShell() {
        allScripts().forEach { (name, script) ->
            assertFalse("$name pipes a download into a shell", Regex("curl[^\\n|]*\\|\\s*(sudo\\s+)?(ba)?sh").containsMatchIn(script))
            Regex("fetch '([^']+)' \"[^\"]+\" ([0-9a-f]+)").findAll(script).forEach { m ->
                assertTrue("$name: ${m.groupValues[1]} must be https", m.groupValues[1].startsWith("https://"))
                assertEquals("$name: sha256 length", 64, m.groupValues[2].length)
            }
            assertFalse("$name has a § left", script.contains('§'))
        }
        val sb = MmInstallScripts.singBoxInstall("amd64", spec(), "{}")
        assertTrue(sb.contains("fetch 'https://github.com/SagerNet/sing-box/releases/download/v1.14.7/sing-box-1.14.7-linux-amd64.tar.gz'"))
        assertTrue(sb.contains("maximus-mm-sing-box check -c"))
        assertTrue(sb.contains("udp_free 31000"))
        assertTrue(sb.contains("fw_open 31001/udp"))
        assertTrue(sb.contains("put /etc/maximus-manager/sing-box/config.json 0640 <<'MM_EOF'\n{}\nMM_EOF"))
        assertThrows(IllegalArgumentException::class.java) { MmInstallScripts.singBoxInstall("mips", spec(), "{}") }
        assertThrows(IllegalArgumentException::class.java) { MmInstallScripts.xuiInstall("amd64", 2053, "a b", "p", "x") }
        assertThrows(IllegalArgumentException::class.java) { MmInstallScripts.dohInstall("amd64", "not a domain", 443, 853, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { MmInstallScripts.singBoxUninstall(listOf("443/tcp; reboot")) }
    }

    @Test
    fun secretsStayOutOfCommandLines() {
        val s = spec()
        val config = MmServerConfigs.singBox(s).toString()
        val script = MmInstallScripts.singBoxInstall("amd64", s, config)
        // The only place the secrets appear is the quoted heredoc that writes the config file.
        val outside = script.replace(Regex("<<'MM_EOF'\\n[\\s\\S]*?\\nMM_EOF"), "")
        listOf(s.uuid, s.reality.privateKey, s.hy2Password, s.trojanPassword).forEach { assertFalse(outside.contains(it)) }
    }

    // ------------------------------------------------------------ preflight

    @Test
    fun preflightBlocksWhatWouldFail() {
        val o = MmInstallOptions(realityPort = 443)
        val ok = MmPreflight.check(MmRecipe.XRAY, facts(), o)
        assertFalse(ok.toString(), MmPreflight.blocked(ok))
        val busy = MmPreflight.check(MmRecipe.XRAY, facts("tcp LISTEN 0 128 0.0.0.0:443 0.0.0.0:* users:((\"nginx\",pid=2,fd=3))"), o)
        assertTrue(busy.any { it.code == "port_busy" && it.detail.contains("nginx") })
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.XRAY, facts(os = "ID=debian\nVERSION_ID=\"12\""), o)))
        assertTrue(MmPreflight.check(MmRecipe.XRAY, facts(os = "ID=ubuntu\nVERSION_ID=\"25.04\""), o).any { it.code == "os_untested" && it.level == MmCheck.Level.WARN })
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.MARZBAN, facts(memKb = 500_000), o)))
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.HIDDIFY, facts(freeBytes = 1_000_000_000), o)))
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.DNSTT, facts(), o)))
        assertFalse(MmPreflight.blocked(MmPreflight.check(MmRecipe.DNSTT, facts("udp UNCONN 0 0 127.0.0.53%lo:53 0.0.0.0:*"), o.copy(domain = "t.example.com"))))
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.DNSTT, facts(sudo = "sudo-password"), o.copy(domain = "t.example.com"))))
        assertFalse(MmPreflight.blocked(MmPreflight.check(MmRecipe.SINGBOX, facts(sudo = "sudo-password"), o)))
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.SINGBOX, facts(sudo = "none"), o)))
        assertTrue(MmPreflight.blocked(MmPreflight.check(MmRecipe.HIDDIFY, facts("tcp LISTEN 0 128 0.0.0.0:80 0.0.0.0:*"), o)))
    }

    @Test
    fun installParserKeepsProtocolLinesOutOfTheLog() {
        val p = MmInstallParser()
        assertEquals(null, p.feed("##STEP 3"))
        assertEquals(3, p.step)
        assertEquals(null, p.feed("##RESULT CERT_SHA256=abc"))
        assertEquals(null, p.feed("##RESULT LINK=vless://x@y:1?a=b#c"))
        assertEquals(null, p.feed("##RESULT LINK=vless://z@y:1?a=b#d"))
        assertEquals("Downloading…", p.feed("Downloading…"))
        assertEquals("abc", p.results["CERT_SHA256"])
        assertEquals(2, p.links.size)
    }

    @Test
    fun planFinishBuildsTheSavedInstall() {
        val plan = MmInstallPlans.plan(MmRecipe.SINGBOX, server, facts(), MmInstallOptions(hysteria2Port = 31000))
        val install = plan.finish(mapOf("CERT_SHA256" to "cd".repeat(32), "VERSION" to "1.14.7"), emptyList())
        assertEquals("SINGBOX", install.kind)
        assertEquals(listOf("443/tcp", "31000/udp"), install.ports)
        assertEquals(2, install.links.size)
        assertTrue(install.links[1].contains("pinSHA256=" + "cd".repeat(32)))
        assertEquals(listOf(MmInstallScripts.SINGBOX_UNIT), install.units)
        val dnstt = MmInstallPlans.plan(MmRecipe.DNSTT, server, facts(), MmInstallOptions(domain = "t.example.com"))
            .finish(mapOf("PUBKEY" to "ee".repeat(32)), emptyList())
        assertTrue(dnstt.links.single().startsWith("dnstt://"))
        // Running the recipe again must not replace the key (that would break every link handed out).
        val dnsttPlan = MmInstallPlans.plan(MmRecipe.DNSTT, server, facts(), MmInstallOptions(domain = "t.example.com"))
        assertTrue(dnsttPlan.script.contains("if [ 0 = 1 ] || ! "))
        assertFalse(dnsttPlan.script.contains("if [ 1 = 1 ]"))
        // The server's SOCKS login reaches the link.
        val withLogin = dnsttPlan.finish(mapOf("PUBKEY" to "ee".repeat(32), "SOCKS_USER" to "u0123456789ab", "SOCKS_PASS" to "b".repeat(40)), emptyList())
        assertTrue(withLogin.links.single().contains("&socksuser=u0123456789ab&sockspass=" + "b".repeat(40)))
    }

    /** Runs sing-box's own config check when a sing-box binary is given (MM_SINGBOX_BIN). */
    @Test
    fun singBoxAcceptsTheServerConfig() {
        val bin = System.getenv("MM_SINGBOX_BIN")?.let(::File)
        assumeTrue("set MM_SINGBOX_BIN to run", bin != null && bin.canExecute())
        val dir = kotlin.io.path.createTempDirectory("mm-sb").toFile()
        val s = spec()
        val json = MmServerConfigs.singBox(s).toString().replace(MmServerConfigs.SINGBOX_DIR, dir.absolutePath)
        val gen = ProcessBuilder("openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes", "-days", "1",
            "-subj", "/CN=www.bing.com", "-keyout", "$dir/key.pem", "-out", "$dir/cert.pem").redirectErrorStream(true).start()
        assertTrue(gen.waitFor(30, TimeUnit.SECONDS))
        File(dir, "config.json").writeText(JSONObject(json).toString(2))
        val p = ProcessBuilder(bin!!.absolutePath, "check", "-c", "$dir/config.json").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(30, TimeUnit.SECONDS))
        assertEquals(out, 0, p.exitValue())
    }
}
