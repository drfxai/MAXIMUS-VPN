package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.core.store.NodeBook
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import java.util.zip.ZipFile

/** Made-up names and documentation addresses only (RFC 5737 / RFC 3849). */
class LogFilesTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun dnsSummaryNamesProblemsButNeverAddresses() {
        val ok = LogFiles.dnsSummary(listOf("a.example" to listOf(ip("203.0.113.7")), "b.example" to listOf(ip("198.51.100.9"))), 12)
        assertEquals("DNS OK • 2/2 names public IPv4 • no IPv6 • 12 ms", ok)
        val bad = LogFiles.dnsSummary(listOf("a.example" to listOf(ip("10.10.34.35")), "b.example" to listOf(ip("2001:db8::1")), "c.example" to null), 30)
        assertTrue(bad, bad.startsWith("DNS problem"))
        assertTrue(bad.contains("no answer: c.example") && bad.contains("private/filtered answer: a.example") && bad.contains("IPv6 answer: b.example"))
        assertFalse(bad.contains("10.10.34.35") || bad.contains("2001:db8"))
    }

    @Test fun exportReadsEachFileAndRedactsIt() {
        val dir = Files.createTempDirectory("logfiles").toFile()
        val helper = File(dir, "helper.log").apply { writeText("10:00:00 [helper] engines in C:\\Users\\Example Person\\AppData from 203.0.113.9\n") }
        val proxy = File(dir, "proxy-mode.log").apply { writeText("10:00:01 [proxy] node de1.example.com ok\n") }
        val book = NodeBook(listOf(Node("n1", "x", NodeProtocol.VLESS, "de1.example.com", 443, "{}")))
        val files = listOf("Helper" to helper, "System Proxy mode" to proxy, "App" to File(dir, "missing.log"))

        val zip = File(dir, "out/log.zip")
        LogFiles.export(zip, listOf("state: CONNECTED"), listOf("10:00:02 [sing-box] started"), book, files)
        val names = ZipFile(zip).use { z -> z.entries().toList().map { it.name } }
        assertEquals(listOf("maximus-log.txt", "summary.txt", "live-log.txt", "helper.txt", "system-proxy-mode.txt"), names)
        val all = ZipFile(zip).use { z -> z.entries().toList().joinToString("\n") { z.getInputStream(it).readBytes().toString(Charsets.UTF_8) } }
        listOf("Example Person", "203.0.113.9", "de1.example.com").forEach { assertFalse(it, all.contains(it)) }
        assertTrue(all.contains("C:\\Users\\<user>\\AppData") && all.contains("<server>"))

        val txt = File(dir, "log.txt")
        LogFiles.export(txt, listOf("state: IDLE"), emptyList(), book, files)
        val t = txt.readText()
        assertTrue(t.startsWith("MAXIMUS VPN desktop") && t.contains("===== Helper (1 lines) =====") && !t.contains("Example Person"))
    }

    @Test fun nodeServersAreSecretsInTheExportIdentity() {
        val id = LogFiles.identity(NodeBook(listOf(Node("n1", "x", NodeProtocol.TROJAN, "fi3.example.com", 443, "{}"))))
        assertTrue("fi3.example.com" in id.secrets)
    }
}
