package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.modes.GhostRiderView
import com.drfxai.maximus.core.modes.OperatingMode
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme

/*
 * The Android Home mode switcher (Daily / Unlock / GOD / Trade / Ghost), the GOD cascade panel with its two tools, the
 * Trade fixed-exit card and the Ghost Rider dashboard, drawn as in app/.../ui/home/HomeScreen.kt and ui/ghost.
 */

fun modeTitle(m: OperatingMode, lang: String) = when (m) {
    OperatingMode.DAILY -> AndroidStrings.MODE_DAILY_TITLE; OperatingMode.UNLOCK -> AndroidStrings.MODE_UNLOCK_TITLE
    OperatingMode.GOD -> AndroidStrings.MODE_GOD_TITLE; OperatingMode.TRADE -> AndroidStrings.MODE_TRADE_TITLE; OperatingMode.GHOST -> AndroidStrings.MODE_GHOST_TITLE
}.t(lang)

fun modeSubtitle(m: OperatingMode, lang: String) = when (m) {
    OperatingMode.DAILY -> AndroidStrings.MODE_DAILY_SUBTITLE.t(lang); OperatingMode.UNLOCK -> AndroidStrings.UNLOCK_MODE_SUBTITLE.t(lang)
    OperatingMode.GOD -> AndroidStrings.MODE_GOD_SUBTITLE.t(lang); OperatingMode.TRADE -> AndroidStrings.MODE_TRADE_SUBTITLE.t(lang)
    OperatingMode.GHOST -> S3.MODE_GHOST_SUBTITLE.t(lang)
}

