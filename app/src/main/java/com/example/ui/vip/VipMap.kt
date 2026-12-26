package com.example.ui.vip

import android.content.Context
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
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

/** The world's land outline, parsed once per process from the bundled asset (about 60 KB of path data). */
internal object VipMapData {
    @Volatile private var land: Path? = null

    fun land(context: Context): Path? = land ?: synchronized(this) {
        land ?: runCatching {
            val text = context.assets.open("vip/vip_world.txt").bufferedReader().use { it.readText() }
            PathParser().parsePathString(text.replace('\n', ' ')).toPath()
        }.getOrNull().also { land = it }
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
 * The dark world map with a marker for every server's country (nearby ones merged into a cluster with a count), the
 * "you" dot, and, while connected, the route from you to the server. The frame fits the server pins and the "you" dot
 * ([VipGeo.fitPoints]), so servers in the United States and Germany are both on screen; with nothing to place it
 * shows Europe to the Gulf.
 */
@Composable
internal fun VipMapCanvas(state: VipUiState, c: VipPalette, persian: Boolean, locale: Locale, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val land = remember { VipMapData.land(context) }
    val measurer = rememberTextMeasurer(cacheSize = 16)
    val regions = regionNames()
    val youLabel = stringResource(R.string.vip_you)
    val mapDescription = stringResource(R.string.vip_map_description)
    val connected = state.connectedHere && state.connectedId != null
    val pulse by if (connected) {
        rememberInfiniteTransition(label = "vip-route")
            .animateFloat(0f, 1f, infiniteRepeatable(tween(1600), RepeatMode.Restart), label = "vip-route-pulse")
    } else remember { androidx.compose.runtime.mutableFloatStateOf(0f) }

    Canvas(modifier.fillMaxSize().semantics { contentDescription = mapDescription }) {
        // Frame every server pin plus the "you" dot, clear of the title on top and the fade (or banner) at the bottom.
        val pins = state.nodes.mapNotNull { VipGeo.position(it.country) } + listOfNotNull(VipGeo.position(state.userCountry))
        val insets = VipGeo.Insets(
            left = 44.dp.toPx(), top = 104.dp.toPx(), right = 44.dp.toPx(), bottom = (if (connected) 84.dp else 40.dp).toPx()
        )
        val fit = VipGeo.fitPoints(pins, size.width, size.height, insets)
        if (land != null) {
            withTransform({
                translate(fit.dx, fit.dy)
                scale(fit.scale, fit.scale, pivot = Offset.Zero)
            }) {
                drawPath(land, c.mapLand)
                drawPath(land, c.mapStroke, style = Stroke(width = 0.7.dp.toPx() / fit.scale))
            }
        }

        val margin = 6.dp.toPx()
        fun inside(p: Pair<Float, Float>) = p.first in margin..(size.width - margin) && p.second in margin..(size.height - margin)

        val placed = state.nodes.mapNotNull { n -> VipGeo.position(n.country)?.let { n to fit.toScreen(it) } }.filter { inside(it.second) }
        val clusters = VipGeo.cluster(placed, radius = 30.dp.toPx())
        val you = VipGeo.position(state.userCountry)?.let { fit.toScreen(it) }?.takeIf { inside(it) }
        val target = clusters.firstOrNull { cl -> cl.items.any { it.profile.id == state.connectedId } }

        if (connected && you != null && target != null) drawRoute(c, Offset(you.first, you.second), Offset(target.x, target.y), pulse)

        // Keep labels off the status bar, the back button and title (start side), and, when connected, the banner.
        val titleWidth = 210.dp.toPx()
        val titleRect = if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl)
            Rect(size.width - titleWidth, 0f, size.width, 100.dp.toPx()) else Rect(0f, 0f, titleWidth, 100.dp.toPx())
        val taken = mutableListOf(titleRect)
        val top = 36.dp.toPx()
        val bottom = size.height - if (connected) 76.dp.toPx() else 12.dp.toPx()

        fun markerR(cl: VipGeo.Cluster<FreeNode>) = (if (cl.size > 1) 20.dp else 10.dp).toPx()
        // Markers first, so no label covers one.
        clusters.forEach { cl ->
            val r = markerR(cl)
            taken += Rect(cl.x - r, cl.y - r, cl.x + r, cl.y + r)
            drawMarker(c, cl, cl == target && connected, connected && cl != target, persian, measurer)
        }
        val youR = 12.dp.toPx()
        val youRect = you?.let { Rect(it.first - youR, it.second - youR, it.first + youR, it.second + youR) }
        if (youRect != null) taken += youRect
        clusters.forEach { cl ->
            val isTarget = cl == target
            if (connected && !isTarget) return@forEach
            // Only servers with a measured ping get a label; the cards list the rest.
            val best = cl.items.filter { it.online }.mapNotNull { it.latencyMs }.minOrNull() ?: return@forEach
            val label = clusterName(cl.items, regions, locale, persian)
            val text = buildAnnotatedString {
                append(label)
                append("  ")
                append(latencyText(best, persian, if (VipFormat.tier(best) == VipFormat.Tier.SLOW) c.warning else c.success))
            }
            drawPill(c, measurer, text, c.text1, cl.x, cl.y, (if (cl.size > 1) 14.dp else 6.dp).toPx() + 6.dp.toPx(),
                top = top, bottom = bottom, taken = taken, border = if (isTarget && connected) c.success.copy(alpha = 0.45f) else c.surface3)
        }

        if (you != null) {
            val o = Offset(you.first, you.second)
            drawCircle(c.info.copy(alpha = 0.22f), radius = 12.dp.toPx(), center = o)
            drawCircle(c.info, radius = 6.dp.toPx(), center = o)
            drawCircle(Color.White.copy(alpha = 0.9f), radius = 6.dp.toPx(), center = o, style = Stroke(1.5.dp.toPx()))
            val layout = measurer.measure(AnnotatedString(youLabel), TextStyle(color = c.info, fontSize = 12.sp, fontWeight = FontWeight.Bold))
            val w = layout.size.width + 16.dp.toPx()
            val h = 24.dp.toPx()
            // To the side of the dot that has room.
            val left = if (o.x - 16.dp.toPx() - w > 0f) o.x - 16.dp.toPx() - w else o.x + 16.dp.toPx()
            val rect = Rect(Offset(left, o.y - h / 2), Size(w, h))
            if (taken.none { it != youRect && it.overlaps(rect) } && rect.top > top) {
                drawRoundRect(c.surface1.copy(alpha = 0.94f), rect.topLeft, rect.size, CornerRadius(h / 2))
                drawRoundRect(c.surface3, rect.topLeft, rect.size, CornerRadius(h / 2), style = Stroke(1.dp.toPx()))
                drawText(layout, topLeft = Offset(rect.left + 8.dp.toPx(), rect.top + (h - layout.size.height) / 2))
            }
        }
    }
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

private fun DrawScope.drawMarker(
    c: VipPalette, cl: VipGeo.Cluster<FreeNode>, connected: Boolean, dim: Boolean, persian: Boolean, measurer: TextMeasurer
) {
    val o = Offset(cl.x, cl.y)
    val base = if (connected) c.success else c.gold
    val alpha = if (dim) 0.35f else 1f
    if (cl.size > 1) {
        drawCircle(base.copy(alpha = 0.22f * alpha), radius = 20.dp.toPx(), center = o)
        drawCircle(base.copy(alpha = alpha), radius = 14.dp.toPx(), center = o)
        val t = measurer.measure(AnnotatedString(VipFormat.num(cl.size, persian)),
            TextStyle(color = c.onGold.copy(alpha = alpha), fontSize = 12.sp, fontWeight = FontWeight.ExtraBold))
        drawText(t, topLeft = Offset(o.x - t.size.width / 2f, o.y - t.size.height / 2f))
    } else {
        drawCircle(base.copy(alpha = 0.25f * alpha), radius = 10.dp.toPx(), center = o)
        drawCircle(base.copy(alpha = alpha), radius = 6.dp.toPx(), center = o)
    }
}

/**
 * A 24-dp label pill for the marker at ([mx], [my]): below it when that space is free, otherwise above, then to either
 * side, otherwise none. [gap] is the marker radius plus the spacing.
 */
private fun DrawScope.drawPill(
    c: VipPalette, measurer: TextMeasurer, text: AnnotatedString, color: Color, mx: Float, my: Float, gap: Float,
    top: Float, bottom: Float, taken: MutableList<Rect>, border: Color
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
    drawRoundRect(c.surface1.copy(alpha = 0.94f), rect.topLeft, rect.size, CornerRadius(h / 2))
    drawRoundRect(border, rect.topLeft, rect.size, CornerRadius(h / 2), style = Stroke(1.dp.toPx()))
    drawText(layout, topLeft = Offset(rect.left + 8.dp.toPx(), rect.top + (h - layout.size.height) / 2))
}

/** A curved route from you (blue) to the server (green) with a soft glow and a dot pulsing at its middle. */
private fun DrawScope.drawRoute(c: VipPalette, from: Offset, to: Offset, pulse: Float) {
    val mid = Offset((from.x + to.x) / 2, (from.y + to.y) / 2)
    val dx = to.x - from.x
    val dy = to.y - from.y
    val len = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(1f)
    // The normal that points up the screen, so the arc bows north like a flight path.
    var nx = -dy / len
    var ny = dx / len
    if (ny > 0) { nx = -nx; ny = -ny }
    val control = Offset(mid.x + nx * len * 0.3f, mid.y + ny * len * 0.3f)
    val path = Path().apply { moveTo(from.x, from.y); quadraticTo(control.x, control.y, to.x, to.y) }
    drawPath(path, c.success.copy(alpha = 0.18f), style = Stroke(8.dp.toPx(), cap = StrokeCap.Round))
    drawPath(path, Brush.linearGradient(listOf(c.info, c.success), start = from, end = to), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
    val dot = Offset(0.25f * from.x + 0.5f * control.x + 0.25f * to.x, 0.25f * from.y + 0.5f * control.y + 0.25f * to.y)
    drawCircle(c.success.copy(alpha = 0.3f * (1f - pulse)), radius = (4 + 8 * pulse).dp.toPx(), center = dot)
    drawCircle(c.success, radius = 4.dp.toPx(), center = dot)
}
