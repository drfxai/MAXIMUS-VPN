package com.example.vpn.netaware

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #463: new log and report lines carry no raw IP, UUID, token or subscription URL, and the diagnostic report stays
 * readable (the 2026-12-29 report drowned its decisions in hundreds of Psiphon "updated server" DEBUG lines).
 */
class DiagnosticRedactionAndNoiseTest {
    @After fun tearDown() = NetworkDecisionLog.clear()

    private val ipv4 = Regex("\\b\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b")
    private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    @Test fun decisionLogRedactsAddressesUuidsAndSubscriptionUrls() {
        NetworkDecisionLog.record("dns", "server 198.51.100.23 for 3f1e2d4c-1a2b-4c3d-8e9f-0a1b2c3d4e5f via " +
            "https://sub.example.org/sub?token=abcdefghijklmnop")
        val line = NetworkDecisionLog.lines().single()
        assertFalse(line, ipv4.containsMatchIn(line.replace("198.51.x.x", "")))
        assertFalse(line, uuid.containsMatchIn(line))
        assertFalse(line, line.contains("abcdefghijklmnop"))
    }

    @Test fun decisionLogIsBounded() {
        repeat(NetworkDecisionLog.MAX_LINES + 25) { NetworkDecisionLog.record("race", "line $it") }
        assertEquals(NetworkDecisionLog.MAX_LINES, NetworkDecisionLog.lines().size)
        assertTrue(NetworkDecisionLog.lines().last().endsWith("line ${NetworkDecisionLog.MAX_LINES + 24}"))
    }

    @Test fun decisionReasonAndLadderLinesNameStepsNotAddresses() {
        val reason = DecisionReason(network = "Irancell", udpFiltered = true,
            skipped = listOf(DecisionReason.Skipped("US · VIP Hysteria2 Fast", PathScorer.SkipReason.UDP_FILTERED)),
            chosen = "US · VIP Tunnel XHTTP", why = DecisionReason.Why.BEST_SCORE, dnsStep = ResolveLadder.Step.CLEAN_IP)
        assertEquals("Irancell: UDP filtered; US · VIP Hysteria2 Fast skipped; US · VIP Tunnel XHTTP selected; clean IP used; " +
            "most stable path on this network.", reason.englishLine())
        ResolveLadder.Step.entries.forEach { assertFalse(ipv4.containsMatchIn(it.label)) }
    }

    @Test fun profileSummaryHasCapabilitiesOnly() {
        val store = NetAwareFixtures.MemoryStore()
        val book = NetworkProfileBook(store.load, store.save, clock = { 1_000L })
        book.recordUdp(NetAwareFixtures.IRANCELL, filtered = true)
        book.recordHeavy(NetAwareFixtures.IRANCELL, true)
        val summary = book.profile(NetAwareFixtures.IRANCELL).summary(1_000L)
        assertEquals("UDP filtered · heavy · nothing learned yet", summary)
    }

    @Test fun reportSnapshotCollapsesEngineFloodAndKeepsDecisions() {
        val lines = buildList {
            add("12:55:01 [NETWORK] Irancell (cell:43235): filtered (metered, udp filtered)")
            add("12:55:02 [SMART] First wave: US · VIP Tunnel XHTTP carried a real request in 1244 ms (4 raced in parallel, 2100 ms).")
            repeat(480) { i -> add("12:56:${(i % 60).toString().padStart(2, '0')} [PSIPHON] DEBUG updated server ${"%08x".format(i * 7919)} region FR") }
            add("12:58:30 [FAILOVER] Node US · VIP Hysteria2 Fast failed a real traffic check (2/2 in a row, 2 in 1 min).")
            repeat(300) { i -> add("12:59:${(i % 60).toString().padStart(2, '0')} [RADIANCE] dial attempt $i to edge") }
            add("13:00:00 [NETAWARE] Irancell: UDP filtered; US · VIP Tunnel XHTTP selected; most stable path on this network.")
        }
        val out = com.example.vpn.netaware.LogNoise.collapse(lines)
        // Snapshot: 2 decisions + 3 kept + 1 marker (Psiphon) + 1 decision + 3 kept + 1 marker (Radiance) + 1 decision.
        assertEquals(12, out.size)
        assertTrue(out.any { it.startsWith("… 477 more similar lines collapsed: ") && it.contains("[psiphon] debug updated server") })
        assertTrue(out.any { it.startsWith("… 297 more similar lines collapsed: ") })
        assertTrue(out.any { it.contains("[SMART] First wave") })
        assertTrue(out.any { it.contains("[FAILOVER]") })
        assertTrue(out.last().contains("[NETAWARE]"))
        assertEquals("the marker sits where the flood began", out[5], out.first { it.startsWith("… 477") })
    }

    @Test fun reportIsBoundedEvenWithManyDistinctLines() {
        val lines = (0 until 5_000).map { "[ENGINE] distinct message ${('a' + it % 26)}${('a' + (it / 26) % 26)}${('a' + (it / 676) % 26)}" }
        val out = LogNoise.collapse(lines, maxLines = 500)
        assertEquals(500, out.size)
        assertTrue(out.any { it.contains("lines left out to keep the report readable") })
    }
}
