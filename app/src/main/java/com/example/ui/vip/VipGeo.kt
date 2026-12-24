package com.example.ui.vip

import kotlin.math.PI
import kotlin.math.ln
import kotlin.math.tan

/**
 * Where VIP servers sit on the hero map. Pure code, shared by the map and its tests.
 *
 * The map assets are built from Natural Earth 1:50m admin-0 countries (public domain) by
 * `scripts/vip-map/gen_world_map.py`: `assets/vip/vip_world.txt` holds the land outlines of the whole world (lat -58..84,
 * Antarctica left out) in the Miller projection, one SVG path per line, in map units (1 unit = 0.001 rad), and
 * `assets/vip/vip_dots.txt` the dotted landmass on a [DOT_STEP]-unit grid. [project] puts a longitude/latitude in the
 * same units, so markers, dots and land line up.
 *
 * The visible part of the map follows the servers: [fitPoints] frames every server and the "you" dot (a server in the
 * United States and one in Germany show the Atlantic between them), and falls back to [VIEW] (Europe to the Gulf) when
 * there is nothing to place.
 */
object VipGeo {
    private const val LON0 = -180.0
    private const val LAT_TOP = 84.0
    private const val LAT_BOTTOM = -58.0

    /** The grid step of the dotted landmass, in map units (the asset's own "# step" line wins). */
    const val DOT_STEP = 24f

    /** The whole map: lon -180..180, lat -58..84. */
    val WORLD: MapRect = MapRect(MapPoint(0f, 0f), project(180.0, LAT_BOTTOM))

    /** The part of the map the hero frames when nothing is placed (Europe to the Gulf): lon -8..62, lat 21..66. */
    val VIEW: MapRect = MapRect(project(-8.0, 66.0), project(62.0, 21.0))

    /** The smallest area [fitPoints] zooms to, so one server never fills the screen: about 40 degrees of longitude. */
    const val MIN_SPAN = 700f

    data class MapPoint(val x: Float, val y: Float)

    data class MapRect(val topLeft: MapPoint, val bottomRight: MapPoint) {
        val width: Float get() = bottomRight.x - topLeft.x
        val height: Float get() = bottomRight.y - topLeft.y
    }

    enum class Region { WEST, NORTH, EAST, SOUTH, MIDDLE_EAST, ASIA, AFRICA, NORTH_AMERICA, SOUTH_AMERICA, EAST_ASIA, SOUTH_ASIA, OCEANIA }

    /** A country's marker position (its main server hub or capital, otherwise Natural Earth's label point). */
    data class Anchor(val lon: Double, val lat: Double, val region: Region)

    private fun miller(latDeg: Double): Double = 1.25 * ln(tan(PI / 4 + 0.4 * Math.toRadians(latDeg.coerceIn(LAT_BOTTOM, LAT_TOP))))

    fun project(lon: Double, lat: Double): MapPoint =
        MapPoint(((Math.toRadians(lon) - Math.toRadians(LON0)) * 1000).toFloat(), ((miller(LAT_TOP) - miller(lat)) * 1000).toFloat())

    fun anchor(country: String?): Anchor? = country?.trim()?.uppercase(java.util.Locale.ROOT)?.let { ANCHORS[if (it == "UK") "GB" else it] }

    /** The map position of [country], or null when the country is unknown (the card list still shows it). */
    fun position(country: String?): MapPoint? = anchor(country)?.let { project(it.lon, it.lat) }

    fun region(country: String?): Region? = anchor(country)?.region

    /** Every country code the map can place. */
    val countries: Set<String> get() = ANCHORS.keys

    /**
     * How the map is scaled into a canvas of [width] x [height] pixels: [toScreen] maps map units to pixels.
     */
    data class Fit(val scale: Float, val dx: Float, val dy: Float) {
        fun toScreen(p: MapPoint): Pair<Float, Float> = (p.x * scale + dx) to (p.y * scale + dy)
        fun toMapX(px: Float): Float = (px - dx) / scale
        fun toMapY(py: Float): Float = (py - dy) / scale
    }

