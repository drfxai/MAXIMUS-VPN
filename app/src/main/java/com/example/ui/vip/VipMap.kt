package com.example.ui.vip

import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.freeconfigs.FreeNode
import java.util.Locale

/** The world's land outline and dotted landmass, parsed once per process from the bundled assets. */
internal object VipMapData {
    @Volatile private var land: Path? = null
    @Volatile private var dots: VipGeo.Dots? = null

    fun land(context: Context): Path? = land ?: synchronized(this) {
        land ?: runCatching {
            val text = context.assets.open("vip/vip_world.txt").bufferedReader().use { it.readText() }
            PathParser().parsePathString(text.replace('\n', ' ')).toPath()
        }.getOrNull().also { land = it }
    }

    fun dots(context: Context): VipGeo.Dots? = dots ?: synchronized(this) {
        dots ?: runCatching {
            VipGeo.parseDots(context.assets.open("vip/vip_dots.txt").bufferedReader().use { it.readText() })
        }.getOrNull().also { dots = it }
    }
}

/** Region names for clusters that span several countries of one region. */
@Composable
private fun regionNames(): Map<VipGeo.Region, String> = mapOf(
    VipGeo.Region.WEST to stringResource(R.string.vip_region_west),
    VipGeo.Region.NORTH to stringResource(R.string.vip_region_north),
    VipGeo.Region.EAST to stringResource(R.string.vip_region_east),
    VipGeo.Region.SOUTH to stringResource(R.string.vip_region_south),
    VipGeo.Region.MIDDLE_EAST to stringResource(R.string.vip_region_middle_east),
    VipGeo.Region.ASIA to stringResource(R.string.vip_region_asia),
    VipGeo.Region.AFRICA to stringResource(R.string.vip_region_africa),
    VipGeo.Region.NORTH_AMERICA to stringResource(R.string.vip_region_north_america),
    VipGeo.Region.SOUTH_AMERICA to stringResource(R.string.vip_region_south_america),
    VipGeo.Region.EAST_ASIA to stringResource(R.string.vip_region_east_asia),
    VipGeo.Region.SOUTH_ASIA to stringResource(R.string.vip_region_south_asia),
    VipGeo.Region.OCEANIA to stringResource(R.string.vip_region_oceania)
)

/** "38 ms" as one left-to-right unit: the number, then the unit at 82% size and 85% opacity. */
internal fun latencyText(ms: Long, persian: Boolean, color: Color): AnnotatedString = buildAnnotatedString {
    append('\u2066')
    withStyle(SpanStyle(color = color, fontWeight = FontWeight.Bold)) { append(VipFormat.num(ms, persian)) }
    append('\u2009')
    withStyle(SpanStyle(color = color.copy(alpha = color.alpha * 0.85f), fontSize = 0.82.em, fontWeight = FontWeight.SemiBold)) { append("ms") }
    append('\u2069')
}

/**
 * The world map behind the VIP title: a dotted landmass, a gold pin for every server's country (nearby ones merged into
 * a cluster with a count), the blue "you" pin, a glowing arc from you to the connected server (or the fastest one) and a
 * faint dashed arc to the next best. The frame follows the servers ([VipGeo.fitPoints]): servers in the United States
 * and Germany are both on screen. The World / Europe / America chips ([VipMapRegion]) move the frame, animated.
 *
 * Two layers: the land is drawn only when the frame changes; the pins, arcs and pulse redraw each animation frame.
 */
