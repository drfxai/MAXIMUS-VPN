package com.example.vpn.sidecar

import com.example.vpn.BundledResolvers
import com.example.vpn.engine.UniversalImportEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/** Build 228 DNS mode: VayDNS links, Unbar and WhiteDNS soar:// import, resolver defaults, Unbar discovery list. */
class DnsModeBuild228Test {
    private val hexKey = "ab".repeat(32)
    private val soarKey = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
    private fun b64url(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    // ---- VayDNS ----

    @Test fun vaydnsLinkRoundTripsAndBuildsTheCommand() {
        val p = VaydnsSidecar.parse("vaydns://$hexKey@t.example.com?udp=5.5.5.5&tcp=6.6.6.6&rps=40&record=null#My%20tunnel")
        assertTrue(VaydnsSidecar().handles(p))
        assertEquals("My tunnel", p.name)
        val s = VaydnsSidecar.settings(p)
        assertEquals(listOf(VaydnsSidecar.ResolverKind.UDP, VaydnsSidecar.ResolverKind.TCP), s.resolvers.map { it.kind })
        val cmd = VaydnsSidecar.command(s, "/x/libvaydns.so", 41000)
        assertEquals("/x/libvaydns.so", cmd.first())
        assertTrue(cmd.containsAll(listOf("-udp", "-tcp", "-pubkey", hexKey, "-domain", "-listen", "127.0.0.1:41000", "-rps", "40", "-record-type", "null")))
        assertFalse("native format, never dnstt-compat", cmd.contains("-dnstt-compat"))
        assertEquals(s, VaydnsSidecar.settings(VaydnsSidecar.parse(VaydnsSidecar.toLink(p))))
    }

    @Test fun vaydnsWithoutResolversGetsTheRelayOrderedDefaults() {
        val s = VaydnsSidecar.settings(VaydnsSidecar.parse("vaydns://$hexKey@t.example.com"))
        assertEquals(VaydnsSidecar.DEFAULT_RESOLVERS, s.resolvers)
        assertEquals(0, s.rps)
        val udp = s.resolvers.filter { it.kind == VaydnsSidecar.ResolverKind.UDP }.map { it.address.removeSuffix(":53") }
        // 2027-01-02 Iran relay: 8.8.8.8 stable, 85.15.1.14 / 2.189.44.44 intermittent, 178.22.122.100 / 185.51.200.2 failed.
        assertEquals("8.8.8.8", udp.first())
        assertTrue(udp.indexOf("85.15.1.14") < udp.indexOf("178.22.122.100"))
        assertTrue(udp.indexOf("2.189.44.44") < udp.indexOf("185.51.200.2"))
        assertEquals(listOf("178.22.122.100", "185.51.200.2"), udp.takeLast(2))
    }

    @Test fun vaydnsRejectsBadKeysAndDomains() {
        assertThrows(IllegalArgumentException::class.java) { VaydnsSidecar.parse("vaydns://nothex@t.example.com") }
        assertThrows(IllegalArgumentException::class.java) { VaydnsSidecar.parse("vaydns://t.example.com") }
        assertThrows(IllegalArgumentException::class.java) { VaydnsSidecar.parse("dnstt://$hexKey@t.example.com") }
    }

    @Test fun vaydnsResolverSwapKeepsTheServer() {
        val p = VaydnsSidecar.parse("vaydns://$hexKey@t.example.com?udp=5.5.5.5")
        val q = VaydnsSidecar.withResolverIps(p, listOf("7.7.7.7", "8.8.4.4"), tcpToo = setOf("8.8.4.4"))!!
        val s = VaydnsSidecar.settings(q)
        assertEquals(3, s.resolvers.size)
        assertEquals(VaydnsSidecar.ResolverKind.TCP, s.resolvers.last().kind)
        assertEquals(hexKey, s.pubkey)
    }

    // ---- Unbar / soar:// ----

    private fun unbarJson(resolvers: List<String> = emptyList()) = JSONObject().put("v", 1).put("name", "Home").put("zone", "t.example.com")
        .put("pubkey", soarKey).put("resolverMode", "DISCOVERY").put("resolvers", JSONArray(resolvers)).put("country", "IR")

    private fun whiteDns(resolvers: List<String>?): JSONObject {
        val p = JSONObject().put("name", "Ours").put("engine", "soar")
            .put("server", JSONObject().put("domain", "u.example.com").put("public_key", soarKey))
        if (resolvers != null) p.put("resolvers", JSONArray(resolvers))
        return JSONObject().put("schema", "whitedns.profile").put("version", 1).put("profile", p)
    }

    private fun resolversOf(p: com.example.data.model.VlessProfile): List<String> {
        val rs = SoarSidecar.config(p).getJSONArray("resolvers")
        return (0 until rs.length()).map { rs.getString(it) }
    }

    @Test fun unbarLinkFormsAllDecodeToTheSameServer() {
        val json = unbarJson(listOf("5.5.5.5", "6.6.6.6:53")).toString()
        val forms = listOf("unbar://" + b64url(json), "unbar://import?data=" + b64url(json),
            "unbar://t.example.com?pubkey=" + java.net.URLEncoder.encode(soarKey, "UTF-8") + "&name=Home&resolvers=5.5.5.5,6.6.6.6", json)
        for (f in forms) {
            val p = UnbarLinks.parse(f)
            assertTrue(f, SoarSidecar().handles(p))
            assertEquals("t.example.com", SoarSidecar.config(p).getString("domain"))
            assertEquals(listOf("5.5.5.5:53", "6.6.6.6:53"), resolversOf(p))
        }
    }

    @Test fun discoveryModeGetsTheDefaultResolversAndTheLinkRoundTrips() {
        val p = UnbarLinks.parse("unbar://" + b64url(unbarJson().toString()))
        assertEquals("8.8.8.8:53", resolversOf(p).first())
        assertEquals(SoarSidecar.DEFAULT_RESOLVERS.size, resolversOf(p).size)
        val again = UnbarLinks.parse(UnbarLinks.toLink(p))
        assertEquals(resolversOf(p), resolversOf(again))
        assertEquals(p.uuid, again.uuid)
    }

    @Test fun soarWhiteDnsLinksAreAcceptedWithAndWithoutResolvers() {
        val withList = UnbarLinks.parse("soar://" + b64url(whiteDns(listOf("5.5.5.5")).toString()))
        assertEquals(listOf("5.5.5.5:53"), resolversOf(withList))
        assertEquals("u.example.com", SoarSidecar.config(withList).getString("domain"))
        val without = UnbarLinks.parse("soar://" + b64url(whiteDns(null).toString()))
        assertEquals("8.8.8.8:53", resolversOf(without).first())
        // Standard Base64 and a line-wrapped payload too.
        val std = "soar://" + Base64.getEncoder().encodeToString(whiteDns(listOf("5.5.5.5")).toString().toByteArray())
        assertEquals(listOf("5.5.5.5:53"), resolversOf(UnbarLinks.parse(std.chunked(40).joinToString("\n"))))
        // Through the import pipeline as well.
        assertEquals(1, UniversalImportEngine.importText("soar://" + b64url(whiteDns(null).toString())).validCount)
        assertEquals(1, UniversalImportEngine.importText("unbar://" + b64url(unbarJson().toString())).validCount)
    }

    @Test fun jsonSubscriptionsMayMixUnbarAndWhiteDnsObjects() {
        val arr = JSONArray().put(unbarJson(listOf("5.5.5.5"))).put(whiteDns(listOf("6.6.6.6")))
        assertTrue(UnbarLinks.isConfigJson(arr.toString()))
        val ps = UnbarLinks.parseSubscription(arr.toString())
        assertEquals(listOf("t.example.com", "u.example.com"), ps.map { SoarSidecar.config(it).getString("domain") })
        assertNotEquals(ps[0].canonicalFingerprint, ps[1].canonicalFingerprint)
        assertFalse(UnbarLinks.isConfigJson("""{"outbounds":[]}"""))
        assertFalse(UnbarLinks.isConfigJson(JSONObject().put("schema", "whitedns.profile").put("version", 2).toString()))
    }

    @Test fun badUnbarInputFailsClosed() {
        assertThrows(IllegalArgumentException::class.java) { UnbarLinks.parse("unbar://t.example.com") }
        assertThrows(IllegalArgumentException::class.java) { UnbarLinks.normalizeKey(Base64.getEncoder().encodeToString(ByteArray(16))) }
        assertThrows(Exception::class.java) { UnbarLinks.parse("vless://x@y:1") }
        val cotten = whiteDns(listOf("5.5.5.5")).also { it.getJSONObject("profile").put("engine", "cottendns") }
        assertThrows(Exception::class.java) { UnbarLinks.parse("soar://" + b64url(cotten.toString())) }
    }

    @Test fun manualSoarServerUsesTheDefaults() {
        val p = UnbarLinks.manual("Mine", "u.example.com", soarKey)
        assertEquals("Mine", p.name)
        assertEquals("8.8.8.8:53", resolversOf(p).first())
    }

    @Test fun noCommunityServersAreSeeded() {
        val src = listOf(File("src/main/java/com/example"), File("app/src/main/java/com/example")).first { it.isDirectory }
        assertFalse(File(src, "vpn/sidecar/CommunitySoar.kt").exists())
        assertFalse(File(src, "RayApplication.kt").readText().contains("community_soar"))
    }

    // ---- Unbar discovery resolvers ----

    @Test fun discoveryListParsesAndSamplesWalkTheList() {
        val list = BundledResolvers.parseDiscovery(sequenceOf("# header", "2.176.58.21:53", "2.177.46.215", "10.0.0.1", "2.176.58.21", "", "bad"))
        assertEquals(listOf("2.176.58.21", "2.177.46.215"), list)
        val big = (1..50).map { "5.5.5.$it" }
        val day = 86_400_000L
        val a = BundledResolvers.discoverySample("wifi:x", 0, 4, big)
        val b = BundledResolvers.discoverySample("wifi:x", day, 4, big)
        assertEquals(4, a.size); assertEquals(4, a.toSet().size)
        assertNotEquals(a, b)
        assertEquals(a, BundledResolvers.discoverySample("wifi:x", 1000, 4, big))
        assertTrue(BundledResolvers.discoverySample("n", 0, 4, emptyList()).isEmpty())
        assertEquals(2, BundledResolvers.discoverySample("n", 0, 4, listOf("5.5.5.1", "5.5.5.2")).size)
    }

    @Test fun shippedUnbarListIsDisjointFromTheScannedParts() {
        val assets = listOf(File("src/main/assets/resolvers"), File("app/src/main/assets/resolvers")).first { it.isDirectory }
        val file = File(assets, "unbar-ir.txt")
        assertTrue(file.readText().contains("github.com/viahamed/unbar"))
        val list = BundledResolvers.parseDiscovery(file.readLines().asSequence())
        assertTrue(list.size > 1000)
        val parts = (1..6).flatMap { File(assets, "part_$it.txt").readLines() }.map { it.trim() }.toSet()
        assertTrue(list.none { it in parts })
    }
}
