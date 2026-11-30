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
        assertTrue(script.contains("o''neil"))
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
        assertEquals(setOf(EngineId.NODE, EngineId.LANTERN), files.available())
        File(dir, "psiphon.exe").writeText("x")
        File(dir, "psiphon").mkdirs(); File(dir, "psiphon/public-config.json").writeText("{}")
        assertEquals(EngineId.entries.toSet(), files.available())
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
