package com.drfxai.maximus.desktop

import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import com.drfxai.maximus.desktop.helper.EngineFiles
import com.drfxai.maximus.desktop.helper.GatewayFirewall
import com.drfxai.maximus.desktop.ui.chainLabel
import com.drfxai.maximus.desktop.ui.logSource
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FeaturesDesktopTest {
    @Test fun firewallRuleIsPrivateOnlyAndRemoved() {
        val calls = ArrayList<List<String>>()
        val fw = GatewayFirewall { calls += it; 0 to "" }
        fw.open(10808)
        assertTrue(calls.last().containsAll(listOf("localport=10808", "profile=private", "dir=in", "protocol=TCP")))
        fw.close()
        assertEquals(listOf("netsh", "advfirewall", "firewall", "delete", "rule", "name=${GatewayFirewall.RULE}"), calls.last())
        val n = calls.size; fw.close(); assertEquals(n, calls.size) // nothing to remove twice
    }

    @Test fun logGroupsAndChainLabels() {
        assertEquals("psiphon", logSource("10:00:01 [psiphon] started"))
        assertEquals("sing-box", logSource("10:00:01 [sing-box] sing-box started"))
        assertEquals("app", logSource("plain line"))
        val nodes = listOf(Node("n1", "Frankfurt", NodeProtocol.VLESS, "x.example.com", 443, "{}"))
        assertEquals("Psiphon → Frankfurt", chainLabel("chain-psiphon-node:n1", nodes, "en"))
        assertEquals("Frankfurt → Psiphon", chainLabel("chain-node-psiphon:n1", nodes, "en"))
        assertEquals("لنترن ← Frankfurt", chainLabel("chain-lantern-node:n1", nodes, "fa"))
        assertEquals(null, chainLabel("psiphon", nodes, "en"))
    }

    @Test fun engineFilesOfferChainsAndShirokhorshidOnlyWhenPresent() {
        val dir = Files.createTempDirectory("eng").toFile()
        File(dir, EngineId.SINGBOX).writeText("x")
        File(dir, EngineId.PSIPHON_EXE).writeText("x")
        File(dir, "psiphon").mkdirs(); File(dir, "psiphon/public-config.json").writeText("{}")
        val a = EngineFiles(dir).available()
        assertTrue(EngineId.CHAIN_PSIPHON_NODE in a && EngineId.CHAIN_NODE_PSIPHON in a)
        assertFalse(EngineId.SHIROKHORSHID in a || EngineId.CHAIN_LANTERN_NODE in a)
        File(dir, EngineId.SHIROKHORSHID_EXE).writeText("x")
        assertTrue(EngineId.SHIROKHORSHID in EngineFiles(dir).available())
        assertFalse(EngineFiles(dir).rulesAvailable())
        File(dir, "rules").mkdirs(); File(dir, "rules/geoip-ir.srs").writeText("x"); File(dir, "rules/geosite-category-ir.srs").writeText("x")
        assertTrue(EngineFiles(dir).rulesAvailable())
    }

    @Test fun parallelRunsEverythingAndStops() {
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        parallel((1..50).toList(), 8, AtomicBoolean(false), { i: Int, r: Int -> seen += r; assertEquals(i * 2, r) }) { it * 2 }
        assertEquals(50, seen.size)
        val stop = AtomicBoolean(true)
        var ran = 0
        parallel((1..50).toList(), 4, stop, { _: Int, _: Int -> ran++ }) { it }
        assertEquals(0, ran)
    }

    @Test fun settingsDefaultsAreSafe() {
        val s = DesktopSettings()
        assertFalse(s.gatewayEnabled)
        assertTrue(!s.routing.iranDirect && s.routing.pingDirect) // Global by default
        assertTrue(s.preflight)
        assertEquals(com.drfxai.maximus.core.ipc.ConnectionMode.TUN, s.mode)
    }
}
