package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.hub.FreeNode
import com.drfxai.maximus.core.hub.FreeSort
import com.drfxai.maximus.core.hub.NodeHealth
import com.drfxai.maximus.core.hub.NodeTraits
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled
import com.drfxai.maximus.desktop.ui.icons.Filled
import java.util.Locale

/*
 * VIP (the Android ui/vip VipContent, gold on black) and Free configs (ui/freeconfigs), drawn with the LAB component
 * set both Android screens share. The servers are subscription configs; each test is a real request through it.
 */

val DarkVipColors = LabColors(
    true, Color(0xFF07070A), Color(0xFF5A4318), Color(0xFF121217), Color(0xFF1E1E26), Color(0x14FFFFFF), Color(0x0FFFFFFF),
    Color(0xFFF6F3EC), Color(0xFFA19D94), Color(0xFF6B6860),
    Color(0xFFD4A651), Color(0xFF9C7230), Color(0xFF1A1205), Color(0x26D4A651),
    Color(0xFF4ADE80), Color(0xFFFBBF24), Color(0xFFF87171), Color(0xFF60A5FA))

val LightVipColors = LabColors(
    false, Color(0xFFFBF8F1), Color(0xFFF0DDB0), Color(0xFFFFFFFF), Color(0xFFF5EEDF), Color(0x1F8A6220), Color(0x148A6220),
    Color(0xFF1D1A14), Color(0xFF6E675A), Color(0xFFA39A88),
    Color(0xFFB8862F), Color(0xFF8A6220), Color(0xFF1A1205), Color(0x1FB8862F),
    Color(0xFF16A34A), Color(0xFFD97706), Color(0xFFDC2626), Color(0xFF2563EB))

private fun shine(c: LabColors) = if (c.dark) Color(0xFFF7DFA0) else Color(0xFFE9C46A)
private fun gold(c: LabColors) = Brush.linearGradient(listOf(shine(c), c.accent, c.accent2))
private fun Modifier.labCard(c: LabColors, corner: Dp = 18.dp) = clip(RoundedCornerShape(corner)).background(c.card).border(1.dp, c.stroke, RoundedCornerShape(corner))

private fun countryName(code: String?, lang: String): String? = code?.takeIf { it.length == 2 }?.let { Locale("", it).getDisplayCountry(Locale(lang)).takeIf { n -> n.isNotBlank() && n != it } }

@Composable
private fun SquareButton(c: LabColors, icon: ImageVector, busy: Boolean = false, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(c.card).border(1.dp, c.stroke, RoundedCornerShape(12.dp)).clickable(enabled = !busy, onClick = onClick),
        contentAlignment = Alignment.Center) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = c.accent, strokeWidth = 2.dp) else Icon(icon, null, tint = c.text, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun Tag(text: String, fg: Color, bg: Color, icon: ImageVector? = null) {
    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(bg).padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, tint = fg, modifier = Modifier.size(11.dp)); Spacer(Modifier.width(3.dp)) }
        LabText(text, fg, 10.5.sp, FontWeight.SemiBold, letterSpacing = 0.2.sp, maxLines = 1)
    }
}

@Composable
private fun Flag(c: LabColors, country: String?, fallback: ImageVector) {
    val flag = NodeTraits.flag(country).ifEmpty { null }
    Box(Modifier.size(40.dp).clip(CircleShape).background(c.cardAlt).border(1.5.dp, c.accent.copy(alpha = 0.6f), CircleShape), contentAlignment = Alignment.Center) {
        if (flag != null) Text(flag, fontSize = 22.sp, textAlign = TextAlign.Center) else Icon(fallback, null, tint = c.accent, modifier = Modifier.size(20.dp))
    }
}

private const val EXCELLENT_MS = 150L

@Composable
private fun healthWord(n: FreeNode, lang: String) = when (n.health) {
    NodeHealth.FAST -> if ((n.latencyMs ?: Long.MAX_VALUE) <= EXCELLENT_MS) AndroidStrings.UI_EXCELLENT.t(lang) else AndroidStrings.UI_FAST.t(lang)
    NodeHealth.SLOW -> AndroidStrings.UI_SLOW.t(lang); NodeHealth.OFFLINE -> AndroidStrings.UI_OFFLINE_2.t(lang); NodeHealth.QUEUED -> AndroidStrings.UI_QUEUED.t(lang)
}

