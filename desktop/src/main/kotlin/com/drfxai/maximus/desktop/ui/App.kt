package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.BuildInfo
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.desktop.ui.icons.Outlined
import com.drfxai.maximus.desktop.ui.icons.Rounded
import com.example.ui.theme.AppTheme

/** The sections (no Servers, Panels or AI agent), with the Android app's own icons (filled when selected, outlined otherwise). */
enum class Screen(val label: S, val icon: ImageVector, val unselectedIcon: ImageVector, val parent: Screen? = null) {
    HOME(S.NAV_HOME, Filled.Shield, Outlined.Shield),
    ENGINES(S.NAV_ENGINES, Filled.Hub, Outlined.Hub),
    NODES(S.NAV_NODES, Filled.Dns, Outlined.Dns),
    TOP10(S.NAV_TOP10, Filled.EmojiEvents, Outlined.EmojiEvents),
    // The Android LAB tab (stage 3), after Top 10 as in the Android bottom bar.
    LAB(S.NAV_LAB, Filled.Science, Outlined.Science),
    FINDER(S.NAV_FINDER, Filled.Public, Filled.Public),
    ROUTING(S.NAV_ROUTING, Filled.Tune, Filled.Tune),
    LOGS(S.NAV_LOGS, Filled.Analytics, Outlined.Analytics),
    SETTINGS(S.NAV_SETTINGS, Filled.Settings, Outlined.Settings),
    // Personal configs' tools (the Android Nodes hub): opened from there, with a back arrow; the sidebar keeps Personal configs lit.
    IMPORT(S.NAV_NODES, Filled.FileDownload, Filled.FileDownload, NODES),
    SUBSCRIPTIONS(S.NAV_NODES, Filled.RssFeed, Filled.RssFeed, NODES),
    BENCHMARK(S.NAV_NODES, Filled.Speed, Filled.Speed, NODES),
    // Stage 3: the Android LAB tab, and the screens opened from Personal configs (Nodes hub) and Home.
    PROTOCOLS(S.NAV_LAB, Filled.Hub, Filled.Hub, LAB),
    EDITOR(S.NAV_NODES, Filled.Edit, Filled.Edit, NODES),
    SCAN(S.NAV_NODES, Filled.QrCodeScanner, Filled.QrCodeScanner, NODES),
    FREE(S.NAV_NODES, Filled.Public, Filled.Public, NODES),
    VIP(S.NAV_NODES, Filled.WorkspacePremium, Outlined.WorkspacePremium, NODES),
    ANALYTICS(S.NAV_HOME, Filled.Analytics, Filled.Analytics, HOME),
    CHAT(S.NAV_HOME, Filled.Lock, Filled.Lock, HOME),
    BROWSER(S.NAV_HOME, Filled.Security, Filled.Security, HOME);

    val inSidebar: Boolean get() = parent == null
}

