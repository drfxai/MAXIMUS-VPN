package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.unlock.ServerCheck
import com.drfxai.maximus.core.unlock.ServerHealth
import com.drfxai.maximus.core.unlock.UnlockDnsHealth
import com.drfxai.maximus.core.unlock.UnlockDnsList
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.desktop.ui.icons.Outlined
import com.drfxai.maximus.desktop.ui.icons.Rounded
import com.example.ui.theme.AppTheme
import kotlin.math.cos
import kotlin.math.sin

/*
 * Unlock mode (the Android ui/home/UnlockMode.kt): the key-shield mark, the green status pill, the verified services
 * orbiting the Earth, the Home card and the Unlock DNS sheet, with the same sizes, colours and animations.
 */

private fun A(s: AndroidString, lang: String, vararg args: Any): String = if (args.isEmpty()) s.t(lang) else String.format(s.t(lang), *args)

/** Unlock mode's mark: a shield with a key inside. */
@Composable
fun UnlockKeyShieldIcon(tint: Color, size: Dp = 18.dp) {
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Icon(Outlined.Shield, contentDescription = null, tint = tint, modifier = Modifier.size(size))
        Icon(Rounded.Key, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.46f).offset(y = -(size * 0.02f)))
    }
}

/** The green "DNS 1.2.3.4 • 38 ms" pill under "Unlocked". */
@Composable
fun UnlockStatusPill(server: String, latencyMs: Long?, lang: String, modifier: Modifier = Modifier) {
    val c = AppTheme.colors
    val green = c.statusConnected
    Row(modifier.clip(RoundedCornerShape(50)).background(green.copy(alpha = if (c.isDark) 0.14f else 0.10f))
        .border(1.dp, green.copy(alpha = 0.38f), RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(green))
        Spacer(Modifier.width(7.dp))
        Text(if (latencyMs != null) A(AndroidStrings.UNLOCK_PILL, lang, ltr(server), latencyMs) else A(AndroidStrings.UNLOCK_PILL_NO_MS, lang, ltr(server)),
            color = green, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

private fun UnlockDnsHealth.Service.icon(): ImageVector = when (this) {
    UnlockDnsHealth.Service.GEMINI -> Filled.AutoAwesome
    UnlockDnsHealth.Service.CHATGPT -> Outlined.ChatBubbleOutline
    UnlockDnsHealth.Service.AI_STUDIO -> Filled.AutoFixHigh
    UnlockDnsHealth.Service.ANDROID_DEV -> Filled.Android
}

private fun UnlockDnsHealth.Service.label(lang: String): String = when (this) {
    UnlockDnsHealth.Service.GEMINI -> AndroidStrings.UNLOCK_SERVICE_GEMINI
    UnlockDnsHealth.Service.CHATGPT -> AndroidStrings.UNLOCK_SERVICE_CHATGPT
    UnlockDnsHealth.Service.AI_STUDIO -> AndroidStrings.UNLOCK_SERVICE_AI_STUDIO
    UnlockDnsHealth.Service.ANDROID_DEV -> AndroidStrings.UNLOCK_SERVICE_ANDROID_DEV
}.t(lang)

private fun UnlockDnsHealth.Service.tint(): Color = when (this) {
    UnlockDnsHealth.Service.GEMINI -> Color(0xFF8AB4F8)
    UnlockDnsHealth.Service.CHATGPT -> Color(0xFFE2E4EE)
    UnlockDnsHealth.Service.AI_STUDIO -> Color(0xFFD0BCFF)
    UnlockDnsHealth.Service.ANDROID_DEV -> Color(0xFF3DDC84)
}

private val BADGE = 40.dp
private val BADGE_SLOT = 78.dp

/** The verified services orbiting the left side of the Earth while Unlock mode is connected. */
@Composable
fun BoxScope.UnlockServiceOrbit(services: Map<String, Boolean?>, lang: String) {
    if (services.isEmpty()) return
    BoxWithConstraints(Modifier.matchParentSize()) {
        val side = minOf(maxWidth, maxHeight)
        val radius = side * 0.47f
        val angles = listOf(130f, 158f, 186f, 214f)
        UnlockDnsHealth.Service.entries.forEachIndexed { i, service ->
            val a = Math.toRadians(angles[i % angles.size].toDouble())
            val x = (maxWidth / 2) + radius * cos(a).toFloat()
            val y = (maxHeight / 2) - radius * sin(a).toFloat()
            var shown by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { shown = true }
            AnimatedVisibility(shown, enter = fadeIn(tween(350, delayMillis = 90 * i)) + scaleIn(tween(350, delayMillis = 90 * i), initialScale = 0.8f),
                modifier = Modifier.offset(x = x - BADGE_SLOT / 2, y = y - BADGE / 2)) {
                ServiceBadge(service, services[service.name], lang)
            }
        }
    }
}

@Composable
private fun ServiceBadge(service: UnlockDnsHealth.Service, ok: Boolean?, lang: String) {
    val c = AppTheme.colors
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(BADGE_SLOT)) {
        Box(Modifier.size(BADGE)) {
            Box(Modifier.size(BADGE).clip(RoundedCornerShape(12.dp)).background(c.surfaceElevated.copy(alpha = 0.92f)).border(1.dp, c.borderMedium, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center) { Icon(service.icon(), contentDescription = null, tint = service.tint(), modifier = Modifier.size(20.dp)) }
            val (mark, color) = when (ok) { true -> Filled.Check to c.statusConnected; false -> Rounded.Close to c.statusError; null -> null to c.textMuted }
            Box(Modifier.align(Alignment.TopEnd).offset(x = 5.dp, y = (-5).dp).size(15.dp).clip(CircleShape).background(if (mark == null) c.surfacePill else color),
                contentAlignment = Alignment.Center) { if (mark != null) Icon(mark, contentDescription = null, tint = c.background, modifier = Modifier.size(11.dp)) }
        }
        Text(service.label(lang), color = c.textLight, fontSize = 10.sp, maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 3.dp), textAlign = TextAlign.Center)
    }
}

/** The Home card under the Earth: the servers line that opens the sheet and what Unlock does not do. */
@Composable
fun UnlockDnsCard(c: AppController, lang: String, onOpen: () -> Unit) {
    val col = AppTheme.colors
    val settings by c.settings.collectAsState()
    val ui by c.s3.unlockUi.collectAsState()
    val rows = remember(settings.unlock, settings.unlockList) { c.s3.unlockRows() }
    val usable = settings.unlock.checks.count { it.usable && rows.any { r -> r.first == it.ip } }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onOpen), shape = RoundedCornerShape(16.dp), color = col.surfaceCard,
            border = BorderStroke(1.dp, col.borderSubtle)) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(col.primary.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    Icon(Filled.Dns, contentDescription = null, tint = col.primary, modifier = Modifier.size(19.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(AndroidStrings.UNLOCK_SHEET_TITLE.t(lang), color = col.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Text(when {
                        ui.checking -> AndroidStrings.UNLOCK_HEALTH_CHECKING.t(lang)
                        settings.unlock.checks.isEmpty() -> A(AndroidStrings.UNLOCK_SERVERS_COUNT, lang, rows.size)
                        else -> A(AndroidStrings.UNLOCK_STATUS_SUMMARY, lang, usable, rows.size)
                    } + " • " + (if (settings.unlock.autoPick) AndroidStrings.UNLOCK_AUTO_SHORT else AndroidStrings.UNLOCK_MANUAL_SHORT).t(lang),
                        color = col.textSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                ForwardChevron()
            }
        }
        InfoChip(lang)
    }
}

@Composable
private fun InfoChip(lang: String) {
    val c = AppTheme.colors
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surfaceElevated.copy(alpha = 0.7f)).border(1.dp, c.borderSubtle, RoundedCornerShape(14.dp))
        .padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Filled.Info, contentDescription = null, tint = c.textSecondary, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(10.dp))
        Text(AndroidStrings.UNLOCK_INFO_ONLY_DNS.t(lang) + " " + S3.UNLOCK_SECURE_DNS_NOTE.t(lang), color = c.textSecondary, fontSize = 11.5.sp, lineHeight = 15.sp)
    }
}

