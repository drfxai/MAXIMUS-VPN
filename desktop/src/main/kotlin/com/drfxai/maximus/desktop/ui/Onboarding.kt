package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.desktop.ui.icons.Rounded
import com.example.ui.theme.AppTheme

/** The two languages of the Windows app, as the Android AppLanguage cards (native name and a short badge for the flag). */
enum class DesktopLanguage(val tag: String, val nativeName: String, val badge: String) {
    PERSIAN("fa", "فارسی", "FA"),
    ENGLISH("en", "English", "EN"),
}

/**
 * First launch (the Android LanguagePickerScreen): shown once, before anything else, until a language is chosen. The
 * texts and the layout direction follow the highlighted card, so a Persian speaker reads Persian, right to left,
 * before pressing Continue. The same gradient wash, glowing emblem, card scale and border animations as Android.
 */
@Composable
fun LanguagePickerScreen(initial: String, onContinue: (String) -> Unit) {
    val colors = AppTheme.colors
    var selected by remember { mutableStateOf(DesktopLanguage.entries.firstOrNull { it.tag == initial } ?: DesktopLanguage.PERSIAN) }
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val appear by animateFloatAsState(if (shown) 1f else 0f, tween(650, easing = FastOutSlowInEasing), label = "appear")
    val glow = rememberInfiniteTransition(label = "glow")
    val pulse by glow.animateFloat(0.35f, 0.75f, infiniteRepeatable(tween(2200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")
    val lang = selected.tag

    CompositionLocalProvider(LocalLayoutDirection provides if (lang == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr, LocalLang provides lang) {
        Box(
            Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(
                colors.primary.copy(alpha = if (colors.isDark) 0.20f else 0.14f), colors.background, colors.background,
                colors.metricDownload.copy(alpha = if (colors.isDark) 0.10f else 0.08f))))
        ) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp).alpha(appear),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(Modifier.height(24.dp))
                Box(contentAlignment = Alignment.Center) {
                    Box(Modifier.size(132.dp).clip(CircleShape).background(Brush.radialGradient(listOf(colors.primary.copy(alpha = pulse * 0.55f), Color.Transparent))))
                    (Res.androidEmblem ?: Res.logo)?.let {
                        Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(92.dp).clip(CircleShape)
                            .border(1.5.dp, Brush.linearGradient(listOf(colors.primary, colors.metricDownload)), CircleShape))
                    }
                }
                Spacer(Modifier.height(18.dp))
                Text(S.APP_NAME.t(lang), color = colors.textPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = if (lang == "fa") 0.sp else 3.sp)
                Spacer(Modifier.height(10.dp))
                AnimatedContent(selected, transitionSpec = { fadeIn(tween(260)) togetherWith fadeOut(tween(180)) }, label = "texts") { shownLanguage ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(S.LANG_WELCOME.t(shownLanguage.tag), color = colors.textSecondary, fontSize = 15.sp, textAlign = TextAlign.Center, lineHeight = 21.sp)
                        Spacer(Modifier.height(28.dp))
                        Text(AndroidStrings.LANG_PICKER_TITLE.t(shownLanguage.tag), color = colors.textPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    }
                }
                Spacer(Modifier.height(18.dp))
                Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DesktopLanguage.entries.forEach { language ->
                        LanguageCard(language, AndroidStrings.LANG_PICKER_CARD_CAPTION.t(language.tag), language == selected) { selected = language }
                    }
                }
                Spacer(Modifier.height(28.dp))
                Box(
                    Modifier.widthIn(max = 460.dp).fillMaxWidth().height(56.dp).clip(RoundedCornerShape(16.dp))
                        .background(Brush.horizontalGradient(listOf(colors.primary, colors.primaryDark)))
                        .clickable(role = Role.Button) { onContinue(selected.tag) },
                    contentAlignment = Alignment.Center
                ) { Text(AndroidStrings.LANG_PICKER_CONTINUE.t(lang), color = colors.onPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
                Spacer(Modifier.height(14.dp))
                Text(S.LANG_HINT.t(lang), color = colors.textMuted, fontSize = 12.5.sp, textAlign = TextAlign.Center, lineHeight = 17.sp)
            }
        }
    }
}