@Composable
internal fun VipMapCanvas(state: VipUiState, c: VipPalette, persian: Boolean, locale: Locale, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val land = remember { VipMapData.land(context) }
    val dots = remember { VipMapData.dots(context) }
    val measurer = rememberTextMeasurer(cacheSize = 24)
    val regions = regionNames()
    val youLabel = stringResource(R.string.vip_you)
    val mapDescription = stringResource(R.string.vip_map_description)
    val connected = state.connectedHere && state.connectedId != null
    val transition = rememberInfiniteTransition(label = "vip-map")
    val pulse = transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1800), RepeatMode.Restart), label = "vip-map-pulse")

    BoxWithConstraints(modifier.fillMaxSize().semantics { contentDescription = mapDescription }) {
        val density = LocalDensity.current
        val w = with(density) { maxWidth.toPx() }
        val h = with(density) { maxHeight.toPx() }
        val insets = with(density) {
            VipGeo.Insets(left = 28.dp.toPx(), top = 112.dp.toPx(), right = 28.dp.toPx(), bottom = (if (connected) 92.dp else 52.dp).toPx())
        }
        val pins = state.nodes.mapNotNull { VipGeo.position(it.country) }
        val you = VipGeo.position(state.userCountry)
        val target = remember(state.mapRegion, pins, you, w, h, insets) { mapFrame(state.mapRegion, pins, you, w, h, insets) }
        val spec = tween<Float>(700)
        val scale by animateFloatAsState(target.scale, spec, label = "vip-map-scale")
        val dx by animateFloatAsState(target.dx, spec, label = "vip-map-dx")
        val dy by animateFloatAsState(target.dy, spec, label = "vip-map-dy")

        // Layer 1: the land, redrawn only when the frame moves.
        Canvas(Modifier.fillMaxSize()) {
            val fit = VipGeo.Fit(scale, dx, dy)
            drawRect(Brush.radialGradient(listOf(c.surface2.copy(alpha = if (c.dark) 0.55f else 0.35f), Color.Transparent),
                center = Offset(size.width * 0.55f, size.height * 0.5f), radius = size.maxDimension * 0.75f))
            if (land != null) {
                withTransform({ translate(fit.dx, fit.dy); scale(fit.scale, fit.scale, pivot = Offset.Zero) }) {
                    drawPath(land, c.mapLand.copy(alpha = if (c.dark) 0.45f else 0.5f))
                }
            }
            if (dots != null) drawDots(dots, fit, c.mapDot)
            // Soft edge fade so the map melts into the page.
            drawRect(Brush.radialGradient(listOf(Color.Transparent, Color.Transparent, c.bg.copy(alpha = 0.85f)),
                center = Offset(size.width / 2, size.height * 0.55f), radius = size.maxDimension * 0.72f))
        }

        // Layer 2: arcs, pins, labels and the pulse.
        Canvas(Modifier.fillMaxSize()) {
            val fit = VipGeo.Fit(scale, dx, dy)
            val t = pulse.value
            val margin = 6.dp.toPx()
            fun inside(p: Pair<Float, Float>) = p.first in margin..(size.width - margin) && p.second in margin..(size.height - margin)

            val placed = state.nodes.mapNotNull { n -> VipGeo.position(n.country)?.let { n to fit.toScreen(it) } }.filter { inside(it.second) }
            val clusters = VipGeo.cluster(placed, radius = 26.dp.toPx())
            val youAt = you?.let { fit.toScreen(it) }?.takeIf { inside(it) }
            val selectedId = if (connected) state.connectedId else state.best?.profile?.id
            val selected = clusters.firstOrNull { cl -> cl.items.any { it.profile.id == selectedId } }
            val bestMs: (VipGeo.Cluster<FreeNode>) -> Long = { cl -> cl.items.filter { it.online }.mapNotNull { it.latencyMs }.minOrNull() ?: Long.MAX_VALUE }
            val ranked = clusters.filter { bestMs(it) != Long.MAX_VALUE }.sortedBy(bestMs)
            val runnerUp = ranked.firstOrNull { it != selected }

            if (youAt != null) {
                val from = Offset(youAt.first, youAt.second)
                if (runnerUp != null && !connected) drawFlightArc(c, from, Offset(runnerUp.x, runnerUp.y), t, dashed = true)
                if (selected != null) drawFlightArc(c, from, Offset(selected.x, selected.y), t, dashed = false, live = connected)
            }

            val top = insets.top - 16.dp.toPx()
            val bottom = size.height - insets.bottom + 24.dp.toPx()
            val taken = mutableListOf<Rect>()
            fun markerR(cl: VipGeo.Cluster<FreeNode>) = (if (cl.size > 1) 16.dp else 9.dp).toPx()
            clusters.forEach { cl ->
                val r = markerR(cl)
                taken += Rect(cl.x - r, cl.y - r, cl.x + r, cl.y + r)
                drawPin(c, cl, selected = cl == selected, live = connected && cl == selected, dim = connected && cl != selected, pulse = t, persian = persian, measurer = measurer)
            }
            val youR = 12.dp.toPx()
            val youRect = youAt?.let { Rect(it.first - youR, it.second - youR, it.first + youR, it.second + youR) }
            if (youRect != null) taken += youRect

            // Labels: the selected pin first, then the fastest others; with nothing measured, the names alone.
            val labelled = (listOfNotNull(selected) + (if (ranked.isNotEmpty()) ranked else clusters)).distinct()
                .filter { !connected || it == selected }.take(3)
            labelled.forEach { cl ->
                val isSelected = cl == selected
                val label = clusterName(cl.items, regions, locale, persian)
                val ms = bestMs(cl).takeIf { it != Long.MAX_VALUE }
                val text = buildAnnotatedString {
                    withStyle(SpanStyle(color = if (isSelected) c.goldShine else c.text1)) { append(label) }
                    if (ms != null) {
                        append("  ")
                        append(latencyText(ms, persian, if (VipFormat.tier(ms) == VipFormat.Tier.SLOW) c.warning else c.success))
                    }
                }
                drawPill(c, measurer, text, c.text1, cl.x, cl.y, markerR(cl) + 6.dp.toPx(), top = top, bottom = bottom, taken = taken,
                    border = when { isSelected && connected -> c.success.copy(alpha = 0.6f); isSelected -> c.gold.copy(alpha = 0.85f); else -> c.gold.copy(alpha = 0.35f) },
                    fill = if (isSelected) Color(0xF2141008) else c.surface1.copy(alpha = 0.94f))
            }

            if (youAt != null) drawYou(c, Offset(youAt.first, youAt.second), youLabel, youRect, taken, top, measurer, t)
        }
    }
}

