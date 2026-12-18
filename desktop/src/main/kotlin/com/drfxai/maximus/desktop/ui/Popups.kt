package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache

import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.update.UpdateCheck
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.BuildInfo
import com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.popups.GitHubLogo
import com.example.ui.popups.TelegramLogo
import com.example.ui.popups.YouTubeLogo
import com.example.ui.theme.AppTheme
import com.example.update.UpdateProgressModel
import com.example.update.UpdateProgressModel.Phase
import com.example.update.UpdateProgressModel.Step

/*
 * The launch pop-ups (the Android LaunchPopups / PopupContent): "join the community" and "new update available", in
 * the dark gold-and-violet brand look whatever the app theme; and the verified update sheet (VerifiedUpdateDialog),
 * which follows the theme. Same sizes, gradients, glows and animations as the Android files.
 */

private object Lux {
    val night = Color(0xFF070816)
    val deep = Color(0xFF0D0B26)
    val indigo = Color(0xFF17124A)
    val gold = Color(0xFFE9C46A)
    val goldLight = Color(0xFFFFF1C7)
    val goldDark = Color(0xFFA8792C)
    val violet = Color(0xFF7C4DFF)
    val blue = Color(0xFF3D8BFF)
    val text = Color(0xFFF4F2FF)
    val textSoft = Color(0xFFB9B6D3)
    val glass = Color(0x1AFFFFFF)
}

private val goldBorder = Brush.linearGradient(listOf(Lux.goldLight, Lux.gold, Lux.violet, Lux.blue, Lux.gold))
private val goldText = Brush.verticalGradient(listOf(Lux.goldLight, Lux.gold, Lux.goldDark))
private val violetButton = Brush.horizontalGradient(listOf(Color(0xFF5B2BE8), Lux.violet, Color(0xFF3F51F5)))
private val cardBackground = Brush.verticalGradient(listOf(Lux.indigo, Lux.deep, Lux.night))

/** Paints [this] content (usually text) with [brush] instead of its own colour. */
private fun Modifier.brushed(brush: Brush) = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithCache { onDrawWithContent { drawContent(); drawRect(brush, blendMode = BlendMode.SrcAtop) } }

@Composable
private fun LuxCard(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(28.dp)
    Box(
        modifier.widthIn(max = 420.dp).fillMaxWidth().clip(shape).background(cardBackground)
            .drawBehind {
                drawCircle(Brush.radialGradient(listOf(Lux.violet.copy(alpha = 0.38f), Color.Transparent), Offset(size.width / 2, 0f), size.width * 0.8f),
                    size.width * 0.8f, Offset(size.width / 2, 0f))
            }
            .border(BorderStroke(1.5.dp, goldBorder), shape),
        content = content
    )
}

@Composable
private fun CloseButton(lang: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.size(36.dp).clip(CircleShape).background(Color(0x66000000)).border(1.dp, Color(0x55FFFFFF), CircleShape).clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(Filled.Close, contentDescription = AndroidStrings.UI_CLOSE.t(lang), tint = Lux.text, modifier = Modifier.size(18.dp)) }
}

/** The helmet emblem with its glow and the two blue orbits around it. */
@Composable
private fun Emblem(size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size * 1.5f, size * 1.12f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val c = Offset(this.size.width / 2, this.size.height / 2)
            drawCircle(Brush.radialGradient(listOf(Lux.blue.copy(alpha = 0.45f), Lux.violet.copy(alpha = 0.18f), Color.Transparent), c, this.size.width / 2), this.size.width / 2, c)
            val orbit = Size(this.size.width * 0.98f, this.size.height * 0.36f)
            val tl = Offset(c.x - orbit.width / 2, c.y - orbit.height / 2)
            rotate(-14f, c) { drawOval(Brush.horizontalGradient(listOf(Color.Transparent, Lux.blue, Color(0xFFB7D3FF), Lux.violet, Color.Transparent)), tl, orbit, style = Stroke(2.2.dp.toPx())) }
            rotate(10f, c) { drawOval(Brush.horizontalGradient(listOf(Lux.violet, Color.Transparent, Lux.blue)), tl + Offset(0f, 4f), orbit, alpha = 0.7f, style = Stroke(1.2.dp.toPx())) }
        }
        (Res.androidEmblem ?: Res.logo)?.let {
            Image(it, contentDescription = "MAXIMUS VPN", contentScale = ContentScale.Crop, modifier = Modifier.size(size)
                .shadow(18.dp, CircleShape, ambientColor = Lux.gold, spotColor = Lux.gold).clip(CircleShape)
                .border(1.5.dp, Brush.verticalGradient(listOf(Lux.goldLight, Lux.goldDark)), CircleShape))
        }
    }
}

