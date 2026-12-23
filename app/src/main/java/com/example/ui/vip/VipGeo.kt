package com.example.ui.vip

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.tan

/**
 * Where VIP servers sit on the hero map. Pure code, shared by the map and its tests.
 *
 * The map asset (`assets/vip/vip_map.txt`) is Natural Earth 1:50m admin-0 countries (public domain), clipped to
 * lon -15..68 / lat 8..74, drawn in the Miller projection and simplified; one SVG path per line, in map units
 * (1 unit = 0.001 rad). [project] puts a longitude/latitude in the same units, so markers and land line up.
 */
object VipGeo {
    private const val LON0 = -15.0
    private const val LAT_TOP = 74.0

    /** The part of the map the hero frames (Europe to the Gulf): lon -8..62, lat 21..66, in map units. */
    val VIEW: MapRect = MapRect(project(-8.0, 66.0), project(62.0, 21.0))

    data class MapPoint(val x: Float, val y: Float)

    data class MapRect(val topLeft: MapPoint, val bottomRight: MapPoint) {
        val width: Float get() = bottomRight.x - topLeft.x
        val height: Float get() = bottomRight.y - topLeft.y
    }

    enum class Region { WEST, NORTH, EAST, SOUTH, MIDDLE_EAST, ASIA, AFRICA }

    /** A country's marker position (its main server hub or capital, otherwise Natural Earth's label point). */
    data class Anchor(val lon: Double, val lat: Double, val region: Region)

    private fun miller(latDeg: Double): Double = 1.25 * ln(tan(PI / 4 + 0.4 * Math.toRadians(latDeg)))

    fun project(lon: Double, lat: Double): MapPoint =
        MapPoint(((Math.toRadians(lon) - Math.toRadians(LON0)) * 1000).toFloat(), ((miller(LAT_TOP) - miller(lat)) * 1000).toFloat())

    fun anchor(country: String?): Anchor? = country?.uppercase(java.util.Locale.ROOT)?.let { ANCHORS[it] }

    /** The map position of [country], or null when it is not on this map (the card list still shows it). */
    fun position(country: String?): MapPoint? = anchor(country)?.let { project(it.lon, it.lat) }

    fun region(country: String?): Region? = anchor(country)?.region

    /**
     * How the [VIEW] is scaled into a canvas of [width] x [height] pixels: it covers the canvas (no empty bands)
     * and stays centred, so a wider phone shows more of the sides and a taller one more north and south.
     */
    data class Fit(val scale: Float, val dx: Float, val dy: Float) {
        fun toScreen(p: MapPoint): Pair<Float, Float> = (p.x * scale + dx) to (p.y * scale + dy)
    }

    fun fit(width: Float, height: Float, view: MapRect = VIEW): Fit {
        val scale = maxOf(width / view.width, height / view.height)
        val dx = (width - view.width * scale) / 2f - view.topLeft.x * scale
        val dy = (height - view.height * scale) / 2f - view.topLeft.y * scale
        return Fit(scale, dx, dy)
    }

    /** One map marker: everything within [radius] pixels of each other, so nearby servers do not overlap. */
    data class Cluster<T>(val items: List<T>, val x: Float, val y: Float) {
        val size: Int get() = items.size
    }

    /**
     * Greedy grouping in screen space: each point joins the first cluster whose centre is within [radius], and that
     * centre moves to the mean of its points; otherwise it starts a new cluster. Input order is kept, so the result
     * is stable from frame to frame.
     */
    fun <T> cluster(points: List<Pair<T, Pair<Float, Float>>>, radius: Float): List<Cluster<T>> {
        val groups = mutableListOf<MutableList<Pair<T, Pair<Float, Float>>>>()
        val centres = mutableListOf<Pair<Float, Float>>()
        val r2 = radius * radius
        for (p in points) {
            val (x, y) = p.second
            val at = centres.indexOfFirst { (cx, cy) -> (cx - x) * (cx - x) + (cy - y) * (cy - y) <= r2 }
            if (at < 0) {
                groups += mutableListOf(p)
                centres += x to y
            } else {
                val g = groups[at].apply { add(p) }
                centres[at] = g.sumOf { it.second.first.toDouble() }.toFloat() / g.size to g.sumOf { it.second.second.toDouble() }.toFloat() / g.size
            }
        }
        return groups.mapIndexed { i, g -> Cluster(g.map { it.first }, centres[i].first, centres[i].second) }
    }

