package com.example.vpn.smart

import com.example.vpn.smart.BlockSignature.CutStyle
import com.example.vpn.smart.BlockSignature.Evidence
import com.example.vpn.smart.BlockSignature.Operator
import com.example.vpn.smart.BlockSignature.Pattern
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BlockSignatureTest {
    @Test fun operatorsFollowMahsaNetNovember2026() {
        assertEquals(Pattern.TCP_RST, BlockSignature.expected(Operator.MCI))
        assertEquals(Pattern.TCP_RST, BlockSignature.expected(Operator.TCI))
        assertEquals(Pattern.TCP_RST, BlockSignature.expected(Operator.SHATEL))
        assertEquals(Pattern.NON_TLS_REPLY, BlockSignature.expected(Operator.IRANCELL))
        assertEquals(Pattern.NON_TLS_REPLY, BlockSignature.expected(Operator.ASIATECH))
        assertEquals(Pattern.SILENT_DROP, BlockSignature.expected(Operator.RIGHTEL))
        assertEquals(Pattern.SILENT_DROP, BlockSignature.expected(Operator.IRANCELL, ipv6 = true))
        assertNull(BlockSignature.expected(Operator.OTHER))
    }

    @Test fun mobileNetworkCodesNameTheOperator() {
        assertEquals(Operator.MCI, BlockSignature.operatorForNetworkKey("cell:43211"))
        assertEquals(Operator.IRANCELL, BlockSignature.operatorForNetworkKey("cell:43235"))
        assertEquals(Operator.RIGHTEL, BlockSignature.operatorForNetworkKey("cell:43220"))
        assertEquals(Operator.OTHER, BlockSignature.operatorForNetworkKey("wifi"))
        assertEquals(Operator.OTHER, BlockSignature.operatorForNetworkKey(null))
    }

    @Test fun observedHandshakeCutsWinOverTheExpectation() {
        val c = BlockSignature.classify(Evidence(Operator.MCI, BlockSignature.OperatorSource.NETWORK_CODE,
            handshakeCuts = listOf(CutStyle.SILENT, CutStyle.SILENT, CutStyle.RST)))
        assertTrue(Pattern.SILENT_DROP in c.observed)
        assertTrue(c.has(Pattern.SILENT_DROP))
        assertFalse(c.has(Pattern.TCP_RST))
        assertTrue(c.mismatch)
        assertTrue(c.line(), c.line().contains("differs from the report"))
    }

    @Test fun withNothingMeasuredTheOperatorsPatternIsExpected() {
        val c = BlockSignature.classify(Evidence(Operator.IRANCELL, BlockSignature.OperatorSource.NETWORK_CODE))
        assertTrue(c.observed.isEmpty())
        assertTrue(c.has(Pattern.NON_TLS_REPLY))
        assertTrue(c.iranian)
        assertFalse(c.mismatch)
    }

    @Test fun udpEarlyCutoffAndSilentTunnelsComeFromMeasurements() {
        val c = BlockSignature.classify(Evidence(udpBlocked = false, udpFlowCutoffs = 1, earlyCutoffs = 2, silentTunnels = 1))
        assertTrue(c.has(Pattern.UDP_CUTOFF))
        assertTrue(c.has(Pattern.EARLY_FLOW_CUTOFF))
        assertTrue(c.has(Pattern.SILENT_TUNNEL))
        // No Iranian operator and no handshake pattern: not treated as Iran's filter by these alone.
        assertFalse(c.iranian)
        assertTrue(BlockSignature.classify(Evidence(udpBlocked = true)).has(Pattern.UDP_CUTOFF))
        assertTrue(BlockSignature.classify(Evidence(iranLike = true)).iranian)
        assertTrue(BlockSignature.classify(Evidence(handshakeCuts = listOf(CutStyle.RST))).iranian)
    }

    @Test fun theLogLineNamesOperatorAsnAndPatternsOnly() {
        val line = BlockSignature.classify(Evidence(Operator.SHATEL, BlockSignature.OperatorSource.ADDRESS,
            handshakeCuts = listOf(CutStyle.RST), udpBlocked = true)).line()
        assertEquals("block-signature · operator=shatel (AS31549) via asn · observed=tcp_rst,udp_cutoff · expected=tcp_rst · iran=true", line)
    }

    @Test fun theTableMatchesLongestPrefixForBothFamilies() {
        val t = BlockSignature.OperatorTable.parse("""
            # comment
            tci 2.176.0.0/12
            mci 2.176.10.0/24
            irancell 2a01:5ec0::/29
            bogus 1.2.3.0/24
            shatel not-a-cidr
        """.trimIndent())
        assertEquals(3, t.size)
        assertEquals(Operator.TCI, t.lookup("2.180.1.1"))
        assertEquals(Operator.MCI, t.lookup("2.176.10.200"))
        assertEquals(Operator.IRANCELL, t.lookup("2a01:5ec0:1234::1"))
        assertEquals(Operator.OTHER, t.lookup("8.8.8.8"))
        assertEquals(Operator.OTHER, t.lookup("example.com"))
        assertEquals(Operator.OTHER, t.lookup(null))
    }

    @Test fun addressLiteralsParseWithoutLookups() {
        assertEquals(4, BlockSignature.OperatorTable.parseAddress("37.202.246.137")?.size)
        assertEquals(16, BlockSignature.OperatorTable.parseAddress("2001:db8::1")?.size)
        assertEquals(16, BlockSignature.OperatorTable.parseAddress("::ffff:1.2.3.4")?.size)
        assertNull(BlockSignature.OperatorTable.parseAddress("256.1.1.1"))
        assertNull(BlockSignature.OperatorTable.parseAddress("1:2:3"))
        assertNull(BlockSignature.OperatorTable.parseAddress("a::b::c"))
    }

    @Test fun theBundledTableNamesTheSixIsps() {
        val f = listOf(File("src/main/assets/iran/operators.txt"), File("app/src/main/assets/iran/operators.txt"),
            File("../app/src/main/assets/iran/operators.txt")).firstOrNull { it.isFile } ?: return
        val t = BlockSignature.OperatorTable.parse(f.readText())
        assertTrue(t.size > 300)
        // Well-known ranges: MCI 5.52.0.0/16, TCI 2.176.0.0/12, Irancell 5.112.0.0/12.
        assertEquals(Operator.MCI, t.lookup("5.52.1.1"))
        assertEquals(Operator.TCI, t.lookup("2.180.0.1"))
        assertEquals(Operator.IRANCELL, t.lookup("5.120.0.1"))
        assertEquals(Operator.OTHER, t.lookup("1.1.1.1"))
    }

    @Test fun traceBodiesGiveThePublicAddress() {
        assertEquals("5.52.1.2", BlockSignature.traceAddress("fl=1\nh=x\nip=5.52.1.2\nts=1\nloc=IR\n"))
        assertNull(BlockSignature.traceAddress("loc=IR"))
    }
}