/** The Unlock DNS sheet (Android UnlockDnsSheetContent): in use, servers ranked by latency, add custom, options. */
@Composable
fun UnlockDnsSheet(c: AppController, lang: String, onClose: () -> Unit) {
    val col = AppTheme.colors
    val settings by c.settings.collectAsState()
    val ui by c.s3.unlockUi.collectAsState()
    val status by c.status.collectAsState()
    LaunchedEffect(Unit) {
        val fresh = settings.unlock.checks.maxOfOrNull { it.checkedAt } ?: 0L
        if (System.currentTimeMillis() - fresh > 5 * 60_000L) c.s3.recheckUnlock()
    }
    val u = settings.unlock
    val rows = remember(u, settings.unlockList) { c.s3.unlockRows() }
    val active = status?.unlockServer?.takeIf { status?.mode == com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK }
    val inUse = active ?: c.s3.pickUnlock()
    Surface(Modifier.widthIn(max = 640.dp).fillMaxWidth(), shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = col.surface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 12.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(width = 32.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(col.borderMedium))
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(AndroidStrings.UNLOCK_SHEET_TITLE.t(lang), color = col.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(AndroidStrings.UNLOCK_SHEET_SUBTITLE.t(lang), color = col.textSecondary, fontSize = 13.sp, lineHeight = 17.sp)
                }
                Box(Modifier.size(44.dp).clip(CircleShape).border(1.dp, col.borderMedium, CircleShape).clickable(enabled = !ui.checking) { c.s3.recheckUnlock() },
                    contentAlignment = Alignment.Center) {
                    if (ui.checking) CircularProgressIndicator(Modifier.size(16.dp), color = col.primary, strokeWidth = 2.dp)
                    else Icon(Filled.Refresh, contentDescription = AndroidStrings.UNLOCK_RECHECK.t(lang), tint = col.textPrimary, modifier = Modifier.size(20.dp))
                }
            }
            val checked = u.checks.filter { ch -> rows.any { it.first == ch.ip } }
            val sharedHealth = checked.map { it.health }.distinct().singleOrNull()?.takeIf { checked.size > 1 && checked.size == rows.size && it != ServerHealth.UNKNOWN }
            InUseCard(lang, u.autoPick, inUse, checked.firstOrNull { it.ip == inUse }, if (inUse != null && inUse == active) status?.unlockMs else null, ui.checking, sharedHealth)
            if (UnlockDnsHealth.networkRewritesDns(checked)) Text(S3.UNLOCK_NETWORK_REWRITES.t(lang), color = col.statusWarning, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(horizontal = 4.dp))
            val reachable = checked.count { it.usable }
            SheetLabel(if (checked.isEmpty()) A(AndroidStrings.UNLOCK_SERVERS_COUNT, lang, rows.size) else A(AndroidStrings.UNLOCK_SERVERS_REACHABLE, lang, reachable),
                if (checked.isEmpty()) null else AndroidStrings.UNLOCK_SORTED_BY_LATENCY.t(lang))
            val latencies = checked.filter { it.usable }.mapNotNull { it.latencyMs }
            val fastest = rows.firstOrNull { r -> checked.firstOrNull { it.ip == r.first }?.usable == true }?.first
            SheetCard {
                rows.forEachIndexed { i, (ip, custom) ->
                    if (i > 0) RowDivider()
                    ServerRow(lang, ip, custom, checked.firstOrNull { it.ip == ip }, i + 1, ip == inUse, ip == active, ui.checking, !u.autoPick, ip == fastest,
                        sharedHealth == null, latencies.minOrNull(), latencies.maxOrNull(), { c.s3.selectUnlock(ip) }, { c.s3.removeCustom(ip) })
                }
                if (rows.isNotEmpty()) RowDivider()
                AddCustomDns(lang, enabled = u.custom.size < UnlockDnsList.MAX_CUSTOM) { c.s3.addCustom(it) }
            }
            SheetLabel(AndroidStrings.UNLOCK_OPTIONS.t(lang), null)
            SheetCard {
                OptionSwitchRow(AndroidStrings.UNLOCK_AUTO_PICK.t(lang), (if (u.autoPick) AndroidStrings.UNLOCK_AUTO_PICK_HINT else AndroidStrings.UNLOCK_MANUAL_HINT).t(lang), u.autoPick) { c.s3.setAutoPick(it) }
                RowDivider()
                OptionSwitchRow(AndroidStrings.UNLOCK_SHAPING.t(lang), (if (u.shaping) AndroidStrings.UNLOCK_SHAPING_HINT_ON else AndroidStrings.UNLOCK_SHAPING_HINT_OFF).t(lang), u.shaping) { c.s3.setShaping(it) }
                RowDivider()
                Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(col.surfacePill), contentAlignment = Alignment.Center) {
                        Icon(Filled.Code, contentDescription = null, tint = col.textSecondary, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(AndroidStrings.UNLOCK_LIST_TITLE.t(lang), color = col.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Text(when {
                            ui.listBusy -> AndroidStrings.UNLOCK_LIST_REFRESHING.t(lang)
                            settings.unlockList != null && settings.unlockListAt != null -> A(AndroidStrings.UNLOCK_LIST_UPDATED, lang, agoText(settings.unlockListAt!!, System.currentTimeMillis(), lang))
                            else -> AndroidStrings.UNLOCK_LIST_BUILTIN.t(lang)
                        }, color = col.textSecondary, fontSize = 12.sp)
                        when (ui.listResult) {
                            "NOT_PUBLISHED" -> Text(AndroidStrings.UNLOCK_LIST_NOT_PUBLISHED.t(lang), color = col.textSecondary, fontSize = 11.sp)
                            "FAILED" -> Text(AndroidStrings.UNLOCK_LIST_FAILED.t(lang), color = col.statusError, fontSize = 11.sp)
                            else -> Unit
                        }
                    }
                    Box(Modifier.size(40.dp).clip(CircleShape).clickable(enabled = !ui.listBusy) { c.s3.refreshUnlockList() }, contentAlignment = Alignment.Center) {
                        if (ui.listBusy) CircularProgressIndicator(Modifier.size(16.dp), color = col.primary, strokeWidth = 2.dp)
                        else Icon(Filled.Refresh, contentDescription = AndroidStrings.UNLOCK_LIST_REFRESH.t(lang), tint = col.primary, modifier = Modifier.size(20.dp))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp), verticalAlignment = Alignment.Top) {
                Icon(Filled.Info, contentDescription = null, tint = col.textMuted, modifier = Modifier.padding(top = 1.dp).size(16.dp))
                Spacer(Modifier.width(10.dp))
                Text(AndroidStrings.UNLOCK_INFO_ONLY_DNS.t(lang) + " " + S3.UNLOCK_SECURE_DNS_NOTE.t(lang), color = col.textSecondary, fontSize = 12.sp, lineHeight = 16.sp)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onClose) { Text(AndroidStrings.UI_CLOSE.t(lang), color = col.primary) }
            }
        }
    }
}

