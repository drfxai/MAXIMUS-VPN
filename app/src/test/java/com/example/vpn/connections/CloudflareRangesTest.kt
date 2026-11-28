package com.example.vpn.connections

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

/** Build 183: the pinned Cloudflare ranges and the CIDR matcher behind the relay's Cloudflare split. */
class CloudflareRangesTest {
    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
        .joinToString("") { "%02x".format(it) }

    @Test fun pinnedListsMatchTheirRecordedHashes() {
        assertEquals(CloudflareRanges.V4_SHA256, sha256(CloudflareRanges.V4.joinToString("\n")))
        assertEquals(CloudflareRanges.V6_SHA256, sha256(CloudflareRanges.V6.joinToString("\n")))
        assertEquals(15, CloudflareRanges.V4.size)
        assertEquals(7, CloudflareRanges.V6.size)
        CloudflareRanges.ALL.forEach { assertNotNull(it, CloudflareRanges.Cidr.parse(it)) }
    }

    @Test fun ipv4EdgesOfTheRanges() {
        // 104.16.0.0/13 = 104.16.0.0 .. 104.23.255.255; 104.24.0.0/14 = .. 104.27.255.255
        assertTrue(CloudflareRanges.contains("104.16.0.0"))
        assertTrue(CloudflareRanges.contains("104.23.255.255"))
        assertTrue(CloudflareRanges.contains("104.24.0.0"))
        assertTrue(CloudflareRanges.contains("104.27.255.255"))
        assertFalse(CloudflareRanges.contains("104.28.0.0"))
        assertFalse(CloudflareRanges.contains("104.15.255.255"))
        // 173.245.48.0/20 = .. 173.245.63.255
        assertTrue(CloudflareRanges.contains("173.245.48.0"))
        assertTrue(CloudflareRanges.contains("173.245.63.255"))
        assertFalse(CloudflareRanges.contains("173.245.64.0"))
        assertFalse(CloudflareRanges.contains("173.245.47.255"))
        // 198.41.128.0/17 and 162.158.0.0/15
        assertTrue(CloudflareRanges.contains("198.41.255.255"))
        assertFalse(CloudflareRanges.contains("198.41.127.255"))
        assertTrue(CloudflareRanges.contains("162.159.255.255"))
        assertFalse(CloudflareRanges.contains("162.160.0.0"))
        // Not in the published lists.
        assertFalse(CloudflareRanges.contains("8.8.8.8"))
        assertFalse(CloudflareRanges.contains("1.1.1.1"))
        assertFalse(CloudflareRanges.contains("0.0.0.0"))
        assertFalse(CloudflareRanges.contains("255.255.255.255"))
    }

    @Test fun ipv6EdgesOfTheRanges() {
        assertTrue(CloudflareRanges.contains("2606:4700::"))
        assertTrue(CloudflareRanges.contains("2606:4700:ffff:ffff:ffff:ffff:ffff:ffff"))
        assertTrue(CloudflareRanges.contains("[2606:4700:4700::1111]"))
        assertTrue(CloudflareRanges.contains("2606:4700::6810:84e5%wlan0"))
        assertFalse(CloudflareRanges.contains("2606:4701::"))
        assertFalse(CloudflareRanges.contains("2606:46ff:ffff::"))
        // 2a06:98c0::/29 = 2a06:98c0:: .. 2a06:98c7:ffff:...
        assertTrue(CloudflareRanges.contains("2a06:98c0::1"))
        assertTrue(CloudflareRanges.contains("2a06:98c7:ffff:ffff:ffff:ffff:ffff:ffff"))
        assertFalse(CloudflareRanges.contains("2a06:98c8::"))
        assertFalse(CloudflareRanges.contains("2001:4860:4860::8888"))
        assertFalse(CloudflareRanges.contains("::1"))
        assertFalse(CloudflareRanges.contains("::"))
    }

    @Test fun ipv4MappedIpv6IsMatchedAsIpv4() {
        assertTrue(CloudflareRanges.contains("::ffff:104.16.1.1"))
        assertTrue(CloudflareRanges.contains("::ffff:6810:101"))
        assertFalse(CloudflareRanges.contains("::ffff:8.8.8.8"))
    }

    @Test fun namesAndMalformedTextAreNeverMatched() {
        for (bad in listOf(null, "", " ", "discord.com", "104.16.0", "104.16.0.0.1", "256.16.0.1", "104.16.0.-1", "104.016.0.1x",
                "2606::4700::1", "2606:4700:0:0:0:0:0:0:1", "2606:4700:zzzz::", "12345::", ":", "1.2.3.4/32")) {
            assertFalse(bad.toString(), CloudflareRanges.contains(bad))
        }
    }

    @Test fun cidrParsingEdgeCases() {
        val all4 = CloudflareRanges.Cidr.parse("0.0.0.0/0")!!
        assertTrue(all4.contains(CloudflareRanges.literal("8.8.8.8")!!))
        assertFalse(all4.contains(CloudflareRanges.literal("2606:4700::1")!!))
        val one = CloudflareRanges.Cidr.parse("104.16.1.1/32")!!
        assertTrue(one.contains(CloudflareRanges.literal("104.16.1.1")!!))
        assertFalse(one.contains(CloudflareRanges.literal("104.16.1.2")!!))
        // Host bits in the network part are masked.
        assertTrue(CloudflareRanges.Cidr.parse("104.16.9.9/13")!!.contains(CloudflareRanges.literal("104.23.0.1")!!))
        val v6 = CloudflareRanges.Cidr.parse("2a06:98c0::/29")!!
        assertEquals(29, v6.bits)
        assertTrue(CloudflareRanges.Cidr.parse("::/128")!!.contains(CloudflareRanges.literal("::")!!))
        assertNull(CloudflareRanges.Cidr.parse("1.2.3.4/33"))
        assertNull(CloudflareRanges.Cidr.parse("::/129"))
        assertNull(CloudflareRanges.Cidr.parse("1.2.3.4/-1"))
        assertNull(CloudflareRanges.Cidr.parse("1.2.3.4"))
        assertNull(CloudflareRanges.Cidr.parse("example.com/24"))
    }
}