class BlockAwareOrderTest {
    private val iran = BlockSignature.classify(Evidence(Operator.MCI, BlockSignature.OperatorSource.NETWORK_CODE))
    private val udpCut = BlockSignature.classify(Evidence(Operator.RIGHTEL, BlockSignature.OperatorSource.NETWORK_CODE, udpBlocked = true))
    private val elsewhere = BlockSignature.classify(Evidence())

    @Test fun nothingChangesOffIransFilter() {
        val items = listOf("ech", "frag", "udp")
        val t = mapOf("ech" to BlockAwareOrder.Traits(ech = true), "frag" to BlockAwareOrder.Traits(fragment = true),
            "udp" to BlockAwareOrder.Traits(udpHeavy = true))
        val r = BlockAwareOrder.order(items, elsewhere) { t.getValue(it) }
        assertEquals(items, r.items)
        assertTrue(r.dropped.isEmpty())
    }

    @Test fun echIsDroppedAndFragmentPresetsGoLast() {
        val t = mapOf("frag" to BlockAwareOrder.Traits(fragment = true), "ech" to BlockAwareOrder.Traits(ech = true),
            "reality" to BlockAwareOrder.Traits(), "lantern" to BlockAwareOrder.Traits(multiExit = true))
        val r = BlockAwareOrder.order(listOf("frag", "ech", "reality", "lantern"), iran) { t.getValue(it) }
        assertEquals(listOf("reality", "lantern", "frag"), r.items)
        assertEquals(listOf("ech"), r.dropped.map { it.first })
    }

