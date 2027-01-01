package com.example.manager

import com.example.core.AppResult
import com.example.data.model.AppSettings
import com.example.data.model.VlessProfile
import com.example.manager.core.MmFacts
import com.example.manager.core.MmParsers
import com.example.manager.core.MmServer
import com.example.manager.install.MmClientLinks
import com.example.manager.install.MmInstallOptions
import com.example.manager.install.MmInstallPlans
import com.example.manager.install.MmInstallScripts
import com.example.manager.install.MmPq
import com.example.manager.install.MmRecipe
import com.example.manager.install.MmSecrets
import com.example.manager.install.MmServerConfigs
import com.example.panels.ThreeXUiConfigGenerator
import com.example.panels.VlessEncryptionOptInRequired
import com.example.vless.VlessParser
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.engine.RuntimeCapabilities
import com.example.xray.XrayConfigBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

/**
 * Post-quantum options of Maximus Manager's Xray installs: VLESS Encryption (mlkem768x25519plus) and REALITY's
 * ML-DSA-65 signature, from server config to share link to the app's own client config.
 * tools/xray-pq-validation/check.py runs the fixtures written here against the pinned Xray server build.
 */
class MmPostQuantumTest {

    /** Shapes as `xray vlessenc` / `xray mldsa65` (Xray 26.9.9) print them. */
    private val enc = "mlkem768x25519plus.native.0rtt.SHHrZdO_ZY_-GbD3JaNLD0jx8PYWaEAxuaHaOcTKXA4"
    private val dec = "mlkem768x25519plus.native.600s.mPctdLhTXDrlF09fZRgpsLTnePDaEJdq6yXjsv8n5kw"
    private val verify = "H80vby0RU7L0eHDGWGv1_3r4Ha3whDu7thVNlO9TxNw" + "A".repeat(2603 - 43)

    private val server = MmServer(name = "VPS", host = "203.0.113.9", hostKeySha256 = "SHA256:x", password = "pw")

    private fun facts(): MmFacts = MmParsers.facts(
        listOf("@@OS", "ID=ubuntu\nVERSION_ID=\"24.04\"\nPRETTY_NAME=\"Ubuntu 24.04 LTS\"", "@@UNAME", "Linux 6.8.0 x86_64",
            "@@MEM", "MemTotal: 2000000 kB", "MemAvailable: 1000000 kB",
            "@@DISK", "Filesystem 1-blocks Used Available Capacity Mounted on", "/dev/vda1 40000000000 1 20000000000 1% /",
            "@@PORTS", "tcp LISTEN 0 128 0.0.0.0:22 0.0.0.0:* users:((\"sshd\",pid=1,fd=3))",
            "@@UFW", "Status: inactive", "@@SWAP", "Filename", "@@SUDO", "root", "@@END").joinToString("\n")
    )

    private fun query(link: String): Map<String, String> = URI(link).rawQuery.split('&').associate {
        val (k, v) = it.split('=', limit = 2); k to URLDecoder.decode(v, "UTF-8")
    }

    // ------------------------------------------------------------ options

    @Test
    fun vlessEncryptionIsOnByDefaultOnlyWhereManagerWritesTheLinks() {
        val o = MmInstallOptions()
        assertEquals(MmPq(vlessEncryption = true, mldsa65 = false), o.pq(MmRecipe.XRAY))
        assertEquals(MmPq(vlessEncryption = true, mldsa65 = false), o.pq(MmRecipe.XUI))
        // sing-box implements neither; Marzban writes its own links without them.
        assertEquals(MmPq.OFF, o.pq(MmRecipe.SINGBOX))
        assertEquals(MmPq.OFF, o.pq(MmRecipe.MARZBAN))
        assertEquals(MmPq.OFF, o.copy(vlessEncryption = false).pq(MmRecipe.XRAY))
        assertEquals(MmPq(vlessEncryption = false, mldsa65 = true), o.copy(vlessEncryption = false, mldsa65 = true).pq(MmRecipe.XRAY))
    }

    // ------------------------------------------------------------ server configs

