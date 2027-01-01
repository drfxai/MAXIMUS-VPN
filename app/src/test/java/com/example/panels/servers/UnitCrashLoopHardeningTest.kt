package com.example.panels.servers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every Maximus systemd unit stops a crash loop instead of restarting forever: a start limit in
 * [Unit], a restart delay that backs off, and a fixed 15 s delay on systemd older than 254.
 */
class UnitCrashLoopHardeningTest {
    private val unit = ToolScripts.unit("Maximus Tunnel Hysteria2 client", listOf("ExecStart=/usr/local/lib/maximus/tunnel/hysteria client"))

    private fun section(name: String): List<String> {
        val lines = unit.lines()
        val start = lines.indexOf("[$name]")
        val end = lines.drop(start + 1).indexOfFirst { it.startsWith("[") }.let { if (it < 0) lines.size else start + 1 + it }
        return lines.subList(start + 1, end)
    }

    @Test
    fun startLimitIsInTheUnitSection() {
        assertTrue(section("Unit").containsAll(listOf("StartLimitIntervalSec=300", "StartLimitBurst=10")))
        assertTrue(section("Service").none { it.startsWith("StartLimit") })
    }

    @Test
    fun restartBacksOff() {
        val service = section("Service")
        assertTrue(service.containsAll(listOf("Restart=always", "RestartSec=5", "RestartSteps=6", "RestartMaxDelaySec=120")))
        assertEquals(1, service.count { it.startsWith("RestartSec=") })
    }

    @Test
    fun olderSystemdGetsAFixedDelay() {
        val text = ToolScripts.script("write_file /etc/systemd/system/x.service 0644 <<'EOF'\nx\nEOF", listOf("a"), mutating = false).text
        assertTrue(text.contains("sd_compat_unit() {"))
        assertTrue(text.contains("case \"\$1\" in /etc/systemd/system/*.service) sd_compat_unit \"\$wf\" ;; esac"))
        assertTrue(text.contains("\"\${sdv:-0}\" -lt 254"))
        assertTrue(text.contains("-e 's/^RestartSec=.*/RestartSec=15/'"))
    }
}