@Composable
fun MaximusApp(c: AppController, initial: Screen = Screen.HOME, settingsPage: SettingsPage? = null, smartSheetOpen: Boolean = false,
               shareOpen: Boolean = false, labSection: LabSection? = null, unlockSheetOpen: Boolean = false) {
    val lang by c.lang.collectAsState()
    val settings by c.settings.collectAsState()
    var screen by remember { mutableStateOf(initial) }
    var smartSheet by remember { mutableStateOf(smartSheetOpen) }
    var unlockSheet by remember { mutableStateOf(unlockSheetOpen) }
    var editing by remember { mutableStateOf<Node?>(null) }
    var sharing by remember { mutableStateOf<Pair<Boolean, Node?>?>(if (shareOpen) true to null else null) }
    var protocolsBack by remember { mutableStateOf(Screen.LAB) }
    val homeNav = HomeNav(openUnlock = { unlockSheet = true }, openAnalytics = { screen = Screen.ANALYTICS }, openChat = { screen = Screen.CHAT },
        openBrowser = { screen = Screen.BROWSER })
    MaximusTheme(lang, dark = settings.darkTheme) {
        Surface(Modifier.fillMaxSize(), color = AppTheme.colors.background) {
            // First launch: the Android language picker, before anything else, until a language is chosen.
            AnimatedContent(settings.languageChosen, transitionSpec = { fadeIn(tween(500)) togetherWith fadeOut(tween(300)) }, label = "firstLaunch") { chosen ->
            if (!chosen) LanguagePickerScreen(settings.language) { c.chooseLanguage(it) } else Box(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxSize()) {
                Sidebar(c, lang, screen) { screen = it }
                Box(Modifier.fillMaxHeight().width(1.dp).background(AppTheme.colors.borderSubtle))
                Column(Modifier.fillMaxSize()) {
                    MessageBar(c, lang)
                    WizardDialog(c, lang)
                    // Android's NavHost default: a 700 ms cross-fade between destinations.
                    AnimatedContent(screen, transitionSpec = { fadeIn(tween(700)) togetherWith fadeOut(tween(700)) }, label = "screen") { s ->
                        Box(Modifier.fillMaxSize()) {
                            when (s) {
                                Screen.HOME -> HomeScreen(c, lang, onOpenSmartSheet = { smartSheet = true }, nav = homeNav) { screen = Screen.ENGINES }
                                Screen.ENGINES -> ConnectionScreen(c, lang)
                                Screen.NODES -> NodesScreen(c, lang, onOpen = { if (it == Screen.PROTOCOLS) protocolsBack = Screen.NODES; screen = it },
                                    onEdit = { editing = it; screen = Screen.EDITOR }, onShare = { sharing = true to it })
                                Screen.LAB -> LabScreen(c, lang, labSection, onOpenProtocols = { protocolsBack = Screen.LAB; screen = Screen.PROTOCOLS }, onOpenChain = { screen = Screen.ENGINES })
                                Screen.PROTOCOLS -> ProtocolsScreen(c, lang) { screen = protocolsBack }
                                Screen.EDITOR -> ConfigEditorScreen(c, lang, editing) { editing = null; screen = Screen.NODES }
                                Screen.SCAN -> ScanShareScreen(c, lang) { screen = Screen.NODES }
                                Screen.FREE -> FreeConfigsScreen(c, lang) { screen = Screen.NODES }
                                Screen.VIP -> VipScreen(c, lang) { screen = Screen.NODES }
                                Screen.ANALYTICS -> AnalyticsScreen(c, lang) { screen = Screen.HOME }
                                Screen.CHAT -> SecretChatScreen(c, lang) { screen = Screen.HOME }
                                Screen.BROWSER -> GodBrowserScreen(c, lang) { screen = Screen.HOME }
                                Screen.TOP10 -> Top10Screen(c, lang) { screen = Screen.BENCHMARK }
                                Screen.IMPORT -> ImportScreen(c, lang) { screen = Screen.NODES }
                                Screen.SUBSCRIPTIONS -> SubscriptionsScreen(c, lang, { screen = Screen.NODES })
                                Screen.BENCHMARK -> BenchmarkScreen(c, lang) { screen = Screen.NODES }
                                Screen.FINDER -> FinderScreen(c, lang)
                                Screen.ROUTING -> RoutingScreen(c, lang)
                                Screen.LOGS -> LogsScreen(c, lang)
                                Screen.SETTINGS -> SettingsScreen(c, lang, settingsPage, onOpenRouting = { screen = Screen.ROUTING }, onOpenLogs = { screen = Screen.LOGS })
                            }
                        }
                    }
                }
            }
            // Over the whole window: the Smart Connect sheet, then the launch sequence (tour, pop-ups, update sheet).
            SmartConnectOverlay(c, lang, smartSheet) { smartSheet = false }
            ModalOverlay(unlockSheet, onDismiss = { unlockSheet = false }, kind = OverlayKind.SHEET) { UnlockDnsSheet(c, lang) { unlockSheet = false } }
            val book by c.book.collectAsState()
            ModalOverlay(sharing != null, onDismiss = { sharing = null }, kind = OverlayKind.SHEET) {
                ShareOfflineContent(book.nodes, sharing?.second, lang, onCopy = { t ->
                    runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(t), null) }
                    c.message.value = S3.LINK_COPIED.t(lang) }) { sharing = null }
            }
            LaunchOverlays(c, lang) { screen = Screen.ENGINES }
            DeepLinkDialog(c, lang)
            }
            }
        }
    }
}