    @Test
    fun xrayServerConfigCarriesKeySlotsOnlyWhenAsked() {
        val k = MmSecrets.realityKeys()
        fun inbound(pq: MmPq) = MmServerConfigs.xrayReality(443, "uuid-1", k, "abcd", "www.microsoft.com", pq)
            .getJSONArray("inbounds").getJSONObject(0)
        val on = inbound(MmPq(vlessEncryption = true, mldsa65 = true))
        assertEquals(MmPq.DECRYPTION_SLOT, on.getJSONObject("settings").getString("decryption"))
        assertFalse("decryption cannot sit next to fallbacks", on.getJSONObject("settings").has("fallbacks"))
        assertEquals("xtls-rprx-vision", on.getJSONObject("settings").getJSONArray("clients").getJSONObject(0).getString("flow"))
        val reality = on.getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals(MmPq.MLDSA65_SEED_SLOT, reality.getString("mldsa65Seed"))
        assertEquals(k.privateKey, reality.getString("privateKey"))

        val off = inbound(MmPq.OFF)
        assertEquals("none", off.getJSONObject("settings").getString("decryption"))
        assertFalse(off.getJSONObject("streamSettings").getJSONObject("realitySettings").has("mldsa65Seed"))
        // The default stays the old config, so existing callers are unchanged.
        assertEquals(off.toString(), MmServerConfigs.xrayReality(443, "uuid-1", k, "abcd", "www.microsoft.com")
            .getJSONArray("inbounds").getJSONObject(0).toString())
    }

    @Test
    fun xuiInboundTakesThePanelsKeys() {
        val k = MmSecrets.realityKeys()
        val (settings, stream, _) = MmServerConfigs.xuiRealityInbound("uuid-2", k, "abcd", "www.microsoft.com", dec to enc, "seed123" to verify)
        assertEquals(dec, settings.getString("decryption"))
        assertEquals(enc, settings.getString("encryption"))
        assertFalse(settings.has("fallbacks"))
        val reality = stream.getJSONObject("realitySettings")
        assertEquals("seed123", reality.getString("mldsa65Seed"))
        assertEquals(verify, reality.getJSONObject("settings").getString("mldsa65Verify"))
        assertEquals("chrome", reality.getJSONObject("settings").getString("fingerprint"))

        val (plain, plainStream, _) = MmServerConfigs.xuiRealityInbound("uuid-2", k, "abcd", "www.microsoft.com")
        assertEquals("none", plain.getString("decryption"))
        assertTrue(plain.has("fallbacks"))
        assertFalse(plainStream.getJSONObject("realitySettings").has("mldsa65Seed"))
    }

    // ------------------------------------------------------------ Xray #7508 opt-in

    /**
     * Same rule as Panels (ThreeXUiConfigGenerator.needsVlessEncryptionOptIn): VLESS Encryption with no TLS or REALITY
     * in front of it is exposed to XTLS/Xray-core#7508, so Maximus Manager never writes such an inbound without the
     * user's opt-in. Inside REALITY it is allowed: a peer without the REALITY key never reaches VLESS.
     */
    @Test
    fun vlessEncryptionWithoutTlsNeedsTheSameOptInAsPanels() {
        assertFalse(ThreeXUiConfigGenerator.UPSTREAM_XRAY_7508_FIXED)
        assertTrue(MmPq.needsOptIn(dec, "none"))
        assertTrue(MmPq.needsOptIn(dec, ""))
        assertFalse(MmPq.needsOptIn(dec, "reality"))
        assertFalse(MmPq.needsOptIn(dec, "REALITY"))
        assertFalse(MmPq.needsOptIn(dec, "tls"))
        assertFalse(MmPq.needsOptIn("none", "none"))
        assertFalse(MmPq.needsOptIn("", "none"))

        fun settings(d: String) = JSONObject().put("decryption", d)
        val bare = JSONObject().put("network", "tcp").put("security", "none")
        val e = assertThrows(VlessEncryptionOptInRequired::class.java) { MmPq.requireOptInIfNeeded(settings(dec), bare) }
        assertTrue(e.message.orEmpty().contains("7508"))
        assertThrows(VlessEncryptionOptInRequired::class.java) { MmPq.requireOptInIfNeeded(settings(MmPq.DECRYPTION_SLOT), null) }
        // Explicit opt-in, plain VLESS, and VLESS Encryption inside REALITY/TLS all pass.
        MmPq.requireOptInIfNeeded(settings(dec), bare, allowWithoutTls = true)
        MmPq.requireOptInIfNeeded(settings("none"), bare)
        MmPq.requireOptInIfNeeded(settings(dec), JSONObject().put("security", "reality"))
        MmPq.requireOptInIfNeeded(settings(dec), JSONObject().put("security", "tls"))
    }

