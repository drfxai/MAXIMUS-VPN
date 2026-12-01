package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme

// Desktop ports of the Android app's building blocks (app/src/main/java/com/example/ui/home/HomeScreen.kt,
// settings/SettingsComponents.kt, components/CyberComponents.kt): same shapes, sizes, colours and animations.

/** Keeps a technical run (version, IP, "86 ms") left-to-right inside Persian text (Unicode isolate). */
fun ltr(s: String): String = "\u2066$s\u2069"

/** The app mark: the launcher artwork in a 12 dp rounded square (Android Home's top bar). */
@Composable
fun AppMark(size: Dp = 44.dp) {
    // The round emblem with its own transparency: no tile, border or box behind it.
    Box(Modifier.size(size)) {
        (Res.emblem ?: Res.logo)?.let { Image(it, contentDescription = "MAXIMUS VPN", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

/** The power button over the Earth: frosted glass with a ring in the state's colour (Android GlassPowerButton). */
@Composable
fun GlassPowerButton(accent: Color, busy: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val ring by animateColorAsState(accent, label = "powerRing")
    val pulse = rememberInfiniteTransition(label = "powerPulse")
    val glow by pulse.animateFloat(0.0f, if (busy) 1f else 0f, infiniteRepeatable(tween(1200, easing = LinearOutSlowInEasing)), label = "powerGlow")
    Box(modifier.size(84.dp), contentAlignment = Alignment.Center) {
        if (busy) Canvas(Modifier.size(84.dp)) {
            drawCircle(ring.copy(alpha = 0.5f * (1 - glow)), radius = size.minDimension / 2 * (0.78f + 0.22f * glow), style = Stroke(2.dp.toPx()))
        }
        Box(
            Modifier.size(64.dp).clip(CircleShape)
                .background(AppTheme.colors.surfaceCard.copy(alpha = 0.78f))
                .border(1.5.dp, ring.copy(alpha = 0.8f), CircleShape)
                .clickable(onClickLabel = "Connect or disconnect", onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(Filled.PowerSettingsNew, contentDescription = "Connect or disconnect", tint = ring, modifier = Modifier.size(28.dp))
        }
    }
}

/** The Smart connect button's four states (Android SmartButtonState). */
enum class SmartButtonState {
    OFF, CONNECTING, ON, MANUAL;

    val tapStops: Boolean get() = this != OFF
}

/**
 * Smart connect as a three-state toggle in the main power button's colours: lavender when off, a pulsing gold while
 * connecting, green when on (Android SmartConnectButton).
 */
@Composable
fun SmartConnectButton(state: SmartButtonState, lang: String, onClick: () -> Unit) {
    val dark = AppTheme.colors.isDark
    val target = when (state) {
        SmartButtonState.OFF -> if (dark) Color(0xFFD0BCFF) else Color(0xFF6D28D9)
        SmartButtonState.CONNECTING, SmartButtonState.MANUAL -> if (dark) Color(0xFFFFB703) else Color(0xFFD97706)
        SmartButtonState.ON -> if (dark) Color(0xFF00F59B) else Color(0xFF059669)
    }
    val content = when (state) {
        SmartButtonState.OFF -> if (dark) Color(0xFF21134A) else Color.White
        SmartButtonState.CONNECTING, SmartButtonState.MANUAL -> if (dark) Color(0xFF2A1A00) else Color.White
        SmartButtonState.ON -> if (dark) Color(0xFF00281A) else Color.White
    }
    val fill by animateColorAsState(target, label = "smartFill")
    val pulse = rememberInfiniteTransition(label = "smartPulse")
    val glow by pulse.animateFloat(0.18f, if (state == SmartButtonState.CONNECTING) 0.45f else 0.18f,
        infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "smartGlow")
    val shape = RoundedCornerShape(11.dp)
    Box(
        Modifier.fillMaxWidth()
            .then(if (state == SmartButtonState.OFF) Modifier else Modifier.border(3.dp, fill.copy(alpha = glow), shape))
            .padding(if (state == SmartButtonState.OFF) 0.dp else 3.dp)
    ) {
        Row(
            Modifier.fillMaxWidth().height(44.dp).clip(shape).background(fill).clickable(onClick = onClick),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
        ) {
            when (state) {
                SmartButtonState.CONNECTING -> CircularProgressIndicator(Modifier.size(14.dp), color = content, strokeWidth = 2.dp, trackColor = content.copy(alpha = 0.25f))
                SmartButtonState.OFF -> Icon(Filled.Bolt, contentDescription = null, tint = content, modifier = Modifier.size(15.dp))
                SmartButtonState.ON, SmartButtonState.MANUAL -> Box(Modifier.size(8.dp).clip(CircleShape).background(content))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                when (state) {
                    SmartButtonState.OFF -> AndroidStrings.UI_AUTO_CONNECT.t(lang)
                    SmartButtonState.CONNECTING -> AndroidStrings.UI_CONNECTING_2.t(lang)
                    SmartButtonState.ON -> AndroidStrings.UI_AUTO_CONNECT_ON.t(lang)
                    SmartButtonState.MANUAL -> AndroidStrings.UI_YOUR_PICK_RUNNING.t(lang)
                },
                color = content, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
            )
            if (state.tapStops) {
                Text(
                    (if (state == SmartButtonState.CONNECTING) AndroidStrings.UI_TAP_TO_STOP else AndroidStrings.UI_TAP_TO_DISCONNECT).t(lang)
                        .replace(if (lang == "fa") "لمس کنید" else "tap", if (lang == "fa") "کلیک کنید" else "click"),
                    color = content.copy(alpha = 0.78f), fontSize = 11.sp, maxLines = 1
                )
            }
        }
    }
}

/** A country code in a ring of the state's colour; while [pulse], a second ring grows and fades every 2 s (FlagRing). */
@Composable
fun FlagRing(code: String, color: Color, pulse: Boolean) {
    val c = AppTheme.colors
    val t = if (pulse) rememberInfiniteTransition(label = "flagPulse").animateFloat(0f, 1f,
        infiniteRepeatable(tween(2000, easing = LinearOutSlowInEasing)), label = "flagPulseT").value else 0f
    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(44.dp)) {
            val r = size.minDimension / 2f - 2.dp.toPx()
            if (pulse) drawCircle(color.copy(alpha = 0.45f * (1f - t)), radius = r * (0.9f + 0.25f * t), style = Stroke(1.5.dp.toPx()))
            drawCircle(color.copy(alpha = 0.6f), radius = r * 0.9f, style = Stroke(1.5.dp.toPx()))
        }
        // Windows has no flag emoji, so the ISO code stands in for the Android flag.
        Box(Modifier.size(32.dp).clip(CircleShape).background(c.surfaceCardHighlight), contentAlignment = Alignment.Center) {
            Text(code, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = c.textPrimary, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
    }
}

/** Four bars; the first [filled] in [on], the rest in [off] (Android SignalBars). */
@Composable
fun SignalBars(filled: Int, on: Color, off: Color) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(bottom = 3.dp)) {
        listOf(4, 7, 10, 13).forEachIndexed { i, h ->
            Box(Modifier.width(3.dp).height(h.dp).clip(RoundedCornerShape(1.dp)).background(if (i < filled) on else off.copy(alpha = 0.35f)))
        }
    }
}

/** Latency in a small pill: green under 120 ms, amber under 300 ms, red above (Android LatencyPill). */
@Composable
fun LatencyPill(latencyMs: Long?) {
    val c = AppTheme.colors
    val (color, label) = when {
        latencyMs == null -> c.textMuted to "— ms"
        latencyMs < 120 -> c.statusConnected to "${latencyMs}ms"
        latencyMs < 300 -> c.statusWarning to "${latencyMs}ms"
        else -> c.statusError to "${latencyMs}ms"
    }
    Row(
        Modifier.clip(RoundedCornerShape(8.dp)).background(c.surfaceElevated).border(1.dp, c.borderSubtle, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (latencyMs != null) { Box(Modifier.size(6.dp).clip(CircleShape).background(color)); Spacer(Modifier.width(5.dp)) }
        Text(ltr(label), color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace, maxLines = 1)
    }
}

/** A status chip (Android: the grey pill on the active-connection card). */
@Composable
fun StatusChip(text: String, color: Color = AppTheme.colors.textMuted, background: Color = AppTheme.colors.surfaceCardHighlight) {
    Text(text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = color, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(7.dp)).background(background).padding(horizontal = 9.dp, vertical = 3.dp))
}

/** The card the Home screen uses: surfaceCard, 16 dp corners and a hairline border. */
@Composable
fun MaximusCard(modifier: Modifier = Modifier, corner: Dp = 16.dp, borderColor: Color = AppTheme.colors.borderSubtle,
                content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(corner), color = AppTheme.colors.surfaceCard, border = BorderStroke(1.dp, borderColor)) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), content = content)
    }
}