@Composable
private fun NodeRow(c: LabColors, node: FreeNode, best: Boolean, last: Boolean, lang: String, testing: Boolean, fallback: ImageVector, onClick: () -> Unit) {
    val healthColor = when (node.health) { NodeHealth.FAST -> c.good; NodeHealth.SLOW -> c.okay; NodeHealth.OFFLINE -> c.bad; NodeHealth.QUEUED -> c.text3 }
    Column {
        Row(Modifier.fillMaxWidth().background(if (best) Brush.horizontalGradient(listOf(c.accentSoft, Color.Transparent)) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent)))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Flag(c, node.country, fallback)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LabText(countryName(node.country, lang) ?: node.node.name.ifBlank { "VIP" }, c.text, 15.5.sp, FontWeight.SemiBold, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    if (best) {
                        Spacer(Modifier.width(7.dp))
                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(gold(c)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                            LabText(AndroidStrings.UI_BEST.t(lang), c.onAccent, 10.sp, FontWeight.ExtraBold, letterSpacing = 0.8.sp, maxLines = 1)
                        }
                    }
                }
                Spacer(Modifier.height(5.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    val secure = node.secureLabel
                    if (secure != null) Tag(secure, c.good, c.good.copy(alpha = 0.13f), Filled.Lock) else Tag(AndroidStrings.UI_UNENCRYPTED.t(lang), c.okay, c.okay.copy(alpha = 0.14f), Filled.Warning)
                    (listOf(node.protocol) + node.tags).filter { it != secure }.distinct().take(2).forEach { Tag(it, c.text2, c.cardAlt) }
                    node.sites.sorted().forEach { Tag(it, c.info, c.info.copy(alpha = 0.12f)) }
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(horizontalAlignment = Alignment.End) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (testing) CircularProgressIndicator(Modifier.size(10.dp), color = c.accent, strokeWidth = 1.5.dp) else Box(Modifier.size(7.dp).clip(CircleShape).background(healthColor))
                    Spacer(Modifier.width(6.dp))
                    LabText(node.latencyMs?.let { ltr("$it ms") } ?: "—", c.text, 15.sp, FontWeight.Bold, maxLines = 1)
                }
                Spacer(Modifier.height(3.dp))
                LabText(healthWord(node, lang), c.text2, 11.5.sp, maxLines = 1)
            }
        }
        if (!last) Box(Modifier.fillMaxWidth().height(1.dp).background(c.divider))
    }
}