    @Test
    fun managerBuildersOnlyPutVlessEncryptionBehindReality() {
        val k = MmSecrets.realityKeys()
        // Every inbound Maximus Manager writes passes its own guard; all of them are REALITY.
        for (pq in listOf(MmPq(), MmPq(vlessEncryption = true, mldsa65 = true), MmPq.OFF)) {
            val inbound = MmServerConfigs.xrayReality(443, "uuid-1", k, "abcd", "www.microsoft.com", pq).getJSONArray("inbounds").getJSONObject(0)
            assertEquals("reality", inbound.getJSONObject("streamSettings").getString("security"))
            assertFalse(MmPq.needsOptIn(inbound.getJSONObject("settings").getString("decryption"), "reality"))
        }
        val (settings, stream, _) = MmServerConfigs.xuiRealityInbound("uuid-2", k, "abcd", "www.microsoft.com", dec to enc)
        assertEquals("reality", stream.getString("security"))
        assertEquals(dec, settings.getString("decryption"))
    }

    @Test
    fun marzbanStaysWithoutPostQuantumKeys() {
        val m = MmServerConfigs.marzbanXray(8443, MmSecrets.realityKeys(), "abcd", "www.microsoft.com").toString()
        assertFalse(m.contains("MM_PQ_")); assertFalse(m.contains("mldsa65"))
    }

    // ------------------------------------------------------------ installer

    @Test
    fun xrayInstallerMakesTheKeysOnTheServer() {
        val plan = MmInstallPlans.plan(MmRecipe.XRAY, server, facts(), MmInstallOptions(mldsa65 = true))
        val s = plan.script
        assertTrue(s.contains("/usr/local/bin/maximus-mm-xray vlessenc"))
        assertTrue(s.contains("/usr/local/bin/maximus-mm-xray mldsa65"))
        assertTrue(s.contains("result ${MmPq.RESULT_ENCRYPTION}"))
        assertTrue(s.contains("result ${MmPq.RESULT_MLDSA65_VERIFY}"))
        // Slots are filled after the config is written and before Xray checks it.
        val write = s.indexOf("<<'MM_EOF'\n{"); val fill = s.indexOf("vlessenc"); val test = s.indexOf("maximus-mm-xray run -test")
        assertTrue(write in 0 until fill); assertTrue(fill < test)
        assertTrue(s.contains("grep -q MM_PQ_"))
        assertFalse(s.contains('§'))

        val plain = MmInstallPlans.plan(MmRecipe.XRAY, server, facts(), MmInstallOptions(vlessEncryption = false)).script
        assertFalse(plain.contains("vlessenc")); assertFalse(plain.contains("mldsa65"))
        assertEquals("", MmInstallScripts.xrayPqFill("/x/xray", "/x/config.json", "www.microsoft.com", MmPq.OFF))
        assertThrows(IllegalArgumentException::class.java) { MmInstallScripts.xrayPqFill("/x/xray; reboot", "/x/c.json", "a.com", MmPq()) }
    }

    @Test
    fun xrayInstallerIsValidShell() {
        val sh = listOf("/bin/sh", "/usr/bin/sh").firstOrNull { File(it).canExecute() }
        assumeTrue("needs a POSIX sh", sh != null)
        for (o in listOf(MmInstallOptions(), MmInstallOptions(mldsa65 = true), MmInstallOptions(vlessEncryption = false, mldsa65 = true))) {
            val script = MmInstallPlans.plan(MmRecipe.XRAY, server, facts(), o).script
            val p = ProcessBuilder(sh, "-n").redirectErrorStream(true).start()
            p.outputStream.use { it.write(script.toByteArray()) }
            val out = p.inputStream.bufferedReader().readText()
            assertTrue(p.waitFor(20, TimeUnit.SECONDS))
            assertEquals("not valid sh: $out", 0, p.exitValue())
        }
    }