/** Where the map looks for a region chip, in pixels for a [w] x [h] canvas. */
internal fun mapFrame(
    region: VipMapRegion, pins: List<VipGeo.MapPoint>, you: VipGeo.MapPoint?, w: Float, h: Float, insets: VipGeo.Insets
): VipGeo.Fit = when (region) {
    VipMapRegion.EUROPE -> VipGeo.fitPoints(VipGeo.corners(VipGeo.EUROPE), w, h, insets)
    VipMapRegion.AMERICA -> VipGeo.fitPoints(VipGeo.corners(VipGeo.AMERICAS), w, h, insets)
    VipMapRegion.WORLD -> {
        val points = pins + listOfNotNull(you)
        if (pins.isEmpty()) VipGeo.fitPoints(VipGeo.corners(VipGeo.WORLD_DEFAULT), w, h, insets)
        else VipGeo.fitPoints(points, w, h, insets, minSpan = VipGeo.WORLD_MIN_SPAN)
    }
}

/** The dotted landmass: dots no closer than about 2.6 dp (far-out frames thin the grid), only those on screen. */
private fun DrawScope.drawDots(dots: VipGeo.Dots, fit: VipGeo.Fit, color: Color) {
    val stepPx = dots.step * fit.scale
    val k = kotlin.math.ceil(2.6.dp.toPx() / stepPx).toInt().coerceAtLeast(1)
    val radius = (stepPx * k * 0.24f).coerceIn(0.45.dp.toPx(), 1.1.dp.toPx())
    val minX = fit.toMapX(-radius)
    val maxX = fit.toMapX(size.width + radius)
    val minY = fit.toMapY(-radius)
    val maxY = fit.toMapY(size.height + radius)
    val points = ArrayList<Offset>(4096)
    for (i in 0 until dots.size) {
        if (dots.col[i] % k != 0 || dots.row[i] % k != 0) continue
        val x = dots.xy[2 * i]
        val y = dots.xy[2 * i + 1]
        if (x < minX || x > maxX || y < minY || y > maxY) continue
        points += Offset(x * fit.scale + fit.dx, y * fit.scale + fit.dy)
    }
    drawPoints(points, PointMode.Points, color, strokeWidth = radius * 2, cap = StrokeCap.Round)
}
/** The pill's name: one country, the shared region, or the fastest country and how many more. */
internal fun clusterName(items: List<FreeNode>, regions: Map<VipGeo.Region, String>, locale: Locale, persian: Boolean): String {
    val countries = items.mapNotNull { it.country?.uppercase(Locale.ROOT) }.distinct()
    if (countries.size <= 1) return VipFormat.countryName(countries.firstOrNull(), locale) ?: countries.firstOrNull().orEmpty()
    val region = countries.map { VipGeo.region(it) }.distinct().singleOrNull()
    if (region != null) return regions[region].orEmpty()
    val fastest = items.filter { it.online }.minByOrNull { it.latencyMs ?: Long.MAX_VALUE } ?: items.first()
    return (VipFormat.countryName(fastest.country, locale) ?: fastest.country.orEmpty()) + " +" + VipFormat.num(countries.size - 1, persian)
}