    @Test fun udpHeavyEnginesAreSkippedWhenUdpIsCut() {
        val t = mapOf("hy2" to BlockAwareOrder.Traits(udpHeavy = true), "psiphon" to BlockAwareOrder.Traits(multiExit = true))
        val r = BlockAwareOrder.order(listOf("hy2", "psiphon"), udpCut) { t.getValue(it) }
        assertEquals(listOf("psiphon"), r.items)
        // Only UDP engines left: nothing is dropped, the search still runs.
        val only = BlockAwareOrder.order(listOf("hy2"), udpCut) { t.getValue(it) }
        assertEquals(listOf("hy2"), only.items)
        assertTrue(only.dropped.isEmpty())
        // UDP not cut on MCI here: kept.
        assertEquals(listOf("hy2", "psiphon"), BlockAwareOrder.order(listOf("hy2", "psiphon"), iran) { t.getValue(it) }.items)
    }

    @Test fun fakeSniFollowsTheHandshakePattern() {
        val rst = BlockSignature.classify(Evidence(handshakeCuts = listOf(CutStyle.RST)))
        val drop = BlockSignature.classify(Evidence(handshakeCuts = listOf(CutStyle.SILENT)))
        assertTrue(BlockAwareOrder.decide(BlockAwareOrder.Traits(fakeSni = true), rst).factor!! > 1.0)
        assertTrue(BlockAwareOrder.decide(BlockAwareOrder.Traits(fakeSni = true), drop).factor!! < 1.0)
    }

    @Test fun earlyCutoffsFavourEnginesWithManyExits() {
        val early = BlockSignature.classify(Evidence(Operator.TCI, BlockSignature.OperatorSource.ADDRESS, earlyCutoffs = 1))
        val t = mapOf("server" to BlockAwareOrder.Traits(), "lantern" to BlockAwareOrder.Traits(multiExit = true))
        assertEquals(listOf("lantern", "server"), BlockAwareOrder.order(listOf("server", "lantern"), early) { t.getValue(it) }.items)
    }

    @Test fun traitsComeFromPlainFields() {
        assertTrue(BlockAwareOrder.traitsOf(null, "HYSTERIA2", "tcp").udpHeavy)
        assertTrue(BlockAwareOrder.traitsOf(null, "VLESS", "kcp").udpHeavy)
        assertTrue(BlockAwareOrder.traitsOf("masque", "MIXED", null).udpHeavy)
        assertTrue(BlockAwareOrder.traitsOf("aether", "MIXED", null, carrier = "wireguard").udpHeavy)
        assertFalse(BlockAwareOrder.traitsOf("aether", "MIXED", null, carrier = "h2").udpHeavy)
        assertFalse(BlockAwareOrder.traitsOf("aether", "MIXED", null, carrier = "auto").udpHeavy)
        assertTrue(BlockAwareOrder.traitsOf(null, "VLESS", "ws", finalMask = """{"tcp":[{"type":"fragment"}]}""").fragment)
        assertTrue(BlockAwareOrder.traitsOf(null, "VLESS", "ws", echConfig = "AEX+DQ==").ech)
        assertTrue(BlockAwareOrder.traitsOf("radiance", "MIXED", null).multiExit)
        assertFalse(BlockAwareOrder.traitsOf("dns-tunnel", "MIXED", null).udpHeavy)
    }
}