    @Test
    fun finishPutsTheReportedKeysInTheLink() {
        val plan = MmInstallPlans.plan(MmRecipe.XRAY, server, facts(), MmInstallOptions(mldsa65 = true))
        val install = plan.finish(mapOf("VERSION" to "26.9.9", MmPq.RESULT_ENCRYPTION to enc, MmPq.RESULT_MLDSA65_VERIFY to verify), emptyList())
        val q = query(install.links.single())
        assertEquals(enc, q["encryption"]); assertEquals(verify, q["pqv"]); assertEquals("chrome", q["fp"]); assertEquals("reality", q["security"])
        assertEquals(enc, install.secrets["vlessEncryption"]); assertEquals(verify, install.secrets["mldsa65Verify"])
        assertFalse("the server half never reaches the phone", install.secrets.values.any { it.startsWith("mlkem768x25519plus.native.600s") })

        // A server that got a slot but reported no key: no link that cannot connect.
        assertThrows(IllegalStateException::class.java) { plan.finish(mapOf("VERSION" to "26.9.9", MmPq.RESULT_MLDSA65_VERIFY to verify), emptyList()) }
        assertThrows(IllegalStateException::class.java) { plan.finish(mapOf(MmPq.RESULT_ENCRYPTION to enc, MmPq.RESULT_MLDSA65_VERIFY to "short"), emptyList()) }

        val off = MmInstallPlans.plan(MmRecipe.XRAY, server, facts(), MmInstallOptions(vlessEncryption = false)).finish(mapOf("VERSION" to "26.9.9"), emptyList())
        val qo = query(off.links.single())
        assertEquals("none", qo["encryption"]); assertNull(qo["pqv"])
        assertFalse(off.secrets.containsKey("vlessEncryption"))
    }

    @Test
    fun linkBuilderRefusesMalformedKeys() {
        assertThrows(IllegalArgumentException::class.java) {
            MmClientLinks.vlessReality("h", 443, "u", "p", "s", "a.com", "n", encryption = "mlkem768x25519plus.native.0rtt.a&b=c")
        }
        assertThrows(IllegalArgumentException::class.java) { MmClientLinks.vlessReality("h", 443, "u", "p", "s", "a.com", "n", mldsa65Verify = "abc") }
        // Old call shape is unchanged.
        assertEquals("none", query(MmClientLinks.vlessReality("h", 443, "u", "p", "s", "a.com", "n"))["encryption"])
    }

    // ------------------------------------------------------------ the app's own client

    private fun mmLink(encryption: String = enc, pqv: String = verify): String {
        val k = MmSecrets.realityKeys()
        return MmClientLinks.vlessReality("203.0.113.9", 443, "11111111-2222-3333-4444-555555555555", k.publicKey, "abcd1234",
            "www.microsoft.com", "VPS · Xray REALITY", encryption = encryption, mldsa65Verify = pqv)
    }

    private fun parse(link: String): VlessProfile = (VlessParser.parse(link) as AppResult.Success).data

    private fun outbound(p: VlessProfile): JSONObject {
        val outs = JSONObject(XrayConfigBuilder.buildJson(p, AppSettings())).getJSONArray("outbounds")
        return (0 until outs.length()).map { outs.getJSONObject(it) }.first { it.optString("tag") == "proxy" }
    }

    @Test
    fun androidImportsAndRunsThePostQuantumLink() {
        val p = parse(mmLink())
        assertEquals(enc, p.encryption)
        assertEquals(verify, ProfileExtras.read(p).optString(ProfileExtras.MLDSA65_VERIFY))
        assertNull(RuntimeCapabilities.unsupportedReason(p))

        val out = outbound(p)
        val user = out.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals(enc, user.getString("encryption"))
        assertEquals("xtls-rprx-vision", user.getString("flow"))
        val reality = out.getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals(verify, reality.getString("mldsa65Verify"))
        // Xray REALITY servers v26.9.8+ need the X25519MLKEM768 key share that the chrome fingerprint sends.
        assertEquals("chrome", reality.getString("fingerprint"))

        // Share link round trip keeps both keys.
        val again = parse(VlessParser.toUri(p))
        assertEquals(enc, again.encryption)
        assertEquals(verify, ProfileExtras.read(again).optString(ProfileExtras.MLDSA65_VERIFY))
        val q = query(VlessParser.toUri(p))
        assertEquals(enc, q["encryption"]); assertEquals(verify, q["pqv"])
    }

