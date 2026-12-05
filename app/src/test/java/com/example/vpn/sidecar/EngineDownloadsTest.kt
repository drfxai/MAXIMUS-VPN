package com.example.vpn.sidecar

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

class EngineDownloadsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var dir: File

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun elf(abi: String, size: Int = 4096): ByteArray {
        val (klass, machine) = when (abi) { "arm64-v8a" -> 2 to 183; "armeabi-v7a" -> 1 to 40; else -> 2 to 62 }
        val b = ByteArray(size) { (it * 31 % 251).toByte() }
        b[0] = 0x7f; b[1] = 'E'.code.toByte(); b[2] = 'L'.code.toByte(); b[3] = 'F'.code.toByte()
        b[4] = klass.toByte(); b[5] = 1; b[18] = (machine and 0xff).toByte(); b[19] = (machine shr 8).toByte()
        return b
    }

    private fun gzip(bytes: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(bytes) } }.toByteArray()

    private fun entryJson(name: String, abi: String, program: ByteArray, packed: ByteArray = gzip(program)) = JSONObject()
        .put("name", name).put("version", "V1.0.6+300").put("abi", abi)
        .put("size", program.size).put("sha256", sha(program))
        .put("download_size", packed.size).put("download_sha256", sha(packed))
        .put("url", "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/MaximusEngine-$name-$abi-${sha(program).take(12)}.so.gz")

    private fun manifestJson(vararg entries: JSONObject) =
        JSONObject().put("schema", 1).put("release", "V1.0.6").put("build", 300).put("engines", JSONArray(entries.toList())).toString()

    @Before fun setUp() {
        dir = tmp.newFolder("engine-programs")
        EngineDownloads.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
    }

    @After fun tearDown() {
        EngineDownloads.testOverride = null
        EngineExec.sdkInt = { android.os.Build.VERSION.SDK_INT }
        Sidecars.nativeLibraryDir = null
    }

    @Test fun parsesAStrictManifestAndPicksThePhonesBestAbi() {
        val p64 = elf("arm64-v8a"); val p32 = elf("armeabi-v7a")
        val m = EngineDownloads.parse(manifestJson(entryJson("mihomo", "armeabi-v7a", p32), entryJson("mihomo", "arm64-v8a", p64)))
        assertEquals(2, m.entries.size)
        assertEquals("arm64-v8a", m.pick("mihomo", listOf("arm64-v8a", "armeabi-v7a"))!!.abi)
        assertEquals("armeabi-v7a", m.pick("mihomo", listOf("armeabi-v7a"))!!.abi)
        assertNull(m.pick("mihomo", listOf("x86_64")))
        assertNull(m.pick("soar", listOf("arm64-v8a")))
    }

    @Test fun acceptsCompanionReleaseUrlsAndTheV106Layout() {
        // From the release after V1.0.6 the pins point at the companion release engines-<tag>; V1.0.6 APKs pin the
        // app release itself. Both shapes parse; trust comes from the pinned sizes and hashes either way.
        val p = elf("arm64-v8a")
        val legacy = entryJson("dnstt", "arm64-v8a", p)
        val companion = JSONObject(legacy.toString()).put("url",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.0.7/MaximusEngine-dnstt-arm64-v8a-${sha(p).take(12)}.so.gz")
        assertEquals(legacy.getString("url"), EngineDownloads.parse(manifestJson(legacy)).entries.single().url)
        assertEquals(companion.getString("url"), EngineDownloads.parse(manifestJson(companion)).entries.single().url)
    }

    @Test fun refusesManifestsThatCouldPointAnywhereElse() {
        val p = elf("arm64-v8a")
        val good = entryJson("dnstt", "arm64-v8a", p)
        val bad = listOf(
            JSONObject(good.toString()).put("url", "http://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/MaximusEngine-dnstt-arm64-v8a-${sha(p).take(12)}.so.gz"),
            JSONObject(good.toString()).put("url", "https://evil.example/drfxai/releases/download/V1.0.6/MaximusEngine-dnstt-arm64-v8a-${sha(p).take(12)}.so.gz"),
            JSONObject(good.toString()).put("url", "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/MaximusEngine-soar-arm64-v8a-${sha(p).take(12)}.so.gz"),
            JSONObject(good.toString()).put("url", good.getString("url") + "?x=1"),
            JSONObject(good.toString()).put("sha256", "ABC"),
            JSONObject(good.toString()).put("name", "../tor"),
            JSONObject(good.toString()).put("abi", "mips"),
            JSONObject(good.toString()).put("size", 0),
            JSONObject(good.toString()).put("download_size", EngineDownloads.MAX_PROGRAM_BYTES + 1)
        )
        bad.forEach { e ->
            try { EngineDownloads.parse(manifestJson(e)); fail("accepted $e") } catch (_: Exception) {}
        }
        try { EngineDownloads.parse(manifestJson(good, good)); fail("accepted a repeated entry") } catch (_: Exception) {}
        try { EngineDownloads.parse(JSONObject(manifestJson(good)).put("schema", 2).toString()); fail("accepted schema 2") } catch (_: Exception) {}
        assertEquals(1, EngineDownloads.parse(manifestJson(good)).entries.size)
    }

    @Test fun acceptsOnlyThisProjectsReleaseDownloadUrls() {
        val p = elf("arm64-v8a")
        val asset = "MaximusEngine-dnstt-arm64-v8a-${sha(p).take(12)}.so.gz"
        val good = entryJson("dnstt", "arm64-v8a", p)
        fun withUrl(url: String) = JSONObject(good.toString()).put("url", url)
        listOf(
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V1.0.7/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-V10.20.30/$asset"
        ).forEach { url ->
            assertTrue(url, EngineDownloads.isAllowedUrl(url, "dnstt", "arm64-v8a", sha(p)))
            assertEquals(url, EngineDownloads.parse(manifestJson(withUrl(url))).entries.single().url)
        }
        val refused = listOf(
            // Another owner, repository or host that merely starts the same way.
            "https://github.com/someone/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            "https://github.com/drfxai/OTHER/releases/download/V1.0.6/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN-evil/releases/download/V1.0.6/$asset",
            "https://github.com.evil.example/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            "https://github.com@evil.example/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            "https://evil.example/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            // Asset hosts are reached only through GitHub's own redirect, never pinned directly.
            "https://objects.githubusercontent.com/github-production-release-asset/1/$asset",
            "https://release-assets.githubusercontent.com/github-production-release-asset/1/$asset",
            "http://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            "HTTPS://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset",
            // Anything but <release>/<asset> after the prefix.
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/x/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/../$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/..%2F/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/latest/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/engines-latest/$asset",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset?x=1",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset#x",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/$asset/",
            // The file must be exactly the pinned program's hash-named asset.
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/MaximusEngine-dnstt-arm64-v8a-000000000000.so.gz",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/MaximusEngine-dnstt-x86_64-${sha(p).take(12)}.so.gz",
            "https://github.com/drfxai/MAXIMUS-VPN/releases/download/V1.0.6/${asset}x"
        )
        refused.forEach { url ->
            assertFalse(url, EngineDownloads.isAllowedUrl(url, "dnstt", "arm64-v8a", sha(p)))
            try { EngineDownloads.parse(manifestJson(withUrl(url))); fail("accepted $url") } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun installsOnlyTheExactPinnedProgram() = runBlocking {
        val program = elf("arm64-v8a", 100_000)
        val m = EngineDownloads.parse(manifestJson(entryJson("soar", "arm64-v8a", program)))
        EngineDownloads.testOverride = m to dir
        val entry = m.entries.single()
        val seen = mutableListOf<Int>()
        val file = EngineDownloads.install(dir, entry, gzip(program).inputStream()) { seen += it }
        assertTrue(file.readBytes().contentEquals(program))
        assertEquals(100, seen.last())
        assertFalse("must not stay writable", file.canWrite())
        assertTrue(file.canRead() && file.canExecute())
        assertEquals(file.canonicalPath, EngineDownloads.installed("soar")!!.canonicalPath)
        assertTrue(EngineDownloads.verifiedForLaunch(file))
        // Only the program and its pin are left: no temporary files.
        assertEquals(setOf("libsoar.so", "libsoar.so.sha256"), dir.list()!!.toSet())
    }

    @Test fun refusesTamperedTruncatedOrOversizedDownloads() = runBlocking {
        val program = elf("arm64-v8a", 50_000)
        val packed = gzip(program)
        val entry = EngineDownloads.parse(manifestJson(entryJson("usque", "arm64-v8a", program))).entries.single()
        val tampered = packed.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }
        val cases = mapOf(
            "tampered" to tampered,
            "truncated" to packed.copyOf(packed.size - 10),
            "oversized" to packed + ByteArray(10)
        )
        for ((label, bytes) in cases) {
            try { EngineDownloads.install(dir, entry, bytes.inputStream()); fail("installed a $label download") } catch (_: IllegalStateException) {}
        }
        // A download whose gzip matches its pin but unpacks to another program (wrong program pin) is refused too.
        val other = elf("arm64-v8a", 50_000).also { it[100] = 9 }
        val wrongProgram = JSONObject(entryJson("usque", "arm64-v8a", program).toString())
            .put("download_size", gzip(other).size).put("download_sha256", sha(gzip(other)))
        val e2 = EngineDownloads.parse(manifestJson(wrongProgram)).entries.single()
        try { EngineDownloads.install(dir, e2, gzip(other).inputStream()); fail("installed the wrong program") } catch (_: IllegalStateException) {}
        // A program for another CPU is refused even if pinned.
        val x86 = elf("x86_64", 4096)
        val e3 = EngineDownloads.parse(manifestJson(JSONObject(entryJson("usque", "arm64-v8a", x86).toString()))).entries.single()
        try { EngineDownloads.install(dir, e3, gzip(x86).inputStream()); fail("installed an x86_64 program as arm64") } catch (_: IllegalStateException) {}
        assertTrue("nothing left behind: ${dir.list()!!.toList()}", dir.list()!!.isEmpty())
    }

    @Test fun aProgramFromAnotherBuildIsNotUsedAndIsCleanedUp() = runBlocking {
        val old = elf("arm64-v8a", 8000)
        val oldManifest = EngineDownloads.parse(manifestJson(entryJson("dnstt", "arm64-v8a", old)))
        EngineDownloads.install(dir, oldManifest.entries.single(), gzip(old).inputStream())
        val new = elf("arm64-v8a", 8000).also { it[200] = 7 }
        EngineDownloads.testOverride = EngineDownloads.parse(manifestJson(entryJson("dnstt", "arm64-v8a", new))) to dir
        assertNull(EngineDownloads.installed("dnstt"))
        EngineDownloads.removeStale()
        assertTrue(dir.list()!!.isEmpty())
    }

    @Test fun aProgramChangedOnDiskIsRefusedAtLaunch() = runBlocking {
        val program = elf("arm64-v8a", 8000)
        val m = EngineDownloads.parse(manifestJson(entryJson("slipstream", "arm64-v8a", program)))
        EngineDownloads.testOverride = m to dir
        val file = EngineDownloads.install(dir, m.entries.single(), gzip(program).inputStream())
        file.setWritable(true, true)
        file.writeBytes(program.copyOf().also { it[300] = 1 })
        file.setLastModified(file.lastModified() + 5000)
        assertFalse(EngineDownloads.verifiedForLaunch(file))
        assertFalse(file.exists())
        try { EngineExec.command(listOf(file.absolutePath, "-v")); fail("started a changed program") } catch (_: IllegalStateException) {}
    }

    @Test fun downloadedProgramsStartThroughTheLinkerOnAndroid10AndLater() = runBlocking {
        val p64 = elf("arm64-v8a"); val p32 = elf("armeabi-v7a")
        val m = EngineDownloads.parse(manifestJson(entryJson("soar", "arm64-v8a", p64), entryJson("dnstt", "armeabi-v7a", p32)))
        EngineDownloads.testOverride = m to dir
        EngineDownloads.deviceAbis = { listOf("arm64-v8a", "armeabi-v7a") }
        val soar = EngineDownloads.install(dir, m.pick("soar", listOf("arm64-v8a"))!!, gzip(p64).inputStream())
        val dnstt = EngineDownloads.install(dir, m.pick("dnstt", listOf("armeabi-v7a"))!!, gzip(p32).inputStream())
        EngineExec.sdkInt = { 29 }
        assertEquals(listOf("/system/bin/linker64", soar.absolutePath, "-config", "c"), EngineExec.command(listOf(soar.absolutePath, "-config", "c")))
        assertEquals(listOf("/system/bin/linker", dnstt.absolutePath), EngineExec.command(listOf(dnstt.absolutePath)))
        EngineExec.sdkInt = { 28 }
        assertEquals(listOf(soar.absolutePath, "-config", "c"), EngineExec.command(listOf(soar.absolutePath, "-config", "c")))
        // A program Android installed from the APK is started as before.
        EngineExec.sdkInt = { 35 }
        val bundled = tmp.newFolder("lib").resolve("libsingbox.so").apply { writeBytes(p64) }
        assertEquals(listOf(bundled.absolutePath, "run"), EngineExec.command(listOf(bundled.absolutePath, "run")))
    }

    @Test fun sidecarsFindAProgramInTheApkFirstThenADownload() = runBlocking {
        val program = elf("arm64-v8a")
        val m = EngineDownloads.parse(manifestJson(entryJson("mihomo", "arm64-v8a", program)))
        EngineDownloads.testOverride = m to dir
        Sidecars.nativeLibraryDir = tmp.newFolder("native").absolutePath
        assertNull(Sidecars.executable(MihomoSidecar))
        assertTrue(Sidecars.canDownload(MihomoSidecar))
        val file = EngineDownloads.install(dir, m.entries.single(), gzip(program).inputStream())
        assertEquals(file.canonicalPath, Sidecars.executable(MihomoSidecar)!!.canonicalPath)
        assertFalse(Sidecars.canDownload(MihomoSidecar))
        val inApk = File(Sidecars.nativeLibraryDir, "libmihomo.so").apply { writeBytes(program); setExecutable(true) }
        assertEquals(inApk.absolutePath, Sidecars.executable(MihomoSidecar)!!.absolutePath)
        assertTrue(EngineDownloads.delete("mihomo"))
        assertNotNull(Sidecars.executable(MihomoSidecar))
    }

    @Test fun downloadableListMatchesTheBuildScriptsAndKeepsCoreEnginesInside() {
        val txt = listOf(File("../scripts/engines/downloadable.txt"), File("scripts/engines/downloadable.txt")).first { it.isFile }
        val names = txt.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }.toSet()
        val core = setOf(SingBoxSidecar.binary, AetherSidecar.binary, ServerlessSidecar.binary, ByedpiSidecar.binary, PsiphonSidecar.BINARY, TorSidecar.BINARY)
        assertTrue("core engines must stay in the APK", names.intersect(core).isEmpty())
        val known = Sidecars.ENGINES.map { it.binary }.toSet()
        assertTrue("unknown engine in downloadable.txt: ${names - known}", known.containsAll(names))
        // Gradle reads the same file for the APK's exclusions and BuildConfig.
        assertEquals(names, com.example.BuildConfig.DOWNLOADABLE_ENGINES.split(',').toSet())
        assertFalse(com.example.BuildConfig.ALL_ENGINES)
    }

    @Test fun everyLanguageHasTheEngineDownloadStrings() {
        fun keys(locale: String): Set<String> {
            val f = listOf(File("src/main/res/$locale/strings_engines.xml"), File("app/src/main/res/$locale/strings_engines.xml")).first { it.isFile }
            return Regex("<string name=\"([a-z0-9_]+)\"").findAll(f.readText()).map { it.groupValues[1] }.toSet()
        }
        val en = keys("values")
        assertEquals(en, keys("values-fa"))
        assertEquals(en, keys("values-ru"))
    }
}