@Composable
private fun EmptyCard(c: LabColors, title: String, body: String, busy: Boolean = false, action: String? = null, onAction: () -> Unit = {}) {
    Column(Modifier.padding(top = 4.dp).fillMaxWidth().labCard(c).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (busy) { CircularProgressIndicator(Modifier.size(24.dp), color = c.accent, strokeWidth = 2.5.dp); Spacer(Modifier.height(12.dp)) }
        LabText(title, c.text, 16.sp, FontWeight.SemiBold, maxLines = 1)
        Spacer(Modifier.height(6.dp))
        LabText(body, c.text2, 13.sp, maxLines = 4, lineHeight = 19.sp)
        if (action != null) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.clip(RoundedCornerShape(12.dp)).background(gold(c)).clickable(onClick = onAction).padding(horizontal = 18.dp, vertical = 10.dp)) {
                LabText(action, c.onAccent, 14.sp, FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Stat(c: LabColors, value: String, unit: String, label: String, modifier: Modifier) {
    Column(modifier) {
        Row(verticalAlignment = Alignment.Bottom) {
            LabText(value, c.text, 22.sp, FontWeight.ExtraBold, letterSpacing = (-0.5).sp, maxLines = 1)
            if (unit.isNotEmpty()) { Spacer(Modifier.width(3.dp)); LabText(unit, c.text2, 12.sp, FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(bottom = 3.dp)) }
        }
        LabText(label, c.text2, 12.sp, maxLines = 1)
    }
}

@Composable
private fun SectionHead(c: LabColors, title: String, testing: Boolean, lang: String, onTest: () -> Unit, onStop: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 22.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        LabText(title, c.text2, 12.sp, FontWeight.SemiBold, letterSpacing = if (lang == "fa") 0.sp else 1.sp, maxLines = 1, modifier = Modifier.weight(1f))
        if (!testing) Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onTest).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            LabText(AndroidStrings.UI_TEST_ALL.t(lang), c.accent, 13.sp, FontWeight.SemiBold, maxLines = 1)
            Icon(AutoMirroredFilled.KeyboardArrowRight, null, tint = c.accent, modifier = Modifier.size(15.dp))
        } else Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onStop).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(12.dp), color = c.accent, strokeWidth = 1.5.dp)
            Spacer(Modifier.width(6.dp))
            LabText(AndroidStrings.UI_TESTING_4.t(lang), c.accent, 13.sp, FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@Composable
private fun Dock(c: LabColors, best: FreeNode, title: String, lang: String, connected: Boolean, modifier: Modifier, onConnect: () -> Unit) {
    Box(modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, c.bg, c.bg))).padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 14.dp),
        contentAlignment = Alignment.Center) {
        Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().height(60.dp).clip(RoundedCornerShape(18.dp)).background(gold(c)).clickable(onClick = onConnect).padding(start = 20.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                LabText(if (connected) AndroidStrings.UI_DISCONNECT_2.t(lang) else title, c.onAccent, 16.sp, FontWeight.ExtraBold, maxLines = 1)
                LabText(listOfNotNull(countryName(best.country, lang), "${best.protocol} ${best.secureLabel.orEmpty()}".trim(), best.latencyMs?.let { ltr("$it ms") }).joinToString(" · "),
                    c.onAccent.copy(alpha = 0.72f), 12.sp, maxLines = 1)
            }
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(c.onAccent.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(Filled.PowerSettingsNew, null, tint = c.onAccent, modifier = Modifier.size(22.dp))
            }
        }
    }
}

