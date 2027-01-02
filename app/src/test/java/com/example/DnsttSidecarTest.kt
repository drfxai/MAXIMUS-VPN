package com.example

import com.example.data.model.AppSettings
import com.example.data.model.OperationalMode
import com.example.data.model.VlessProfile
import com.example.vpn.engine.ProfileExtras
import com.example.vpn.sidecar.DnsttSidecar
import com.example.vpn.sidecar.DnsttSidecar.ResolverKind
import com.example.vpn.sidecar.SidecarContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class DnsttSidecarTest {
    private val key = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    private fun refused(link: String): String {
        try {
            DnsttSidecar.parse(link)
        } catch (e: IllegalArgumentException) {
            return e.message!!
        }
        fail("expected $link to be refused")
        error("unreachable")
    }

    @Test
    fun parsesADohLinkAndBuildsTheCommandLine() {
        val profile = DnsttSidecar.parse("dnstt://$key@t.example.com?doh=https://1.1.1.1/dns-query#My%20tunnel")
        val engine = DnsttSidecar()
        assertTrue(engine.handles(profile))
        assertNull(engine.problem(profile))
        assertEquals("My tunnel", profile.name)
        assertEquals("t.example.com", profile.address)

        val dir = File(System.getProperty("java.io.tmpdir"))
        val context = SidecarContext(dir, File(dir, "libdnstt.so"), 41000, "u", "p", OperationalMode.DAILY)
        val launch = engine.prepare(profile, AppSettings(), context)
        assertEquals(
            listOf(File(dir, "libdnstt.so").absolutePath, "-doh", "https://1.1.1.1/dns-query", "-udp", "8.8.8.8:53",
                "-dot", "1.1.1.1:853", "-doh", "https://9.9.9.9/dns-query", "-pubkey", key, "-qps", "4", "-handshake-timeout", "15s", "t.example.com", "127.0.0.1:41000"),
            launch.command
        )
        assertFalse(launch.socksAuth)
        assertEquals("dns-tunnel", engine.id)
        assertEquals("dnstt", engine.binary)
    }

    @Test
    fun dotAndUdpResolversGetDefaultPortsAndIpv6Brackets() {
        val dot = DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?dot=9.9.9.9"))
        assertEquals(ResolverKind.DOT, dot.kind)
        assertEquals("9.9.9.9:853", dot.resolver)
        val udp = DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8:5353&utls=none"))
        assertEquals("8.8.8.8:5353", udp.resolver)
        assertEquals("none", udp.utls)
        assertEquals(
            listOf("x", "-udp", "8.8.8.8:5353", "-pubkey", key, "-utls", "none", "-qps", "4", "-handshake-timeout", "15s", "t.example.com", "127.0.0.1:1"),
            DnsttSidecar.command(udp, "x", 1)
        )
        val v6 = DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?dot=[2606:4700:4700::1111]"))
        assertEquals("[2606:4700:4700::1111]:853", v6.resolver)
    }

    @Test
    fun missingResolverDefaultsToCloudflareDohAndKnownNamesBecomeAddresses() {
        assertEquals("https://1.1.1.1/dns-query", DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com")).resolver)
        val google = DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?doh=https://dns.google/dns-query"))
        // 2027-01-01: dns.google maps to 8.8.4.4, the default DoH chain's bootstrap (DohChain.GOOGLE); same Google DoH service.
        assertEquals("https://8.8.4.4/dns-query", google.resolver)
    }

    @Test
    fun refusesHostnameResolvers() {
        assertTrue(refused("dnstt://$key@t.example.com?doh=https://doh.example.net/dns-query").contains("IP address"))
        assertTrue(refused("dnstt://$key@t.example.com?dot=dns.example.net:853").contains("IP address"))
        assertTrue(refused("dnstt://$key@t.example.com?udp=resolver.example.net").contains("IP address"))
        assertTrue(refused("dnstt://$key@t.example.com?doh=http://1.1.1.1/dns-query").contains("https"))
    }

    @Test
    fun refusesBrokenLinks() {
        assertTrue(refused("dnstt://abcd@t.example.com").contains("64 hex"))
        assertTrue(refused("dnstt://$key@localhost").contains("domain"))
        assertTrue(refused("dnstt://t.example.com?doh=https://1.1.1.1/dns-query").contains("@"))
        assertTrue(refused("dnstt://$key@t.example.com?doh=https://1.1.1.1/dns-query&doh=https://1.1.1.1/dns-query").contains("twice"))
        assertTrue(refused("vless://x@y:1").contains("dnstt://"))
        assertNull(DnsttSidecar.parseOrNull("dnstt://$key@t.example.com?utls=a;b"))
    }

    @Test
    fun queryRateStaysUnderFivePerSecond() {
        val slow = DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8&qps=2")
        assertEquals(2, DnsttSidecar.settings(slow).qps)
        assertTrue(DnsttSidecar.toLink(slow).contains("&qps=2"))
        assertEquals(listOf("-qps", "2"), DnsttSidecar.command(DnsttSidecar.settings(slow), "x", 1).let { it.subList(it.indexOf("-qps"), it.indexOf("-qps") + 2) })
        // A profile saved before the cap existed gets the default.
        val old = DnsttSidecar.parse("dnstt://$key@t.example.com")
        assertEquals(DnsttSidecar.DEFAULT_QPS, DnsttSidecar.settings(old).qps)
        assertFalse(DnsttSidecar.toLink(old).contains("qps"))
        for (bad in listOf("5", "6", "0", "-1", "2.5", "fast")) {
            assertTrue(refused("dnstt://$key@t.example.com?qps=$bad").contains("per second"))
        }
    }

    @Test
    fun queryAlphabetIsOptInAndRoundTrips() {
        // No alphabet: plain base32 names, nothing new in the link or the command line.
        val plain = DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8")
        assertEquals("", DnsttSidecar.settings(plain).alphabet)
        assertFalse(DnsttSidecar.toLink(plain).contains("alphabet"))
        assertFalse(DnsttSidecar.command(DnsttSidecar.settings(plain), "x", 1).contains("-alphabet"))

        val alphabet = "v9u8t0s1rqponmlkjihgfedcba765432"
        val custom = DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8&alphabet=${alphabet.uppercase()}#A")
        val s = DnsttSidecar.settings(custom)
        assertEquals(alphabet, s.alphabet)
        assertEquals(listOf("x", "-udp", "8.8.8.8:53", "-pubkey", key, "-qps", "4", "-alphabet", alphabet, "-handshake-timeout", "15s", "t.example.com", "127.0.0.1:1"),
            DnsttSidecar.command(s, "x", 1))
        assertEquals(s, DnsttSidecar.settings(DnsttSidecar.parse(DnsttSidecar.toLink(custom))))
        assertEquals(DnsttSidecar.ALPHABET_DEFAULT,
            DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?alphabet=default")).alphabet)
        assertEquals("the standard base32 alphabet is plain base32", "",
            DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?alphabet=abcdefghijklmnopqrstuvwxyz234567")).alphabet)
        for (bad in listOf("short", alphabet.dropLast(1) + "v", alphabet.dropLast(1) + "-")) {
            assertTrue(refused("dnstt://$key@t.example.com?alphabet=$bad").contains("alphabet"))
        }
        // A fresh install brings the server's alphabet; the phone keeps its own resolvers.
        val fresh = DnsttSidecar.profile(key, "t.example.com", alphabet = "default")
        val kept = DnsttSidecar.carryOver(plain, fresh)
        assertEquals("default", DnsttSidecar.settings(kept).alphabet)
        assertEquals(DnsttSidecar.settings(plain).resolvers, DnsttSidecar.settings(kept).resolvers)
    }

    @Test
    fun linkRoundTripsAndBadStoredProfilesReportAProblem() {
        val profile = DnsttSidecar.profile(key.uppercase(), "T.Example.com.", "9.9.9.9", ResolverKind.DOT, "Tunnel #1")
        val link = DnsttSidecar.toLink(profile)
        val again = DnsttSidecar.parse(link)
        assertEquals(DnsttSidecar.settings(profile), DnsttSidecar.settings(again))
        assertEquals("Tunnel #1", again.name)
        assertEquals("t.example.com", DnsttSidecar.settings(profile).domain)

        val engine = DnsttSidecar()
        val broken = ProfileExtras.with(profile, DnsttSidecar.KEY_RESOLVER, "https://doh.example.net/dns-query")
        assertTrue(engine.handles(broken))
        assertNotNull(engine.problem(broken))
        assertFalse(engine.handles(VlessProfile(name = "v", address = "example.com", port = 443, uuid = "x")))
    }

    @Test
    fun severalResolversAreUsedInOrderWithOneRateLimitByDefault() {
        val link = "dnstt://$key@t.example.com?doh=https://1.1.1.1/dns-query&udp=8.8.8.8&dot=9.9.9.9&qps=3"
        val s = DnsttSidecar.settings(DnsttSidecar.parse(link))
        assertEquals(
            listOf(ResolverKind.DOH to "https://1.1.1.1/dns-query", ResolverKind.UDP to "8.8.8.8:53", ResolverKind.DOT to "9.9.9.9:853"),
            s.resolvers.map { it.kind to it.address }
        )
        assertFalse(s.perResolver)
        assertEquals(3, s.totalQps)
        assertEquals(
            listOf("x", "-doh", "https://1.1.1.1/dns-query", "-udp", "8.8.8.8:53", "-dot", "9.9.9.9:853", "-pubkey", key, "-qps", "3",
                "-handshake-timeout", "15s", "t.example.com", "127.0.0.1:1"),
            DnsttSidecar.command(s, "x", 1)
        )
        // Older builds read the first resolver from the single-resolver keys.
        val extras = ProfileExtras.read(DnsttSidecar.parse(link))
        assertEquals("doh", extras.getString(DnsttSidecar.KEY_RESOLVER_KIND))
        assertEquals("https://1.1.1.1/dns-query", extras.getString(DnsttSidecar.KEY_RESOLVER))
        val again = DnsttSidecar.parse(DnsttSidecar.toLink(DnsttSidecar.parse(link)))
        assertEquals(s, DnsttSidecar.settings(again))
    }

    @Test
    fun perResolverLimitIsOptInAndNeedsTwoResolvers() {
        val two = DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8&udp=1.1.1.1&qps=2&perresolver=1"))
        assertTrue(two.perResolver)
        assertEquals(4, two.totalQps)
        assertTrue(DnsttSidecar.command(two, "x", 1).contains("-qps-per-resolver"))
        val one = DnsttSidecar.settings(DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8&perresolver=1"))
        assertFalse(one.perResolver)
        assertFalse(DnsttSidecar.command(one, "x", 1).contains("-qps-per-resolver"))
        val many = (1..(DnsttSidecar.MAX_RESOLVERS + 1)).joinToString("&") { "udp=10.0.0.$it" }
        assertTrue(refused("dnstt://$key@t.example.com?$many").contains("up to"))
    }

    @Test
    fun backupDomainsGoToTheClientAndRoundTrip() {
        val link = "dnstt://$key@t.example.com?doh=https://1.1.1.1/dns-query&domains=t.example.net,T.Example.org."
        val s = DnsttSidecar.settings(DnsttSidecar.parse(link))
        assertEquals(listOf("t.example.net", "t.example.org"), s.backupDomains)
        val cmd = DnsttSidecar.command(s, "x", 1)
        assertEquals("t.example.net,t.example.org", cmd[cmd.indexOf("-domains") + 1])
        assertEquals("t.example.com", cmd[cmd.size - 2])
        assertEquals(s, DnsttSidecar.settings(DnsttSidecar.parse(DnsttSidecar.toLink(DnsttSidecar.parse(link)))))
        assertTrue(refused("dnstt://$key@t.example.com?domains=t.example.com").contains("repeats"))
        assertTrue(refused("dnstt://$key@t.example.com?domains=localhost").contains("not a valid"))
        assertTrue(refused("dnstt://$key@t.example.com?domains=a.example.net,b.example.net,c.example.net,d.example.net").contains("up to"))
    }

    @Test
    fun editingKeepsOtherExtrasAndOldProfilesStillWork() {
        val base = ProfileExtras.with(DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8"), "note", "keep")
        val s = DnsttSidecar.validate(key, "t.example.com", listOf(ResolverKind.UDP to "8.8.8.8", ResolverKind.UDP to "1.1.1.1"), "", "2",
            listOf("t.example.net"), perResolver = true)
        val edited = DnsttSidecar.withSettings(base, s)
        assertEquals("keep", ProfileExtras.read(edited).optString("note"))
        assertEquals(s, DnsttSidecar.settings(edited))
        assertEquals(base.id, edited.id)
        // Going back to one resolver and no backups drops the extra keys.
        val single = DnsttSidecar.withSettings(edited, DnsttSidecar.validate(key, "t.example.com", ResolverKind.UDP, "8.8.8.8", ""))
        val extras = ProfileExtras.read(single)
        assertFalse(extras.has(DnsttSidecar.KEY_RESOLVERS))
        assertFalse(extras.has(DnsttSidecar.KEY_BACKUP_DOMAINS))
        assertFalse(extras.has(DnsttSidecar.KEY_PER_RESOLVER))
    }

    @Test
    fun socksLoginParsesRoundTripsAndReachesTheLaunch() {
        val profile = DnsttSidecar.parse(
            "dnstt://$key@t.example.com?doh=https://1.1.1.1/dns-query&socksuser=test%40user&sockspass=p%26ss%20word#Tunnel")
        val s = DnsttSidecar.settings(profile)
        assertEquals("test@user", s.socksUser)
        assertEquals("p&ss word", s.socksPass)
        assertTrue(s.hasSocksAuth)
        // The link is a secret; it round-trips without losing the login.
        val again = DnsttSidecar.parse(DnsttSidecar.toLink(profile))
        assertEquals(s, DnsttSidecar.settings(again))
        // Stored extras carry it, and clearing it removes both keys.
        val extras = ProfileExtras.read(profile)
        assertEquals("test@user", extras.getString(DnsttSidecar.KEY_SOCKS_USER))
        val cleared = DnsttSidecar.withSettings(profile, s.copy(socksUser = "", socksPass = ""))
        assertFalse(ProfileExtras.read(cleared).has(DnsttSidecar.KEY_SOCKS_USER))
        assertFalse(ProfileExtras.read(cleared).has(DnsttSidecar.KEY_SOCKS_PASS))
        // prepare() hands the profile login to Xray instead of the random one.
        val dir = File(System.getProperty("java.io.tmpdir"))
        val context = SidecarContext(dir, File(dir, "libdnstt.so"), 41000, "random-user", "random-pass", OperationalMode.DAILY)
        val launch = DnsttSidecar().prepare(profile, AppSettings(), context)
        assertTrue(launch.socksAuth)
        assertEquals("test@user", launch.resolvedSocksUser(context.socksUser))
        assertEquals("p&ss word", launch.resolvedSocksPass(context.socksPass))
        // dnstt-client never sees the login, so its log is kept.
        assertTrue(launch.logOutput)
        // A fresh install without a login keeps the stored one.
        val fresh = DnsttSidecar.profile(key, "t.example.com")
        assertEquals("test@user", DnsttSidecar.settings(DnsttSidecar.carryOver(profile, fresh)).socksUser)
    }

    @Test
    fun halfASocksLoginIsRefused() {
        assertTrue(refused("dnstt://$key@t.example.com?socksuser=only").contains("together"))
        assertTrue(refused("dnstt://$key@t.example.com?sockspass=only").contains("together"))
        assertTrue(refused("dnstt://$key@t.example.com?socksuser=&sockspass=x").contains("together"))
        // No login at all stays valid and sends none.
        val plain = DnsttSidecar.parse("dnstt://$key@t.example.com")
        assertFalse(DnsttSidecar.settings(plain).hasSocksAuth)
        assertFalse(DnsttSidecar.toLink(plain).contains("socks"))
    }

    @Test
    fun readinessWaitsForTheSessionAndCoversTheHandshake() {
        val profile = DnsttSidecar.parse("dnstt://$key@t.example.com?udp=8.8.8.8")
        val dir = File(System.getProperty("java.io.tmpdir"))
        val launch = DnsttSidecar().prepare(profile, AppSettings(), SidecarContext(dir, File(dir, "libdnstt.so"), 41000, "u", "p", OperationalMode.DAILY))
        val ready = launch.readyLine!!
        assertTrue(ready.containsMatchIn("2026/12/28 19:58:41 session ready"))
        assertFalse(ready.containsMatchIn("2026/12/28 19:58:41 begin session ea9644e3"))
        assertFalse(ready.containsMatchIn("DNSTT_SESSION_DEAD: smux session closed"))
        assertTrue(launch.readyTimeoutMs > DnsttSidecar.HANDSHAKE_TIMEOUT_S * 1_000L)
    }

    @Test
    fun aPlusInALinkIsKept() {
        val s = DnsttSidecar.settings(DnsttSidecar.parse(
            "dnstt://$key@t.example.com?doh=https://1.1.1.1/dns-query&socksuser=a+b&sockspass=p+q%2Br%20s#My+tunnel"))
        assertEquals("a+b", s.socksUser)
        assertEquals("p+q+r s", s.socksPass)
        // Links written by this app round-trip unchanged.
        val again = DnsttSidecar.settings(DnsttSidecar.parse(DnsttSidecar.toLink(DnsttSidecar.parse(
            "dnstt://$key@t.example.com?socksuser=a+b&sockspass=p+q"))))
        assertEquals("p+q", again.socksPass)
    }

    @Test
    fun installerLinksCarryResolversOfEveryKindAndTheLogin() {
        val link = "dnstt://$key@t.example.com?" + DnsttSidecar.installerResolverQuery() +
            DnsttSidecar.socksLoginQuery("u0123456789ab", "f".repeat(40)) + "#x"
        val s = DnsttSidecar.settings(DnsttSidecar.parse(link))
        assertEquals(listOf(ResolverKind.DOH, ResolverKind.DOH, ResolverKind.DOT, ResolverKind.UDP), s.resolvers.map { it.kind })
        assertEquals("https://1.1.1.1/dns-query", s.resolvers.first().address)
        assertTrue(s.hasSocksAuth)
        assertEquals("", DnsttSidecar.socksLoginQuery("", "x"))
        // Order of preference reaches the client's command line unchanged.
        val cmd = DnsttSidecar.command(s, "x", 1)
        assertEquals(listOf("-doh", "-doh", "-dot", "-udp"), cmd.filter { it in setOf("-doh", "-dot", "-udp") })
        assertEquals(5, DnsttSidecar.expectedKbPerSecond(s.copy(qps = 4, perResolver = false)))
    }
}