@Composable
private fun LanguageCard(language: DesktopLanguage, caption: String, selected: Boolean, onSelect: () -> Unit) {
    val colors = AppTheme.colors
    val scale by animateFloatAsState(if (selected) 1f else 0.97f, tween(220), label = "scale")
    val container by animateColorAsState(if (selected) colors.surfaceCardHighlight else colors.surfaceCard, tween(220), label = "container")
    val border = if (selected) BorderStroke(1.5.dp, Brush.linearGradient(listOf(colors.primary, colors.metricDownload))) else BorderStroke(1.dp, colors.borderSubtle)
    Surface(
        shape = RoundedCornerShape(20.dp), color = container, border = border,
        modifier = Modifier.fillMaxWidth().scale(scale).clip(RoundedCornerShape(20.dp)).selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
    ) {
        // Each card reads in its own language's direction.
        CompositionLocalProvider(LocalLayoutDirection provides if (language.tag == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr) {
            Row(Modifier.heightIn(min = 84.dp).padding(horizontal = 18.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(48.dp).clip(CircleShape).background(
                        if (selected) Brush.linearGradient(listOf(colors.primary, colors.metricDownload)) else Brush.linearGradient(listOf(colors.surfaceElevated, colors.surfacePill))),
                    contentAlignment = Alignment.Center
                ) { Text(language.badge, color = if (selected) colors.onPrimary else colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(language.nativeName, color = colors.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Filled.Language, null, tint = colors.textMuted, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(caption, color = colors.textSecondary, fontSize = 13.sp)
                    }
                }
                Box(
                    Modifier.size(26.dp).clip(CircleShape).background(if (selected) colors.primary else Color.Transparent)
                        .border(1.5.dp, if (selected) colors.primary else colors.borderMedium, CircleShape),
                    contentAlignment = Alignment.Center
                ) { if (selected) Icon(Filled.Check, null, tint = colors.onPrimary, modifier = Modifier.size(16.dp)) }
            }
        }
    }
}

/**
 * The landing tour (the Android LandingTourDialog): the architecture and security model in a card with the logo header,
 * mission banner, technology pillars and the comparison box, ending in "choose a method and connect". Every pillar
 * describes what this Windows build really does (no Android-only feature is claimed).
 */
@Composable
fun LandingTourCard(lang: String, onDismiss: () -> Unit, onChooseMethod: () -> Unit) {
    val colors = AppTheme.colors
    Surface(
        Modifier.widthIn(max = 560.dp).fillMaxWidth(0.94f).padding(vertical = 16.dp).heightIn(max = 760.dp),
        shape = RoundedCornerShape(24.dp), color = colors.surfaceCard, border = BorderStroke(1.dp, colors.borderMedium)
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF0A0C14)).border(1.dp, colors.primary, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center) {
                        Res.logo?.let { Image(it, contentDescription = "Logo", modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.Crop) }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(S.APP_NAME.t(lang), fontSize = 17.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                        Text(AndroidStrings.UI_ARCHITECTURE_SECURITY_MODEL.t(lang), fontSize = 11.sp, color = colors.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
                Box(Modifier.size(36.dp).clip(CircleShape).background(colors.surfaceElevated).clickable(role = Role.Button, onClick = onDismiss), contentAlignment = Alignment.Center) {
                    Icon(Rounded.Close, contentDescription = AndroidStrings.UI_CLOSE.t(lang), tint = colors.textSecondary, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
            Surface(shape = RoundedCornerShape(14.dp), color = colors.primary.copy(alpha = 0.12f), border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.3f)), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(AndroidStrings.UI_BUILT_FOR_THE_ADVERSARIAL_INTERNET.t(lang), fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = colors.primary,
                        letterSpacing = if (lang == "fa") 0.sp else 1.sp)
                    Spacer(Modifier.height(4.dp))
                    Text(S.TOUR_MISSION.t(lang), fontSize = 12.sp, color = colors.textPrimary, lineHeight = 17.sp)
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(AndroidStrings.UI_CORE_TECHNOLOGY_PILLARS.t(lang), fontSize = 14.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
            Spacer(Modifier.height(10.dp))
            // The Android pillar colours; deeper shades on the light card so the icons keep their contrast.
            val dark = colors.isDark
            PillarRow(Filled.Lock, "VLESS Reality", AndroidStrings.UI_ELIMINATES_TLS_CERTIFICATE_FINGERPRINTS.t(lang) + " " + S.TOUR_REALITY_NOTE.t(lang), if (dark) Color(0xFF00E5FF) else Color(0xFF00838F))
            PillarRow(Filled.Shield, S.TOUR_FALLBACK_TITLE.t(lang), S.TOUR_FALLBACK_DESC.t(lang), if (dark) Color(0xFFFF5252) else Color(0xFFD32F2F))
            PillarRow(Filled.Speed, S.TOUR_FRONTING_TITLE.t(lang), S.TOUR_FRONTING_DESC.t(lang), if (dark) Color(0xFFB388FF) else Color(0xFF6A3FC4))
            PillarRow(Filled.Security, S.TOUR_DNS_TITLE.t(lang), S.TOUR_DNS_DESC.t(lang), if (dark) Color(0xFF00E676) else Color(0xFF00873E))
            Spacer(Modifier.height(16.dp))
            Surface(shape = RoundedCornerShape(14.dp), color = if (colors.isDark) Color(0xFF141724) else Color(0xFFF1F5F9),
                border = BorderStroke(1.dp, colors.borderSubtle), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(AndroidStrings.UI_COMPARISON_TRADITIONAL_VS_MAXIMUS.t(lang).let { if (lang == "fa") it.replace("MAXIMUS", "ماکسیموس") else it },
                        fontSize = 10.sp, fontWeight = FontWeight.ExtraBold, color = colors.textMuted, letterSpacing = if (lang == "fa") 0.sp else 0.8.sp)
                    Spacer(Modifier.height(10.dp))
                    ComparisonItem(S.TOUR_CMP_DPI.t(lang), S.TOUR_CMP_DPI_OLD.t(lang), S.TOUR_CMP_DPI_NEW.t(lang))
                    ComparisonItem(S.TOUR_CMP_FIREWALL.t(lang), S.TOUR_CMP_FIREWALL_OLD.t(lang), S.TOUR_CMP_FIREWALL_NEW.t(lang))
                    ComparisonItem(S.TOUR_CMP_DNS.t(lang), S.TOUR_CMP_DNS_OLD.t(lang), S.TOUR_CMP_DNS_NEW.t(lang))
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(
                Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(12.dp)).background(colors.primary)
                    .clickable(role = Role.Button) { onDismiss(); onChooseMethod() },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Filled.Public, contentDescription = null, tint = colors.onPrimary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(S.TOUR_CTA.t(lang), fontWeight = FontWeight.Bold, fontSize = 13.sp, color = colors.onPrimary)
            }
        }
    }
}

@Composable
private fun PillarRow(icon: ImageVector, title: String, desc: String, color: Color) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.Top) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(color.copy(alpha = 0.15f)).border(1.dp, color.copy(alpha = 0.4f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(17.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = AppTheme.colors.textPrimary)
            Spacer(Modifier.height(2.dp))
            Text(desc, fontSize = 12.sp, color = AppTheme.colors.textSecondary, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun ComparisonItem(feature: String, conventional: String, maximus: String) {
    // The Android red / green, darkened on the light card so both stay readable.
    val bad = if (AppTheme.colors.isDark) Color(0xFFEF5350) else Color(0xFFC62828)
    val good = if (AppTheme.colors.isDark) Color(0xFF4ADE80) else Color(0xFF15803D)
    Column(Modifier.padding(vertical = 4.dp)) {
        Text(feature, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold, color = AppTheme.colors.textPrimary)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("✗ $conventional", fontSize = 11.sp, lineHeight = 15.sp, color = bad, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Text("✓ $maximus", fontSize = 11.sp, lineHeight = 15.sp, color = good, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1.2f))
        }
    }
}
