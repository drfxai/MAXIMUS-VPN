package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.helper.ConnectionManager
import com.drfxai.maximus.desktop.helper.EngineFiles
import com.drfxai.maximus.desktop.helper.HelperMain
import com.drfxai.maximus.desktop.helper.LogBook
import com.drfxai.maximus.desktop.ui.S
import com.drfxai.maximus.desktop.win.Autostart
import com.drfxai.maximus.desktop.win.Elevation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopTest {
    @Test fun everyStringHasBothLanguagesAndMatchingPlaceholders() {
        S.entries.forEach { s ->
            assertTrue(s.name, s.en.isNotBlank() && s.fa.isNotBlank())
            assertEquals(s.name, Regex("%d").findAll(s.en).count(), Regex("%d").findAll(s.fa).count())
        }
        assertTrue(S.CONNECT.t("fa").any { it in '\u0600'..'\u06FF' })
        assertEquals("Connect", S.CONNECT.t("en"))
    }

    @Test fun windowsArgumentQuoting() {
        assertEquals("plain", Elevation.winArg("plain"))
        assertEquals("\"C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe\"", Elevation.winArg("C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe"))
        assertEquals("\"a \\\"b\\\"\"", Elevation.winArg("a \"b\""))
        assertEquals("\"C:\\dir with space\\\\\"", Elevation.winArg("C:\\dir with space\\"))
        assertEquals("\"\"", Elevation.winArg(""))
        assertEquals("'it''s'", Elevation.psQuote("it's"))
    }

    @Test fun elevatedHelperCommand() {
        val dir = File("C:\\Users\\o'neil\\AppData\\Local\\MAXIMUS VPN\\control")
        val cmd = Elevation.elevatedCommand("C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe", Elevation.helperArgs(dir, exitWhenIdle = true))
        assertEquals("powershell.exe", cmd.first())
        val script = cmd.last()
        assertTrue(script.startsWith("Start-Process -FilePath 'C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe'"))
        assertTrue(script.contains("-Verb RunAs"))
        // The control directory is passed base64url-encoded (ASCII), never as a raw path.
        assertFalse(script.contains("o''neil"))
        assertTrue(script.contains(com.drfxai.maximus.desktop.helper.HelperArgs.CONTROL_DIR_B64))
        assertTrue(script.contains("--exit-when-idle"))
        val task = Elevation.installTaskCommand("C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe", dir)
        assertEquals(listOf("schtasks.exe", "/Create", "/F", "/TN", Elevation.TASK_NAME, "/SC", "ONLOGON", "/RL", "HIGHEST", "/TR"), task.dropLast(1))
        assertFalse(task.last().contains("--exit-when-idle"))
        assertEquals("\"C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe\" --minimized", Autostart.command("C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe"))
    }

    @Test fun helperTokenIsCreatedOnceAndKept() {
        val dir = Files.createTempDirectory("ctl").toFile()
        val t = HelperMain.ensureToken(dir)
        assertEquals(64, t.length)
        assertEquals(t, HelperMain.ensureToken(dir))
        dir.deleteRecursively()
    }

    @Test fun engineAvailabilityFollowsTheFiles() {
        val dir = Files.createTempDirectory("eng").toFile()
        val files = EngineFiles(dir)
        assertTrue(files.available().isEmpty())
        File(dir, "sing-box.exe").writeText("x")
        assertEquals(setOf(EngineId.NODE), files.available())
        File(dir, "radiance.exe").writeText("x")
        assertEquals(setOf(EngineId.NODE, EngineId.LANTERN, EngineId.CHAIN_LANTERN_NODE), files.available())
        File(dir, "psiphon.exe").writeText("x")
        File(dir, "psiphon").mkdirs(); File(dir, "psiphon/public-config.json").writeText("{}")
        assertEquals(EngineId.entries.toSet() - EngineId.SHIROKHORSHID - EngineId.SHIROKHORSHID_OVER_LANTERN - EngineId.TOR - EngineId.MASQUE - EngineId.AETHER, files.available())
        File(dir, "shirokhorshid.exe").writeText("x")
        // Tor, MASQUE and Aether are downloaded engines: never available from the bundled folder alone.
        assertEquals(EngineId.entries.toSet() - EngineId.TOR - EngineId.MASQUE - EngineId.AETHER, files.available())
        dir.deleteRecursively()
    }

    @Test fun connectWithoutEnginesFailsWithAReason() {
        val dir = Files.createTempDirectory("run").toFile()
        val m = ConnectionManager(EngineFiles(File(dir, "none")), File(dir, "run"), LogBook(), probeCloudflare = { CloudflareState(0, 3) })
        m.connect(ConnectRequest(smart = true))
        val deadline = System.currentTimeMillis() + 5000
        while (m.status().state == TunnelState.CONNECTING && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(TunnelState.FAILED, m.status().state)
        assertEquals(FailureCode.ENGINE_MISSING, m.status().failure?.code)
        assertEquals(TunnelState.IDLE, m.disconnect().state)
        dir.deleteRecursively()
    }
}

class DesktopUiTest {
    @Test fun androidStringsAreSharedInBothLanguages() {
        val s = com.drfxai.maximus.desktop.ui.AndroidStrings
        assertEquals("Not connected", s.UI_NOT_CONNECTED.en)
        assertTrue(s.UI_NOT_CONNECTED.fa.any { it in '\u0600'..'\u06FF' })
        // Android's \u0020 escapes and %1$s placeholders survive the generator.
        assertTrue(s.UI_TAP_TO_STOP.en.startsWith("  ·"))
        assertTrue(s.UI_TAP_THE_BUTTON_TO_STOP.fa.contains("%1\$s"))
    }

    @Test fun smartButtonFollowsTheTunnel() {
        val ui = com.drfxai.maximus.desktop.ui.SmartButtonState::class
        fun st(state: TunnelState) = com.drfxai.maximus.core.ipc.HelperStatus(state)
        assertEquals("OFF", com.drfxai.maximus.desktop.ui.smartButtonState(null, "smart").name)
        assertEquals("CONNECTING", com.drfxai.maximus.desktop.ui.smartButtonState(st(TunnelState.CONNECTING), "smart").name)
        assertEquals("ON", com.drfxai.maximus.desktop.ui.smartButtonState(st(TunnelState.CONNECTED), "smart").name)
        assertEquals("MANUAL", com.drfxai.maximus.desktop.ui.smartButtonState(st(TunnelState.CONNECTED), "lantern").name)
        assertEquals("OFF", com.drfxai.maximus.desktop.ui.smartButtonState(st(TunnelState.FAILED), "smart").name)
        assertTrue(ui.simpleName == "SmartButtonState")
    }

    @Test fun globeModeAndWording() {
        assertEquals(com.example.ui.home.EarthMode.ON, com.drfxai.maximus.desktop.ui.earthMode(TunnelState.CONNECTED))
        assertEquals(com.example.ui.home.EarthMode.CONNECTING, com.drfxai.maximus.desktop.ui.earthMode(TunnelState.CONNECTING))
        assertEquals(com.example.ui.home.EarthMode.OFF, com.drfxai.maximus.desktop.ui.earthMode(TunnelState.KILL_SWITCH))
        assertEquals("Click the button to connect", com.drfxai.maximus.desktop.ui.clickify("Tap the button to connect"))
        assertEquals("\u2066203.0.113.1\u2069", com.drfxai.maximus.desktop.ui.ltr("203.0.113.1"))
    }

    @Test fun brandAssetsAndFontsAreBundled() {
        val cl = DesktopUiTest::class.java.classLoader
        for (p in listOf("brand/app-icon.png", "brand/tray-icon.png", "android/earth_land.bin", "android/ic_maximus_logo.jpg",
            "fonts/MaximusUI-Regular.ttf", "fonts/MaximusUI-Medium.ttf", "fonts/MaximusUI-SemiBold.ttf", "fonts/MaximusUI-Bold.ttf", "fonts/OFL.txt")) {
            assertTrue(p, (cl.getResourceAsStream(p)?.use { it.readBytes().size } ?: 0) > 0)
        }
        // The globe's land lattice decodes to thousands of points, as on Android.
        assertTrue(com.drfxai.maximus.desktop.ui.Res.land.size > 3000)
        val ico = File("packaging/maximus.ico").readBytes()
        assertEquals(0, ico[0].toInt()); assertEquals(1, ico[2].toInt())
        assertTrue("icon sizes", (ico[4].toInt() and 0xFF) >= 8)
    }

    @Test fun appNameVersionAndBuildNaming() {
        // MAXIMUS VPN in English, «ماکسیموس VPN» in Persian; version V1.0.1 from desktop/version.txt; no pre-release wording.
        assertEquals("MAXIMUS VPN", S.APP_NAME.t("en"))
        assertEquals("ماکسیموس VPN", S.APP_NAME.t("fa"))
        assertEquals("Windows x64", S.BUILD_BADGE.t("en"))
        val v = File("version.txt").readText().trim()
        assertTrue(v, Regex("""\d+\.\d+\.\d+""").matches(v))
        assertEquals(v, BuildInfo.VERSION)
        assertEquals("V$v", BuildInfo.DISPLAY_VERSION)
        val old = listOf("alpha", "آلفا", "مکسیموس", "وی‌پی‌ان", "Maximus VPN")
        S.entries.forEach { s -> old.forEach { w -> assertFalse("${s.name}: $w", s.en.contains(w, ignoreCase = w == "alpha") || s.fa.contains(w)) } }
        val iss = File("packaging/inno/maximus.iss").readText()
        assertTrue(iss.contains("#define AppNameFa \"ماکسیموس VPN\""))
        assertTrue(iss.contains("OutputBaseFilename=MAXIMUS-VPN-V{#AppVersion}-Windows-x64-Setup"))
        assertFalse(iss.contains("alpha", ignoreCase = true))
        // The MSI replaces any other version with the upgrade code (the earlier 1.1.x MSIs are higher than 1.0.1).
        val wxs = File("packaging/wix/main.wxs").readText()
        assertFalse(wxs.contains("JpDisallowDowngrade"))
        assertTrue(wxs.contains("IncludeMinimum=\"no\"") && Regex("""OnlyDetect="yes"""").find(wxs) == null)
    }
}
