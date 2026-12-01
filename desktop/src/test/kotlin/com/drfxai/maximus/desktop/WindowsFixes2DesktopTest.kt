package com.drfxai.maximus.desktop

import com.drfxai.maximus.desktop.helper.EngineFiles
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Test sing-box processes of Smart Connect / the config finder are stopped on exit; Lantern gets the bundled rule-sets. */
class WindowsFixes2DesktopTest {
    private val outbound = """{"type":"socks","tag":"proxy","server":"127.0.0.1","server_port":9}"""
    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows")

    @Test fun missingEngineStartsNothing() {
        val root = Files.createTempDirectory("tt").toFile()
        try {
            val o = TunnelTester(singbox = File(root, "none/sing-box.exe"), testRoot = File(root, "test")).test(outbound, false, false, 1)
            assertEquals("sing-box.exe is missing", o.error)
            assertEquals(0, TunnelTester.running())
            assertTrue(!File(root, "test").exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun eachTunnelTestGetsItsOwnFolder() {
        val root = Files.createTempDirectory("tt").toFile()
        try {
            val a = TunnelTester.testDir(root); val b = TunnelTester.testDir(root)
            assertTrue(a != b && a.isDirectory && b.isDirectory && a.parentFile == root)
        } finally { root.deleteRecursively() }
    }

    /** A stand-in sing-box that never says it started: the test waits on it until stopAll() (app exit) kills it. */
    @Test fun stopAllKillsARunningTestAndItsFolderGoes() {
        if (windows) return // the stand-in engine is a POSIX shell script
        val root = Files.createTempDirectory("tt").toFile()
        val pool = Executors.newSingleThreadExecutor()
        try {
            val pidFile = File(root, "pid")
            val fake = File(root, "sing-box").apply {
                writeText("#!/bin/sh\necho \$\$ > '${pidFile.absolutePath}'\nexec sleep 60\n")
                setExecutable(true)
            }
            val testRoot = File(root, "test")
            val started = System.nanoTime()
            val result = pool.submit<TunnelTester.Outcome> { TunnelTester(singbox = fake, testRoot = testRoot).test(outbound, false, false, 30) }
            val deadline = System.currentTimeMillis() + 10_000
            while ((!pidFile.isFile || pidFile.readText().isBlank() || TunnelTester.running() == 0) && System.currentTimeMillis() < deadline) Thread.sleep(50)
            val pid = pidFile.readText().trim().toLong()
            assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the test engine should be running")
            assertEquals(1, testRoot.listFiles()?.size)

            TunnelTester.stopAll()

            val o = result.get(10, TimeUnit.SECONDS)
            assertNotNull(o.error)
            assertTrue((System.nanoTime() - started) < TimeUnit.SECONDS.toNanos(20), "the test should end when its engine is stopped")
            assertTrue(!ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the test engine must not outlive stopAll()")
            assertEquals(0, TunnelTester.running())
            assertEquals(0, testRoot.listFiles()?.size ?: 0, "the per-test folder is removed")
        } finally { pool.shutdownNow(); TunnelTester.stopAll(); root.deleteRecursively() }
    }

    /** sing-box 1.14's real start line ends the wait at once: the test goes on to the traffic check, not a timeout. */
    @Test fun realStartedLineEndsTheWait() {
        if (windows) return // the stand-in engine is a POSIX shell script
        val root = Files.createTempDirectory("tt").toFile()
        try {
            val fake = File(root, "sing-box").apply {
                writeText("#!/bin/sh\necho '+0000 2026-01-01 00:00:00 INFO sing-box started (0.00s)'\nexec sleep 60\n")
                setExecutable(true)
            }
            val t0 = System.nanoTime()
            val o = TunnelTester(singbox = fake, testRoot = File(root, "test")).test(outbound, false, false, 20)
            val secs = (System.nanoTime() - t0) / 1e9
            assertNotNull(o.error) // nothing listens on the stand-in's port, so the traffic check fails
            assertTrue(o.error != "sing-box did not start" && !o.error!!.contains("sing-box started"), "got: ${o.error}")
            assertTrue(secs < 15, "the ready line must end the wait (took $secs s)")
            assertEquals(0, TunnelTester.running())
        } finally { TunnelTester.stopAll(); root.deleteRecursively() }
    }

    @Test fun radianceGetsTheBundledRuleSetFolderOnlyWhenItExists() {
        val root = Files.createTempDirectory("eng").toFile()
        try {
            val files = EngineFiles(root)
            assertEquals(emptyMap(), files.radianceRuleSetEnv())
            File(root, "rules").mkdirs()
            assertEquals(mapOf(EngineFiles.RULESET_DIR_ENV to File(root, "rules").absolutePath), files.radianceRuleSetEnv())
            assertEquals("MAXIMUS_RULESET_DIR", EngineFiles.RULESET_DIR_ENV)
        } finally { root.deleteRecursively() }
    }

    /** The env name the Windows Radiance patch reads must match the one the app passes. */
    @Test fun radiancePatchReadsTheSameEnv() {
        val go = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "scripts/radiance/maximus_rulesets.go") }.firstOrNull { it.isFile }
        assertNotNull(go)
        assertTrue(go.readText().contains("os.Getenv(\"${EngineFiles.RULESET_DIR_ENV}\")"))
        val build = File(go.parentFile, "build-windows.sh").readText()
        assertTrue(build.contains("maximus_rulesets.go") && build.contains("maximusLocalRuleSets(opts.Route.RuleSet)"))
    }
}