/** VIP: the MAXIMUS VIP subscription, tested on this network, with Connect VIP on the fastest server. */
@Composable
fun VipScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val col = if (com.example.ui.theme.AppTheme.colors.isDark) DarkVipColors else LightVipColors
    val book by c.book.collectAsState()
    val syncing by c.s3.vipSyncing.collectAsState()
    val error by c.s3.vipError.collectAsState()
    val listTesting by c.s3.listTesting.collectAsState()
    val testingIds by c.testing.collectAsState()
    val status by c.status.collectAsState()
    val sub = book.subscriptions.firstOrNull { it.url == com.drfxai.maximus.core.hub.VipSubscription.URL }
    LaunchedEffect(Unit) { if (sub == null || (sub.lastUpdatedAt ?: 0L) + 360 * 60_000L < System.currentTimeMillis()) c.s3.refreshVip() }
    val nodes = book.nodes.filter { it.subscriptionId == sub?.id }.map(FreeNode::of)
    val rows = FreeNode.rows(nodes)
    val best = nodes.filter { it.online }.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
    val connectedHere = status?.state == TunnelState.CONNECTED && nodes.any { "node:${it.node.id}" == status?.current }
    Box(Modifier.fillMaxSize().background(col.bg).background(Brush.radialGradient(listOf(col.glow.copy(alpha = if (col.dark) 0.55f else 0.6f), Color.Transparent), radius = 950f, center = Offset(540f, -160f)))) {
        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = if (best != null) 120.dp else 32.dp)) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SquareButton(col, AutoMirroredFilled.ArrowBack, onClick = onBack)
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.clip(CircleShape).background(gold(col)).padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Filled.WorkspacePremium, null, tint = col.onAccent, modifier = Modifier.size(15.dp)); Spacer(Modifier.width(5.dp))
                        LabText("VIP", col.onAccent, 12.sp, FontWeight.Bold, letterSpacing = 1.5.sp, maxLines = 1)
                    }
                    Spacer(Modifier.weight(1f))
                    SquareButton(col, Filled.Refresh, busy = syncing) { c.s3.refreshVip() }
                }
                Column(Modifier.padding(start = 4.dp, top = 8.dp, bottom = 18.dp)) {
                    Text("MAXIMUS VIP", maxLines = 1, style = TextStyle(brush = gold(col), fontFamily = MaximusFont, fontSize = 30.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = (-0.6).sp))
                    Spacer(Modifier.height(4.dp))
                    LabText(AndroidStrings.UI_PRIVATE_SERVERS_TESTED_ON_YOUR.t(lang), col.text2, 14.sp)
                }
                when {
                    nodes.isEmpty() && syncing -> EmptyCard(col, AndroidStrings.UI_OPENING_VIP.t(lang), AndroidStrings.UI_GETTING_THE_VIP_SERVERS.t(lang), busy = true)
                    nodes.isEmpty() -> EmptyCard(col, AndroidStrings.UI_NO_VIP_SERVERS_YET.t(lang), error ?: S3.VIP_EMPTY_BODY.t(lang), action = AndroidStrings.UI_TRY_AGAIN.t(lang)) { c.s3.refreshVip() }
                    else -> {
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Brush.linearGradient(listOf(col.cardAlt, col.card)))
                            .border(1.dp, col.accent.copy(alpha = 0.4f), RoundedCornerShape(22.dp)).padding(18.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(gold(col)), contentAlignment = Alignment.Center) {
                                    Icon(Filled.Verified, null, tint = col.onAccent, modifier = Modifier.size(24.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    LabText(AndroidStrings.UI_PRIVATE_NETWORK.t(lang), col.text, 16.sp, FontWeight.Bold, maxLines = 1)
                                    LabText(String.format(S3.VIP_HAND_PICKED.t(lang), nodes.size), col.text2, 12.5.sp, maxLines = 1)
                                }
                                val tint = if (connectedHere) col.good else col.accent
                                Row(Modifier.clip(RoundedCornerShape(9.dp)).background(tint.copy(alpha = 0.13f)).padding(start = 7.dp, end = 9.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (connectedHere) Filled.Check else Filled.Shield, null, tint = tint, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(5.dp))
                                    LabText((if (connectedHere) AndroidStrings.UI_PROTECTED else AndroidStrings.UI_PRIVATE).t(lang), tint, 11.5.sp, FontWeight.SemiBold, maxLines = 1)
                                }
                            }
                            Spacer(Modifier.height(16.dp)); Box(Modifier.fillMaxWidth().height(1.dp).background(col.divider)); Spacer(Modifier.height(14.dp))
                            Row {
                                Stat(col, best?.latencyMs?.toString() ?: "—", if (best != null) "ms" else "", S3.BEST_PING.t(lang), Modifier.weight(1f))
                                Stat(col, "${nodes.count { it.online }}", "/ ${nodes.size}", S3.ONLINE.t(lang), Modifier.weight(1f))
                                Stat(col, "${nodes.count { it.secureLabel != null }}", "/ ${nodes.size}", S3.ENCRYPTED.t(lang), Modifier.weight(1f))
                            }
                        }
                        Row(Modifier.padding(top = 12.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Feature(col, Filled.Lock, AndroidStrings.UI_CURATED.t(lang), AndroidStrings.UI_BY_MAXIMUS.t(lang), Modifier.weight(1f))
                            Feature(col, Filled.Bolt, AndroidStrings.UI_LIVE_TEST.t(lang), AndroidStrings.UI_YOUR_NETWORK.t(lang), Modifier.weight(1f))
                            Feature(col, Filled.Sync, AndroidStrings.UI_AUTO_SYNC.t(lang), AndroidStrings.UI_EVERY_6_H.t(lang), Modifier.weight(1f))
                        }
                        error?.let { m -> Notice(col, m) }
                        SectionHead(col, String.format(AndroidStrings.UI_VIP_SERVERS.t(lang), nodes.size), listTesting == "vip", lang, { c.s3.testList("vip", nodes.map { it.node }) }, { c.s3.stopListTest() })
                        Column(Modifier.fillMaxWidth().labCard(col)) {
                            rows.forEachIndexed { i, n -> NodeRow(col, n, n == best, i == rows.lastIndex, lang, n.node.id in testingIds, Filled.WorkspacePremium) { c.connectNode(n.node.id) } }
                        }
                    }
                }
            }
        }
        if (best != null) Dock(col, best, AndroidStrings.UI_CONNECT_VIP.t(lang), lang, connectedHere, Modifier.align(Alignment.BottomCenter)) {
            if (connectedHere) c.disconnect() else c.connectNode(best.node.id)
        }
    }
}