    /** [view] covers the canvas (no empty bands) and stays centred. */
    fun fit(width: Float, height: Float, view: MapRect = VIEW): Fit {
        val scale = maxOf(width / view.width, height / view.height)
        val dx = (width - view.width * scale) / 2f - view.topLeft.x * scale
        val dy = (height - view.height * scale) / 2f - view.topLeft.y * scale
        return Fit(scale, dx, dy)
    }

    /** The pixels around the map's edges that markers should stay out of (the title on top, the fade at the bottom). */
    data class Insets(val left: Float = 0f, val top: Float = 0f, val right: Float = 0f, val bottom: Float = 0f)

    /**
     * Frames [points] (servers and the "you" dot) inside the canvas minus [insets], keeping at least [MIN_SPAN] map
     * units across so a single country does not fill the screen. The world always covers the whole canvas (no empty
     * bands above the Arctic or past the date line): the frame is shifted back inside it, and it never zooms out
     * further than the world's height. No points: the default [VIEW].
     */
    fun fitPoints(points: List<MapPoint>, width: Float, height: Float, insets: Insets = Insets(), minSpan: Float = MIN_SPAN): Fit {
        if (points.isEmpty() || width <= 0f || height <= 0f) return fit(width, height)
        val minX = points.minOf { it.x }
        val maxX = points.maxOf { it.x }
        val minY = points.minOf { it.y }
        val maxY = points.maxOf { it.y }
        val spanX = maxOf(maxX - minX, minSpan)
        val spanY = maxOf(maxY - minY, minSpan * 0.5f)
        val safeW = (width - insets.left - insets.right).coerceAtLeast(width * 0.3f)
        val safeH = (height - insets.top - insets.bottom).coerceAtLeast(height * 0.3f)
        // Contain the points in the safe area, but never so far out that the world stops covering the canvas.
        val cover = maxOf(width / WORLD.width, height / WORLD.height)
        val scale = minOf(safeW / spanX, safeH / spanY).coerceAtLeast(cover)
        val cx = (minX + maxX) / 2f
        val cy = (minY + maxY) / 2f
        var dx = insets.left + safeW / 2f - cx * scale
        var dy = insets.top + safeH / 2f - cy * scale
        // Keep the world under the whole canvas.
        dx = clamp(dx, width - WORLD.bottomRight.x * scale, -WORLD.topLeft.x * scale)
        dy = clamp(dy, height - WORLD.bottomRight.y * scale, -WORLD.topLeft.y * scale)
        return Fit(scale, dx, dy)
    }

    /** The frames behind the map's region chips. */
    val EUROPE: MapRect = MapRect(project(-12.0, 62.0), project(45.0, 35.0))
    val AMERICAS: MapRect = MapRect(project(-128.0, 55.0), project(-60.0, 12.0))
    /** World with nothing placed: the Americas through Asia. */
    val WORLD_DEFAULT: MapRect = MapRect(project(-125.0, 65.0), project(110.0, -30.0))
    /** The World chip never zooms in closer than about 150 degrees of longitude. */
    const val WORLD_MIN_SPAN = 2600f

    fun corners(r: MapRect): List<MapPoint> = listOf(r.topLeft, r.bottomRight)

    /** [v] within lo..hi; when float rounding leaves the range empty (the world exactly as tall as the canvas), the middle. */
    private fun clamp(v: Float, lo: Float, hi: Float): Float = if (lo > hi) (lo + hi) / 2f else v.coerceIn(lo, hi)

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

    /**
     * The dotted landmass from `vip_dots.txt`: rows of "y x0-x1 x2-x3", each run a stretch of land cells [step] apart.
     * Returns the cell centres as (x, y) pairs packed in one array, plus each dot's grid column and row so the map can
     * thin them out when zoomed far out.
     */
    class Dots(val xy: FloatArray, val col: IntArray, val row: IntArray, val step: Float) {
        val size: Int get() = col.size
    }

