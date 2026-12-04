package com.drfxai.maximus.desktop

import com.drfxai.maximus.desktop.win.UrlProtocol
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Windows `maximus:` links: the command line, the per-user protocol keys and the single-instance handoff. */
class DeepLinkDesktopTest {
    @Test fun linkIsTakenFromTheCommandLine() {
        assertEquals("maximus://import?url=x", SingleInstance.linkFromArgs(arrayOf("--minimized", "\"maximus://import?url=x\"")))
        assertEquals("hiddify://import/https://a.b", SingleInstance.linkFromArgs(arrayOf("hiddify://import/https://a.b")))
        assertNull(SingleInstance.linkFromArgs(arrayOf("--minimized")))
        assertNull(SingleInstance.linkFromArgs(arrayOf("https://example.com", "file://c/x")))
    }

    @Test fun protocolKeysPointAtTheLauncher() {
        val exe = "C:\\Program Files\\MAXIMUS VPN\\MAXIMUS VPN.exe"
        val e = UrlProtocol.entries(exe)
        assertEquals("", e["Software\\Classes\\maximus"]!!["URL Protocol"])
        assertEquals("\"$exe\" \"%1\"", e["Software\\Classes\\maximus\\shell\\open\\command"]!![""])
        assertTrue(e.keys.all { it.startsWith("Software\\Classes\\maximus") })
    }

    @Test fun handoffNeedsTheToken() {
        val msg = SingleInstance.message("tok", "maximus://import?url=a\r\nevil").lines()
        assertEquals("maximus://import?url=aevil", SingleInstance.read(msg, "tok"))
        assertNull(SingleInstance.read(msg, "other"))
        assertEquals("", SingleInstance.read(SingleInstance.message("tok", null).lines(), "tok"))
    }

    @Test fun secondStartHandsItsLinkToTheFirst() {
        val dir = Files.createTempDirectory("mvpn-si").toFile()
        val got = java.util.concurrent.LinkedBlockingQueue<String>()
        // The first claim in this JVM owns the lock; a second claim from another process would hand off. In one JVM the
        // OS lock cannot be taken twice, so check the hand-off path directly against the first claim's port file.
        assertTrue(SingleInstance.claim(null, dir) { got.put(it ?: "<show>") })
        val (port, token) = java.io.File(dir, "instance.port").readLines().let { it[0].toInt() to it[1] }
        java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port).use { s ->
            s.getOutputStream().write(SingleInstance.message(token, "maximus://import?url=b").toByteArray())
            assertEquals("ok", s.getInputStream().bufferedReader().readLine())
        }
        assertEquals("maximus://import?url=b", got.poll(5, java.util.concurrent.TimeUnit.SECONDS))
        java.net.Socket(java.net.InetAddress.getLoopbackAddress(), port).use { s ->
            s.getOutputStream().write(SingleInstance.message("wrong", "maximus://import?url=c").toByteArray())
            assertEquals("no", s.getInputStream().bufferedReader().readLine())
        }
        assertFalse(got.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS) != null)
    }
}