@Composable
private fun healthStyle(health: ServerHealth, checking: Boolean, hasCheck: Boolean, lang: String): Pair<Color, String> {
    val c = AppTheme.colors
    return when {
        checking && !hasCheck -> c.textMuted to AndroidStrings.UNLOCK_HEALTH_CHECKING.t(lang)
        health == ServerHealth.HEALTHY -> c.statusConnected to AndroidStrings.UNLOCK_HEALTH_HEALTHY.t(lang)
        health == ServerHealth.SLOW -> c.statusWarning to AndroidStrings.UNLOCK_HEALTH_SLOW.t(lang)
        health == ServerHealth.BLOCKED -> c.statusError to AndroidStrings.UNLOCK_HEALTH_BLOCKED.t(lang)
        else -> c.textMuted to AndroidStrings.UNLOCK_HEALTH_UNKNOWN.t(lang)
    }
}

@Composable
private fun InUseCard(lang: String, autoPick: Boolean, inUse: String?, check: ServerCheck?, activeMs: Long?, checking: Boolean, sharedHealth: ServerHealth?) {
    val c = AppTheme.colors
    val ms = activeMs ?: check?.latencyMs?.takeIf { check.usable }
    val (healthColor, healthText) = healthStyle(check?.health ?: ServerHealth.UNKNOWN, checking, check != null, lang)
    Surface(shape = RoundedCornerShape(20.dp), color = c.surfaceCard, border = BorderStroke(1.dp, c.borderSubtle), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(c.surfacePill), contentAlignment = Alignment.Center) {
                Icon(Filled.Public, contentDescription = null, tint = c.primary, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                val mode = (if (autoPick) AndroidStrings.UNLOCK_AUTO_SHORT else AndroidStrings.UNLOCK_MANUAL_SHORT).t(lang)
                Text(A(AndroidStrings.UNLOCK_IN_USE_MODE, lang, mode).let { if (lang == "fa") it else it.uppercase() }, color = c.textSecondary, fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold, letterSpacing = if (lang == "fa") 0.sp else 0.6.sp, maxLines = 1)
                Text(inUse?.let { ltr(it) } ?: "—", color = c.textPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            Column(horizontalAlignment = Alignment.End) {
                if (ms != null) Text(buildAnnotatedString {
                    append("\u2066")
                    withStyle(SpanStyle(fontSize = 19.sp, fontWeight = FontWeight.Bold)) { append(ms.toString()) }
                    withStyle(SpanStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold)) { append(" ms") }
                    append("\u2069")
                }, color = healthColor, maxLines = 1)
                if (check != null || checking) Text(if (sharedHealth != null) A(AndroidStrings.UNLOCK_ALL_SERVERS, lang, healthText) else healthText,
                    color = c.textSecondary, fontSize = 12.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SheetLabel(text: String, trailing: String?) {
    val c = AppTheme.colors
    val fa = LocalLang.current == "fa"
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (fa) text else text.uppercase(), color = c.textSecondary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = if (fa) 0.sp else 0.8.sp,
            modifier = Modifier.weight(1f), maxLines = 1)
        trailing?.let { Text(it, color = c.textMuted, fontSize = 12.sp, maxLines = 1) }
    }
}

@Composable
private fun SheetCard(content: @Composable () -> Unit) {
    val c = AppTheme.colors
    Surface(shape = RoundedCornerShape(20.dp), color = c.surfaceCard, border = BorderStroke(1.dp, c.borderSubtle), modifier = Modifier.fillMaxWidth()) { Column { content() } }
}

@Composable
private fun RowDivider() = Box(Modifier.fillMaxWidth().height(1.dp).background(AppTheme.colors.borderSubtle))

@Composable
private fun OptionSwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = AppTheme.colors
    Row(Modifier.clickable { onChange(!checked) }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = c.textPrimary, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
            Text(detail, color = c.textSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Spacer(Modifier.width(8.dp))
        Switch(checked, onChange, colors = SwitchDefaults.colors(checkedThumbColor = c.onPrimary, checkedTrackColor = c.primary, checkedBorderColor = c.primary,
            uncheckedThumbColor = c.textMuted, uncheckedTrackColor = c.surfaceElevated, uncheckedBorderColor = c.borderMedium))
    }
}

@Composable
private fun SmallTag(text: String, color: Color) {
    Text(text, color = color, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.14f)).padding(horizontal = 5.dp, vertical = 1.dp))
}

@Composable
private fun ServerRow(lang: String, ip: String, custom: Boolean, check: ServerCheck?, rank: Int, selected: Boolean, active: Boolean, checking: Boolean,
                      selectable: Boolean, fastest: Boolean, showHealth: Boolean, minMs: Long?, maxMs: Long?, onSelect: () -> Unit, onRemove: () -> Unit) {
    val c = AppTheme.colors
    val health = check?.health ?: ServerHealth.UNKNOWN
    val blocked = health == ServerHealth.BLOCKED
    val dim by animateFloatAsState(if (blocked && !selected) 0.5f else 1f, label = "unlock_row_alpha")
    val (statusColor, statusText) = healthStyle(health, checking, check != null, lang)
    val latency = check?.latencyMs?.takeIf { !blocked }
    Row(Modifier.fillMaxWidth().alpha(dim).background(if (selected) c.primary.copy(alpha = if (c.isDark) 0.06f else 0.05f) else Color.Transparent)
        .then(if (selectable) Modifier.clickable(onClick = onSelect) else Modifier)
        .padding(start = 12.dp, end = if (custom) 4.dp else 14.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(if (selected) c.primaryContainer.copy(alpha = 0.6f) else c.surfaceElevated), contentAlignment = Alignment.Center) {
            if (selected) Icon(Filled.Check, contentDescription = null, tint = c.primary, modifier = Modifier.size(19.dp))
            else Text(rank.toString(), color = c.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ltr(ip), color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                if (custom) { Spacer(Modifier.width(6.dp)); SmallTag(AndroidStrings.UNLOCK_CUSTOM_BADGE.t(lang), c.primary) }
                if (check?.shape != null && !blocked) { Spacer(Modifier.width(6.dp)); SmallTag(AndroidStrings.UNLOCK_SHAPED_BADGE.t(lang), c.statusWarning) }
                if (check?.tcp == true && !blocked) { Spacer(Modifier.width(6.dp)); SmallTag("TCP", c.textSecondary) }
            }
            Text(when {
                latency != null && fastest -> A(AndroidStrings.UNLOCK_LATENCY_FASTEST, lang, latency)
                latency != null -> A(AndroidStrings.UNLOCK_LATENCY_MS, lang, latency)
                else -> "—"
            }, color = c.textSecondary, fontSize = 12.sp)
        }
        if (active) {
            Text(AndroidStrings.UNLOCK_IN_USE.t(lang), color = c.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(c.surfacePill).padding(horizontal = 10.dp, vertical = 4.dp))
            Spacer(Modifier.width(10.dp))
        }
        if (showHealth || blocked || check == null) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
            Spacer(Modifier.width(6.dp))
            Text(statusText, color = statusColor, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            if (latency != null) Spacer(Modifier.width(10.dp))
        }
        if (latency != null) {
            val span = (maxMs ?: latency) - (minMs ?: latency)
            val fraction = if (span <= 0L) 0.6f else 0.2f + 0.6f * ((maxMs ?: latency) - latency).toFloat() / span
            Box(Modifier.width(48.dp).height(5.dp).clip(RoundedCornerShape(3.dp)).background(c.surfacePill)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).clip(RoundedCornerShape(3.dp)).background(if (selected) c.primary else statusColor))
            }
        }
        if (custom) Box(Modifier.size(34.dp).clip(CircleShape).clickable(onClick = onRemove), contentAlignment = Alignment.Center) {
            Icon(Rounded.Close, contentDescription = A(AndroidStrings.UNLOCK_REMOVE, lang, ip), tint = c.textMuted, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun AddCustomDns(lang: String, enabled: Boolean, onAdd: (String) -> UnlockDnsList.CustomResult) {
    val c = AppTheme.colors
    var editing by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val full = A(AndroidStrings.UNLOCK_CUSTOM_FULL, lang, UnlockDnsList.MAX_CUSTOM)
    if (!editing) {
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { editing = true; error = null }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).border(1.dp, if (enabled) c.borderMedium else c.borderSubtle, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                Icon(Filled.Add, contentDescription = null, tint = if (enabled) c.primary else c.textMuted, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(12.dp))
            Text(if (enabled) AndroidStrings.UNLOCK_ADD_CUSTOM.t(lang) else full, color = if (enabled) c.primary else c.textMuted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
        return
    }
    Column(Modifier.fillMaxWidth().padding(12.dp)) {
        LtrField {
            OutlinedTextField(input, { input = it.filter { ch -> ch.isDigit() || ch == '.' }.take(15); error = null }, Modifier.fillMaxWidth(),
                placeholder = { Text(AndroidStrings.UNLOCK_CUSTOM_HINT.t(lang), fontSize = 13.sp) }, isError = error != null,
                supportingText = error?.let { m -> @Composable { Text(m, fontSize = 11.sp) } }, singleLine = true, shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.primary, unfocusedBorderColor = c.borderMedium, focusedTextColor = c.textPrimary,
                    unfocusedTextColor = c.textPrimary, cursorColor = c.primary))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { editing = false; input = ""; error = null }) { Text(AndroidStrings.UNLOCK_CANCEL.t(lang), color = c.textSecondary) }
            TextButton(onClick = {
                when (onAdd(input)) {
                    is UnlockDnsList.CustomResult.Added -> { editing = false; input = ""; error = null }
                    UnlockDnsList.CustomResult.Invalid -> error = AndroidStrings.UNLOCK_CUSTOM_INVALID.t(lang)
                    UnlockDnsList.CustomResult.Duplicate -> error = AndroidStrings.UNLOCK_CUSTOM_DUPLICATE.t(lang)
                    UnlockDnsList.CustomResult.Full -> error = full
                }
            }, enabled = input.isNotBlank()) { Text(AndroidStrings.UNLOCK_CUSTOM_ADD.t(lang), color = c.primary, fontWeight = FontWeight.SemiBold) }
        }
    }
}

/** Text fields with addresses, keys and links stay left-to-right in the Persian layout. */
@Composable
fun LtrField(content: @Composable () -> Unit) =
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) { content() }