/** Page title and subtitle (Android SettingsTopBar / picker header). */
@Composable
fun PageHeader(title: String, subtitle: String?, trailing: @Composable RowScope.() -> Unit = {}) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = c.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = c.textSecondary, fontSize = 13.sp)
        }
        trailing()
    }
}

/** Uppercase group label with a hint at the end (Android PickerGroupLabel). */
@Composable
fun PickerGroupLabel(text: String, hint: String? = null) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 16.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (LocalLang.current == "fa") text else text.uppercase(), color = c.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold,
            letterSpacing = if (LocalLang.current == "fa") 0.sp else 0.8.sp, modifier = Modifier.weight(1f), maxLines = 1)
        if (hint != null) Text(hint, color = c.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Rounded group of rows (Android PickerGroupCard / SettingsGroup: 20 dp corners). */
@Composable
fun PickerGroupCard(content: @Composable ColumnScope.() -> Unit) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(20.dp)
    Column(Modifier.fillMaxWidth().clip(shape).background(c.surfaceCard).border(1.dp, c.borderSubtle, shape), content = content)
}

@Composable
fun PickerDivider() = Box(Modifier.fillMaxWidth().height(1.dp).background(AppTheme.colors.borderSubtle))

/** A chevron that points forward in both reading directions. */
@Composable
fun ForwardChevron(tint: Color = AppTheme.colors.textMuted) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Icon(Filled.ChevronRight, null, tint = tint, modifier = Modifier.size(18.dp).graphicsLayer { scaleX = if (rtl) -1f else 1f })
}