private fun DrawScope.drawPin(
    c: VipPalette, cl: VipGeo.Cluster<FreeNode>, selected: Boolean, live: Boolean, dim: Boolean, pulse: Float,
    persian: Boolean, measurer: TextMeasurer
) {
    val o = Offset(cl.x, cl.y)
    val base = if (live) c.success else c.gold
    val alpha = if (dim) 0.4f else 1f
    // A soft glow under every pin; the selected one also sends out a pulse ring.
    drawCircle(Brush.radialGradient(listOf(base.copy(alpha = 0.45f * alpha), base.copy(alpha = 0f)), center = o, radius = 18.dp.toPx()),
        radius = 18.dp.toPx(), center = o)
    if (selected) {
        drawCircle(base.copy(alpha = 0.55f * (1f - pulse)), radius = (8 + 16 * pulse).dp.toPx(), center = o, style = Stroke(1.5.dp.toPx()))
    }
    if (cl.size > 1) {
        drawCircle(base.copy(alpha = alpha), radius = 12.dp.toPx(), center = o)
        drawCircle(c.goldShine.copy(alpha = 0.8f * alpha), radius = 12.dp.toPx(), center = o, style = Stroke(1.dp.toPx()))
        val t = measurer.measure(AnnotatedString(VipFormat.num(cl.size, persian)),
            TextStyle(color = c.onGold.copy(alpha = alpha), fontSize = 11.sp, fontWeight = FontWeight.ExtraBold))
        drawText(t, topLeft = Offset(o.x - t.size.width / 2f, o.y - t.size.height / 2f))
    } else {
        drawCircle(base.copy(alpha = 0.28f * alpha), radius = 8.dp.toPx(), center = o, style = Stroke(1.5.dp.toPx()))
        drawCircle(base.copy(alpha = alpha), radius = 4.5.dp.toPx(), center = o)
        drawCircle(c.goldShine.copy(alpha = 0.9f * alpha), radius = 1.6.dp.toPx(), center = o)
    }
}

/** The blue "you" pin and its label, on whichever side has room. */
private fun DrawScope.drawYou(
    c: VipPalette, o: Offset, label: String, own: Rect?, taken: List<Rect>, top: Float, measurer: TextMeasurer, pulse: Float
) {
    drawCircle(Brush.radialGradient(listOf(c.info.copy(alpha = 0.45f), c.info.copy(alpha = 0f)), center = o, radius = 16.dp.toPx()),
        radius = 16.dp.toPx(), center = o)
    drawCircle(c.info.copy(alpha = 0.35f * (1f - pulse)), radius = (7 + 9 * pulse).dp.toPx(), center = o, style = Stroke(1.dp.toPx()))
    drawCircle(c.info, radius = 5.dp.toPx(), center = o)
    drawCircle(Color.White.copy(alpha = 0.9f), radius = 5.dp.toPx(), center = o, style = Stroke(1.5.dp.toPx()))
    val layout = measurer.measure(AnnotatedString(label), TextStyle(color = c.info, fontSize = 12.sp, fontWeight = FontWeight.Bold))
    val w = layout.size.width + 16.dp.toPx()
    val h = 24.dp.toPx()
    val above = Rect(Offset((o.x - w / 2).coerceIn(4.dp.toPx(), size.width - w - 4.dp.toPx()), o.y - 14.dp.toPx() - h), Size(w, h))
    val side = if (o.x - 16.dp.toPx() - w > 0f) Rect(Offset(o.x - 16.dp.toPx() - w, o.y - h / 2), Size(w, h))
        else Rect(Offset(o.x + 16.dp.toPx(), o.y - h / 2), Size(w, h))
    val rect = listOf(above, side).firstOrNull { r -> r.top > top && taken.none { it != own && it.overlaps(r) } } ?: return
    drawRoundRect(c.surface1.copy(alpha = 0.94f), rect.topLeft, rect.size, CornerRadius(h / 2))
    drawRoundRect(c.info.copy(alpha = 0.6f), rect.topLeft, rect.size, CornerRadius(h / 2), style = Stroke(1.dp.toPx()))
    drawText(layout, topLeft = Offset(rect.left + 8.dp.toPx(), rect.top + (h - layout.size.height) / 2))
}