@Composable
private fun LuxPrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, leading: @Composable (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier.height(54.dp).shadow(14.dp, shape, ambientColor = Lux.violet, spotColor = Lux.violet).clip(shape).background(violetButton)
            .border(1.dp, Brush.verticalGradient(listOf(Color(0xCCD9CCFF), Color(0x33FFFFFF))), shape).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
    ) {
        leading?.invoke()
        Text(text, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        trailing?.invoke()
    }
}

/** The gold wordmark: the app name in a serif (Latin) or the bundled face (Persian), painted with the gold gradient. */
@Composable
private fun GoldWordmark(lang: String, fontSize: TextUnit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Box(Modifier.width(34.dp).height(1.5.dp).background(Brush.horizontalGradient(listOf(Color.Transparent, Lux.gold))))
        Text(S.APP_NAME.t(lang), modifier = Modifier.padding(horizontal = 10.dp).brushed(goldText),
            fontFamily = if (lang == "fa") MaximusFont else FontFamily.Serif, fontWeight = FontWeight.SemiBold,
            fontSize = fontSize, letterSpacing = if (lang == "fa") 0.sp else 2.sp, color = Lux.gold)
        Box(Modifier.width(34.dp).height(1.5.dp).background(Brush.horizontalGradient(listOf(Lux.gold, Color.Transparent))))
    }
}