/**
 * One connection method (Android ConfigMethodRow): tinted icon tile or protocol chip, title with an optional badge,
 * description; a selected row shows the check on a filled primary circle (Android SettingsChoiceRow).
 */
@Composable
fun ConfigMethodRow(
    title: String, detail: String, icon: ImageVector, accent: Color,
    selected: Boolean = false, onClick: (() -> Unit)?, badge: Pair<String, Boolean>? = null, chip: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val c = AppTheme.colors
    val bg by animateColorAsState(if (selected) c.primary.copy(alpha = 0.08f) else Color.Transparent, label = "rowSelected")
    Row(
        Modifier.fillMaxWidth().background(bg)
            .then(if (onClick == null) Modifier else Modifier.selectable(selected = selected, role = Role.RadioButton, onClick = onClick))
            .heightIn(min = 64.dp).padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(accent.copy(alpha = .13f)), contentAlignment = Alignment.Center) {
            if (chip != null) Text(chip, color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1)
            else Icon(icon, null, tint = accent, modifier = Modifier.size(20.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.SemiBold, color = if (onClick == null) c.textSecondary else c.textPrimary,
                    fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                badge?.let { (text, highlight) ->
                    Spacer(Modifier.width(8.dp))
                    Text(text, color = if (highlight) accent else c.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(if (highlight) accent.copy(alpha = .14f) else c.surfacePill)
                            .padding(horizontal = 8.dp, vertical = 2.dp))
                }
            }
            Text(detail, color = c.textSecondary, fontSize = 12.5.sp, lineHeight = 17.sp)
        }
        if (trailing != null) trailing()
        else if (onClick != null) SelectionMark(selected)
    }
}