/** The Smart Connect sheet over the window while the session it describes lasts. */
@Composable
private fun SmartConnectOverlay(c: AppController, lang: String, open: Boolean, onClose: () -> Unit) {
    val status by c.status.collectAsState()
    val book by c.book.collectAsState()
    val s = status
    val mode = com.drfxai.maximus.core.smart.SmartSearch.mode(s)
    ModalOverlay(open && s != null && mode != null, onDismiss = onClose, kind = OverlayKind.SHEET) {
        if (s != null && mode != null) SmartConnectSheetContent(s, mode, book.nodes, lang, onStop = { c.disconnect(); onClose() }, onClose = onClose)
    }
}

/** Navigation for a desktop window: the Android bottom bar's items, colours and icons, as a sidebar. */
@Composable
private fun Sidebar(c: AppController, lang: String, current: Screen, onSelect: (Screen) -> Unit) {
    val colors = AppTheme.colors
    val status by c.status.collectAsState()
    val state = status?.state ?: TunnelState.IDLE
    Column(Modifier.width(232.dp).fillMaxHeight().background(colors.surfaceCard).padding(horizontal = 12.dp, vertical = 16.dp)) {
        // Brand header, as on the Android Home top bar.
        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            AppMark()
            Spacer(Modifier.width(12.dp))
            Column {
                Text(S.APP_NAME.t(lang), color = colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp, maxLines = 1)
                Text("DrFXAi • MAXIMUS VPN Core", color = colors.primary, fontSize = 9.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        Spacer(Modifier.height(18.dp))
        ConnectionPill(state, lang)
        Spacer(Modifier.height(14.dp))
        Screen.entries.filter { it.inSidebar }.forEach { s -> NavItem(s, s == current || current.parent == s, lang) { onSelect(s) } }
        Spacer(Modifier.weight(1f))
        Text("${S.VERSION.t(lang)} ${ltr(BuildInfo.DISPLAY_VERSION)}", color = colors.textMuted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp))
        Text(S.BUILD_BADGE.t(lang), color = colors.primary.copy(alpha = 0.8f), fontSize = 11.sp, modifier = Modifier.padding(horizontal = 8.dp))
    }
}

/** A small live status line under the brand: dot in the Earth's state colour and the state name. */
@Composable
private fun ConnectionPill(state: TunnelState, lang: String) {
    val colors = AppTheme.colors
    val color by animateColorAsState(when (state) {
        TunnelState.CONNECTED -> colors.statusConnected
        TunnelState.CONNECTING, TunnelState.DISCONNECTING -> colors.statusWarning
        TunnelState.FAILED, TunnelState.KILL_SWITCH -> colors.statusError
        TunnelState.IDLE -> colors.textMuted
    }, label = "pill")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceElevated).border(1.dp, colors.borderSubtle, RoundedCornerShape(12.dp))
        .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        Text(headline(state, null, lang), color = colors.textLight, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** One destination: icon and label in the Android NavigationBarItem colours, with the indicator behind it. */
@Composable
private fun NavItem(s: Screen, selected: Boolean, lang: String, onClick: () -> Unit) {
    val colors = AppTheme.colors
    val bg by animateColorAsState(if (selected) colors.surfaceElevated else Color.Transparent, label = "navBg")
    val fg by animateColorAsState(if (selected) colors.primary else colors.textSecondary, label = "navFg")
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(14.dp)).background(bg).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(if (selected) s.icon else s.unselectedIcon, contentDescription = s.label.t(lang), tint = fg, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Text(s.label.t(lang), color = fg, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) {
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(6.dp).clip(CircleShape).background(colors.primary))
        }
    }
}