    @Test
    fun visionRunsOverVlessEncryptionOnAnyTransport() {
        val p = parse(mmLink()).copy(security = "none", transport = "ws", publicKey = "", shortId = "", path = "/x", sni = "")
        assertNull(RuntimeCapabilities.unsupportedReason(p))
        val user = outbound(p).getJSONObject("settings").getJSONArray("vnext").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals("xtls-rprx-vision", user.getString("flow"))
        // Without VLESS Encryption the old rule stands.
        assertNotNull(RuntimeCapabilities.unsupportedReason(p.copy(encryption = "none")))
        assertTrue(RuntimeCapabilities.usesVlessEncryption(enc))
        assertFalse(RuntimeCapabilities.usesVlessEncryption("none"))
        assertFalse(RuntimeCapabilities.usesVlessEncryption(""))
    }

    // ------------------------------------------------------------ real Xray fixtures

    /**
     * Fixtures for tools/xray-pq-validation/check.py, which runs them with the pinned server Xray: the installer's
     * own key-filling shell, the server config with its slots, and the outbound this app builds from the link.
     */
    @Test
    fun writesRealXrayValidationFixtures() {
        val out = System.getenv("MAXIMUS_XRAY_PQ_FIXTURES")?.let { File(it).apply { mkdirs() } }
        val keys = MmSecrets.realityKeys(); val uuid = MmSecrets.uuid(); val sid = MmSecrets.hex(8); val sni = "www.microsoft.com"
        val pq = MmPq(vlessEncryption = true, mldsa65 = true)
        val serverConfig = MmServerConfigs.xrayReality(443, uuid, keys, sid, sni, pq)
        val fill = MmInstallScripts.script(MmInstallScripts.xrayPqFill(FIXTURE_BIN, FIXTURE_CONFIG, sni, pq))
        // Placeholders that pass the same checks as real keys; the check swaps in what Xray printed.
        val link = MmClientLinks.vlessReality("203.0.113.9", 443, uuid, keys.publicKey, sid, sni, "fixture",
            encryption = ENC_PLACEHOLDER, mldsa65Verify = VERIFY_PLACEHOLDER)
        val profile = parse(link)
        assertNull(RuntimeCapabilities.unsupportedReason(profile))
        val client = outbound(profile)
        assertTrue(client.toString().contains(ENC_PLACEHOLDER)); assertTrue(client.toString().contains(VERIFY_PLACEHOLDER))
        val plain = outbound(parse(MmClientLinks.vlessReality("203.0.113.9", 443, uuid, keys.publicKey, sid, sni, "fixture")))
        out?.let {
            File(it, "server.json").writeText(serverConfig.toString(2))
            File(it, "pq-fill.sh").writeText(fill)
            // As the app hands them to libXray v26.12.31 (LibXrayFormat: flat outbound settings, Xray-core #7505).
            File(it, "client-outbound.json").writeText(com.example.xray.LibXrayFormat.config(JSONObject().put("outbounds", org.json.JSONArray().put(client)))
                .getJSONArray("outbounds").getJSONObject(0).toString(2))
            File(it, "client-outbound-plain.json").writeText(com.example.xray.LibXrayFormat.config(JSONObject().put("outbounds", org.json.JSONArray().put(plain)))
                .getJSONArray("outbounds").getJSONObject(0).toString(2))
            File(it, "meta.json").writeText(JSONObject().put("bin", FIXTURE_BIN).put("config", FIXTURE_CONFIG)
                .put("encryptionPlaceholder", ENC_PLACEHOLDER).put("verifyPlaceholder", VERIFY_PLACEHOLDER)
                .put("encryptionResult", MmPq.RESULT_ENCRYPTION).put("verifyResult", MmPq.RESULT_MLDSA65_VERIFY).toString(2))
        }
    }

    private companion object {
        const val FIXTURE_BIN = "/mm-pq-fixture/xray"
        const val FIXTURE_CONFIG = "/mm-pq-fixture/config.json"
        const val ENC_PLACEHOLDER = "mlkem768x25519plus.native.0rtt.MMPQENCRYPTIONPLACEHOLDER"
        val VERIFY_PLACEHOLDER = "MMPQVERIFYPLACEHOLDER" + "A".repeat(2603 - 21)
    }
}
