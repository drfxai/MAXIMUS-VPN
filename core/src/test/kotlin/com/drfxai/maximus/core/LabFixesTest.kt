package com.drfxai.maximus.core

import com.drfxai.maximus.core.lab.ConfigRevival
import com.drfxai.maximus.core.lab.DiscoveryKind
import com.drfxai.maximus.core.lab.LabBook
import com.drfxai.maximus.core.lab.LabBooks
import com.drfxai.maximus.core.lab.LabDiscovery
import com.drfxai.maximus.core.lab.LabFamily
import com.drfxai.maximus.core.lab.ProtocolLab
import com.drfxai.maximus.core.lab.ShadowLink
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.NodeProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Windows LAB fixes: protocol rounds that did not run, network visits, prior transports, revival duplicates. */
class LabFixesTest {
    private fun node(id: String, protocol: NodeProtocol = NodeProtocol.TROJAN, link: String? = null, ok: Boolean? = null) =
        Node(id, "Sample $id", protocol, "edge.example.com", 443, "{}", link = link, lastTestOk = ok)

    @Test fun cancelledRoundsAreSkippedNotFailures() {
        var calls = 0
        val lab = ProtocolLab { list -> calls++; list.map { 120L } }
        // Cancel after the first round: the two rounds that never ran must not count as "no answer".
        val r = lab.runOnSaved(listOf(node("a")), rounds = 3, cancelled = { calls >= 1 }).single()
        assertEquals(1, calls)
        assertEquals(3, r.latenciesMs.size)
        assertEquals(2, r.skippedRounds)
        assertEquals(1, r.measuredRounds)
        assertTrue(r.wasMeasured && r.works)
        // Success is out of the rounds measured, so a short run is not scored as 1/3 reliable.
        assertEquals(ProtocolLab.score(r.copy(latenciesMs = listOf(120L), skippedRounds = 0), com.drfxai.maximus.core.lab.LabPriority.BALANCED), r.score)
    }

    @Test fun notRunEntriesAreNotMeasured() {
        val lab = ProtocolLab { list -> list.map { ProtocolLab.NOT_RUN } }
        val r = lab.runOnSaved(listOf(node("a")), rounds = 3).single()
        assertFalse(r.wasMeasured)
        assertFalse(r.works)
        assertEquals("Test did not run", r.note)
        // A real failure stays a measured "no answer".
        val failed = ProtocolLab { list -> list.map { null } }.runOnSaved(listOf(node("b")), rounds = 2).single()
        assertTrue(failed.wasMeasured); assertFalse(failed.works); assertEquals(2, failed.measuredRounds)
    }

    @Test fun aShortMeasureListCountsAsNotRun() {
        val r = ProtocolLab { emptyList() }.runOnSaved(listOf(node("a")), rounds = 2).single()
        assertFalse(r.wasMeasured)
    }

    @Test fun visitsCountReturnsNotEverySighting() {
        val min = 60_000L
        var b = LabBooks.seen(LabBook(), "home", "Wi-Fi · home", 0)
        assertEquals(1, b.networks.single().visits)
        b = LabBooks.seen(b, "home", "Wi-Fi · home", 5 * min)
        b = LabBooks.seen(b, "home", "Wi-Fi · home", 10 * min)
        assertEquals(1, b.networks.first { it.key == "home" }.visits)
        b = LabBooks.seen(b, "home", "Wi-Fi · home", 10 * min + LabBooks.VISIT_GAP_MS)
        assertEquals(2, b.networks.first { it.key == "home" }.visits)
        b = LabBooks.seen(b, "cafe", "Wi-Fi · cafe", 10 * min + LabBooks.VISIT_GAP_MS + min)
        b = LabBooks.seen(b, "home", "Wi-Fi · home", 10 * min + LabBooks.VISIT_GAP_MS + 2 * min)
        assertEquals(3, b.networks.first { it.key == "home" }.visits)
    }

    @Test fun healthComesFromConnectionResults() {
        var b = LabBooks.seen(LabBook(), "home", "Wi-Fi", 0)
        assertNull(b.networks.single().health)
        b = LabBooks.result(b, "home", true); b = LabBooks.result(b, "home", false); b = LabBooks.result(b, "home", true); b = LabBooks.result(b, "home", true)
        assertEquals(75, b.networks.single().health)
    }

    @Test fun priorTransportsUseTheFamilysTransport() {
        val d = listOf(
            LabDiscovery(DiscoveryKind.TRANSPORT_WORKS, "home", LabFamily.WEBSOCKET.displayName, "", 1),
            LabDiscovery(DiscoveryKind.TRANSPORT_WORKS, "home", LabFamily.HYSTERIA2.displayName, "", 1),
            LabDiscovery(DiscoveryKind.TRANSPORT_WORKS, "home", "UDP", "", 1),
            LabDiscovery(DiscoveryKind.TRANSPORT_BLOCKED, "home", LabFamily.REALITY.displayName, "", 1),
            LabDiscovery(DiscoveryKind.TRANSPORT_WORKS, "other", LabFamily.REALITY.displayName, "", 1),
        )
        // WebSocket is plain TCP (as plan() orders it), not TLS; unknown subjects and other networks are ignored.
        assertEquals(listOf("TCP_PLAIN", "UDP"), ShadowLink.priorTransports(d, "home"))
    }

    @Test fun revivalDoesNotStackSuffixesOrDuplicates() {
        assertEquals("Sample · revived", ConfigRevival.revivedName("Sample"))
        assertEquals("Sample · revived", ConfigRevival.revivedName("Sample · revived"))
        val original = node("o", link = "vless://o", ok = false)
        val copy = node("c", link = "vless://variant", ok = true)
        assertEquals("c", ConfigRevival.alreadyRevived(original, setOf("vless://variant"), listOf(original, copy))?.id)
        // A copy that failed since does not block a new revival; an unrelated config never does.
        assertNull(ConfigRevival.alreadyRevived(original, setOf("vless://variant"), listOf(original, copy.copy(lastTestOk = false))))
        assertNull(ConfigRevival.alreadyRevived(original, setOf("vless://other"), listOf(original, copy)))
    }
}
