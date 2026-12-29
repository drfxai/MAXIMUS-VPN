package com.example.panels.servers.tunnel

import com.example.panels.servers.InstalledTool
import com.example.panels.servers.ManagedServer
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.tunnel.TunnelAlertLogic.Check
import com.example.panels.servers.tunnel.TunnelAlertLogic.Kind
import com.example.panels.servers.tunnel.TunnelAlertLogic.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelAlertTest {
    private val iranT = Target("srv:iran", Kind.IRAN, "Tehran", "198.51.100.20", 22)
    private val abroadT = Target("srv:abroad", Kind.ABROAD, "Frankfurt", "203.0.113.7", 22)

    private fun run(state: Map<String, TunnelAlertLogic.Entry>, vararg checks: Check) = TunnelAlertLogic.next(state, checks.toList())

    @Test fun alertsOnceAfterThreeFailuresAndOnceWhenBack() {
        var s = emptyMap<String, TunnelAlertLogic.Entry>()
        repeat(2) { s = run(s, Check(iranT, false)).also { o -> assertTrue(o.down.isEmpty()) }.state }
        val third = run(s, Check(iranT, false))
        assertEquals(listOf(iranT), third.down)
        s = third.state
        // Still down: no second alert for the same outage.
        repeat(5) { s = run(s, Check(iranT, false)).also { o -> assertTrue(o.down.isEmpty()); assertTrue(o.up.isEmpty()) }.state }
        val back = run(s, Check(iranT, true))
        assertEquals(listOf(iranT), back.up)
        assertTrue(back.down.isEmpty())
        // A pass with no alert before says nothing.
        assertTrue(run(back.state, Check(iranT, true)).up.isEmpty())
    }

    @Test fun aPassInBetweenResetsTheCountAndUncheckedKeepsIt() {
        var s = run(emptyMap(), Check(abroadT, false)).state
        s = run(s, Check(abroadT, false)).state
        s = run(s, Check(abroadT, true)).state
        s = run(s, Check(abroadT, false)).state
        s = run(s, Check(abroadT, false)).state
        assertTrue(run(s, Check(abroadT, null)).down.isEmpty())
        s = run(s, Check(abroadT, null)).state
        assertEquals(2, s.getValue(abroadT.key).fails)
        assertEquals(listOf(abroadT), run(s, Check(abroadT, false)).down)
    }

    @Test fun stateSurvivesEncoding() {
        val s = run(run(run(emptyMap(), Check(iranT, false)).state, Check(iranT, false)).state, Check(iranT, false)).state
        val back = TunnelAlertLogic.decode(TunnelAlertLogic.encode(s))
        assertEquals(s, back)
        assertTrue(TunnelAlertLogic.decode("not json").isEmpty())
    }

    @Test fun targetsCoverBothServersAndTheirPanels() {
        val abroad = ManagedServer(name = "Frankfurt", host = "203.0.113.7", location = ServerLocation.ABROAD, hostKeySha256 = "SHA256:def", password = "pw")
            .withTool(InstalledTool(ServerToolCatalog.XUI, port = 2053))
        val spec = mapOf("role" to "iran", "iranId" to "x", "abroadId" to abroad.id)
        val iranPlain = ManagedServer(name = "Tehran", host = "198.51.100.20", location = ServerLocation.IRAN, hostKeySha256 = "SHA256:abc", password = "pw")
        // Without a tunnel there is nothing to watch.
        assertTrue(TunnelAlertLogic.targets(listOf(iranPlain, abroad)).isEmpty())
        val tunnelSettings = TunnelSpec(
            iranId = iranPlain.id, abroadId = abroad.id, transports = setOf(TunnelTransport.REALITY), rotationHours = 24,
            seed = "00112233445566778899aabbccddeeff", avoidPorts = emptySet(), fixedPorts = mapOf(TunnelTransport.REALITY to 31001),
            entryPort = 42001, entryUuid = "11111111-2222-4333-8444-555555555555", entrySni = "www.digikala.com", entryShortId = "a1b2c3d4",
            linkUuid = "66666666-7777-4888-9999-000000000000", exitSni = "www.microsoft.com", exitShortId = "0f0e0d0c",
            xhttpPath = "/a1b2c3d4e5f6", hyPort = 45000, hyAuth = "A".repeat(24), hyObfs = "b".repeat(24), hyLocalPort = 15000
        ).toSettings(TunnelSpec.ROLE_IRAN)
        assertTrue(spec.isNotEmpty())
        val iran = iranPlain.withTool(InstalledTool(ServerToolCatalog.MAXIMUS_TUNNEL, port = 42001, settings = tunnelSettings))
        val t = TunnelAlertLogic.targets(listOf(iran, abroad)).getValue(iran)
        assertEquals(Kind.IRAN, t[0].kind); assertEquals("srv:${iran.id}", t[0].key)
        assertEquals(Kind.ABROAD, t[1].kind); assertEquals("203.0.113.7", t[1].host)
        assertEquals(Kind.PANEL, t[2].kind); assertEquals(2053, t[2].port); assertTrue(t[2].label.contains("x-ui"))
    }

    @Test fun probeScriptParsesAndChangesNothing() {
        val script = TunnelAlertLogic.probeScript(listOf(abroadT, Target("panel:a:xui", Kind.PANEL, "x", "203.0.113.7", 2053))).text
        assertTrue(script.contains("probe 0 '203.0.113.7' 22")); assertTrue(script.contains("probe 1 '203.0.113.7' 2053"))
        assertFalse(script.contains("§") || script.contains("@@"))
        val p = ProcessBuilder("sh", "-n").redirectErrorStream(true).start()
        p.outputStream.use { it.write(script.toByteArray()) }
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(out, 0, p.waitFor())
        val parsed = TunnelAlertLogic.parseProbes("noise\nR 0 ok\nR 1 no\nR 2 unknown\n")
        assertEquals(true, parsed[0]); assertEquals(false, parsed[1]); assertNull(parsed[2]); assertTrue(2 in parsed)
        assertTrue(runCatching { TunnelAlertLogic.probeScript(listOf(abroadT.copy(host = "x;rm -rf /"))) }.isFailure)
    }
}