@Composable
private fun CommunityTile(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, logo: @Composable () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier.height(104.dp).clip(shape).background(Brush.verticalGradient(listOf(Color(0x2A8C7BFF), Lux.glass)))
            .border(1.dp, Brush.linearGradient(listOf(Lux.gold.copy(alpha = 0.9f), Lux.violet, Lux.blue.copy(alpha = 0.9f))), shape)
            .clickable(role = Role.Button, onClick = onClick).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center
    ) {
        logo()
        Spacer(Modifier.height(10.dp))
        Text(label, color = Lux.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** "Join the community": the official Telegram, YouTube and GitHub. Every tap only opens a public page. */
@Composable
fun CommunityPopupContent(lang: String, onOpenLink: (String) -> Unit, onClose: () -> Unit, onDontShowAgain: () -> Unit) {
    LuxCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 18.dp, bottom = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Emblem(150.dp)
            Spacer(Modifier.height(6.dp))
            GoldWordmark(lang, 20.sp)
            Spacer(Modifier.height(10.dp))
            Text(AndroidStrings.UI_PREMIUM_SPEED.t(lang), color = Lux.text, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, lineHeight = 38.sp)
            Text(AndroidStrings.UI_ELITE_SECURITY.t(lang), modifier = Modifier.brushed(Brush.horizontalGradient(listOf(Color(0xFFC9B6FF), Lux.violet, Lux.blue))),
                color = Lux.violet, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center, lineHeight = 38.sp)
            Spacer(Modifier.height(10.dp))
            Text(S.COMMUNITY_TEXT.t(lang), color = Lux.textSoft, fontSize = 14.sp, lineHeight = 20.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CommunityTile("YouTube", { onOpenLink(Links.YOUTUBE) }, Modifier.weight(1f)) { YouTubeLogo(40.dp) }
                CommunityTile("GitHub", { onOpenLink(Links.GITHUB) }, Modifier.weight(1f)) { GitHubLogo(40.dp) }
                CommunityTile("Telegram", { onOpenLink(Links.TELEGRAM) }, Modifier.weight(1f)) { TelegramLogo(40.dp) }
            }
            Spacer(Modifier.height(16.dp))
            LuxPrimaryButton(S.JOIN_COMMUNITY.t(lang), { onOpenLink(Links.TELEGRAM) }, Modifier.fillMaxWidth(), trailing = {
                Spacer(Modifier.width(10.dp))
                Icon(AutoMirroredFilled.ArrowForward, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
            })
            Spacer(Modifier.height(6.dp))
            Text(AndroidStrings.UI_DON_T_SHOW_AGAIN.t(lang),
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onDontShowAgain).padding(horizontal = 12.dp, vertical = 8.dp),
                color = Lux.textSoft, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
        CloseButton(lang, onClose, Modifier.align(Alignment.TopEnd).padding(12.dp))
    }
}

/**
 * "New update available": the offered and the installed version. A build number is shown when the signed manifest gave
 * one ([build]): a same-version rebuild reads "V1.0.3 (201)" against the installed "V1.0.3 (196)".
 */
@Composable
fun UpdatePopupContent(lang: String, version: String, build: Int? = null, onLater: () -> Unit, onDownload: () -> Unit) {
    Box(Modifier.widthIn(max = 420.dp).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        LuxCard(Modifier.padding(top = 62.dp)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 76.dp, bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(AndroidStrings.UI_NEW_UPDATE_AVAILABLE.t(lang), modifier = Modifier.brushed(goldText),
                    fontFamily = if (lang == "fa") MaximusFont else FontFamily.Serif, fontWeight = FontWeight.Bold,
                    fontSize = 24.sp, color = Lux.gold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false)
                Spacer(Modifier.height(8.dp))
                Text(S.UPDATE_POPUP_TEXT.t(lang), color = Lux.textSoft, fontSize = 15.sp, lineHeight = 21.sp, textAlign = TextAlign.Center)
                Spacer(Modifier.height(14.dp))
                Row(
                    Modifier.clip(CircleShape).background(Color(0x33000000))
                        .border(1.2.dp, Brush.horizontalGradient(listOf(Lux.goldDark, Lux.goldLight, Lux.goldDark)), CircleShape)
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Filled.Settings, contentDescription = null, tint = Lux.gold, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(String.format(AndroidStrings.UI_VERSION.t(lang), ltr(UpdateCheck.display(version, build))), color = Lux.goldLight, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(6.dp))
                Text(String.format(S.UPDATE_YOU_HAVE.t(lang), ltr(installedDisplay(build))) + " · " + S.BUILD_BADGE.t(lang), color = Lux.textSoft.copy(alpha = 0.75f), fontSize = 12.sp)
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val laterShape = RoundedCornerShape(18.dp)
                    Box(
                        Modifier.weight(1f).height(54.dp).clip(laterShape).background(Lux.glass).border(1.dp, Color(0x55B9B6D3), laterShape).clickable(role = Role.Button, onClick = onLater),
                        contentAlignment = Alignment.Center
                    ) { Text(AndroidStrings.UI_LATER.t(lang), color = Lux.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold) }
                    LuxPrimaryButton(S.UPD_DOWNLOAD_BUTTON.t(lang), onDownload, Modifier.weight(1.35f), leading = {
                        Icon(Filled.Download, contentDescription = null, tint = Color.White, modifier = Modifier.size(22.dp))
                        Spacer(Modifier.width(8.dp))
                    })
                }
            }
            CloseButton(lang, onLater, Modifier.align(Alignment.TopEnd).padding(12.dp))
        }
        Emblem(128.dp)
    }
}

// ---------------------------------------------------------------- verified update sheet

/**
 * The verified update sheet (the Android VerifiedUpdateDialog). Everything it shows comes from the download's real
 * status through the shared UpdateProgressModel: no invented progress, speed or step, and the installer starts only on
 * "Install now" after the release's signed manifest checked out and the size and SHA-256 matched it; the elevated helper
 * repeats those checks (and Authenticode) on its own copy before it runs the installer.
 */
@Composable
fun VerifiedUpdateSheet(c: AppController, lang: String) {
    val offer by c.update.collectAsState()
    val downloading by c.updDownloading.collectAsState()
    val percent by c.updPercent.collectAsState()
    val status by c.updStatus.collectAsState()
    val verifiedFile by c.updVerified.collectAsState()
    val error by c.updError.collectAsState()
    val release = offer ?: return
    VerifiedUpdateSheetContent(lang, release, downloading, percent, verifiedFile?.isFile == true, error, status,
        onPrimary = { c.updatePrimary() }, onDismiss = { c.closeUpdateSheet() }, onOfficialLink = { Links.open(release.notesUrl ?: Links.GITHUB + "/releases") })
}

@Composable
fun VerifiedUpdateSheetContent(
    lang: String, release: UpdateCheck.Offer, downloading: Boolean, progress: Int, verified: Boolean, error: String?, downloadStatus: String?,
    onPrimary: () -> Unit, onDismiss: () -> Unit, onOfficialLink: () -> Unit,
) {
    val colors = AppTheme.colors
    val accent = colors.primary
    val accentDeep = colors.primaryDark
    val state = UpdateProgressModel.state(downloading, verified, error, downloadStatus, progress, release.installer.size)
    // Speed and time left from a short window of real byte counts (never extrapolated before bytes arrive).
    val samples = remember { mutableStateListOf<Pair<Long, Long>>() }
    LaunchedEffect(state.receivedBytes, state.phase) {
        val bytes = state.receivedBytes
        if (state.phase != Phase.DOWNLOADING || bytes == null) { samples.clear(); return@LaunchedEffect }
        samples.add(System.currentTimeMillis() to bytes)
        while (samples.size > 2 && samples.last().first - samples.first().first > 6_000) samples.removeAt(0)
    }
    val rate = UpdateProgressModel.bytesPerSecond(samples.toList())

    Box(Modifier.padding(bottom = 12.dp), contentAlignment = Alignment.BottomCenter) {
        Surface(
            modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(0.94f),
            shape = RoundedCornerShape(30.dp), color = colors.surfaceCard,
            border = BorderStroke(1.dp, Brush.verticalGradient(listOf(accent.copy(alpha = 0.55f), accent.copy(alpha = 0.08f)))),
            shadowElevation = 28.dp
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).animateContentSize()) {
                Hero(lang, state, accent, accentDeep)
                Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    VersionChips(lang, release, accent)
                    StepIndicator(lang, state, accent)
                    AnimatedVisibility(state.busy, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) { ProgressCard(lang, state, rate, accent, accentDeep) }
                    StatusLine(lang, state, error)
                    SheetPrimaryButton(lang, state, release, accent, accentDeep, onPrimary)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(if (state.busy) AndroidStrings.UI_CANCEL_DOWNLOAD.t(lang) else AndroidStrings.UI_LATER.t(lang), color = colors.textSecondary, fontSize = 13.sp,
                            modifier = Modifier.clip(RoundedCornerShape(20.dp)).clickable(role = Role.Button, onClick = onDismiss).padding(horizontal = 12.dp, vertical = 10.dp))
                        Row(Modifier.clip(RoundedCornerShape(20.dp)).clickable(role = Role.Button, onClick = onOfficialLink).padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(AndroidStrings.UI_GITHUB_RELEASE.t(lang), color = colors.textMuted, fontSize = 11.sp)
                            Spacer(Modifier.width(4.dp))
                            Icon(AutoMirroredFilled.OpenInNew, contentDescription = null, tint = colors.textMuted, modifier = Modifier.size(13.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Hero(lang: String, state: UpdateProgressModel.State, accent: Color, accentDeep: Color) {
    val colors = AppTheme.colors
    val glow = rememberInfiniteTransition(label = "update-glow")
    val pulse by glow.animateFloat(0.82f, 1.08f, infiniteRepeatable(tween(1_800, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")
    val glowAlpha by glow.animateFloat(0.35f, 0.7f, infiniteRepeatable(tween(1_800, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "glow")
    val ready = state.phase == Phase.READY
    Box(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(accent.copy(alpha = 0.28f), accentDeep.copy(alpha = 0.10f), Color.Transparent)))
        .padding(horizontal = 20.dp, vertical = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(84.dp)) {
                // Soft animated halo behind the emblem; calmer once the package is verified.
                Box(Modifier.size(84.dp).scale(if (ready) 1f else pulse).alpha(if (ready) 0.55f else glowAlpha)
                    .background(Brush.radialGradient(listOf(accent.copy(alpha = 0.9f), Color.Transparent)), CircleShape))
                (Res.androidEmblem ?: Res.logo)?.let {
                    Image(it, contentDescription = "MAXIMUS VPN", contentScale = ContentScale.Crop, modifier = Modifier.size(62.dp).clip(RoundedCornerShape(20.dp))
                        .border(1.5.dp, Brush.linearGradient(listOf(accent, accentDeep.copy(alpha = 0.4f))), RoundedCornerShape(20.dp)))
                }
                if (ready) Box(Modifier.align(Alignment.BottomEnd).size(26.dp).clip(CircleShape).background(colors.surfaceCard).padding(2.dp)) {
                    Icon(Filled.Verified, contentDescription = AndroidStrings.UI_VERIFIED.t(lang), tint = colors.statusConnected, modifier = Modifier.fillMaxWidth().fillMaxHeight())
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(S.APP_NAME.t(lang), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = accent, letterSpacing = if (lang == "fa") 0.sp else 1.6.sp)
                Text(if (ready) AndroidStrings.UI_READY_TO_INSTALL.t(lang) else AndroidStrings.UI_SECURE_UPDATE.t(lang), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Filled.VerifiedUser, contentDescription = null, tint = if (ready) colors.statusConnected else colors.textSecondary, modifier = Modifier.size(14.dp))
                    Text(if (ready) S.UPD_VERIFIED_LINE.t(lang) else S.UPD_CHECKED_LINE.t(lang), fontSize = 12.sp, color = colors.textSecondary)
                }
            }
        }
    }
}

/** This app's version, with its build number when the offer carries one (so a same-version rebuild reads clearly). */
internal fun installedDisplay(offerBuild: Int?): String =
    if (offerBuild != null && BuildInfo.BUILD > 0) UpdateCheck.display(BuildInfo.VERSION, BuildInfo.BUILD) else BuildInfo.DISPLAY_VERSION

@Composable
private fun VersionChips(lang: String, release: UpdateCheck.Offer, accent: Color) {
    val colors = AppTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip(S.UPD_INSTALLED.t(lang), ltr(installedDisplay(release.build)), container = colors.surfacePill, content = colors.textSecondary, modifier = Modifier.weight(1f))
            Icon(AutoMirroredFilled.ArrowForward, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
            Chip(S.UPD_NEW.t(lang), ltr(release.display) + " · " + S.BUILD_BADGE.t(lang),
                container = accent.copy(alpha = 0.16f), content = accent, border = accent.copy(alpha = 0.45f), modifier = Modifier.weight(1.3f))
        }
        Text(String.format(AndroidStrings.UI_DOWNLOAD_SIZE_FROM_THE_OFFICIAL.t(lang), ltr(UpdateProgressModel.megabytes(release.installer.size))), fontSize = 11.sp, color = colors.textMuted)
    }
}

@Composable
private fun Chip(label: String, value: String, container: Color, content: Color, modifier: Modifier = Modifier, border: Color? = null) {
    Surface(modifier = modifier, shape = RoundedCornerShape(14.dp), color = container, border = border?.let { BorderStroke(1.dp, it) }) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(if (LocalLang.current == "fa") label else label.uppercase(), fontSize = 9.sp, letterSpacing = if (LocalLang.current == "fa") 0.sp else 1.1.sp,
                fontWeight = FontWeight.Bold, color = content.copy(alpha = 0.75f))
            Text(value, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun StepIndicator(lang: String, state: UpdateProgressModel.State, accent: Color) {
    val steps = listOf(Step.DOWNLOAD to S.UPD_STEP_DOWNLOAD.t(lang), Step.VERIFY to S.UPD_STEP_VERIFY.t(lang), Step.INSTALL to S.UPD_STEP_INSTALL.t(lang))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        steps.forEachIndexed { index, (step, label) ->
            val done = state.isDone(step)
            val active = state.activeStep == step && state.phase != Phase.IDLE && state.phase != Phase.FAILED
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StepConnector(index > 0, done || active, accent, Modifier.weight(1f))
                    StepDot(index + 1, done, active, state.phase == Phase.FAILED && step == Step.DOWNLOAD, state.busy && active, accent)
                    StepConnector(index < steps.lastIndex, done, accent, Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                Text(label, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = if (active || done) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active || done) AppTheme.colors.textPrimary else AppTheme.colors.textMuted)
            }
        }
    }
}

@Composable
private fun StepConnector(visible: Boolean, lit: Boolean, accent: Color, modifier: Modifier) {
    Box(modifier.height(2.dp).clip(CircleShape).background(when { !visible -> Color.Transparent; lit -> accent.copy(alpha = 0.8f); else -> AppTheme.colors.borderMedium }))
}

@Composable
private fun StepDot(number: Int, done: Boolean, active: Boolean, failed: Boolean, spinning: Boolean, accent: Color) {
    val colors = AppTheme.colors
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(30.dp).clip(CircleShape).background(when {
        failed -> colors.statusError.copy(alpha = 0.16f); done -> colors.statusConnected.copy(alpha = 0.18f); active -> accent.copy(alpha = 0.18f); else -> colors.surfacePill
    }).border(1.dp, when { failed -> colors.statusError; done -> colors.statusConnected; active -> accent; else -> colors.borderMedium }, CircleShape)) {
        when {
            failed -> Icon(Filled.ErrorOutline, contentDescription = null, tint = colors.statusError, modifier = Modifier.size(17.dp))
            done -> Icon(Filled.Check, contentDescription = null, tint = colors.statusConnected, modifier = Modifier.size(17.dp))
            spinning -> CircularProgressIndicator(Modifier.size(16.dp), color = accent, strokeWidth = 2.dp)
            else -> Text("$number", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = if (active) accent else colors.textMuted)
        }
    }
}

@Composable
private fun ProgressCard(lang: String, state: UpdateProgressModel.State, rate: Double?, accent: Color, accentDeep: Color) {
    val colors = AppTheme.colors
    val animated by animateFloatAsState(state.percent / 100f, tween(450, easing = FastOutSlowInEasing), label = "update-progress")
    val shimmer = rememberInfiniteTransition(label = "update-shimmer")
    val offset by shimmer.animateFloat(0f, 1f, infiniteRepeatable(tween(1_400, easing = LinearEasing)), label = "shimmer")
    val verifying = state.activeStep == Step.VERIFY
    Surface(shape = RoundedCornerShape(18.dp), color = accent.copy(alpha = 0.07f), border = BorderStroke(1.dp, accent.copy(alpha = 0.18f))) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(when (state.phase) {
                    Phase.CONNECTING -> AndroidStrings.UI_CONNECTING_2.t(lang)
                    Phase.CHECKING_DIGEST, Phase.CHECKING_SIGNATURE -> AndroidStrings.UI_CHECKING_SHA_256.t(lang)
                    else -> ltr("${state.percent}%")
                }, fontSize = if (verifying || state.phase == Phase.CONNECTING) 16.sp else 26.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                val received = state.receivedBytes
                val total = state.totalBytes
                if (received != null && total != null && !verifying) {
                    Text(ltr("${UpdateProgressModel.megabytes(received)} / ${UpdateProgressModel.megabytes(total)}"), fontSize = 12.sp, color = colors.textSecondary)
                }
            }
            // Thick gradient bar with a moving sheen; indeterminate only while connecting / verifying.
            Box(Modifier.fillMaxWidth().height(10.dp).clip(CircleShape).background(accent.copy(alpha = 0.14f))) {
                val fill = if (state.phase == Phase.CONNECTING) 0.12f + 0.2f * offset else if (verifying) 1f else animated
                Box(Modifier.fillMaxWidth(fill.coerceIn(0.02f, 1f)).fillMaxHeight().clip(CircleShape).background(Brush.horizontalGradient(listOf(accentDeep, accent, colors.primaryLight))))
                Box(Modifier.fillMaxWidth(fill.coerceIn(0.02f, 1f)).fillMaxHeight().clip(CircleShape).background(Brush.horizontalGradient(
                    0f to Color.Transparent, (offset - 0.15f).coerceIn(0f, 1f) to Color.Transparent, offset to Color.White.copy(alpha = 0.35f),
                    (offset + 0.15f).coerceIn(0f, 1f) to Color.Transparent, 1f to Color.Transparent)))
            }
            val left = state.totalBytes?.let { t -> state.receivedBytes?.let { t - it } }
            val detail = when {
                verifying -> S.UPD_VERIFYING_DETAIL.t(lang)
                state.phase == Phase.CONNECTING -> S.UPD_REACHING.t(lang)
                rate != null -> ltr(listOfNotNull(UpdateProgressModel.speed(rate), left?.let { UpdateProgressModel.eta(it, rate) }).joinToString(" · "))
                else -> S.UPD_MEASURING.t(lang)
            }
            Text(detail, fontSize = 12.sp, color = colors.textSecondary)
        }
    }
}

@Composable
private fun StatusLine(lang: String, state: UpdateProgressModel.State, error: String?) {
    val colors = AppTheme.colors
    when {
        error != null && state.phase == Phase.FAILED -> Surface(shape = RoundedCornerShape(14.dp), color = colors.statusError.copy(alpha = 0.10f),
            border = BorderStroke(1.dp, colors.statusError.copy(alpha = 0.35f))) {
            Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.ErrorOutline, contentDescription = null, tint = colors.statusError, modifier = Modifier.size(18.dp))
                Text(ltr(error), fontSize = 12.sp, color = colors.textPrimary)
            }
        }
        error != null -> Text(ltr(error), fontSize = 12.sp, color = colors.statusError)
        state.phase == Phase.READY -> Text(S.UPD_READY_NOTE.t(lang), fontSize = 12.sp, color = colors.textSecondary)
        state.phase == Phase.IDLE -> Text(S.UPDATE_VERIFY_NOTE.t(lang), fontSize = 12.sp, color = colors.textSecondary)
        else -> Unit
    }
}

@Composable
private fun SheetPrimaryButton(lang: String, state: UpdateProgressModel.State, release: UpdateCheck.Offer, accent: Color, accentDeep: Color, onPrimary: () -> Unit) {
    val colors = AppTheme.colors
    // While a download or check runs, the button *is* the progress: it stays in brand colour and fills up.
    val busy = state.busy
    val ready = state.phase == Phase.READY
    val (icon: ImageVector, label: String) = when {
        ready -> Filled.InstallDesktop to S.UPD_INSTALL_NOW.t(lang)
        busy && state.activeStep == Step.VERIFY -> Filled.VerifiedUser to S.UPD_VERIFYING.t(lang)
        busy -> Filled.CloudDownload to (if (state.phase == Phase.CONNECTING) AndroidStrings.UI_CONNECTING_2.t(lang) else String.format(S.UPD_DOWNLOADING.t(lang), ltr("${state.percent}%")))
        state.phase == Phase.FAILED -> Filled.Refresh to S.UPD_RETRY.t(lang)
        else -> Filled.CloudDownload to String.format(S.UPD_DOWNLOAD_SECURELY.t(lang), ltr(UpdateProgressModel.megabytes(release.installer.size)))
    }
    val gradient = if (ready) Brush.horizontalGradient(listOf(colors.statusConnected.copy(alpha = 0.95f), accent)) else Brush.horizontalGradient(listOf(accentDeep, accent))
    val fill by animateFloatAsState(if (busy) (if (state.activeStep == Step.VERIFY) 1f else state.percent / 100f) else 1f, tween(450), label = "button-fill")
    Box(
        Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(16.dp)).background(if (busy) accent.copy(alpha = 0.22f) else Color.Transparent)
            .then(if (busy) Modifier else Modifier.clickable(role = Role.Button, onClick = onPrimary)),
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.align(Alignment.CenterStart).fillMaxHeight().fillMaxWidth(fill.coerceIn(0f, 1f)).background(gradient, RoundedCornerShape(16.dp)))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            if (busy && state.activeStep == Step.VERIFY) CircularProgressIndicator(Modifier.size(18.dp), color = Color.White, strokeWidth = 2.dp)
            else Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Text(label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ---------------------------------------------------------------- the launch sequence

/**
 * What the window shows over the app on start, one at a time (the Android LaunchPopups order): the landing tour once
 * after the first language choice, the quick-start wizard (its own dialog), then "join the community" unless hidden,
 * then "new update available" when GitHub has a newer Windows release that "Later" has not hidden for the day. The
 * verified update sheet opens from the pop-up or from Settings > App updates.
 */
@Composable
fun LaunchOverlays(c: AppController, lang: String, onChooseMethod: () -> Unit) {
    val settings by c.settings.collectAsState()
    val offer by c.update.collectAsState()
    val sheet by c.updateSheet.collectAsState()
    val wizard by c.wizard.collectAsState()
    val wizardRunning by c.wizardRunning.collectAsState()
    val session by c.launchSession.collectAsState()

    val tour = !settings.tourSeen || session.tourOpen
    ModalOverlay(tour, onDismiss = { c.closeTour() }) { LandingTourCard(lang, onDismiss = { c.closeTour() }, onChooseMethod = onChooseMethod) }

    val wizardOpen = !settings.wizardDone && (wizard != null || wizardRunning)
    val community = !tour && !wizardOpen && !sheet && !settings.communityHidden && !session.communityHandled
    ModalOverlay(community, onDismiss = { c.launchSession.value = session.copy(communityHandled = true) }) {
        Box(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 24.dp)) {
            CommunityPopupContent(lang, onOpenLink = { Links.open(it) }, onClose = { c.launchSession.value = session.copy(communityHandled = true) },
                onDontShowAgain = { c.updateSettings { it.copy(communityHidden = true) }; c.launchSession.value = session.copy(communityHandled = true) })
        }
    }

    val o = offer
    val updatePopup = !tour && !wizardOpen && !community && !sheet && !session.updateHandled && o != null &&
        UpdateCheck.shouldPopup(o.snoozeKey, settings.updateSnoozedVersion, settings.updateSnoozedUntil, System.currentTimeMillis())
    val later = { c.snoozeUpdate(); c.launchSession.value = session.copy(updateHandled = true) }
    ModalOverlay(updatePopup, onDismiss = later) {
        Box(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 24.dp)) {
            UpdatePopupContent(lang, o?.version ?: "", o?.build, onLater = later, onDownload = { c.launchSession.value = session.copy(updateHandled = true); c.installUpdate() })
        }
    }

    ModalOverlay(sheet, onDismiss = { c.closeUpdateSheet() }, kind = OverlayKind.SHEET, dismissOnScrim = false) { VerifiedUpdateSheet(c, lang) }
}
