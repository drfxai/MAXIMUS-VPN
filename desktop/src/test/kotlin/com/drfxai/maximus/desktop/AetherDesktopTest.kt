package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.AetherLaunch
import com.drfxai.maximus.core.engine.CloudflareState
import com.drfxai.maximus.core.engine.Candidate
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.failure.FailureCode
import com.drfxai.maximus.core.ipc.ConnectRequest
import com.drfxai.maximus.core.ipc.IpcCodec
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.helper.ConnectionManager
import com.drfxai.maximus.desktop.helper.EngineFiles
import com.drfxai.maximus.desktop.helper.LogBook
import com.drfxai.maximus.desktop.helper.Sidecar
import com.drfxai.maximus.desktop.ui.aetherModeLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Aether on Windows: settings, the IPC field, the manual pick without the engine, and no process left after Stop. */
class AetherDesktopTest {
    @Test fun settingsAndRequestCarryTheAetherModeWithAutoAsDefault() {
        assertEquals("auto", DesktopSettings().aetherMode)
        // A settings file from before this field reads back as Automatic.
        assertEquals("auto", DesktopSettings.parse("""{"language":"en","languageChosen":true}""").aetherMode)
        assertEquals("h2", DesktopSettings.parse("""{"language":"en","languageChosen":true,"aetherMode":"h2"}""").aetherMode)
        val req = ConnectRequest(false, Candidate(EngineId.AETHER), aetherMode = "h3-via")
        val back = IpcCodec.json.decodeFromString(ConnectRequest.serializer(), IpcCodec.json.encodeToString(ConnectRequest.serializer(), req))
        assertEquals("h3-via", back.aetherMode)
        // An older UI's request (no field) runs the automatic ladder.
        assertEquals("auto", IpcCodec.json.decodeFromString(ConnectRequest.serializer(), """{"smart":true}""").aetherMode)
    }

    @Test fun everyModeHasALabelInBothLanguages() {
        AetherLaunch.MODES.forEach { m ->
            assertTrue(m, aetherModeLabel(m, "en").isNotBlank())
            assertTrue(m, aetherModeLabel(m, "fa").isNotBlank())
        }
        assertNotEquals(aetherModeLabel("h3", "en"), aetherModeLabel("auto", "en"))
    }

    @Test fun aManualAetherPickWithoutTheDownloadedEngineFailsClearly() {
        val dir = Files.createTempDirectory("aether").toFile()
        val bundled = File(dir, "bundled").apply { mkdirs() }
        File(bundled, "sing-box.exe").writeText("x")
        val files = EngineFiles(bundled)
        assertFalse(EngineId.AETHER in files.available())
        val m = ConnectionManager(files, File(dir, "run"), LogBook(), probeCloudflare = { CloudflareState(0, 0) })
        m.connect(ConnectRequest(false, Candidate(EngineId.AETHER)))
        var s = m.status()
        for (i in 0 until 50) { if (s.state == TunnelState.FAILED) break; Thread.sleep(100); s = m.status() }
        assertEquals(TunnelState.FAILED, s.state)
        assertEquals(FailureCode.ENGINE_MISSING, s.failure?.code)
        m.disconnect()
        dir.deleteRecursively()
    }

    /** Stop ends the engine's own children too (Aether starts psiphon.exe for the handshake through Psiphon). */
    @Test fun stopLeavesNoChildProcess() {
        val dir = Files.createTempDirectory("sidecar").toFile()
        val windows = System.getProperty("os.name").lowercase().contains("win")
        val command = if (windows) listOf("cmd.exe", "/c", "ping -n 60 127.0.0.1 > nul") else listOf("sh", "-c", "sleep 60; true")
        val s = Sidecar("child-test", command, emptyMap(), dir, LogBook(), Regex("(?!)")).start()
        var children = emptyList<ProcessHandle>()
        for (i in 0 until 50) {
            children = s.handle!!.descendants().toList()
            if (children.isNotEmpty()) break
            Thread.sleep(100)
        }
        assertTrue("the test program started its child", children.isNotEmpty())
        s.stop()
        Thread.sleep(500)
        assertFalse(s.alive())
        children.forEach { assertFalse("child ${it.pid()} still running", it.isAlive) }
        dir.deleteRecursively()
    }
}
