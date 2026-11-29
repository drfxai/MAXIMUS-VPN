package com.example.vpn.connections

import com.example.vpn.cleanip.Cdn
import com.example.vpn.cleanip.CdnEdgeScanner
import com.example.vpn.cleanip.CdnEdgeScanner.Handshake
import com.example.vpn.cleanip.CdnRanges
import com.example.vpn.sidecar.PsiphonSidecar
import com.example.vpn.sidecar.ShirokhorshidSidecar
import com.example.vpn.sidecar.ShirokhorshidSidecar.Mode
import com.example.vpn.sidecar.ShirokhorshidSidecar.Options
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** Build 184: Shir o Khorshid's multi-CDN scan with full certificate verification, its core routes and per-network memory. */
class ShirokhorshidCdnRoutesTest {
    private val store = linkedMapOf<String, String>()
    private val routes = ShirokhorshidCdnRoutes

    @Before fun setUp() {
        BuiltinMethodMemory.read = { store[it] }
        BuiltinMethodMemory.write = { k, v -> if (v == null) store.remove(k) else store[k] = v }
        BuiltinMethodMemory.keys = { store.keys.toSet() }
    }

    @After fun tearDown() {
        BuiltinMethodMemory.read = { null }
        BuiltinMethodMemory.write = { _, _ -> }
        BuiltinMethodMemory.keys = { emptySet() }
    }

    @Test fun everyRequestedCdnHasAFrontWithItsOwnEdges() {
        assertEquals(listOf(Cdn.FASTLY, Cdn.AKAMAI, Cdn.CLOUDFRONT, Cdn.BUNNY, Cdn.CLOUDFLARE), routes.FRONTS.map { it.cdn })
        routes.FRONTS.forEach { front ->
            assertTrue(front.sni.isNotBlank() && front.sni.contains('.'))
            val list = routes.candidates(front, 12, Random(7))
            assertTrue("${front.cdn}", list.isNotEmpty())
            assertTrue("${front.cdn} $list", list.all { CdnRanges.cdnOf(it) == front.cdn })
        }
        // Fastly serves pypi.org on its .223 address map only.
        assertTrue(routes.candidates(routes.FRONTS.first { it.cdn == Cdn.FASTLY }, 12, Random(1)).all { it.endsWith(".223") })
    }

    @Test fun akamaiAndBunnyEdgesAreSingleAddressesOnTheirOwnLists() {
        listOf(Cdn.AKAMAI, Cdn.BUNNY).forEach { cdn ->
            assertTrue(cdn.ranges.isNotEmpty())
            cdn.ranges.forEach { assertTrue("$cdn $it", it.endsWith("/32") && CdnRanges.parse(it) != null) }
            cdn.ranges.forEach { assertEquals(cdn, CdnRanges.cdnOf(it.removeSuffix("/32"))) }
        }
        // The older lists keep their addresses.
        assertEquals(Cdn.FASTLY, CdnRanges.cdnOf("151.101.1.1"))
        assertEquals(Cdn.CLOUDFRONT, CdnRanges.cdnOf("13.32.5.9"))
    }

    @Test fun onlyAnEdgeWhoseCertificateVerifiesBuildsARoute() = runBlocking {
        val seen = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val scanner = CdnEdgeScanner(handshake = { ip, port, sni, _ ->
            seen += "${CdnRanges.cdnOf(ip)}:$sni:$port"
            when (CdnRanges.cdnOf(ip)) {
                Cdn.AKAMAI -> Handshake(10, 30, certMatches = true)
                Cdn.BUNNY -> Handshake(20, 40, certMatches = true)
                // An interception: TLS completes with a certificate that does not verify for the name.
                Cdn.FASTLY -> Handshake(5, 5, certMatches = false)
                // The chain failed verification: no TLS time, an interception as well.
                Cdn.CLOUDFRONT -> Handshake(5, null, certMatches = false)
                else -> Handshake(null, null)
            }
        }, download = { _, _, _, _ -> null }, random = Random(2), concurrency = 2)
        val found = routes.scan(scanner, random = Random(2))
        assertEquals(listOf(Cdn.AKAMAI, Cdn.BUNNY), found.map { it.cdn })
        assertEquals("a248.e.akamai.net", found.first().sni)
        assertTrue(found.all { r -> r.edges.size in 1..routes.EDGES_PER_ROUTE && r.edges.all { CdnRanges.cdnOf(it) == r.cdn } })
        // Each front was handshaken with its own name on 443.
        routes.FRONTS.forEach { f -> assertTrue("${f.cdn}", "${f.cdn}:${f.sni}:443" in seen) }
    }