    fun parseDots(text: String): Dots {
        var step = DOT_STEP
        val xy = ArrayList<Float>(24_000)
        val cols = ArrayList<Int>(12_000)
        val rows = ArrayList<Int>(12_000)
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty()) return@forEach
            if (line.startsWith("#")) {
                line.removePrefix("#").trim().split(' ').takeIf { it.size == 2 && it[0] == "step" }?.get(1)?.toFloatOrNull()?.let { step = it }
                return@forEach
            }
            val parts = line.split(' ')
            val y = parts[0].toFloatOrNull() ?: return@forEach
            val r = (y / step).toInt()
            for (run in parts.drop(1)) {
                val a = run.substringBefore('-').toIntOrNull() ?: continue
                val b = run.substringAfter('-').toIntOrNull() ?: continue
                var x = a
                while (x <= b) {
                    xy += x.toFloat(); xy += y
                    cols += (x / step).toInt(); rows += r
                    x += step.toInt().coerceAtLeast(1)
                }
            }
        }
        return Dots(xy.toFloatArray(), cols.toIntArray(), rows.toIntArray(), step)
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
        "US" to Anchor(-96.80, 37.50, Region.NORTH_AMERICA),
        "CA" to Anchor(-79.38, 43.65, Region.NORTH_AMERICA),
        "MX" to Anchor(-99.13, 19.43, Region.NORTH_AMERICA),
        "PA" to Anchor(-79.52, 8.98, Region.NORTH_AMERICA),
        "CR" to Anchor(-84.09, 9.93, Region.NORTH_AMERICA),
        "BR" to Anchor(-46.63, -23.55, Region.SOUTH_AMERICA),
        "AR" to Anchor(-58.38, -34.60, Region.SOUTH_AMERICA),
        "CL" to Anchor(-70.67, -33.45, Region.SOUTH_AMERICA),
        "CO" to Anchor(-74.07, 4.71, Region.SOUTH_AMERICA),
        "PE" to Anchor(-77.04, -12.05, Region.SOUTH_AMERICA),
        "JP" to Anchor(139.69, 35.69, Region.EAST_ASIA),
        "KR" to Anchor(126.98, 37.57, Region.EAST_ASIA),
        "CN" to Anchor(116.40, 39.90, Region.EAST_ASIA),
        "HK" to Anchor(114.17, 22.32, Region.EAST_ASIA),
        "TW" to Anchor(121.56, 25.04, Region.EAST_ASIA),
        "MN" to Anchor(106.92, 47.92, Region.EAST_ASIA),
        "SG" to Anchor(103.82, 1.35, Region.SOUTH_ASIA),
        "MY" to Anchor(101.69, 3.14, Region.SOUTH_ASIA),
        "TH" to Anchor(100.50, 13.76, Region.SOUTH_ASIA),
        "VN" to Anchor(106.63, 10.82, Region.SOUTH_ASIA),
        "ID" to Anchor(106.85, -6.21, Region.SOUTH_ASIA),
        "PH" to Anchor(120.98, 14.60, Region.SOUTH_ASIA),
        "IN" to Anchor(72.88, 19.08, Region.SOUTH_ASIA),
        "BD" to Anchor(90.41, 23.81, Region.SOUTH_ASIA),
        "LK" to Anchor(79.86, 6.93, Region.SOUTH_ASIA),
        "NP" to Anchor(85.32, 27.72, Region.SOUTH_ASIA),
        "AU" to Anchor(151.21, -33.87, Region.OCEANIA),
        "NZ" to Anchor(174.76, -36.85, Region.OCEANIA),
        "ZA" to Anchor(28.05, -26.20, Region.AFRICA),
        "NG" to Anchor(3.38, 6.52, Region.AFRICA),
        "KE" to Anchor(36.82, -1.29, Region.AFRICA),
        "ET" to Anchor(38.75, 9.03, Region.AFRICA),
        "GH" to Anchor(-0.19, 5.60, Region.AFRICA),
        "YE" to Anchor(45.87, 15.33, Region.MIDDLE_EAST)
    )
}