@Composable
private fun Feature(c: LabColors, icon: ImageVector, title: String, body: String, modifier: Modifier) {
    Row(modifier.labCard(c, 14.dp).padding(horizontal = 9.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = c.accent, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(7.dp))
        Column { LabText(title, c.text, 12.sp, FontWeight.SemiBold, maxLines = 1); LabText(body, c.text2, 11.sp, maxLines = 1) }
    }
}

@Composable
private fun Notice(c: LabColors, text: String) {
    Row(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.okay.copy(alpha = 0.12f)).padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Filled.Warning, null, tint = c.okay, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(8.dp))
        LabText(text, c.text, 12.5.sp, maxLines = 3)
    }
}

@Composable
private fun FilterChip(c: LabColors, text: String, selected: Boolean, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(10.dp)).background(if (selected) c.accentSoft else c.card).border(1.dp, if (selected) c.accent.copy(alpha = 0.5f) else c.stroke, RoundedCornerShape(10.dp))
        .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 7.dp)) {
        LabText(text, if (selected) c.accent else c.text2, 12.5.sp, FontWeight.SemiBold, maxLines = 1)
    }
}

/** Free configs: the signed MAXIMUS Free list (signature and hash checked), tested here, filtered and sorted. */
@Composable
fun FreeConfigsScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val col = labColors
    val book by c.book.collectAsState()
    val settings by c.settings.collectAsState()
    val syncing by c.s3.freeSyncing.collectAsState()
    val error by c.s3.freeError.collectAsState()
    val listTesting by c.s3.listTesting.collectAsState()
    val progress by c.s3.listProgress.collectAsState()
    val testingIds by c.testing.collectAsState()
    val status by c.status.collectAsState()
    var sort by remember { mutableStateOf(FreeSort.FASTEST) }
    var protocol by remember { mutableStateOf<String?>(null) }
    var site by remember { mutableStateOf<String?>(null) }
    val available = c.s3.freeAvailable()
    val sub = book.subscriptions.firstOrNull { com.drfxai.maximus.core.hub.FreeConfigList.isList(it.url) }
    LaunchedEffect(available, settings.freeConfigs) {
        if (available && settings.freeConfigs && (sub == null || (sub.lastUpdatedAt ?: 0L) + 360 * 60_000L < System.currentTimeMillis())) c.s3.refreshFree()
    }
    val all = book.nodes.filter { it.subscriptionId == sub?.id }.map(FreeNode::of)
    val shown = FreeNode.rows(all.filter { (protocol == null || it.protocol == protocol) && (site == null || site in it.sites) }, sort)
    val best = all.filter { it.online }.minByOrNull { it.latencyMs ?: Long.MAX_VALUE }
    val connectedHere = status?.state == TunnelState.CONNECTED && all.any { "node:${it.node.id}" == status?.current }
    Box(Modifier.fillMaxSize().background(col.bg)) {
        Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(bottom = if (best != null) 110.dp else 32.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SquareButton(col, AutoMirroredFilled.ArrowBack, onClick = onBack)
                    Spacer(Modifier.weight(1f))
                    if (available && settings.freeConfigs) SquareButton(col, Filled.Refresh, busy = syncing) { c.s3.refreshFree() }
                }
                TitleBar(col, com.drfxai.maximus.core.hub.FreeConfigList.NAME, S3.FREE_SUBTITLE.t(lang))
                when {
                    !available -> Box(Modifier.padding(horizontal = 16.dp)) { EmptyCard(col, S3.FREE_OFF_TITLE.t(lang), S3.FREE_UNSIGNED_BUILD.t(lang)) }
                    !settings.freeConfigs -> Box(Modifier.padding(horizontal = 16.dp)) { EmptyCard(col, S3.FREE_OFF_TITLE.t(lang), S3.FREE_OFF_BODY.t(lang), action = S3.TURN_ON.t(lang)) { c.updateSettings { it.copy(freeConfigs = true) } } }
                    all.isEmpty() && syncing -> Box(Modifier.padding(horizontal = 16.dp)) { EmptyCard(col, S3.FREE_LOADING.t(lang), S3.FREE_VERIFYING.t(lang), busy = true) }
                    all.isEmpty() -> Box(Modifier.padding(horizontal = 16.dp)) { EmptyCard(col, S3.FREE_EMPTY.t(lang), error ?: S3.FREE_EMPTY_BODY.t(lang), action = AndroidStrings.UI_TRY_AGAIN.t(lang)) { c.s3.refreshFree() } }
                    else -> {
                        Panel(col) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Filled.VerifiedUser, null, tint = col.good, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    LabText(S3.FREE_VERIFIED.t(lang), col.text, 14.sp, FontWeight.SemiBold, maxLines = 1)
                                    LabText(sub?.lastUpdatedAt?.let { String.format(AndroidStrings.UI_UPDATED_AGO.t(lang), agoText(it, System.currentTimeMillis(), lang)) } ?: AndroidStrings.UI_NOT_UPDATED_YET.t(lang), col.text2, 12.sp, maxLines = 1)
                                }
                                Badge("${all.count { it.online }}/${all.size}", col.good)
                            }
                            Hairline(col)
                            Row(Modifier.padding(14.dp)) {
                                Stat(col, "${all.count { it.health == NodeHealth.FAST }}", "", AndroidStrings.UI_FAST.t(lang), Modifier.weight(1f))
                                Stat(col, "${all.count { it.health == NodeHealth.SLOW }}", "", AndroidStrings.UI_SLOW.t(lang), Modifier.weight(1f))
                                Stat(col, "${all.count { it.health == NodeHealth.OFFLINE }}", "", AndroidStrings.UI_OFFLINE_2.t(lang), Modifier.weight(1f))
                                Stat(col, "${all.count { it.health == NodeHealth.QUEUED }}", "", AndroidStrings.UI_QUEUED.t(lang), Modifier.weight(1f))
                            }
                            AnimatedVisibility(listTesting == "free") {
                                Column(Modifier.padding(horizontal = 14.dp).padding(bottom = 12.dp)) {
                                    LabText(String.format(S3.TESTED_OF.t(lang), progress.first, progress.second), col.text2, 12.sp, maxLines = 1)
                                    Spacer(Modifier.height(6.dp))
                                    Meter(col, if (progress.second > 0) progress.first.toFloat() / progress.second else 0f, col.accent, Modifier.fillMaxWidth())
                                }
                            }
                        }
                        error?.let { Box(Modifier.padding(horizontal = 16.dp)) { Notice(col, it) } }
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FreeSort.entries.forEach { s -> FilterChip(col, when (s) { FreeSort.FASTEST -> S3.SORT_FASTEST; FreeSort.STABLE -> S3.SORT_STABLE; FreeSort.COUNTRY -> S3.SORT_COUNTRY }.t(lang), sort == s) { sort = s } }
                            Box(Modifier.width(1.dp).height(28.dp).background(col.divider))
                            FilterChip(col, S3.ALL.t(lang), protocol == null) { protocol = null }
                            all.map { it.protocol }.distinct().sorted().forEach { p -> FilterChip(col, p, protocol == p) { protocol = if (protocol == p) null else p } }
                            Box(Modifier.width(1.dp).height(28.dp).background(col.divider))
                            com.drfxai.maximus.core.hub.FreeConfigList.SITE_TAGS.forEach { t -> FilterChip(col, t, site == t) { site = if (site == t) null else t } }
                        }
                        Box(Modifier.padding(horizontal = 12.dp)) {
                            SectionHead(col, String.format(S3.SERVERS_N.t(lang), shown.size), listTesting == "free", lang, { c.s3.testList("free", shown.map { it.node }) }, { c.s3.stopListTest() })
                        }
                        Panel(col) { shown.forEachIndexed { i, n -> NodeRow(col, n, n == best, i == shown.lastIndex, lang, n.node.id in testingIds, Filled.Public) { c.connectNode(n.node.id) } } }
                        Footnote(col, S3.FREE_FOOTNOTE.t(lang))
                    }
                }
            }
        }
        if (best != null && settings.freeConfigs && available) Dock(col, best, S3.CONNECT_FASTEST.t(lang), lang, connectedHere, Modifier.align(Alignment.BottomCenter)) {
            if (connectedHere) c.disconnect() else c.connectNode(best.node.id)
        }
    }
}