    @Test fun aSkippedCdnIsNotDialed() = runBlocking {
        val dialed = java.util.Collections.synchronizedSet(mutableSetOf<Cdn?>())
        val scanner = CdnEdgeScanner(handshake = { ip, _, _, _ -> dialed += CdnRanges.cdnOf(ip); Handshake(null, null) },
            download = { _, _, _, _ -> null }, concurrency = 2)
        assertTrue(routes.scan(scanner, skip = setOf(Cdn.CLOUDFLARE)).isEmpty())
        assertFalse(Cdn.CLOUDFLARE in dialed)
        assertTrue(Cdn.AKAMAI in dialed)
    }

    @Test fun overridesAlwaysVerifyTheCertificateAndSendChrome() {
        val akamai = ShirokhorshidCdnRoutes.Route(Cdn.AKAMAI, "a248.e.akamai.net", listOf("2.16.53.11", "23.48.23.133"), 40)
        val bunny = ShirokhorshidCdnRoutes.Route(Cdn.BUNNY, "bunny.net", listOf("102.219.126.20"), 30)
        val json = routes.overrides(listOf(akamai, bunny))
        assertEquals(2, json.length())
        (0 until json.length()).map { json.getJSONObject(it) }.forEach { o ->
            assertFalse(o.has("SkipCertVerify"))
            assertFalse(o.has("DisableSNI"))
            val verify = o.getJSONArray("VerifyServerNames")
            assertEquals(1, verify.length())
            assertEquals(o.getString("SNIServerName"), verify.getString(0))
            assertEquals("Chrome-131", o.getString("TLSProfile"))
            assertTrue(o.getJSONArray("DialAddresses").length() > 0)
            assertTrue(o.getJSONArray("MatchDialAddressRegexes").length() > 0)
        }
        // Faster first.
        assertEquals("maximus-bunny", json.getJSONObject(0).getString("OverrideID"))
        // A route with nothing usable is left out.
        assertEquals(0, routes.overrides(listOf(akamai.copy(edges = listOf("not-an-ip", "2.16.0.0/16")))).length())
    }

    private val settings = JSONObject()
        .put("PropagationChannelId", "TEST-CHANNEL").put("SponsorId", "TEST-SPONSOR")
        .put("RemoteServerListURLs", JSONArray().put(JSONObject().put("URL", "aHR0cHM6Ly9leGFtcGxlLmludmFsaWQvbGlzdA==")))
        .put("RemoteServerListSignaturePublicKey", "TEST-KEY")
        // The network settings cannot decide the overrides.
        .put("FrontedMeekDialOverrides", JSONArray().put(JSONObject().put("SkipCertVerify", true)))

    private fun config() = PsiphonSidecar.buildConfig(JSONObject(settings.toString()), "", 40123, File("/tmp/sok-routes-test"))
    private val route = ShirokhorshidCdnRoutes.Route(Cdn.AKAMAI, "a248.e.akamai.net", listOf("2.16.53.11"), 40)

    @Test fun theCoreConfigCarriesTheRoutesOnlyWhenCdnFrontingRuns() {
        val auto = ShirokhorshidSidecar.applyOptions(config(), Options(), routes = listOf(route))
        val overrides = auto.getJSONArray("FrontedMeekDialOverrides")
        assertEquals(1, overrides.length())
        assertEquals("maximus-akamai", overrides.getJSONObject(0).getString("OverrideID"))
        assertFalse(overrides.toString().contains("SkipCertVerify"))
        assertTrue(auto.getBoolean("FrontedMeekCDNScanUseBuiltInSpec"))
        // Direct mode with CDN fronting, and the CDN-fronted-only form, keep them.
        assertTrue(ShirokhorshidSidecar.applyOptions(config(), Options(mode = Mode.DIRECT), routes = listOf(route)).has("FrontedMeekDialOverrides"))
        assertTrue(ShirokhorshidSidecar.applyOptions(config(), Options(), routes = listOf(route), fronted = true).has("FrontedMeekDialOverrides"))
        // Conduit only, CDN fronting off, a personal pairing or a chain hop: none (and nothing from the settings either).
        listOf(
            ShirokhorshidSidecar.applyOptions(config(), Options(mode = Mode.CONDUIT), routes = listOf(route)),
            ShirokhorshidSidecar.applyOptions(config(), Options(cdnFronting = false), routes = listOf(route)),
            ShirokhorshidSidecar.applyOptions(config(), Options(personalPairing = "A".repeat(43)), routes = listOf(route)),
            ShirokhorshidSidecar.applyOptions(config(), Options(), routes = listOf(route), chained = true),
            ShirokhorshidSidecar.applyOptions(config(), Options())
        ).forEach { assertFalse(it.toString(), it.has("FrontedMeekDialOverrides")) }
    }