/** The filled check of a selected choice (Android SettingsChoiceRow). */
@Composable
fun SelectionMark(selected: Boolean) {
    val c = AppTheme.colors
    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(22.dp).clip(CircleShape).background(c.primary), contentAlignment = Alignment.Center) {
            Icon(Filled.Check, contentDescription = "selected", tint = c.onPrimary, modifier = Modifier.size(15.dp))
        } else Box(Modifier.size(20.dp).clip(CircleShape).border(1.5.dp, c.borderMedium, CircleShape))
    }
}

/** Icon in a tinted rounded square (Android SettingsIconTile). */
@Composable
fun IconTile(icon: ImageVector, tint: Color = AppTheme.colors.primary, size: Int = 36) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(11.dp)).background(tint.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size((size * 0.55f).dp))
    }
}

/** A row with a switch; the whole row toggles (Android SettingsSwitchRow). */
@Composable
fun SwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, subtitle: String? = null, icon: ImageVector? = null) {
    val c = AppTheme.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) { IconTile(icon); Spacer(Modifier.width(16.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            if (!subtitle.isNullOrBlank()) { Spacer(Modifier.height(2.dp)); Text(subtitle, color = c.textSecondary, fontSize = 12.5.sp, lineHeight = 17.sp) }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, colors = SwitchDefaults.colors(
            checkedThumbColor = c.onPrimary, checkedTrackColor = c.primary, checkedBorderColor = c.primary,
            uncheckedThumbColor = c.textMuted, uncheckedTrackColor = c.surfaceElevated, uncheckedBorderColor = c.borderMedium))
    }
}

/** A row of text with a leading tile (Android SettingsNavRow, without navigation). */
@Composable
fun InfoRow(title: String, subtitle: String?, icon: ImageVector, tint: Color = AppTheme.colors.primary, trailing: @Composable RowScope.() -> Unit = {}) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, tint); Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            if (!subtitle.isNullOrBlank()) Text(subtitle, color = c.textSecondary, fontSize = 12.5.sp, lineHeight = 17.sp)
        }
        trailing()
    }
}

/** Hairline divider inset to the text column (Android SettingsDivider). */
@Composable
fun GroupDivider(inset: Boolean = true) {
    Box(Modifier.fillMaxWidth().padding(start = if (inset) 68.dp else 16.dp, end = 16.dp).height(1.dp).background(AppTheme.colors.borderSubtle.copy(alpha = 0.7f)))
}

/** Primary filled button in the theme's lavender. */
@Composable
fun PrimaryButton(text: String, icon: ImageVector? = null, enabled: Boolean = true, onClick: () -> Unit) {
    val c = AppTheme.colors
    Button(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(12.dp),
        colors = ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary, disabledContainerColor = c.surfaceElevated, disabledContentColor = c.textMuted)) {
        if (icon != null) { Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
    }
}

/** Outlined secondary button (Android OutlinedButton with the border colour of the cards). */
@Composable
fun SecondaryButton(text: String, icon: ImageVector? = null, enabled: Boolean = true, accent: Color = AppTheme.colors.primary, onClick: () -> Unit) {
    val c = AppTheme.colors
    OutlinedButton(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, if (enabled) c.borderMedium else c.borderSubtle),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = accent, disabledContentColor = c.textMuted)) {
        if (icon != null) { Icon(icon, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
    }
}

/** A small round icon button in a tinted circle (Android Home's top-bar buttons). */
@Composable
fun RoundIconButton(icon: ImageVector, description: String, tint: Color = AppTheme.colors.primary, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(CircleShape).background(tint.copy(alpha = if (enabled) 0.15f else 0.06f))
            .clickable(enabled = enabled, onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(icon, contentDescription = description, tint = if (enabled) tint else tint.copy(alpha = 0.4f), modifier = Modifier.size(17.dp)) }
}

/** Soft vertical wash in the accent colour behind a page (Android picker sheet background). */
fun accentWash(accent: Color): Brush = Brush.verticalGradient(listOf(accent.copy(alpha = .10f), Color.Transparent))
