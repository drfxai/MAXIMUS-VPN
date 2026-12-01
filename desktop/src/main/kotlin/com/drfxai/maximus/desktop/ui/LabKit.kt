package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.AppTheme

/*
 * The Android LAB component set (app/.../ui/lab/LabKit.kt and protocols/ProtocolsTheme.kt), which the Android Smart
 * Connect sheet is drawn with: flat panels with hairline borders, compact rows, thin meters and small badges. Same
 * palettes (dark and light), sizes and shapes; the bundled Maximus UI font in place of the Android Inter subset.
 */

data class LabColors(
    val dark: Boolean,
    val bg: Color, val glow: Color, val card: Color, val cardAlt: Color, val stroke: Color, val divider: Color,
    val text: Color, val text2: Color, val text3: Color,
    val accent: Color, val accent2: Color, val onAccent: Color, val accentSoft: Color,
    val good: Color, val okay: Color, val bad: Color, val info: Color,
)

val DarkLabColors = LabColors(
    true, Color(0xFF0A0B10), Color(0xFF3B2A7A), Color(0xFF13141B), Color(0xFF1A1B24), Color(0x14FFFFFF), Color(0x0FFFFFFF),
    Color(0xFFF5F6FA), Color(0xFFA3A6B6), Color(0xFF6B6E80),
    Color(0xFFA78BFA), Color(0xFF6366F1), Color(0xFFFFFFFF), Color(0x26A78BFA),
    Color(0xFF34D399), Color(0xFFFBBF24), Color(0xFFF87171), Color(0xFF60A5FA),
)

val LightLabColors = LabColors(
    false, Color(0xFFF5F6FA), Color(0xFFDCD3FF), Color(0xFFFFFFFF), Color(0xFFF1F2F7), Color(0x140F172A), Color(0x0F0F172A),
    Color(0xFF0F1222), Color(0xFF545A70), Color(0xFF8C91A6),
    Color(0xFF7C3AED), Color(0xFF4F46E5), Color(0xFFFFFFFF), Color(0x1A7C3AED),
    Color(0xFF059669), Color(0xFFD97706), Color(0xFFDC2626), Color(0xFF2563EB),
)

val labColors: LabColors
    @Composable @ReadOnlyComposable get() = if (AppTheme.colors.isDark) DarkLabColors else LightLabColors

internal val Gutter = 16.dp

@Composable
internal fun LabText(text: String, color: Color, size: TextUnit, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier,
                     letterSpacing: TextUnit = 0.sp, maxLines: Int = 2, lineHeight: TextUnit = TextUnit.Unspecified) =
    Text(text, modifier = modifier, color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
        style = TextStyle(fontFamily = MaximusFont, fontSize = size, fontWeight = weight, letterSpacing = letterSpacing, lineHeight = lineHeight))

/** A flat panel: one surface, a hairline border, 14 dp corners. */
@Composable
internal fun Panel(c: LabColors, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.padding(horizontal = Gutter).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.card)
        .border(1.dp, c.stroke, RoundedCornerShape(14.dp)), content = content)
}

@Composable
internal fun Hairline(c: LabColors, start: Dp = 0.dp) = Box(Modifier.padding(start = start).fillMaxWidth().height(1.dp).background(c.divider))

/** Small uppercase label above a group (sentence case in Persian, which has no capitals). */
@Composable
internal fun GroupLabel(c: LabColors, text: String) {
    val fa = LocalLang.current == "fa"
    Row(Modifier.fillMaxWidth().padding(start = Gutter + 4.dp, end = Gutter + 4.dp, top = 22.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        LabText(if (fa) text else text.uppercase(), c.text3, 11.sp, FontWeight.SemiBold, Modifier.weight(1f), letterSpacing = if (fa) 0.sp else 0.8.sp, maxLines = 1)
    }
}

/** A small rectangular status badge. */
@Composable
internal fun Badge(text: String, color: Color) {
    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(5.dp))
        LabText(text, color, 11.sp, FontWeight.SemiBold, maxLines = 1)
    }
}

/** A thin horizontal meter, 0..1. */
@Composable
internal fun Meter(c: LabColors, value: Float?, color: Color, modifier: Modifier = Modifier) {
    Box(modifier.height(4.dp).clip(RoundedCornerShape(2.dp)).background(c.cardAlt)) {
        if (value != null && value > 0f) Box(Modifier.fillMaxHeight().fillMaxWidth(value.coerceIn(0f, 1f)).clip(RoundedCornerShape(2.dp)).background(color))
    }
}

/** A label/value line inside a panel. */
@Composable
internal fun KeyValue(c: LabColors, key: String, value: String, valueColor: Color? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        LabText(key, c.text2, 13.5.sp, modifier = Modifier.weight(1f), maxLines = 1)
        Spacer(Modifier.width(12.dp))
        LabText(value, valueColor ?: c.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
    }
}

/** Outlined neutral button, compact. */
@Composable
internal fun LabSecondaryButton(c: LabColors, text: String, icon: ImageVector?, modifier: Modifier = Modifier, color: Color? = null, onClick: () -> Unit) {
    val tint = color ?: c.text
    Row(modifier.height(40.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, if (color != null) color.copy(alpha = 0.35f) else c.stroke, RoundedCornerShape(10.dp))
        .clickable(onClick = onClick).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        icon?.let { Icon(it, null, tint = tint, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)) }
        LabText(text, tint, 13.sp, FontWeight.SemiBold, maxLines = 1)
    }
}

/** Screen title bar: title, subtitle, optional trailing action. */
@Composable
internal fun TitleBar(c: LabColors, title: String, subtitle: String?, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = Gutter + 4.dp, end = Gutter, top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            LabText(title, c.text, 21.sp, FontWeight.Bold, letterSpacing = if (LocalLang.current == "fa") 0.sp else (-0.3).sp, maxLines = 1)
            subtitle?.let { LabText(it, c.text2, 12.5.sp, maxLines = 1) }
        }
        trailing?.invoke()
    }
}

/** A quiet note under a group. */
@Composable
internal fun Footnote(c: LabColors, text: String) =
    LabText(text, c.text3, 11.5.sp, modifier = Modifier.padding(horizontal = Gutter + 4.dp, vertical = 10.dp), maxLines = 5, lineHeight = 16.sp)
