package com.example.vpn.dns

import com.example.vpn.BundledResolvers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 2027-01-01 resolver scan: curated lists, DoT flags, transport tags and TCP-first ranking. */
class ResolverListsTest {
    private val assets = listOf(File("src/main/assets/resolvers"), File("app/src/main/assets/resolvers")).first { it.isDirectory }

    @Test fun dotIsProbedOnlyForDnsSbDns4euAndShecan() {
        val dot = (ResolverScanner.PUBLIC + ResolverScanner.IRAN).filter { it.dot }.map { it.ip }.toSet()
        assertEquals(setOf("45.11.45.11", "185.222.222.222", "86.54.11.100", "178.22.122.100"), dot)
        // A configured Shecan gets its DoT probe too.
        assertTrue(ResolverScanner.candidates(listOf("178.22.122.100"), emptyList()).first().dot)
        assertFalse(ResolverScanner.candidates(listOf("1.1.1.1"), emptyList()).first().dot)
    }

    @Test fun iranianListKeepsWorkingResolversTcpFirstAndDropsDeadOnes() {
        val iran = ResolverScanner.IRAN.map { it.ip }
        for (ip in listOf("178.22.122.100", "78.157.42.100", "185.55.226.26", "85.15.1.14", "2.189.44.44", "2.189.1.1",
            "217.218.127.127", "217.218.155.155")) assertTrue(ip, ip in iran)
        for (ip in listOf("185.55.225.25", "185.55.224.24", "37.32.5.60", "78.157.60.6", "194.104.158.48", "5.202.100.100"))
            assertFalse(ip, ip in iran)
        assertTrue(iran.none { it.startsWith("10.202.") })
        val udpOnly = ResolverScanner.IRAN.filter { it.transport == ResolverScanner.Transport.UDP }.map { it.ip }
        assertEquals(listOf("217.218.127.127", "217.218.155.155"), udpOnly)
        // UDP-only ones come after every TCP-capable one.
        assertTrue(ResolverScanner.IRAN.takeLast(udpOnly.size).all { it.transport == ResolverScanner.Transport.UDP })
    }

    @Test fun bundledTagsParseAndRankTcpFirst() {
        val tags = BundledResolvers.parseTags(sequenceOf("# comment", "2.189.44.44 both", "217.218.127.127 udp",
            "85.15.1.14 tcp", "10.0.0.1 both", "1.2.3.4 quic", ""))
        assertEquals(mapOf("2.189.44.44" to "both", "217.218.127.127" to "udp", "85.15.1.14" to "tcp"), tags)
        val ranked = BundledResolvers.tcpFirst(listOf("217.218.127.127", "9.9.9.9", "85.15.1.14", "2.189.44.44")) { tags[it] }
        assertEquals(listOf("2.189.44.44", "85.15.1.14", "9.9.9.9", "217.218.127.127"), ranked)
        assertNull(tags["9.9.9.9"])
    }

    @Test fun shippedPartsMatchTheTransportFileInTcpFirstOrder() {
        val parts = (1..6).map { File(assets, "part_$it.txt").readLines().filter { it.isNotBlank() } }
        parts.forEach { assertTrue(it.size in 50..10_000) }
        val all = parts.flatten()
        assertEquals(all.size, all.toSet().size)
        val tags = BundledResolvers.parseTags(File(assets, "transport.txt").readLines().asSequence())
        assertEquals(all, tags.keys.toList())
        val order = all.map { when (tags.getValue(it)) { "both" -> 0; "tcp" -> 1; else -> 2 } }
        assertEquals(order.sorted(), order)
        assertTrue(all.all(BundledResolvers::publicIpv4))
        for (dead in listOf("185.55.225.25", "185.55.224.24", "37.32.5.60", "37.32.5.61", "78.157.60.6", "194.104.158.48",
            "5.202.100.100", "5.202.100.101")) assertFalse(dead, dead in all)
    }
}
