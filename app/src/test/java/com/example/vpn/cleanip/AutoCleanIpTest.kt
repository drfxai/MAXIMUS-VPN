package com.example.vpn.cleanip

import com.example.data.model.VlessProfile
import com.example.vpn.smart.RouteRecipe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Clean-IP scanner v2 automatic mode: when an edge replaces a config's own address, and the per-network overrides. */
class AutoCleanIpTest {
    private fun cfg(id: String, transport: String = "ws", address: String = "edge.example.com", sni: String = "edge.example.com",
                    host: String = sni, favorite: Boolean = false) = VlessProfile(
        id = id, name = id, address = address, port = 443, uuid = "11111111-1111-1111-1111-111111111111",
        transport = transport, security = "tls", sni = sni, host = host, path = "/ws", isFavorite = favorite
    )

    @Test fun choosesAnEdgeOnlyWhenTheOwnAddressFailsIsSlowOrClearlyLoses() {
        val edges = mapOf("104.16.1.1" to 300L, "104.17.2.2" to 250L, "104.18.3.3" to null)
        // Own address carried nothing: the fastest verified edge.
        val failed = AutoCleanIp.choose(null, edges)
        assertEquals("104.17.2.2", failed?.ip)
        assertEquals(AutoCleanIp.Reason.ORIGINAL_FAILED, failed?.reason)
        // Slow own address: any faster edge.
        assertEquals(AutoCleanIp.Reason.ORIGINAL_SLOW, AutoCleanIp.choose(2_000, edges)?.reason)
        assertNull("slow but the edges are slower still", AutoCleanIp.choose(1_600, mapOf("104.16.1.1" to 1_700L)))
        // Working own address: only a clear win (>= 150 ms and <= 80 %).
        assertEquals(AutoCleanIp.Reason.FASTER, AutoCleanIp.choose(800, edges)?.reason)
        assertNull(AutoCleanIp.choose(300, edges))
        assertNull("a 20 % win under 150 ms is noise", AutoCleanIp.choose(400, mapOf("104.16.1.1" to 300L)))
        // Nothing verified: keep the own address.
        assertNull(AutoCleanIp.choose(null, mapOf("104.16.1.1" to null)))
        assertNull(AutoCleanIp.choose(null, emptyMap()))
        // The config's own address is never its own replacement, and junk is ignored.
        assertNull(AutoCleanIp.choose(null, mapOf("104.16.1.1" to 100L, "junk" to 50L), originalAddress = "104.16.1.1"))
        // Ties go to the lower address, so the choice is stable.
        assertEquals("104.16.1.1", AutoCleanIp.choose(null, mapOf("104.17.2.2" to 100L, "104.16.1.1" to 100L))?.ip)
        assertTrue(AutoCleanIp.needs(null))
        assertTrue(AutoCleanIp.needs(1_500))
        assertTrue(!AutoCleanIp.needs(900))
    }

    @Test fun targetsAreFrontedSelectedFirstThenFavouritesAndBounded() {
        val reality = cfg("r").copy(security = "reality")
        val plain = cfg("p", transport = "tcp")
        val copy = cfg("c").copy(name = "⚡ [CF-Optimized] c")
        val list = listOf(cfg("a"), reality, cfg("b", favorite = true), plain, copy, cfg("s", transport = "xhttp"), cfg("d"))
        val t = AutoCleanIp.targets(list, selectedId = "s", limit = 3, isCopy = { it.name.startsWith("⚡") })
        assertEquals(listOf("s", "b", "a"), t.map { it.id })
        assertEquals(listOf("b", "a", "s", "d"), AutoCleanIp.targets(list, null, 10, isCopy = { it.name.startsWith("⚡") }).map { it.id })
        assertTrue(AutoCleanIp.targets(list, "s", 0).isEmpty())
    }

    @Test fun pinKeepsTheTlsIdentityForDomainAndLiteralAddresses() {
        val domain = cfg("a", sni = "", host = "")
        val p = AutoCleanIp.pin(domain, "104.16.1.1")
        assertEquals("104.16.1.1", p.address)
        assertEquals("edge.example.com", p.sni)
        assertEquals("edge.example.com", p.host)
        assertEquals(domain.uuid, p.uuid)
        assertEquals(domain.path, p.path)
        assertEquals(domain.effectiveFingerprint, p.effectiveFingerprint)
        // A "clean IP" config (literal address) keeps its own SNI and Host.
        val literal = cfg("b", address = "104.18.9.9", sni = "worker.example.dev", host = "")
        val q = AutoCleanIp.pin(literal, "[2606:4700::1]")
        assertEquals("2606:4700::1", q.address)
        assertEquals("worker.example.dev", q.sni)
        assertEquals("worker.example.dev", q.host)
        // gRPC has no Host header to fill.
        assertEquals("", AutoCleanIp.pin(cfg("g", transport = "grpc", host = ""), "104.16.1.1").host)
    }