/** The mode card: header (icon, title, subtitle; opens the Unlock sheet in Unlock mode) and the segmented switch. */
@Composable
fun ModeSwitchCard(c: AppController, lang: String, onOpenUnlock: () -> Unit, onOpenChat: () -> Unit, onOpenBrowser: () -> Unit) {
    val settings by c.settings.collectAsState()
    val status by c.status.collectAsState()
    val col = AppTheme.colors
    val mode = settings.operatingMode
    val god = mode == OperatingMode.GOD
    val accent = when (mode) { OperatingMode.GOD -> Color(0xFFFF5252); OperatingMode.GHOST -> Color(0xFF7C5CFF); else -> col.primary }
    val bg by animateColorAsState(if (god) Color(0xFF2E0F16) else col.surfaceElevated.copy(alpha = 0.5f), label = "modeBg")
    val border by animateColorAsState(if (god) Color(0xFFE53935).copy(alpha = 0.6f) else col.borderSubtle, label = "modeBorder")
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = bg, border = BorderStroke(1.dp, border)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = mode == OperatingMode.UNLOCK, onClick = onOpenUnlock),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    if (mode == OperatingMode.UNLOCK) UnlockKeyShieldIcon(accent, 19.dp)
                    else Icon(when (mode) { OperatingMode.GOD, OperatingMode.GHOST -> Filled.Shield; OperatingMode.TRADE -> Filled.Lock; else -> Filled.Bolt },
                        contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(modeTitle(mode, lang), fontWeight = FontWeight.Bold, fontSize = 13.5.sp, color = if (god) Color(0xFFFFEBEE) else col.textPrimary)
                    Text(modeSubtitle(mode, lang), fontSize = 10.5.sp, color = if (god) Color(0xFFFFCDD2).copy(alpha = 0.8f) else col.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (mode == OperatingMode.UNLOCK) ForwardChevron()
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(11.dp)).background(col.surfaceInput).border(1.dp, col.borderSubtle, RoundedCornerShape(11.dp)).padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                listOf(OperatingMode.DAILY to "Daily", OperatingMode.UNLOCK to "Unlock", OperatingMode.GOD to "GOD", OperatingMode.TRADE to "Trade", OperatingMode.GHOST to "Ghost")
                    .forEach { (m, label) ->
                        val selected = m == mode
                        val chipBg by animateColorAsState(if (selected) col.surfaceCardHighlight else Color.Transparent, label = "modeChip")
                        Box(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(chipBg).clickable(enabled = !selected) { c.setOperatingMode(m) }.padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center) {
                            Text(label, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) col.textPrimary else col.textMuted, maxLines = 1)
                        }
                    }
            }
            AnimatedVisibility(god, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column {
                    Spacer(Modifier.height(10.dp))
                    Surface(shape = RoundedCornerShape(8.dp), color = Color(0xFF1A0A0F), border = BorderStroke(1.dp, Color(0xFFE53935).copy(alpha = 0.3f)), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(AndroidStrings.UI_CASCADE_FAILOVER_LADDER.t(lang), fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFF8A80), letterSpacing = 0.5.sp)
                                Text(AndroidStrings.GOD_BRIDGES_MESH_UNAVAILABLE.t(lang), fontSize = 9.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFCC80))
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(AndroidStrings.GOD_LADDER_STEPS.t(lang), fontSize = 11.sp, fontWeight = FontWeight.Medium, color = Color(0xFFE0E0E0))
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GodTool(Modifier.weight(1f), Filled.Lock, AndroidStrings.GOD_SECRET_CHAT_PREVIEW.t(lang), Color(0xFF7B1FA2), onOpenChat)
                        GodTool(Modifier.weight(1f), Filled.Public, AndroidStrings.UI_HARDENED_BROWSER.t(lang), Color(0xFF00796B), onOpenBrowser)
                    }
                }
            }
            if (status?.state == TunnelState.CONNECTED && status?.mode == com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK && mode != OperatingMode.UNLOCK ||
                status?.state == TunnelState.CONNECTED && mode == OperatingMode.UNLOCK && status?.mode != com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK) {
                Spacer(Modifier.height(8.dp))
                Text(S3.MODE_APPLIES_NEXT.t(lang), color = col.textMuted, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun GodTool(modifier: Modifier, icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, color: Color, onClick: () -> Unit) {
    Row(modifier.height(36.dp).clip(RoundedCornerShape(10.dp)).background(color).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, fontSize = 11.sp, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Trade mode: the pinned exit, the steadiest configs to pin, and Connect — fixed exit. */
@Composable
fun TradeModeCard(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    val status by c.status.collectAsState()
    val col = AppTheme.colors
    val pinned = book.nodes.firstOrNull { it.id == settings.tradePin }
    val connected = status?.state == TunnelState.CONNECTED
    val steady = book.nodes.filter { it.lastTestOk == true && it.id != settings.tradePin }.sortedBy { it.lastLatencyMs ?: Long.MAX_VALUE }.take(3)
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = col.surfaceCard, border = BorderStroke(1.dp, col.borderSubtle)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.Lock, contentDescription = null, tint = col.textSecondary, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(6.dp))
                Text(AndroidStrings.UI_TRADE_FIXED_EXIT.t(lang), fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp, color = col.textSecondary)
                Spacer(Modifier.weight(1f))
                if (connected) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(col.statusConnected)); Spacer(Modifier.width(5.dp))
                    Text(AndroidStrings.UI_LOCKED.t(lang), fontSize = 11.sp, fontWeight = FontWeight.Medium, color = col.statusConnected)
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(pinned?.name ?: S3.TRADE_NO_PIN.t(lang), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = col.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Text(pinned?.let { ltr("${it.server}:${it.port}") } ?: S3.TRADE_PICK_HINT.t(lang), fontSize = 12.5.sp,
                fontFamily = if (pinned != null) FontFamily.Monospace else FontFamily.Default, color = col.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(12.dp))
            Text(AndroidStrings.UI_YOUR_EXIT_IP_LOCATION_AND.t(lang), fontSize = 12.sp, color = col.textSecondary, lineHeight = 17.sp)
            val candidates = if (pinned == null) book.nodes.sortedBy { if (it.lastTestOk == true) it.lastLatencyMs ?: Long.MAX_VALUE else Long.MAX_VALUE }.take(3) else steady
            if (candidates.isNotEmpty()) {
                Spacer(Modifier.height(14.dp)); Box(Modifier.fillMaxWidth().height(1.dp).background(col.borderSubtle)); Spacer(Modifier.height(12.dp))
                Text(AndroidStrings.UI_STEADIEST_EXITS_TO_PIN.t(lang), fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp, color = col.textSecondary)
                Spacer(Modifier.height(6.dp))
                candidates.forEachIndexed { i, n ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(col.borderSubtle))
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { c.updateSettings { it.copy(tradePin = n.id) } }.padding(vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(n.name, fontSize = 14.sp, color = col.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Text(nodeTestText(n, lang), fontSize = 12.sp, color = col.textSecondary, maxLines = 1)
                        Spacer(Modifier.width(8.dp))
                        Icon(Filled.Tag, contentDescription = S3.TRADE_PIN.t(lang), tint = col.primary, modifier = Modifier.size(16.dp))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (pinned != null) col.primary else col.surfaceElevated)
                .clickable(enabled = pinned != null) { if (connected) c.disconnect() else c.connect() },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.Lock, contentDescription = null, tint = if (pinned != null) col.onPrimary else col.textMuted, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(7.dp))
                Text(if (connected) AndroidStrings.UI_EXIT_LOCKED.t(lang) else AndroidStrings.UI_CONNECT_FIXED_EXIT.t(lang), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    color = if (pinned != null) col.onPrimary else col.textMuted)
            }
        }
    }
}

/** Ghost Rider's palette: the one futuristic surface in the app (Android ui/ghost). */
private object GR {
    val accent = Color(0xFF7C5CFF); val accent2 = Color(0xFF22D3EE); val good = Color(0xFF34E0A1)
    val text = Color(0xFFEAF0FF); val text2 = Color(0xFF9AA3C4); val text3 = Color(0xFF636B8C)
    val tile = Color(0xFF141826); val tileHi = Color(0xFF1C2134); val stroke = Color(0x24A6B0FF); val strokeHi = Color(0x40A6B0FF)
}

/** The Ghost Rider dashboard from real connection state; the multi-hop action, the exit hop picker and the panic lock. */
@Composable
fun GhostRiderDashboard(c: AppController, lang: String) {
    val status by c.status.collectAsState()
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    val fa = lang == "fa"
    val hop = book.nodes.firstOrNull { it.id == settings.ghostHop }
    // The helper's label for the path: "Psiphon over Lantern" runs Lantern first; "Psiphon → config" runs Psiphon first.
    val chain = status?.takeIf { it.state == TunnelState.CONNECTED }?.let { st ->
        when {
            st.current == "psiphon-lantern" -> listOf("Lantern", "Psiphon")
            st.currentLabel?.contains(" → ") == true -> st.currentLabel!!.split(" → ").map { it.trim() }
            else -> null
        }
    }
    val model = GhostRiderView.of(status, chain, settings.killSwitch, fa)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Brush.verticalGradient(listOf(Color(0xFF11152A), Color(0xFF0A0C14))))
        .border(1.dp, GR.stroke, RoundedCornerShape(18.dp)).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Brush.linearGradient(listOf(GR.accent, Color(0xFF4330A8)))), contentAlignment = Alignment.Center) {
                Text("👻", fontSize = 19.sp)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Ghost Rider", color = GR.text, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
                    Spacer(Modifier.width(7.dp))
                    Box(Modifier.clip(RoundedCornerShape(5.dp)).border(1.dp, GR.strokeHi, RoundedCornerShape(5.dp)).padding(horizontal = 5.dp, vertical = 1.dp)) {
                        Text(AndroidStrings.UI_ABOVE_GOD.t(lang), color = GR.accent2, fontSize = 8.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    }
                }
                Text(AndroidStrings.UI_MAXIMUM_PRIVACY_ALWAYS_FAILS_CLOSED.t(lang), color = GR.text3, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.height(14.dp))
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(92.dp).clip(CircleShape).background(if (model.connected) GR.accent.copy(alpha = 0.14f) else GR.tile)
                .border(1.5.dp, if (model.connected) GR.strokeHi else GR.stroke, CircleShape), contentAlignment = Alignment.Center) {
                Icon(Filled.Shield, contentDescription = null, tint = if (model.connected) GR.accent2 else GR.text3, modifier = Modifier.size(38.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(model.heroTitle, color = GR.text, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(3.dp))
            Text(ltr(model.exitLine), color = GR.text2, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, maxLines = 2)
        }
        Spacer(Modifier.height(14.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(GR.tile).border(1.dp, GR.stroke, RoundedCornerShape(15.dp)).padding(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(AndroidStrings.UI_TRAFFIC_PATH.t(lang), color = GR.text3, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                if (model.connected) Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(GR.good)); Spacer(Modifier.width(5.dp))
                    Text(AndroidStrings.UI_LIVE.t(lang), color = GR.good, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(10.dp))
            model.hops.forEachIndexed { i, h ->
                HopRow(h)
                if (i != model.hops.lastIndex) Box(Modifier.padding(start = 16.dp).width(2.dp).height(14.dp).background(GR.strokeHi))
            }
        }
        Spacer(Modifier.height(11.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            ProtectionTile(Modifier.weight(1f), AndroidStrings.UI_KILL_SWITCH.t(lang), AndroidStrings.UI_NO_TRAFFIC_ESCAPES_IF_THE.t(lang), settings.mode == com.drfxai.maximus.core.ipc.ConnectionMode.TUN)
            ProtectionTile(Modifier.weight(1f), AndroidStrings.UI_FAILS_CLOSED.t(lang), AndroidStrings.UI_ONLY_DISCONNECT_ENDS_PROTECTION.t(lang), settings.mode == com.drfxai.maximus.core.ipc.ConnectionMode.TUN)
        }
        Spacer(Modifier.height(9.dp))
        ProtectionTile(Modifier.fillMaxWidth(), AndroidStrings.UI_LEAK_PROTECTION.t(lang), S3.GHOST_LEAK_DETAIL.t(lang), settings.mode == com.drfxai.maximus.core.ipc.ConnectionMode.TUN, badge = "IPv6 · DNS · WebRTC")
        Spacer(Modifier.height(11.dp))
        // The exit hop after Psiphon: a personal config, or none (Psiphon over Lantern, two independent networks).
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(GR.tile).border(1.dp, GR.stroke, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 9.dp)) {
            Text(S3.GHOST_EXIT_HOP.t(lang), color = GR.text2, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Spacer(Modifier.height(6.dp))
            val options: List<Node?> = listOf<Node?>(null) + book.nodes.filter { it.lastTestOk != false }.take(4)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                options.forEach { n ->
                    val sel = n?.id == settings.ghostHop || (n == null && hop == null)
                    Text(n?.name?.take(18) ?: "Lantern", color = if (sel) GR.text else GR.text3, fontSize = 10.5.sp, maxLines = 1,
                        modifier = Modifier.padding(end = 6.dp).clip(RoundedCornerShape(6.dp)).background(if (sel) GR.accent.copy(alpha = 0.25f) else Color.Transparent)
                            .clickable { c.updateSettings { it.copy(ghostHop = n?.id) } }.padding(horizontal = 7.dp, vertical = 3.dp))
                }
            }
        }
        Spacer(Modifier.height(13.dp))
        if (model.multiHop) {
            Row(Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(13.dp)).background(GR.accent.copy(alpha = 0.14f)).border(1.dp, GR.strokeHi, RoundedCornerShape(13.dp)),
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.Public, contentDescription = null, tint = GR.accent2, modifier = Modifier.size(17.dp)); Spacer(Modifier.width(8.dp))
                Text(S3.GHOST_ROUTED.t(lang), color = GR.text, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        } else {
            Row(Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(13.dp)).background(Brush.linearGradient(listOf(GR.accent, Color(0xFF5B3FE0)))).clickable { c.connect() },
                horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.Public, contentDescription = null, tint = Color.White, modifier = Modifier.size(17.dp)); Spacer(Modifier.width(8.dp))
                Text(S3.GHOST_ROUTE.t(lang), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(14.dp)).background(Brush.linearGradient(listOf(Color(0xFFFF3D6A), Color(0xFFB91342)))).clickable { c.s3.panic() },
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Icon(Filled.Lock, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(9.dp))
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(AndroidStrings.UI_PANIC_LOCK.t(lang), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
                Text(S3.GHOST_PANIC_DETAIL.t(lang), color = Color.White.copy(alpha = 0.85f), fontSize = 9.5.sp)
            }
        }
    }
}

@Composable
private fun HopRow(hop: GhostRiderView.Hop) {
    val tag = when (hop.role) {
        GhostRiderView.Role.DEVICE -> "DEVICE" to GR.text3; GhostRiderView.Role.ENTRY -> "ENTRY" to GR.accent2
        GhostRiderView.Role.MIDDLE -> "RELAY" to GR.accent2; GhostRiderView.Role.EXIT -> "EXIT" to GR.accent
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(GR.tileHi).border(1.dp, GR.strokeHi, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(tag.second))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(hop.label, color = GR.text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(hop.detail, color = GR.text3, fontSize = 10.5.sp, fontFamily = FontFamily.Monospace, maxLines = 1)
        }
        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(tag.second.copy(alpha = 0.14f)).padding(horizontal = 7.dp, vertical = 3.dp)) {
            Text(tag.first, color = tag.second, fontSize = 9.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
        }
    }
}

@Composable
private fun ProtectionTile(modifier: Modifier, title: String, detail: String, on: Boolean, badge: String? = null) {
    Column(modifier.clip(RoundedCornerShape(13.dp)).background(GR.tile).border(1.dp, GR.stroke, RoundedCornerShape(13.dp)).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Filled.Shield, contentDescription = null, tint = if (on) GR.good else GR.text3, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(7.dp))
            Text(title, color = GR.text2, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1)
            Text(badge ?: if (on) "ON" else "OFF", color = if (on) GR.good else GR.text3, fontSize = 9.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.4.sp, maxLines = 1)
        }
        Spacer(Modifier.height(5.dp))
        Text(detail, color = GR.text3, fontSize = 10.5.sp)
    }
}
