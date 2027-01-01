package com.example.vpn.safety

import com.example.data.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2027-01-01 default DNS: Google DoH (8.8.4.4 bootstrap) → Cloudflare DoH → system resolver. */
class DohChainTest {
    @Test fun defaultIsGoogleDohByNameAndChainIsOnByDefault() {
        val s = AppSettings()
        assertEquals("https://dns.google/dns-query", s.dnsServer)
        assertTrue(s.dnsFallbackChain)
        assertTrue(s.dnsSystemFallback)
        assertTrue(DohChain.applies(s.dnsServer, s.dnsFallbackChain))
    }

    @Test fun chainOrderIsGoogleThenCloudflareThenSystem() {
        val servers = DohChain.xrayServers(systemFallback = true, timeoutMs = 4000)
        assertEquals(3, servers.length())
        assertEquals("https://dns.google/dns-query", servers.getJSONObject(0).getString("address"))
        assertEquals("https://cloudflare-dns.com/dns-query", servers.getJSONObject(1).getString("address"))
        assertEquals(DohChain.SYSTEM, servers.getString(2))
        assertEquals(4000, servers.getJSONObject(0).getInt("timeoutMs"))
        assertEquals(4000, servers.getJSONObject(1).getInt("timeoutMs"))
    }

    @Test fun systemFallbackOffKeepsDnsDohOnly() {
        val servers = DohChain.xrayServers(systemFallback = false, timeoutMs = 4000)
        assertEquals(2, servers.length())
        for (i in 0 until servers.length()) assertTrue(servers.getJSONObject(i).getString("address").startsWith("https://"))
    }

    @Test fun dohNamesArePinnedToBootstrapLiteralsWithGoogle844First() {
        val hosts = DohChain.hostsJson()
        assertEquals(listOf("8.8.4.4", "8.8.8.8"), List(hosts.getJSONArray("dns.google").length()) { hosts.getJSONArray("dns.google").getString(it) })
        assertEquals(listOf("1.1.1.1", "1.0.0.1"), List(hosts.getJSONArray("cloudflare-dns.com").length()) { hosts.getJSONArray("cloudflare-dns.com").getString(it) })
        // Every address the chain can dial is an IP literal: the bootstrap never needs a lookup.
        val ipv4 = Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")
        assertTrue(DohChain.bootstrapAddresses().all(ipv4::matches))
        assertEquals("8.8.4.4", DohChain.bootstrapAddresses().first())
    }

    @Test fun directUseGoesToIpLiteralsNeverTheFilteredNames() {
        assertEquals("https://8.8.4.4/dns-query", DohChain.directUrl(DohChain.DEFAULT_URL))
        assertEquals(listOf("https://8.8.4.4/dns-query", "https://1.1.1.1/dns-query"), DohChain.directUrls(DohChain.DEFAULT_URL, true))
        for (url in DohChain.directUrls(DohChain.DEFAULT_URL, true)) {
            assertFalse(url.contains("dns.google"))
            assertFalse(url.contains("cloudflare-dns.com"))
        }
    }

    @Test fun oldDefaultSpellingsGetTheChainOtherResolversStayAlone() {
        for (old in listOf("https://8.8.8.8/dns-query", "https://8.8.4.4/dns-query", " HTTPS://DNS.GOOGLE/DNS-QUERY ")) {
            assertTrue(old, DohChain.isDefault(old))
        }
        assertFalse(DohChain.applies(DohChain.DEFAULT_URL, chainEnabled = false))
        assertFalse(DohChain.applies("https://9.9.9.9/dns-query", chainEnabled = true))
        assertEquals("https://9.9.9.9/dns-query", DohChain.directUrl("https://9.9.9.9/dns-query"))
        // With the chain off, the default is a single direct DoH at its literal.
        assertEquals(listOf(DnsResolvers.literal(DohChain.DEFAULT_URL)), DohChain.directUrls(DohChain.DEFAULT_URL, false))
        assertEquals("https://8.8.4.4/dns-query", DnsResolvers.literal(DohChain.DEFAULT_URL))
    }
}