/**
 * A 24-dp label pill for the marker at ([mx], [my]): below it when that space is free, otherwise above, then to either
 * side, otherwise none. [gap] is the marker radius plus the spacing.
 */
private fun DrawScope.drawPill(
    c: VipPalette, measurer: TextMeasurer, text: AnnotatedString, color: Color, mx: Float, my: Float, gap: Float,
    top: Float, bottom: Float, taken: MutableList<Rect>, border: Color, fill: Color = c.surface1.copy(alpha = 0.94f)
) {
    val layout = measurer.measure(text, TextStyle(color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold), maxLines = 1)
    val w = layout.size.width + 16.dp.toPx()
    val h = 24.dp.toPx()
    val edge = 4.dp.toPx()
    val x = (mx - w / 2).coerceIn(edge, (size.width - w - edge).coerceAtLeast(edge))
    val rect = listOf(
        Rect(Offset(x, my + gap), Size(w, h)),
        Rect(Offset(x, my - gap - h), Size(w, h)),
        Rect(Offset(mx - gap - w, my - h / 2), Size(w, h)),
        Rect(Offset(mx + gap, my - h / 2), Size(w, h))
    ).firstOrNull { r -> r.top >= top && r.bottom <= bottom && r.left >= 0f && r.right <= size.width && taken.none { it.overlaps(r) } } ?: return
    taken += rect
    drawRoundRect(fill, rect.topLeft, rect.size, CornerRadius(h / 2))
    drawRoundRect(border, rect.topLeft, rect.size, CornerRadius(h / 2), style = Stroke(1.dp.toPx()))
    drawText(layout, topLeft = Offset(rect.left + 8.dp.toPx(), rect.top + (h - layout.size.height) / 2))
}

/**
 * A flight-path arc from you to a server: blue to gold (green while connected) with a soft glow and a bright comet
 * running along it; [dashed] draws the faint arc to the runner-up instead.
 */
private fun DrawScope.drawFlightArc(c: VipPalette, from: Offset, to: Offset, t: Float, dashed: Boolean, live: Boolean = false) {
    val mid = Offset((from.x + to.x) / 2, (from.y + to.y) / 2)
    val dx = to.x - from.x
    val dy = to.y - from.y
    val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
    // The normal that points up the screen, so the arc bows north like a flight path.
    var nx = -dy / len
    var ny = dx / len
    if (ny > 0) { nx = -nx; ny = -ny }
    val bow = (len * 0.28f).coerceAtMost(140.dp.toPx())
    val control = Offset(mid.x + nx * bow, mid.y + ny * bow)
    val path = Path().apply { moveTo(from.x, from.y); quadraticTo(control.x, control.y, to.x, to.y) }
    val end = if (live) c.success else c.gold
    if (dashed) {
        drawPath(path, end.copy(alpha = 0.35f), style = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 5.dp.toPx()), phase = -t * 9.dp.toPx())))
        return
    }
    drawPath(path, end.copy(alpha = 0.16f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
    drawPath(path, Brush.linearGradient(listOf(c.info, end), start = from, end = to), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
    fun at(u: Float) = Offset(
        (1 - u) * (1 - u) * from.x + 2 * (1 - u) * u * control.x + u * u * to.x,
        (1 - u) * (1 - u) * from.y + 2 * (1 - u) * u * control.y + u * u * to.y
    )
    val comet = at(t)
    drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 0.9f), end.copy(alpha = 0f)), center = comet, radius = 7.dp.toPx()),
        radius = 7.dp.toPx(), center = comet)
    drawCircle(Color.White, radius = 2.dp.toPx(), center = comet)
}
