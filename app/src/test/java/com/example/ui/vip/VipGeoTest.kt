package com.example.ui.vip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Map projection, the country lookup and how nearby markers merge into clusters. */
class VipGeoTest {

    @Test fun projectionKeepsCompassDirections() {
        val ams = VipGeo.position("NL")!!
        val ist = VipGeo.position("tr")!!
        val hel = VipGeo.position("FI")!!
        val dxb = VipGeo.position("AE")!!
        assertTrue("Istanbul is east of Amsterdam", ist.x > ams.x)
        assertTrue("Helsinki is north of Amsterdam", hel.y < ams.y)
        assertTrue("Dubai is south-east of Istanbul", dxb.x > ist.x && dxb.y > ist.y)
    }

    @Test fun unknownOrFarCountriesAreNotOnTheMap() {
        assertNull(VipGeo.position(null))
        assertNull(VipGeo.position("US"))
        assertNull(VipGeo.position("XYZ"))
        assertEquals(VipGeo.Region.WEST, VipGeo.region("de"))
        assertEquals(VipGeo.Region.MIDDLE_EAST, VipGeo.region("IR"))
    }

    @Test fun theViewCoversTheCanvasAndEveryHubIsInside() {
        val w = 1170f
        val h = 1008f
        val fit = VipGeo.fit(w, h)
        val (x0, y0) = fit.toScreen(VipGeo.VIEW.topLeft)
        val (x1, y1) = fit.toScreen(VipGeo.VIEW.bottomRight)
        assertTrue(x0 <= 0.5f && y0 <= 0.5f && x1 >= w - 0.5f && y1 >= h - 0.5f)
        listOf("NL", "DE", "FI", "TR", "AE", "IR").forEach { code ->
            val (x, y) = fit.toScreen(VipGeo.position(code)!!)
            assertTrue("$code on screen", x in 0f..w && y in 0f..h)
        }
    }

    @Test fun nearbyPointsMergeAndFarOnesStayApart() {
        val points = listOf("a" to (100f to 100f), "b" to (110f to 105f), "c" to (300f to 300f), "d" to (95f to 98f))
        val clusters = VipGeo.cluster(points, radius = 30f)
        assertEquals(2, clusters.size)
        assertEquals(listOf("a", "b", "d"), clusters[0].items)
        assertEquals(listOf("c"), clusters[1].items)
        assertEquals((100f + 110f + 95f) / 3, clusters[0].x, 0.01f)
    }

    @Test fun samplesClusterTheNetherlandsAndGermanyAtPhoneSize() {
        val fit = VipGeo.fit(1170f, 1008f)
        val placed = VipSamples.nodes.map { n -> n to fit.toScreen(VipGeo.position(n.country)!!) }
        val clusters = VipGeo.cluster(placed, radius = 90f)
        val west = clusters.first { c -> c.items.any { it.profile.id == "ams" } }
        assertTrue(west.items.any { it.country == "DE" })
        assertNotNull(clusters.firstOrNull { c -> c.items.all { it.country == "AE" } })
    }
}
