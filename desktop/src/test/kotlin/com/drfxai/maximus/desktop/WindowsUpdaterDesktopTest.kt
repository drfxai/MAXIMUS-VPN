package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.EngineManifest
import com.drfxai.maximus.core.ipc.UpdateInstallRequest
import com.drfxai.maximus.core.update.UpdateManifest
import com.drfxai.maximus.desktop.helper.EngineFiles
import com.drfxai.maximus.desktop.helper.EngineStore
import com.drfxai.maximus.desktop.helper.SecureDirs
import com.drfxai.maximus.desktop.helper.UpdateInstaller
import com.drfxai.maximus.desktop.ui.S
import com.drfxai.maximus.core.engine.EngineId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WindowsUpdaterDesktopTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun tempDir(name: String) = Files.createTempDirectory(name).toFile()

    @Test fun helperRechecksTheUpdateOnItsOwnCopy() {
        val k = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub = Base64.getEncoder().encodeToString(k.public.encoded)
        val name = "MAXIMUS-VPN-V9.0.0-Windows-x64-Setup.exe"
        val bytes = "setup".toByteArray()
        val m = """{"schema":"maximus-windows-update/1","version":"9.0.0","tag":"V9.0.0","files":[{"name":"$name","size":${bytes.size},"sha256":"${sha(bytes)}"}]}""".toByteArray()
        val sig = Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(k.private); update(UpdateManifest.signedBytes(m)); sign() })
        val download = File(tempDir("dl"), name).apply { writeBytes(bytes) }
        val req = UpdateInstallRequest(download.absolutePath, Base64.getEncoder().encodeToString(m), sig, "V9.0.0", name)
        val staging = tempDir("staging")
        val notSigned: (File) -> Pair<String, String?> = { "NotSigned" to null }
        val checked = UpdateInstaller.check(req, staging, "1.0.1", pub, authenticode = notSigned)
        assertEquals(File(staging, name), checked.file)
        assertEquals("9.0.0", checked.manifest.version)
        // A broken Authenticode signature, a swapped file, or a manifest for another release is refused.
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req, staging, "1.0.1", pub) { "HashMismatch" to null } }
        download.writeBytes("SETUP".toByteArray())
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req, staging, "1.0.1", pub, authenticode = notSigned) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req.copy(tag = "V8.0.0"), staging, "1.0.1", pub, authenticode = notSigned) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req, staging, "9.0.0", pub, authenticode = notSigned) }
    }

    @Test fun helperInstallsASameVersionRebuildOnlyWithAHigherSignedBuild() {
        val k = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val pub = Base64.getEncoder().encodeToString(k.public.encoded)
        val name = "MAXIMUS-VPN-V1.0.3-Windows-x64-Setup.exe"
        val bytes = "rebuild".toByteArray()
        val m = """{"schema":"maximus-windows-update/1","version":"1.0.3","tag":"V1.0.7","build":202,"files":[{"name":"$name","size":${bytes.size},"sha256":"${sha(bytes)}"}]}""".toByteArray()
        val sig = Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(k.private); update(UpdateManifest.signedBytes(m)); sign() })
        val download = File(tempDir("dl"), name).apply { writeBytes(bytes) }
        val req = UpdateInstallRequest(download.absolutePath, Base64.getEncoder().encodeToString(m), sig, "V1.0.7", name)
        val staging = tempDir("staging")
        val notSigned: (File) -> Pair<String, String?> = { "NotSigned" to null }
        assertEquals(202, UpdateInstaller.check(req, staging, "1.0.3", pub, 201, notSigned).manifest.build)
        // The same build, a newer installed build (no downgrade), or a helper without a build number refuse it.
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req, staging, "1.0.3", pub, 202, notSigned) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req, staging, "1.0.3", pub, 300, notSigned) }
        assertThrows(UpdateManifest.Refused::class.java) { UpdateInstaller.check(req, staging, "1.0.3", pub, authenticode = notSigned) }
    }

    @Test fun buildInfoCarriesABuildNumber() {
        assertTrue(BuildInfo.BUILD >= 0)
        assertEquals(BuildInfo.DISPLAY_VERSION, com.drfxai.maximus.desktop.ui.installedDisplay(null))
    }

    @Test fun installerScriptUpgradesInPlace() {
        val msi = UpdateInstaller.installerScript(File("C:\\ProgramData\\MAXIMUS VPN\\staging\\MAXIMUS-VPN-V9.0.0-Windows-x64.msi"))
        assertTrue(msi, msi.contains("msiexec.exe") && msi.contains("'/i'") && msi.contains("'/passive'") && msi.contains("'/norestart'"))
        assertTrue(msi.startsWith("Start-Sleep"))
        val setup = UpdateInstaller.installerScript(File("C:\\ProgramData\\MAXIMUS VPN\\staging\\MAXIMUS-VPN-V9.0.0-Windows-x64-Setup.exe"))
        assertTrue(setup.contains("'/SILENT'") && setup.contains("'/CLOSEAPPLICATIONS'"))
        assertTrue(UpdateInstaller.PINNED_THUMBPRINTS.all { it.matches(Regex("[0-9A-F]{40}")) })
    }

    @Test fun hardenScriptUsesSidsAndChecksOwners() {
        val s = SecureDirs.hardenScript("C:\\ProgramData\\MAXIMUS VPN")
        listOf("*S-1-5-18:(OI)(CI)F", "*S-1-5-32-544:(OI)(CI)F", "*S-1-5-32-545:(OI)(CI)RX", "/inheritance:r", "GetOwner", ".untrusted-", "/reset").forEach {
            assertTrue(it, s.contains(it))
        }
        assertTrue(s.contains("'C:\\ProgramData\\MAXIMUS VPN'"))
        assertEquals("'it''s'", SecureDirs.psQuote("it's"))
    }

    @Test fun engineStoreInstallsChecksAndRemoves() {
        val files = mapOf("tor/tor.exe" to "tor-program".toByteArray(), "tor/pluggable_transports/lyrebird.exe" to "ly".toByteArray(), "data/geoip" to "g".toByteArray())
        val zip = Files.createTempFile("tor", ".zip").toFile()
        ZipOutputStream(zip.outputStream()).use { z -> files.forEach { (n, b) -> z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        val e = EngineManifest.Engine("tor", "16.0.3", "MAXIMUS-VPN-Windows-engine-tor-16.0.3-abcdef123456.zip", zip.length(), sha(zip.readBytes()),
            files.map { (p, b) -> EngineManifest.FileEntry(p, b.size.toLong(), sha(b)) })
        val root = File(tempDir("programdata"), "programs")
        val store = EngineStore(root, EngineManifest.Manifest(engines = listOf(e)))
        assertNull(store.installedVersion("tor"))
        val bundled = tempDir("bundled").apply { File(this, "sing-box.exe").writeText("x") }
        assertFalse(EngineId.TOR in EngineFiles(bundled, store).available())
        store.install("tor", zip)
        assertEquals("16.0.3", store.installedVersion("tor"))
        assertTrue(store.intact("tor"))
        assertTrue(EngineId.TOR in EngineFiles(bundled, store).available())
        assertEquals(File(root, "tor/tor/tor.exe"), store.program("tor"))
        assertEquals("16.0.3", store.states().first { it.id == "tor" }.installedVersion)
        // A file changed after install fails the full check before a start.
        File(root, "tor/tor/tor.exe").writeText("tor-programX")
        assertFalse(store.intact("tor"))
        // A ZIP that does not match the pinned hash is refused and leaves nothing behind.
        val bad = Files.createTempFile("bad", ".zip").toFile().apply { writeBytes(zip.readBytes() + 0) }
        assertThrows(EngineManifest.Refused::class.java) { store.install("tor", bad) }
        assertThrows(EngineManifest.Refused::class.java) { store.install("xray", zip) }
        store.remove("tor")
        assertNull(store.installedVersion("tor"))
        assertThrows(EngineManifest.Refused::class.java) { store.remove("lantern") }
    }

    @Test fun downloadUrlComesOnlyFromTheProjectReleases() {
        val json = """[{"assets":[{"name":"a.zip","browser_download_url":"https://evil.example/a.zip"},
            {"name":"b.zip","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/b.zip"}]}]"""
        assertNull(EngineDownloads.urlOf(json, "a.zip"))
        assertEquals("https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/b.zip", EngineDownloads.urlOf(json, "b.zip"))
    }

    @Test fun engineZipsAreFoundOnTheCompanionReleaseFirst() {
        val name = "MAXIMUS-VPN-Windows-engine-tor-16.0.3-abcdef123456.zip"
        val json = """[{"tag_name":"V1.0.7","prerelease":false,"assets":[{"name":"MAXIMUS-VPN-V1.0.3-Windows-x64.msi","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.7/MAXIMUS-VPN-V1.0.3-Windows-x64.msi"}]},
            {"tag_name":"engines-V1.0.7","prerelease":true,"assets":[{"name":"$name","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.0.7/$name"}]},
            {"tag_name":"V1.0.6","prerelease":false,"assets":[{"name":"$name","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name"}]}]"""
        assertEquals("https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.0.7/$name", EngineDownloads.urlOf(json, name))
        // A ZIP only an older (single-release layout) release carries is still found there.
        val old = """[{"tag_name":"V1.0.6","assets":[{"name":"$name","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name"}]}]"""
        assertEquals("https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name", EngineDownloads.urlOf(old, name))
    }

    @Test fun releaseDownloadsComeOnlyFromThisProjectsReleaseUrls() {
        val name = "MAXIMUS-VPN-Windows-engine-tor-16.0.3-abcdef123456.zip"
        listOf(
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.0.7/$name"
        ).forEach { assertTrue(it, ProjectDownloads.allowed(it, name)) }
        assertTrue(ProjectDownloads.allowed("https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/windows-update.json.sig", "windows-update.json.sig"))
        assertTrue(ProjectDownloads.allowed("https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/MAXIMUS-VPN-V1.0.2-Windows-x64-Setup.exe", "MAXIMUS-VPN-V1.0.2-Windows-x64-Setup.exe"))
        listOf(
            "https://github.com/someone/MAXIMUS-VPN/releases/download/V1.0.6/$name",
            "https://github.com/drfxai/MAXIMUS-VPN-evil/releases/download/V1.0.6/$name",
            "https://github.com.evil.example/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name",
            "https://github.com@evil.example/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name",
            "https://objects.githubusercontent.com/github-production-release-asset/1/$name",
            "https://release-assets.githubusercontent.com/github-production-release-asset/1/$name",
            "http://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/x/$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/../$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/..%2F..%2Fevil/$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/latest/$name",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name?x=1",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name#x",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/other.zip"
        ).forEach { assertFalse(it, ProjectDownloads.allowed(it, name)) }
        // urlOf skips a matching name whose address is anything else, and keeps looking.
        val json = """[{"tag_name":"engines-V1.0.7","assets":[{"name":"$name","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.0.7/../../evil/$name"}]},
            {"tag_name":"V1.0.6","assets":[{"name":"$name","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name"}]}]"""
        assertEquals("https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$name", EngineDownloads.urlOf(json, name))
        val onlyBad = """[{"assets":[{"name":"$name","browser_download_url":"https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/x/$name"}]}]"""
        assertNull(EngineDownloads.urlOf(onlyBad, name))
    }

    @Test fun newStringsHaveBothLanguages() {
        listOf(S.UPDATE_CHECK_NOW, S.UPDATE_CHANGELOG, S.TOR, S.MASQUE, S.ENGINE_DOWNLOAD, S.ENGINE_REMOVE, S.ENGINES_DOWNLOADABLE).forEach {
            assertTrue(it.name, it.fa.any { c -> c in '\u0600'..'\u06FF' })
        }
        assertEquals("Working… 42%", String.format(S.ENGINE_WORKING.t("en"), 42))
    }
}