    @Test fun theScanRunsOnlyForStartsThatUseCdnFronting() {
        assertTrue(routes.applies(Options(), chained = false))
        assertTrue(routes.applies(Options(mode = Mode.DIRECT), chained = false))
        assertFalse(routes.applies(Options(mode = Mode.CONDUIT), chained = false))
        assertFalse(routes.applies(Options(cdnFronting = false), chained = false))
        assertFalse(routes.applies(Options(personalPairing = "A".repeat(43)), chained = false))
        assertFalse(routes.applies(Options(), chained = true))
    }

    @Test fun routesAreRememberedPerNetworkUntilTheyExpire() {
        val now = 1_000_000_000L
        assertTrue(routes.needsScan("cell:43235", now))
        routes.record("cell:43235", listOf(route), now)
        assertFalse(routes.needsScan("cell:43235", now + 1))
        assertEquals(listOf(route), routes.routes("cell:43235", now + 1))
        // Another network learned nothing.
        assertTrue(routes.routes("cell:43211", now).isEmpty())
        assertTrue(routes.needsScan("cell:43211", now))
        // Expired: scanned again, but the old edges are tried first.
        assertTrue(routes.needsScan("cell:43235", now + routes.TTL_MS))
        assertEquals(mapOf(Cdn.AKAMAI to listOf("2.16.53.11")), routes.rememberedEdges("cell:43235"))
        // No network known: nothing kept, nothing scanned.
        routes.record(null, listOf(route), now)
        assertFalse(routes.needsScan(null, now))
    }

    @Test fun aScanThatFoundNothingIsRepeatedSooner() {
        val now = 2_000_000_000L
        routes.record("wifi", emptyList(), now)
        assertFalse(routes.needsScan("wifi", now + routes.EMPTY_TTL_MS - 1))
        assertTrue(routes.needsScan("wifi", now + routes.EMPTY_TTL_MS))
    }

    @Test fun theRouteThatCarriedTheTunnelGoesFirst() {
        val now = 3_000_000_000L
        val fast = ShirokhorshidCdnRoutes.Route(Cdn.BUNNY, "bunny.net", listOf("102.219.126.20"), 20)
        routes.record("cell:43235", listOf(route, fast), now)
        assertEquals(listOf(Cdn.BUNNY, Cdn.AKAMAI), routes.routes("cell:43235", now).map { it.cdn })
        routes.promote("cell:43235", "2.16.53.11", now + 5)
        assertEquals(listOf(Cdn.AKAMAI, Cdn.BUNNY), routes.routes("cell:43235", now + 6).map { it.cdn })
        // An address in no route changes nothing; a rescan keeps the mark.
        routes.promote("cell:43235", "9.9.9.9", now + 7)
        routes.record("cell:43235", listOf(route.copy(medianMs = 90), fast), now + 8)
        assertEquals(Cdn.AKAMAI, routes.routes("cell:43235", now + 9).first().cdn)
    }

    @Test fun storedRoutesAreValidated() {
        val now = 4_000_000_000L
        assertNull(ShirokhorshidCdnRoutes.decode("not json"))
        val tampered = JSONObject().put("at", now).put("r", JSONArray()
            .put(JSONObject().put("c", "AKAMAI").put("s", "evil.example").put("e", JSONArray().put("2.16.53.11")).put("m", 5))
            .put(JSONObject().put("c", "BUNNY").put("s", "bunny.net").put("e", JSONArray().put("151.101.1.1").put("1.2.3")).put("m", 5))
            .put(JSONObject().put("c", "AKAMAI").put("s", "a248.e.akamai.net").put("e", JSONArray().put("2.16.53.11")).put("m", 5)))
        val scan = ShirokhorshidCdnRoutes.decode(tampered.toString())
        assertNotNull(scan)
        assertEquals(listOf(Cdn.AKAMAI), scan!!.routes.map { it.cdn })
        assertEquals("a248.e.akamai.net", scan.routes.single().sni)
    }

    @Test fun learnedRoutesAreClearedWithTheOtherNetworkData() {
        routes.record("wifi", listOf(route), 5_000L)
        assertTrue(store.keys.any { it.startsWith(ShirokhorshidCdnRoutes.PREFIX) })
        BuiltinMethodMemory.clearPrefixes()
        assertTrue(store.keys.none { it.startsWith(ShirokhorshidCdnRoutes.PREFIX) })
    }
}