/** Messages from the app (imports, errors), as the Android amber notice card. */
@Composable
private fun MessageBar(c: AppController, lang: String) {
    val msg by c.message.collectAsState()
    val colors = AppTheme.colors
    AnimatedVisibility(msg != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val m = msg.orEmpty()
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp).clip(RoundedCornerShape(14.dp))
                .background(if (colors.isDark) Color(0xFF2A2116) else Color(0xFFFFF4E0))
                .border(1.dp, Color(0xFFFFB74D).copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Filled.Info, null, tint = if (colors.isDark) Color(0xFFFFB74D) else Color(0xFFB45309), modifier = Modifier.size(20.dp))
            Text(m, Modifier.weight(1f), color = colors.textPrimary, fontSize = 13.sp)
            Icon(Rounded.Close, contentDescription = AndroidStrings.UI_CLOSE.t(lang), tint = colors.textSecondary,
                modifier = Modifier.size(28.dp).clip(CircleShape).clickable { c.message.value = null }.padding(5.dp))
        }
    }
}

/** The headline for a state, worded like the Android Home (shared strings). */
fun headline(state: TunnelState, failed: Boolean?, lang: String): String = when (state) {
    TunnelState.CONNECTED -> AndroidStrings.UI_CONNECTED_2.t(lang)
    TunnelState.CONNECTING -> AndroidStrings.UI_FINDING_A_PATH.t(lang)
    TunnelState.DISCONNECTING -> AndroidStrings.UI_DISCONNECTING.t(lang)
    TunnelState.FAILED -> AndroidStrings.HOME_FAILED_TITLE.t(lang)
    TunnelState.KILL_SWITCH -> stateText(state, lang)
    TunnelState.IDLE -> if (failed == true) AndroidStrings.HOME_FAILED_TITLE.t(lang) else AndroidStrings.UI_NOT_CONNECTED.t(lang)
}

fun selectionLabel(sel: String, nodes: List<Node>, lang: String): String = when {
    sel == "smart" -> S.SMART.t(lang)
    sel.startsWith("node:") -> nodes.firstOrNull { it.id == sel.removePrefix("node:") }?.name ?: S.PERSONAL_CONFIGS.t(lang)
    else -> when (EngineId.fromKey(sel)) {
        EngineId.LANTERN -> S.LANTERN.t(lang)
        EngineId.PSIPHON_OVER_LANTERN -> S.PSIPHON_OVER_LANTERN.t(lang)
        EngineId.PSIPHON -> S.PSIPHON.t(lang)
        EngineId.SHIROKHORSHID -> S.SHIROKHORSHID.t(lang)
        EngineId.SHIROKHORSHID_OVER_LANTERN -> S.SHIROKHORSHID_OVER_LANTERN.t(lang)
        EngineId.TOR -> S.TOR.t(lang)
        EngineId.MASQUE -> S.MASQUE.t(lang)
        EngineId.AETHER -> S.AETHER.t(lang)
        else -> chainLabel(sel, nodes, lang) ?: sel
    }
}

fun nodeTestText(n: Node, lang: String): String = when (n.lastTestOk) {
    null -> S.UNTESTED.t(lang)
    true -> ltr("${n.lastLatencyMs} ms")
    false -> if (com.drfxai.maximus.desktop.NodeTestResults.timedOut(n.lastError)) S.TEST_TIMEOUT.t(lang) else S.TEST_FAILED.t(lang)
}

/** "chain-psiphon-node:<id>" -> "Psiphon → <config name>". */
fun chainLabel(sel: String, nodes: List<Node>, lang: String): String? {
    val e = EngineId.entries.firstOrNull { it.isChain && sel.startsWith(it.key + ":") } ?: return null
    val name = nodes.firstOrNull { it.id == sel.removePrefix(e.key + ":") }?.name ?: S.PERSONAL_CONFIGS.t(lang)
    val fmt = when (e) { EngineId.CHAIN_PSIPHON_NODE -> S.CHAIN_PSIPHON_NODE; EngineId.CHAIN_NODE_PSIPHON -> S.CHAIN_NODE_PSIPHON; else -> S.CHAIN_LANTERN_NODE }
    return String.format(fmt.t(lang), name)
}