    @Test fun overrideIsARememberedRouteForThatNetwork() {
        val p = cfg("a")
        val r = AutoCleanIp.recipe("wifi:home", p, "104.16.1.1", 120, now = 1_000)
        assertEquals("wifi:home", r.network)
        assertEquals("a", r.profileId)
        assertEquals(p.effectiveFingerprint, r.profileFingerprint)
        assertEquals("104.16.1.1", r.endpoint)
        assertEquals(AutoCleanIp.KIND, r.kind)
        assertEquals(1_000 + AutoCleanIp.TTL_MS, r.expiresAt)
        assertNull(r.variantKey)
        assertNull(r.recoveryKey)
        assertEquals(r.id, AutoCleanIp.routeId("a", "104.16.1.1"))
        // Round trip through the route book's JSON.
        assertEquals(r, RouteRecipe.fromJson(r.toJson()))
    }

    @Test fun onlyOverridesWhoseRouteStillStandsAreActive() {
        val o1 = CleanIpOverrides.Override("n", "a", "fp", "104.16.1.1", 100, null, "ORIGINAL_FAILED", 1)
        val o2 = CleanIpOverrides.Override("n", "b", "fp", "104.16.2.2", 100, 900, "FASTER", 1)
        val routes = listOf(AutoCleanIp.recipe("n", cfg("a"), "104.16.1.1", 100, 1), AutoCleanIp.recipe("n", cfg("b"), "104.16.9.9", 100, 1))
        assertEquals(listOf(o1), AutoCleanIp.active(listOf(o1, o2), routes))
        assertTrue(AutoCleanIp.active(listOf(o1), emptyList()).isEmpty())
    }

    @Test fun overridesArePerNetworkExpireAndPersist() {
        var saved: String? = null
        var now = 10_000L
        val store = CleanIpOverrides({ saved }, { saved = it }, clock = { now })
        store.put(CleanIpOverrides.Override("cell:1", "a", "fp1", "104.16.1.1", 120, null, "ORIGINAL_FAILED", now))
        store.put(CleanIpOverrides.Override("wifi:2", "a", "fp1", "104.17.1.1", 90, 2_000, "ORIGINAL_SLOW", now))
        assertEquals("104.16.1.1", store.get("cell:1", "a")?.ip)
        assertEquals("104.17.1.1", store.get("wifi:2", "a", "fp1")?.ip)
        assertNull("a changed config does not inherit the override", store.get("cell:1", "a", "fp-other"))
        // Replacing on one network keeps the other.
        store.put(CleanIpOverrides.Override("cell:1", "a", "fp1", "104.16.3.3", 80, null, "ORIGINAL_FAILED", now))
        assertEquals(1, store.forNetwork("cell:1").size)
        assertEquals("104.16.3.3", store.get("cell:1", "a")?.ip)
        // Persisted and reloaded.
        val reloaded = CleanIpOverrides({ saved }, { saved = it }, clock = { now })
        assertEquals("104.16.3.3", reloaded.get("cell:1", "a")?.ip)
        assertEquals(2_000L, reloaded.get("wifi:2", "a")?.originalMs)
        assertNull(reloaded.get("cell:1", "a")?.originalMs)
        // Remove and clear.
        assertNotNull(reloaded.remove("wifi:2", "a"))
        assertNull(reloaded.remove("wifi:2", "a"))
        assertEquals(1, reloaded.clear("cell:1").size)
        assertTrue(reloaded.forNetwork("cell:1").isEmpty())
        // Expiry.
        store.put(CleanIpOverrides.Override("cell:9", "z", "fp", "104.16.4.4", 80, null, "FASTER", now))
        now += AutoCleanIp.TTL_MS
        assertNull(store.get("cell:9", "z"))
        // Corrupt storage reads as empty.
        assertTrue(CleanIpOverrides({ "not json" }, { }).forNetwork("cell:1").isEmpty())
    }
}