    private val ANCHORS: Map<String, Anchor> = mapOf(
        "AD" to Anchor(1.54, 42.55, Region.WEST),
        "AE" to Anchor(55.27, 25.20, Region.MIDDLE_EAST),
        "AF" to Anchor(69.21, 34.56, Region.ASIA),
        "AL" to Anchor(20.11, 40.65, Region.SOUTH),
        "AM" to Anchor(44.51, 40.18, Region.ASIA),
        "AT" to Anchor(16.37, 48.21, Region.WEST),
        "AX" to Anchor(19.87, 60.16, Region.NORTH),
        "AZ" to Anchor(49.87, 40.41, Region.ASIA),
        "BA" to Anchor(18.07, 44.09, Region.SOUTH),
        "BE" to Anchor(4.35, 50.85, Region.WEST),
        "BG" to Anchor(23.32, 42.70, Region.EAST),
        "BH" to Anchor(50.59, 26.22, Region.MIDDLE_EAST),
        "BY" to Anchor(28.42, 53.82, Region.EAST),
        "CH" to Anchor(8.54, 47.37, Region.WEST),
        "CY" to Anchor(33.38, 35.17, Region.SOUTH),
        "CZ" to Anchor(14.42, 50.08, Region.EAST),
        "DE" to Anchor(8.68, 50.11, Region.WEST),
        "DK" to Anchor(12.57, 55.68, Region.NORTH),
        "DZ" to Anchor(2.81, 27.40, Region.AFRICA),
        "EE" to Anchor(24.75, 59.44, Region.NORTH),
        "EG" to Anchor(31.24, 30.04, Region.AFRICA),
        "EH" to Anchor(-12.63, 23.97, Region.AFRICA),
        "ES" to Anchor(-3.70, 40.42, Region.SOUTH),
        "FI" to Anchor(24.94, 60.17, Region.NORTH),
        "FO" to Anchor(-7.06, 62.19, Region.NORTH),
        "FR" to Anchor(2.35, 48.86, Region.WEST),
        "GB" to Anchor(-0.13, 51.51, Region.WEST),
        "GE" to Anchor(44.79, 41.72, Region.ASIA),
        "GR" to Anchor(23.73, 37.98, Region.SOUTH),
        "HR" to Anchor(16.37, 45.81, Region.SOUTH),
        "HU" to Anchor(19.04, 47.50, Region.EAST),
        "IE" to Anchor(-6.26, 53.35, Region.WEST),
        "IL" to Anchor(34.78, 32.08, Region.MIDDLE_EAST),
        "IQ" to Anchor(44.36, 33.31, Region.MIDDLE_EAST),
        "IR" to Anchor(51.39, 35.69, Region.MIDDLE_EAST),
        "IS" to Anchor(-18.67, 64.78, Region.NORTH),
        "IT" to Anchor(9.19, 45.46, Region.SOUTH),
        "JO" to Anchor(36.38, 30.81, Region.MIDDLE_EAST),
        "KG" to Anchor(74.53, 41.67, Region.ASIA),
        "KW" to Anchor(47.98, 29.38, Region.MIDDLE_EAST),
        "KZ" to Anchor(76.90, 43.24, Region.ASIA),
        "LB" to Anchor(35.99, 34.13, Region.MIDDLE_EAST),
        "LI" to Anchor(9.56, 47.11, Region.WEST),
        "LT" to Anchor(25.28, 54.69, Region.NORTH),
        "LU" to Anchor(6.08, 49.73, Region.WEST),
        "LV" to Anchor(24.11, 56.95, Region.NORTH),
        "LY" to Anchor(18.01, 26.64, Region.AFRICA),
        "MA" to Anchor(-7.19, 31.65, Region.AFRICA),
        "MC" to Anchor(7.40, 43.74, Region.WEST),
        "MD" to Anchor(28.49, 47.43, Region.EAST),
        "ME" to Anchor(19.14, 42.80, Region.SOUTH),
        "MK" to Anchor(21.56, 41.56, Region.SOUTH),
        "MT" to Anchor(14.43, 35.89, Region.SOUTH),
        "NL" to Anchor(4.90, 52.37, Region.WEST),
        "NO" to Anchor(10.75, 59.91, Region.NORTH),
        "OM" to Anchor(58.41, 23.59, Region.MIDDLE_EAST),
        "PK" to Anchor(67.00, 24.86, Region.ASIA),
        "PL" to Anchor(21.01, 52.23, Region.EAST),
        "PS" to Anchor(35.29, 32.05, Region.MIDDLE_EAST),
        "PT" to Anchor(-9.14, 38.72, Region.SOUTH),
        "QA" to Anchor(51.53, 25.29, Region.MIDDLE_EAST),
        "RO" to Anchor(26.10, 44.43, Region.EAST),
        "RS" to Anchor(20.79, 44.19, Region.SOUTH),
        "RU" to Anchor(37.62, 55.76, Region.EAST),
        "SA" to Anchor(46.72, 24.71, Region.MIDDLE_EAST),
        "SD" to Anchor(29.26, 16.33, Region.AFRICA),
        "SE" to Anchor(18.07, 59.33, Region.NORTH),
        "SI" to Anchor(14.92, 46.06, Region.SOUTH),
        "SK" to Anchor(19.05, 48.73, Region.EAST),
        "SM" to Anchor(12.44, 43.93, Region.SOUTH),
        "SY" to Anchor(38.28, 35.01, Region.MIDDLE_EAST),
        "TJ" to Anchor(72.59, 38.20, Region.ASIA),
        "TM" to Anchor(58.68, 39.86, Region.ASIA),
        "TN" to Anchor(9.01, 33.69, Region.AFRICA),
        "TR" to Anchor(28.98, 41.01, Region.MIDDLE_EAST),
        "UA" to Anchor(30.52, 50.45, Region.EAST),
        "UZ" to Anchor(64.01, 41.69, Region.ASIA),
        "VA" to Anchor(12.45, 41.90, Region.SOUTH),
        "XK" to Anchor(20.86, 42.59, Region.SOUTH),
        "YE" to Anchor(45.87, 15.33, Region.MIDDLE_EAST)
    )
}
