package com.drfxai.maximus.core

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.engine.EngineManifest
import com.drfxai.maximus.core.engine.TorConfig
import com.drfxai.maximus.core.engine.WindowsEngines
import com.drfxai.maximus.core.hub.HubManifest
import com.drfxai.maximus.core.update.UpdateCheck
import com.drfxai.maximus.core.update.UpdateManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WindowsUpdaterEnginesTest {
    private fun keys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private fun pub(k: KeyPair) = Base64.getEncoder().encodeToString(k.public.encoded)
    private fun sign(k: KeyPair, bytes: ByteArray) =
        Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(k.private); update(bytes); sign() })
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private val installer = "MAXIMUS-VPN-V1.0.2-Windows-x64.msi".let { it to "installer bytes".toByteArray() }
    private fun manifestJson(version: String = "1.0.2", tag: String = "V1.0.6", name: String = installer.first, bytes: ByteArray = installer.second,
                             authenticode: String = """{"signed":false,"thumbprints":[]}""") =
        """{"schema":"maximus-windows-update/1","version":"$version","tag":"$tag","authenticode":$authenticode,"notes":"fixes",""" +
            """"files":[{"name":"$name","size":${bytes.size},"sha256":"${sha(bytes)}"}]}"""

    @Test fun signedManifestIsAcceptedAndTheInstallerChecked() {
        val k = keys()
        val m = manifestJson().toByteArray()
        val parsed = UpdateManifest.verify(m, sign(k, UpdateManifest.signedBytes(m)), pub(k))
        val entry = UpdateManifest.entryFor(parsed, "V1.0.6", "1.0.1", installer.first)
        val f = Files.createTempFile("upd", ".msi").toFile().apply { writeBytes(installer.second) }
        assertEquals(UpdateManifest.FileVerdict.Ok, UpdateManifest.checkFile(f, entry))
        f.writeBytes("installer bytez".toByteArray())
        assertTrue(UpdateManifest.checkFile(f, entry) is UpdateManifest.FileVerdict.WrongHash)
        f.writeBytes("short".toByteArray())
        assertTrue(UpdateManifest.checkFile(f, entry) is UpdateManifest.FileVerdict.WrongSize)
        f.delete()
    }

    @Test fun unsignedTamperedOrForeignManifestsAreRefused() {
        val k = keys()
        val other = keys()
        val m = manifestJson().toByteArray()
        val good = sign(k, UpdateManifest.signedBytes(m))
        // No key in the build, no signature, a wrong key, or a changed byte.
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.verify(m, good, "") }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.verify(m, "", pub(k)) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.verify(m, good, pub(other)) }
        val tampered = manifestJson(bytes = "evil".toByteArray()).toByteArray()
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.verify(tampered, good, pub(k)) }
        // A signature over the bare manifest (as the free config list is signed) is not an update signature.
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.verify(m, sign(k, m), pub(k)) }
        // ...and an update signature does not make the update manifest a valid free config list.
        assertThrows(HubManifest.Refused::class.java) { HubManifest.verify(UpdateManifest.signedBytes(m), good, pub(k)) }
    }

    @Test fun releaseVersionAndFileRulesHold() {
        val k = keys()
        fun ok(json: String) = json.toByteArray().let { UpdateManifest.verify(it, sign(k, UpdateManifest.signedBytes(it)), pub(k)) }
        val m = ok(manifestJson())
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.7", "1.0.1", installer.first) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.6", "1.0.2", installer.first) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateManifest.entryFor(m, "V1.0.6", "1.0.1", "MAXIMUS-VPN-V1.0.2-Windows-x64-Setup.exe") }
        // An older installer cannot be listed under a newer version, and names outside the pattern are refused.
        assertThrows(UpdateManifest.Refused::class.java) { ok(manifestJson(name = "MAXIMUS-VPN-V1.0.0-Windows-x64.msi")) }
        assertThrows(UpdateManifest.Refused::class.java) { ok(manifestJson(name = "..\\evil.msi")) }
        assertThrows(UpdateManifest.Refused::class.java) { ok(manifestJson(authenticode = """{"signed":true,"thumbprints":[]}""")) }
    }

    @Test fun authenticodePolicy() {
        val unsigned = UpdateManifest.Authenticode(false)
        assertTrue(UpdateManifest.authenticodeAccepts(unsigned, emptyList(), "NotSigned", null))
        assertTrue(UpdateManifest.authenticodeAccepts(unsigned, emptyList(), "Valid", "A".repeat(40)))
        assertFalse(UpdateManifest.authenticodeAccepts(unsigned, emptyList(), "HashMismatch", "A".repeat(40)))
        assertFalse(UpdateManifest.authenticodeAccepts(unsigned, emptyList(), "UnknownError", null))
        val signed = UpdateManifest.Authenticode(true, listOf("B".repeat(40)))
        assertTrue(UpdateManifest.authenticodeAccepts(signed, emptyList(), "Valid", "b".repeat(40)))
        assertFalse(UpdateManifest.authenticodeAccepts(signed, emptyList(), "Valid", "C".repeat(40)))
        assertFalse(UpdateManifest.authenticodeAccepts(signed, emptyList(), "NotSigned", null))
        // A thumbprint pinned in the app wins over an unsigned manifest.
        assertFalse(UpdateManifest.authenticodeAccepts(unsigned, listOf("D".repeat(40)), "NotSigned", null))
        assertTrue(UpdateManifest.authenticodeAccepts(unsigned, listOf("D".repeat(40)), "Valid", "D".repeat(40)))
    }

    @Test fun pickFindsTheSignedManifestAndChangelog() {
        val releases = """[{"tag_name":"V1.0.6","html_url":"h","draft":false,"prerelease":false,"body":"<!-- x -->\r\n- faster Tor\r\n",
            "assets":[{"name":"MAXIMUS-VPN-V1.0.2-Windows-x64.msi","size":5,"browser_download_url":"u-msi"},
            {"name":"SHA256SUMS-windows.txt","size":1,"browser_download_url":"u-sums"},
            {"name":"windows-update.json","size":1,"browser_download_url":"u-man"},
            {"name":"windows-update.json.sig","size":1,"browser_download_url":"u-sig"}]}]"""
        val o = UpdateCheck.pick(releases, "1.0.1", preferSetup = false)!!
        assertTrue(o.signed)
        assertEquals("u-man", o.manifest!!.url)
        assertEquals("- faster Tor", o.notes)
        val unsigned = UpdateCheck.pick(releases.replace("windows-update.json.sig", "other.sig"), "1.0.1", false)!!
        assertFalse(unsigned.signed)
    }

    @Test fun theEnginesCompanionReleaseIsNeverOfferedAsAnUpdate() {
        // engines-<tag> is a prerelease that carries only engine ZIPs and source archives; even if it ever carried
        // Windows-looking files it must not be offered.
        val companion = """{"tag_name":"engines-V1.0.7","html_url":"h","draft":false,"prerelease":true,"body":"",
            "assets":[{"name":"MAXIMUS-VPN-V1.0.9-Windows-x64.msi","size":5,"browser_download_url":"u-msi"},
            {"name":"SHA256SUMS-windows.txt","size":1,"browser_download_url":"u-sums"},
            {"name":"MAXIMUS-VPN-Windows-engine-tor-16.0.3-abcdef123456.zip","size":1,"browser_download_url":"u-zip"}]}"""
        assertNull(UpdateCheck.pick("[$companion]", "1.0.1", preferSetup = false))
    }

    private fun zip(entries: Map<String, ByteArray>): File {
        val f = Files.createTempFile("eng", ".zip").toFile()
        ZipOutputStream(f.outputStream()).use { z -> entries.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        return f
    }

    private fun engineFor(zipFile: File, files: Map<String, ByteArray>) = EngineManifest.Engine("tor", "16.0.3",
        "MAXIMUS-VPN-Windows-engine-tor-16.0.3-abcdef123456.zip", zipFile.length(), sha(zipFile.readBytes()),
        files.map { (p, b) -> EngineManifest.FileEntry(p, b.size.toLong(), sha(b)) })

    @Test fun engineZipIsUnpackedOnlyWhenEverythingMatches() {
        val files = mapOf("tor/tor.exe" to "tor".toByteArray(), "tor/pluggable_transports/lyrebird.exe" to "ly".toByteArray())
        val z = zip(files)
        val e = engineFor(z, files)
        EngineManifest.checkZip(z, e)
        val dest = Files.createTempDirectory("dest").toFile()
        EngineManifest.unpack(z, e, dest)
        assertTrue(EngineManifest.intact(dest, e))
        File(dest, "tor/tor.exe").writeText("swapped")
        assertFalse(EngineManifest.intact(dest, e))
        // A ZIP with an extra or traversing entry, or a changed file, is refused.
        val evil = zip(files + ("../evil.exe" to "x".toByteArray()))
        assertThrows(EngineManifest.Refused::class.java) { EngineManifest.unpack(evil, engineFor(evil, files), Files.createTempDirectory("d").toFile()) }
        val changed = zip(files + ("tor/tor.exe" to "TOR".toByteArray()))
        assertThrows(EngineManifest.Refused::class.java) { EngineManifest.unpack(changed, engineFor(changed, files), Files.createTempDirectory("d").toFile()) }
        assertThrows(EngineManifest.Refused::class.java) { EngineManifest.checkZip(changed, e) }
    }

    @Test fun engineManifestShapeIsChecked() {
        val ok = """{"schema":"maximus-windows-engines/1","engines":[{"id":"tor","version":"16.0.3",
            "asset":"MAXIMUS-VPN-Windows-engine-tor-16.0.3-abcdef123456.zip","size":10,"sha256":"${"a".repeat(64)}",
            "files":[{"path":"tor/tor.exe","size":3,"sha256":"${"b".repeat(64)}"}]}]}"""
        assertEquals("16.0.3", EngineManifest.parse(ok).engine("tor")!!.version)
        assertThrows(EngineManifest.Refused::class.java) { EngineManifest.parse(ok.replace("tor/tor.exe", "../tor.exe")) }
        assertThrows(EngineManifest.Refused::class.java) { EngineManifest.parse(ok.replace("engine-tor-", "engine-xray-")) }
        assertThrows(EngineManifest.Refused::class.java) { EngineManifest.parse(ok.replace("maximus-windows-engines/1", "x")) }
        assertTrue(EngineManifest.parse("""{"schema":"maximus-windows-engines/1","engines":[]}""").engines.isEmpty())
    }

    @Test fun catalogCoversAndroidEnginesAndConnections() {
        val ids = WindowsEngines.ALL.map { it.id }
        listOf("sing-box", "lantern", "psiphon", "shirokhorshid", "tor", "masque", "aether", "xray", "serverless", "mihomo", "dnstt").forEach { assertTrue(it, it in ids) }
        assertEquals("tor", EngineId.TOR.downloadable)
        assertEquals("masque", EngineId.MASQUE.downloadable)
        assertEquals("aether", EngineId.AETHER.downloadable)
        assertEquals(WindowsEngines.Delivery.DOWNLOADABLE, WindowsEngines.byId("aether")!!.delivery)
        assertEquals(listOf(EngineId.AETHER), WindowsEngines.byId("aether")!!.usedBy)
        assertNull(EngineId.LANTERN.downloadable)
        WindowsEngines.downloadable.forEach { assertTrue(it.id, it.main != null) }
        // Tor and MASQUE are manual picks: Smart Connect's built-in order is unchanged.
        assertFalse(EngineId.TOR in com.drfxai.maximus.core.engine.SmartConnectPlanner.BUILT_IN_ORDER)
    }

    @Test fun torrcUsesSnowflakeAndALocalPort() {
        val t = TorConfig.torrc(41234, "pluggable_transports\\lyrebird.exe", "C:\\ProgramData\\MAXIMUS VPN\\run\\tor", "C:\\x\\geoip", null)
        assertTrue(t.contains("SocksPort 127.0.0.1:41234"))
        assertTrue(t.contains("DataDirectory \"C:\\\\ProgramData\\\\MAXIMUS VPN\\\\run\\\\tor\""))
        assertTrue(t.contains("exec pluggable_transports\\lyrebird.exe"))
        assertEquals(2, t.lines().count { it.startsWith("Bridge snowflake ") })
        assertTrue(t.contains(TorConfig.FP_A) && t.contains(TorConfig.FP_B))
        assertThrows(IllegalArgumentException::class.java) { TorConfig.torrc(1, "C:\\Program Files\\lyrebird.exe", "d", null, null) }
        assertThrows(IllegalArgumentException::class.java) { TorConfig.torrc(1, "l.exe", "d", null, null, listOf("snowflake a\nSocksPort 0.0.0.0:1")) }
    }
}
