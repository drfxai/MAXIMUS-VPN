package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.ConnectionMode
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.AppPaths
import com.drfxai.maximus.desktop.BuildInfo
import com.drfxai.maximus.desktop.DesktopSettings
import com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.core.net.LocalProxyPort
import com.example.ui.theme.AppTheme

/** The Android Settings pages (SettingsModel.SettingsPage) the Windows app has, plus a Windows page; Routing opens its own screen. */
enum class SettingsPage { CONNECTION, ROUTING_DNS, SHARING, PRIVACY, ANTI_CENSORSHIP, APPEARANCE, UPDATES, ENGINES, DIAGNOSTICS, WINDOWS, ABOUT }

/** Where the update check stands, in the Android UpdateUi terms. */
data class UpdateUi(val checking: Boolean, val hasUpdate: Boolean, val checkFailed: Boolean, val checked: Boolean, val latestVersion: String?)

private class HubEntry(val page: SettingsPage, val title: AndroidString, val icon: ImageVector)

private val connectionEntry = HubEntry(SettingsPage.CONNECTION, AndroidStrings.UI_CONNECTION, Filled.Hub)
private val routingEntry = HubEntry(SettingsPage.ROUTING_DNS, AndroidStrings.UI_ROUTING_DNS, Filled.Route)
private val sharingEntry = HubEntry(SettingsPage.SHARING, AndroidStrings.UI_SHARING, Filled.WifiTethering)
private val protectionEntries = listOf(
    HubEntry(SettingsPage.PRIVACY, AndroidStrings.UI_PRIVACY_SECURITY, Filled.Security),
    HubEntry(SettingsPage.ANTI_CENSORSHIP, AndroidStrings.UI_ANTI_CENSORSHIP, Filled.VpnLock),
)
private val appEntries = listOf(
    HubEntry(SettingsPage.APPEARANCE, AndroidStrings.UI_APPEARANCE, Filled.Palette),
    HubEntry(SettingsPage.UPDATES, AndroidStrings.UI_APP_UPDATES, Filled.SystemUpdate),
    HubEntry(SettingsPage.ENGINES, AndroidStrings.UI_ENGINE_UPDATES, Filled.Memory),
    HubEntry(SettingsPage.DIAGNOSTICS, AndroidStrings.UI_DIAGNOSTICS, Filled.Terminal),
    HubEntry(SettingsPage.WINDOWS, AndroidString(S.HUB_WINDOWS.en, S.HUB_WINDOWS.fa), Filled.Settings),
)
private val aboutEntry = HubEntry(SettingsPage.ABOUT, AndroidStrings.UI_ABOUT_COMMUNITY, Filled.Info)

object Links {
    const val TELEGRAM = "https://t.me/DrFXAi"
    const val YOUTUBE = "https://www.youtube.com/@DrFXAi"
    const val GITHUB = "https://github.com/drfxai/MAXIMUS-VPN"

    fun open(url: String) {
        runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(url)) }.recoverCatching {
            if (AppPaths.isWindows) ProcessBuilder("rundll32.exe", "url.dll,FileProtocolHandler", url).start() else throw it
        }
    }
}

/** One line under each hub entry, worded like the Android hub (SettingsLabels.hubText) from the Windows settings. */
fun hubText(s: DesktopSettings, page: SettingsPage, u: UpdateUi, selectionName: String, lang: String): String = when (page) {
    SettingsPage.CONNECTION -> "${(if (s.mode == ConnectionMode.TUN) S.MODE_TUN else S.MODE_PROXY).t(lang)} · $selectionName"
    SettingsPage.ROUTING_DNS -> "${(if (s.routing.iranDirect) S.HUB_IRAN_DIRECT else S.HUB_ALL_TUNNEL).t(lang)} · " +
        String.format(S.HUB_RULES.t(lang), s.routing.rules.size)
    SettingsPage.SHARING -> (if (s.gatewayEnabled) S.HUB_GATEWAY_ON else S.HUB_GATEWAY_OFF).t(lang)
    SettingsPage.PRIVACY -> listOfNotNull(
        if (s.killSwitch) AndroidStrings.UI_KILL_SWITCH.t(lang) else null,
        if (s.preflight) S.HUB_PREFLIGHT.t(lang) else null,
    ).ifEmpty { listOf(S.HUB_STANDARD.t(lang)) }.joinToString(" · ")
    SettingsPage.ANTI_CENSORSHIP -> String.format(S.HUB_PSIPHON_EXIT.t(lang), s.psiphonRegion.ifEmpty { S.PSIPHON_COUNTRY_ANY.t(lang) }) +
        " · " + String.format(S.HUB_CDN_IPS.t(lang), s.cdnEdgeIps.split(' ', ',', '\n').count { it.isNotBlank() })
    SettingsPage.APPEARANCE -> (if (s.darkTheme) AndroidStrings.SETTINGS_HUB_DARK else AndroidStrings.SETTINGS_HUB_LIGHT).t(lang) +
        " · " + (if (s.language == "fa") "فارسی" else "English")
    SettingsPage.UPDATES -> when {
        u.checking -> AndroidStrings.SETTINGS_HUB_UPDATE_CHECKING.t(lang)
        u.hasUpdate -> AndroidStrings.SETTINGS_HUB_UPDATE_AVAILABLE.t(lang) + (u.latestVersion?.let { " · " + ltr("V$it") } ?: "")
        u.checkFailed -> String.format(AndroidStrings.SETTINGS_HUB_UPDATE_UNAVAILABLE.t(lang), BuildInfo.VERSION)
        u.checked -> String.format(AndroidStrings.SETTINGS_HUB_UPDATE_CURRENT.t(lang), BuildInfo.VERSION)
        else -> String.format(AndroidStrings.UI_VERSION.t(lang), ltr(BuildInfo.DISPLAY_VERSION))
    }
    SettingsPage.ENGINES -> AndroidStrings.SETTINGS_HUB_ENGINES.t(lang)
    SettingsPage.DIAGNOSTICS -> AndroidStrings.SETTINGS_HUB_DIAGNOSTICS.t(lang)
    SettingsPage.WINDOWS -> S.HUB_WINDOWS_SUB.t(lang)
    SettingsPage.ABOUT -> AndroidStrings.SETTINGS_HUB_ABOUT.t(lang)
}

/**
 * Settings, as on Android: a hub (header with the version and update chip, then Network, Protection and App & tools)
 * and one page per entry, with the Android page transition (a short horizontal slide plus fade, mirrored in RTL).
 */
@Composable
fun SettingsScreen(c: AppController, lang: String, initialPage: SettingsPage? = null, onOpenRouting: () -> Unit, onOpenLogs: () -> Unit) {
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    val offer by c.update.collectAsState()
    val updateState by c.updateState.collectAsState()
    val checking by c.updateChecking.collectAsState()
    var page by remember { mutableStateOf(initialPage) }
    val update = UpdateUi(checking, offer != null, updateState?.startsWith("error") == true, updateState == "none" || offer != null, offer?.version)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val open: (SettingsPage) -> Unit = { if (it == SettingsPage.ROUTING_DNS) onOpenRouting() else page = it }
    val back = { page = null }
    val reviewUpdate: () -> Unit = { if (offer != null) page = SettingsPage.UPDATES else c.checkUpdate() }
    val selectionName = selectionLabel(settings.selection, book.nodes, lang)

    AnimatedContent(
        targetState = page,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            val forward = targetState != null
            val sign = (if (forward) 1 else -1) * (if (rtl) -1 else 1)
            (slideInHorizontally(tween(260)) { full -> sign * full / 5 } + fadeIn(tween(220)))
                .togetherWith(slideOutHorizontally(tween(260)) { full -> -sign * full / 8 } + fadeOut(tween(160)))
        },
        label = "settingsPage"
    ) { current ->
        when (current) {
            null -> SettingsHub(settings, update, selectionName, lang, open, reviewUpdate) { on -> c.updateSettings { it.copy(freeConfigs = on) } }
            SettingsPage.CONNECTION -> ConnectionSettingsPage(c, settings, lang, back)
            SettingsPage.ROUTING_DNS -> LaunchedEffect(Unit) { page = null; onOpenRouting() }
            SettingsPage.SHARING -> SharingSettingsPage(c, settings, lang, back)
            SettingsPage.PRIVACY -> PrivacySettingsPage(c, settings, lang, back)
            SettingsPage.ANTI_CENSORSHIP -> AntiCensorshipSettingsPage(c, settings, lang, back)
            SettingsPage.APPEARANCE -> AppearanceSettingsPage(c, settings, lang, back)
            SettingsPage.UPDATES -> UpdatesSettingsPage(c, settings, update, lang, back)
            SettingsPage.ENGINES -> EngineUpdatesSettingsPage(c, lang, back)
            SettingsPage.DIAGNOSTICS -> DiagnosticsSettingsPage(c, lang, back, onOpenLogs)
            SettingsPage.WINDOWS -> WindowsSettingsPage(c, lang, back)
            SettingsPage.ABOUT -> AboutSettingsPage(lang, back) { c.openTour() }
        }
    }
}

@Composable
private fun SettingsHub(settings: DesktopSettings, update: UpdateUi, selectionName: String, lang: String,
                        onOpen: (SettingsPage) -> Unit, onUpdateChip: () -> Unit, onFreeConfigs: (Boolean) -> Unit = {}) {
    val hub = { p: SettingsPage -> hubText(settings, p, update, selectionName, lang) }
    SettingsPageColumn {
        Spacer(Modifier.height(16.dp))
        HubHeader(update, lang, onUpdateChip)
        // The Android hub's first switch: Free configs on or off (the list is never fetched while off).
        Spacer(Modifier.height(12.dp))
        SettingsGroup {
            SettingsSwitchRow(AndroidStrings.UI_FREE_CONFIGS_2.t(lang), settings.freeConfigs, onFreeConfigs,
                subtitle = AndroidStrings.UI_SHOW_FREE_MAXIMUS_SERVERS_IN.t(lang), icon = Filled.Public)
        }

        SettingsSectionLabel(AndroidStrings.UI_NETWORK_2.t(lang))
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FeaturedSetting(connectionEntry, hub(connectionEntry.page), AppTheme.colors.primary, lang, Modifier.weight(1f).fillMaxHeight(), onOpen)
            FeaturedSetting(routingEntry, hub(routingEntry.page), AppTheme.colors.metricDownload, lang, Modifier.weight(1f).fillMaxHeight(), onOpen)
        }
        Spacer(Modifier.height(10.dp))
        SettingsGroup { HubRow(sharingEntry, hub(sharingEntry.page), lang, onOpen) }

        SettingsSectionLabel(AndroidStrings.UI_PROTECTION.t(lang))
        SettingsGroup {
            protectionEntries.forEachIndexed { i, e -> if (i > 0) SettingsDivider(); HubRow(e, hub(e.page), lang, onOpen) }
        }

        SettingsSectionLabel(AndroidStrings.UI_APP_TOOLS.t(lang))
        SettingsGroup {
            appEntries.forEachIndexed { i, e -> if (i > 0) SettingsDivider(); HubRow(e, hub(e.page), lang, onOpen) }
            SettingsDivider()
            HubRow(aboutEntry, hub(aboutEntry.page), lang, onOpen)
        }
    }
}

@Composable
private fun HubRow(entry: HubEntry, summary: String, lang: String, onOpen: (SettingsPage) -> Unit) {
    SettingsNavRow(title = entry.title.t(lang), subtitle = summary, icon = entry.icon, onClick = { onOpen(entry.page) })
}

@Composable
private fun FeaturedSetting(entry: HubEntry, summary: String, accent: Color, lang: String, modifier: Modifier, onOpen: (SettingsPage) -> Unit) {
    val colors = AppTheme.colors
    Surface(modifier = modifier, shape = SettingsGroupShape, color = colors.surfaceCard, border = BorderStroke(1.dp, accent.copy(alpha = 0.24f))) {
        Column(
            Modifier.background(Brush.linearGradient(listOf(accent.copy(alpha = 0.08f), Color.Transparent)))
                .clickable(role = Role.Button) { onOpen(entry.page) }.padding(14.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                SettingsIconTile(entry.icon, accent)
                Icon(AutoMirroredFilled.KeyboardArrowRight, contentDescription = null, tint = colors.textSecondary, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(entry.title.t(lang), color = colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            Text(summary, color = colors.textSecondary, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}

@Composable
private fun HubHeader(update: UpdateUi, lang: String, onUpdateChip: () -> Unit) {
    val colors = AppTheme.colors
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), color = colors.surfaceCard, border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.26f))) {
        Column(
            Modifier.fillMaxWidth()
                .background(Brush.linearGradient(listOf(colors.primary.copy(alpha = if (colors.isDark) 0.19f else 0.10f), Color.Transparent)))
                .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppLogo(46)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(AndroidStrings.UI_SETTINGS.t(lang), color = colors.textPrimary, fontSize = 26.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() })
                    Text(ltr(String.format(AndroidStrings.UI_MAXIMUS_VPN_V.t(lang), BuildInfo.VERSION)) + " · " + S.BUILD_BADGE.t(lang),
                        color = colors.textSecondary, fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(6.dp))
            UpdateChip(update, lang, onUpdateChip)
        }
    }
}

@Composable
internal fun UpdateChip(update: UpdateUi, lang: String, onClick: () -> Unit) {
    val colors = AppTheme.colors
    val (label, color) = when {
        update.checking -> AndroidStrings.SETTINGS_CHIP_CHECKING.t(lang) to colors.textSecondary
        update.hasUpdate -> AndroidStrings.SETTINGS_CHIP_UPDATE_READY.t(lang) to if (colors.isDark) colors.statusWarning else Color(0xFF92400E)
        update.checkFailed -> AndroidStrings.SETTINGS_CHIP_RETRY.t(lang) to colors.textSecondary
        update.checked -> AndroidStrings.SETTINGS_CHIP_UP_TO_DATE.t(lang) to if (colors.isDark) colors.statusConnected else Color(0xFF065F46)
        else -> AndroidStrings.SETTINGS_CHIP_CHECK.t(lang) to colors.textSecondary
    }
    Box(
        Modifier.clip(RoundedCornerShape(50)).heightIn(min = 48.dp).clickable(enabled = !update.checking, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { SettingsStatusChip(label, color) }
}

@Composable
internal fun AppLogo(size: Int) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size / 4).dp)), contentAlignment = Alignment.Center) {
        Res.logo?.let { Image(it, contentDescription = "Maximus VPN logo", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: AppMark(size.dp)
    }
}

// ---------------------------------------------------------------- pages

@Composable
private fun SettingsPageScaffold(title: String, subtitle: String? = null, onBack: () -> Unit, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SettingsTopBar(title, subtitle, onBack)
        SettingsPageColumn(content = content)
    }
}

@Composable
private fun ConnectionSettingsPage(c: AppController, s: DesktopSettings, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_CONNECTION.t(lang), S.CONNECTION_PAGE_SUB.t(lang), onBack) {
        SettingsSectionLabel(S.MODE_GROUP.t(lang), first = true)
        SettingsGroup {
            SettingsChoiceRow(S.MODE_TUN.t(lang), s.mode == ConnectionMode.TUN, { c.updateSettings { it.copy(mode = ConnectionMode.TUN) } },
                S.MODE_TUN_HINT.t(lang), Filled.Shield)
            SettingsDivider()
            SettingsChoiceRow(S.MODE_PROXY.t(lang), s.mode == ConnectionMode.SYSTEM_PROXY, { c.updateSettings { it.copy(mode = ConnectionMode.SYSTEM_PROXY) } },
                S.MODE_PROXY_HINT.t(lang), Filled.Public)
        }
        if (s.mode == ConnectionMode.SYSTEM_PROXY) LocalProxyPortField(c, s, lang)
        SettingsSectionLabel(S.SMART.t(lang))
        SettingsGroup {
            SettingsSwitchRow(S.QUALITY_SMART.t(lang), s.qualitySmart, { v -> c.updateSettings { it.copy(qualitySmart = v) } }, S.QUALITY_SMART_HINT.t(lang), Filled.Speed)
            SettingsDivider()
            SettingsSwitchRow(S.NODES_IN_SMART.t(lang), s.includeNodesInSmart, { v -> c.updateSettings { it.copy(includeNodesInSmart = v) } }, null, Filled.Bolt)
        }
        SettingsFootnote(S.SMART_HINT.t(lang))
    }

/**
 * System Proxy mode's local port: blank = automatic (a free port each Connect); a valid port is saved as typed and used
 * from the next Connect. A port another program holds is reported on Connect.
 */
@Composable
private fun LocalProxyPortField(c: AppController, s: DesktopSettings, lang: String) {
    var text by remember(s.localProxyPort) { mutableStateOf(if (s.localProxyPort == LocalProxyPort.AUTO) "" else s.localProxyPort.toString()) }
    val gateway = s.gatewayPort.takeIf { s.gatewayEnabled }
    val parsed = LocalProxyPort.parse(text)
    val problem = if (parsed == null) LocalProxyPort.Problem.OUT_OF_RANGE else LocalProxyPort.problem(parsed, gateway)
    SettingsSectionLabel(S.LOCAL_PORT.t(lang))
    SettingsGroup {
        Column(Modifier.padding(16.dp)) {
            Field(text, { v ->
                text = v.filter(Char::isDigit).take(5)
                val port = LocalProxyPort.parse(text)
                if (port != null && LocalProxyPort.problem(port, gateway) == null && port != s.localProxyPort)
                    c.updateSettings { it.copy(localProxyPort = port) }
            }, S.LOCAL_PORT_AUTO.t(lang), mono = true)
            when (problem) {
                LocalProxyPort.Problem.OUT_OF_RANGE -> S.LOCAL_PORT_RANGE.t(lang)
                LocalProxyPort.Problem.GATEWAY -> String.format(S.LOCAL_PORT_GATEWAY.t(lang), text)
                else -> null
            }?.let { Text(it, color = AppTheme.colors.statusError, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
        }
    }
    SettingsFootnote(S.LOCAL_PORT_HINT.t(lang))
}

@Composable
private fun PrivacySettingsPage(c: AppController, s: DesktopSettings, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_PRIVACY_SECURITY.t(lang), null, onBack) {
        SettingsSectionLabel(AndroidStrings.UI_PROTECTION.t(lang), first = true)
        SettingsGroup {
            SettingsSwitchRow(S.KILL_SWITCH.t(lang), s.killSwitch, { v -> c.updateSettings { it.copy(killSwitch = v) } }, S.KILL_SWITCH_HINT.t(lang), Filled.Lock)
            SettingsDivider()
            SettingsSwitchRow(S.PREFLIGHT.t(lang), s.preflight, { v -> c.updateSettings { it.copy(preflight = v) } }, S.PREFLIGHT_HINT.t(lang), Filled.CheckCircle)
        }
        // Android Settings > Learned network data: what LAB and Unlock remembered per network, and Clear.
        val book by c.s3.labBook.collectAsState()
        var confirm by remember { mutableStateOf(false) }
        SettingsSectionLabel(AndroidStrings.UI_LEARNED_NETWORK_DATA.t(lang))
        SettingsGroup {
            if (book.networks.isEmpty()) SettingsInfoLine(AndroidStrings.UI_LEARNED_NETWORK_DATA.t(lang), "—")
            book.networks.sortedByDescending { it.lastSeen }.take(8).forEach { n ->
                SettingsInfoLine(netLabel(n.label), String.format(S3.LEARNED_ROW.t(lang), book.verified.count { it.network == n.key && it.state != com.drfxai.maximus.core.lab.PromotionState.RETIRED },
                    book.discoveries.count { it.network == n.key }))
            }
            SettingsDivider(inset = false)
            Box(Modifier.padding(12.dp)) {
                if (!confirm) SecondaryButton(AndroidStrings.UI_CLEAR_LEARNED_NETWORK_DATA.t(lang), Filled.DeleteOutline, enabled = book.networks.isNotEmpty() || s.unlock.checks.isNotEmpty(),
                    accent = AppTheme.colors.statusError) { confirm = true }
                else Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(AndroidStrings.UI_CLEAR_LEARNED_NETWORK_DATA_2.t(lang), color = AppTheme.colors.textPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    SecondaryButton(AndroidStrings.UI_CANCEL.t(lang), null) { confirm = false }
                    SecondaryButton(S3.CLEAR.t(lang), null, accent = AppTheme.colors.statusError) {
                        c.s3.clearLearned(); confirm = false; c.message.value = AndroidStrings.UI_LEARNED_NETWORK_DATA_CLEARED.t(lang)
                    }
                }
            }
        }
        SettingsFootnote(S3.LEARNED_FOOT.t(lang))
    }

@Composable
private fun AntiCensorshipSettingsPage(c: AppController, s: DesktopSettings, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_ANTI_CENSORSHIP.t(lang), S.ENGINE_OPTIONS.t(lang), onBack) {
        val colors = AppTheme.colors
        SettingsSectionLabel(S.PSIPHON_COUNTRY.t(lang), first = true)
        SettingsGroup {
            Box(Modifier.padding(16.dp)) {
                SettingsChips(listOf("") + listOf("DE", "NL", "FR", "GB", "US", "CA", "SE", "FI", "AT", "CH", "SG", "JP"), s.psiphonRegion,
                    { if (it.isEmpty()) S.PSIPHON_COUNTRY_ANY.t(lang) else it }, { cc -> c.updateSettings { it.copy(psiphonRegion = cc) } },
                    leading = { cc -> if (cc.isNotEmpty()) CountryFlag(cc, 12) })
            }
        }
        // Aether (downloadable): its carrier, as on Android's Aether editor; Automatic runs the ladder.
        SettingsSectionLabel(S.AETHER_MODE.t(lang))
        SettingsGroup {
            Box(Modifier.padding(16.dp)) {
                SettingsChips(com.drfxai.maximus.core.engine.AetherLaunch.MODES, s.aetherMode, { aetherModeLabel(it, lang) },
                    { m -> c.updateSettings { it.copy(aetherMode = m) } })
            }
        }
        SettingsFootnote(S.AETHER_MODE_HINT.t(lang))
        SettingsSectionLabel(S.CDN_EDGE.t(lang))
        SettingsGroup {
            Column(Modifier.padding(16.dp)) {
                var ips by remember { mutableStateOf(s.cdnEdgeIps) }
                var sni by remember { mutableStateOf(s.cdnEdgeSni) }
                LaunchedEffect(s.cdnEdgeIps) { ips = s.cdnEdgeIps }
                Field(ips, { ips = it }, "104.16.0.0/13 172.64.1.1", mono = true)
                Spacer(Modifier.height(8.dp))
                Field(sni, { sni = it }, S.CDN_SNI.t(lang), mono = true)
                Spacer(Modifier.height(8.dp))
                val err = com.drfxai.maximus.core.engine.PsiphonConfig.parseCdnEdge(ips, sni).exceptionOrNull()?.message
                if (err != null) Text(err, color = colors.statusError, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp))
                PrimaryButton(S.SAVE.t(lang), Filled.Check, enabled = err == null) { c.updateSettings { it.copy(cdnEdgeIps = ips.trim(), cdnEdgeSni = sni.trim()) } }
            }
        }
        SettingsFootnote(S.CDN_EDGE_HINT.t(lang))
        // sing-box tls.spoof on personal configs: TUN mode only (the elevated helper has the administrator rights it needs).
        SettingsSectionLabel(S.TLS_SPOOF_SECTION.t(lang))
        SettingsGroup {
            SettingsSwitchRow(S.TLS_SPOOF.t(lang), s.tlsSpoof, { v -> c.updateSettings { it.copy(tlsSpoof = v) } }, S.TLS_SPOOF_HINT.t(lang), Filled.VpnLock)
            if (s.tlsSpoof) {
                SettingsDivider()
                Box(Modifier.padding(16.dp)) {
                    SettingsChips(com.drfxai.maximus.core.singbox.TlsSpoof.SNIS, s.tlsSpoofSni, { it }, { sni -> c.updateSettings { it.copy(tlsSpoofSni = sni) } })
                }
            }
        }
        SettingsFootnote(S.TLS_SPOOF_FOOT.t(lang))
    }

@Composable
private fun SharingSettingsPage(c: AppController, s: DesktopSettings, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_SHARING.t(lang), S.GATEWAY_GROUP.t(lang), onBack) {
        SettingsSectionLabel(S.GATEWAY_GROUP.t(lang), first = true)
        SettingsGroup {
            SettingsSwitchRow(S.GATEWAY.t(lang), s.gatewayEnabled, { v -> c.updateSettings { it.copy(gatewayEnabled = v) } }, S.GATEWAY_HINT.t(lang), Filled.WifiTethering)
            if (s.gatewayEnabled) {
                SettingsDivider()
                val addr = remember { com.drfxai.maximus.desktop.helper.LanGateway.address() }
                SettingsNavRow(S.GATEWAY_ADDRESS.t(lang), ltr("${addr ?: "?"}:${s.gatewayPort}") + " · SOCKS5 / HTTP", Filled.Link,
                    trailing = { Icon(Filled.ContentCopy, null, tint = AppTheme.colors.textMuted, modifier = Modifier.size(18.dp)) }) {
                    runCatching {
                        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection("${addr ?: ""}:${s.gatewayPort}"), null)
                    }
                }
            }
        }
    }

@Composable
private fun AppearanceSettingsPage(c: AppController, s: DesktopSettings, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_APPEARANCE.t(lang), null, onBack) {
        SettingsSectionLabel(AndroidStrings.UI_THEME.t(lang), first = true)
        SettingsGroup {
            SettingsChoiceRow(AndroidStrings.UI_DARK.t(lang), s.darkTheme, { c.updateSettings { it.copy(darkTheme = true) } },
                AndroidStrings.UI_EASY_ON_THE_EYES_AT.t(lang), Filled.DarkMode)
            SettingsDivider()
            SettingsChoiceRow(AndroidStrings.UI_LIGHT.t(lang), !s.darkTheme, { c.updateSettings { it.copy(darkTheme = false) } },
                AndroidStrings.UI_BRIGHT_AND_HIGH_CONTRAST.t(lang), Filled.LightMode)
        }
        SettingsFootnote(AndroidStrings.UI_YOU_CAN_ALSO_SWITCH_WITH.t(lang))
        SettingsSectionLabel(AndroidStrings.SETTINGS_LANGUAGE.t(lang))
        SettingsGroup {
            SettingsChoiceRow("فارسی", s.language == "fa", { c.updateSettings { it.copy(language = "fa") } }, "ادامه به فارسی", Filled.Translate)
            SettingsDivider()
            SettingsChoiceRow("English", s.language == "en", { c.updateSettings { it.copy(language = "en") } }, "Continue in English", Filled.Translate)
        }
        SettingsFootnote(S.LANGUAGE_FOOTNOTE.t(lang))
        SettingsSectionLabel(AndroidStrings.UI_HARDENED_BROWSER.t(lang))
        SettingsGroup {
            SettingsSwitchRow(S3.BR_APP_WINDOW.t(lang), s.browserAppWindow, { on -> c.updateSettings { it.copy(browserAppWindow = on) } },
                subtitle = S3.BR_APP_WINDOW_D.t(lang), icon = Filled.Layers)
        }
    }

@Composable
private fun UpdatesSettingsPage(c: AppController, s: DesktopSettings, update: UpdateUi, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_APP_UPDATES.t(lang), null, onBack) {
        val offer by c.update.collectAsState()
        val state by c.updateState.collectAsState()
        val colors = AppTheme.colors
        SettingsGroup {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                AppLogo(44)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(S.APP_NAME.t(lang), color = colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(String.format(AndroidStrings.UI_VERSION.t(lang), ltr(BuildInfo.DISPLAY_VERSION)) + " · " + S.BUILD_BADGE.t(lang),
                        color = colors.textMuted, fontSize = 13.sp)
                }
                UpdateChip(update, lang) { if (offer == null) c.checkUpdate() }
            }
            SettingsDivider(inset = false)
            val o = offer
            SettingsNavRow(
                title = when {
                    update.checking -> AndroidStrings.UI_CHECKING.t(lang)
                    o != null -> String.format(S.UPDATE_AVAILABLE.t(lang), ltr("V" + o.version))
                    update.checkFailed -> AndroidStrings.UI_RETRY_UPDATE_CHECK.t(lang)
                    else -> AndroidStrings.UI_CHECK_FOR_UPDATES.t(lang)
                },
                subtitle = when {
                    state == "none" -> S.UPDATE_NONE.t(lang)
                    state != null -> state
                    else -> S.UPDATE_VERIFY_NOTE.t(lang)
                },
                icon = if (o != null) Filled.Download else Filled.Refresh,
                enabled = !update.checking,
                trailing = { if (o != null) PrimaryButton(S.UPDATE_INSTALL.t(lang), Filled.PlayArrow) { c.installUpdate() } else SettingsChevron() },
                onClick = { if (o == null) c.checkUpdate() }
            )
        }
        offer?.notes?.takeIf { it.isNotBlank() }?.let { notes ->
            SettingsSectionLabel(S.UPDATE_CHANGELOG.t(lang) + " · " + ltr("V" + offer!!.version))
            SettingsGroup {
                Text(notes, color = colors.textSecondary, fontSize = 13.sp, lineHeight = 19.sp, modifier = Modifier.fillMaxWidth().padding(16.dp))
            }
        }
        SettingsSectionLabel(S.UPDATES.t(lang))
        SettingsGroup {
            SettingsSwitchRow(S.AUTO_UPDATES.t(lang), s.checkUpdates, { v -> c.updateSettings { it.copy(checkUpdates = v) } }, S.UPDATE_VERIFY_NOTE.t(lang), Filled.Notifications)
            SettingsDivider()
            SettingsNavRow(S.UPDATE_CHECK_NOW.t(lang), null, Filled.Refresh, enabled = !update.checking) { c.checkUpdate() }
        }
    }

/** The engines this build carries, as the Android Engine updates inventory. */
fun engineInventory(): List<Pair<String, Boolean>> = listOf(
    "sing-box" to EngineId.SINGBOX, "Lantern / Radiance" to EngineId.RADIANCE, "Psiphon" to EngineId.PSIPHON_EXE,
    "Shir o Khorshid" to EngineId.SHIROKHORSHID_EXE, "wintun" to "wintun.dll",
).map { (name, file) -> name to AppPaths.engine(file).isFile }

@Composable
private fun EngineUpdatesSettingsPage(c: AppController, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_ENGINE_UPDATES.t(lang), null, onBack) {
        val inventory = remember { engineInventory() }
        val states by c.engineStates.collectAsState()
        val busy by c.engineBusy.collectAsState()
        val percent by c.enginePercent.collectAsState()
        val error by c.engineError.collectAsState()
        LaunchedEffect(Unit) { c.refreshEngines() }
        val colors = AppTheme.colors
        SettingsGroup {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsIconTile(Filled.Memory)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(AndroidStrings.UI_CONNECTION_ENGINES.t(lang), color = colors.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(2.dp))
                    Text(S.ENGINES_FOOTNOTE.t(lang), color = colors.textSecondary, fontSize = 12.5.sp, lineHeight = 17.sp)
                }
            }
        }
        SettingsSectionLabel(S.ENGINES_BUNDLED.t(lang))
        SettingsGroup {
            inventory.forEachIndexed { i, (name, bundled) ->
                if (i > 0) SettingsDivider(inset = false)
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(ltr(name), color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    SettingsStatusChip(
                        (if (bundled) AndroidStrings.UI_INCLUDED_IN_THE_APP else AndroidStrings.UI_UNAVAILABLE_ON_THIS_DEVICE).t(lang),
                        if (bundled) colors.statusConnected else colors.textMuted
                    )
                }
            }
        }
        SettingsSectionLabel(S.ENGINES_DOWNLOADABLE.t(lang))
        SettingsGroup {
            com.drfxai.maximus.core.engine.WindowsEngines.downloadable.forEachIndexed { i, w ->
                if (i > 0) SettingsDivider(inset = false)
                val st = states.firstOrNull { it.id == w.id }
                val installed = st?.installedVersion
                val pinned = st?.pinnedVersion
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ltr(w.name), color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            val detail = listOfNotNull(
                                pinned?.let { ltr("v$it") }, st?.size?.takeIf { it > 0 }?.let { ltr("%.1f MB".format(it / 1_048_576.0)) }, ltr(w.license),
                                if (w.usedBy.isEmpty()) S.ENGINE_ADVANCED_ONLY.t(lang) else null,
                            ).joinToString(" · ")
                            Text(detail, color = colors.textMuted, fontSize = 12.sp, lineHeight = 16.sp)
                        }
                        Spacer(Modifier.width(12.dp))
                        when {
                            busy == w.id -> SettingsStatusChip(String.format(S.ENGINE_WORKING.t(lang), percent), colors.primary)
                            pinned == null -> SettingsStatusChip(S.ENGINE_NOT_IN_BUILD.t(lang).substringBefore('.').take(40), colors.textMuted)
                            installed != null -> {
                                SettingsStatusChip(String.format(S.ENGINE_INSTALLED.t(lang), ltr("v$installed")), colors.statusConnected)
                                Spacer(Modifier.width(8.dp))
                                SecondaryButton(S.ENGINE_REMOVE.t(lang), Filled.Delete, enabled = busy == null, accent = colors.statusError) { c.removeEngine(w.id) }
                            }
                            else -> PrimaryButton(S.ENGINE_DOWNLOAD.t(lang), Filled.Download, enabled = busy == null) { c.downloadEngine(w.id) }
                        }
                    }
                    error?.takeIf { it.first == w.id }?.let { (_, msg) ->
                        Spacer(Modifier.height(6.dp))
                        Text(msg.take(300), color = colors.statusError, fontSize = 12.sp, lineHeight = 16.sp)
                    }
                }
            }
        }
        SettingsSectionLabel(S.ENGINES_UNAVAILABLE.t(lang))
        SettingsGroup {
            com.drfxai.maximus.core.engine.WindowsEngines.ALL.filter { it.delivery == com.drfxai.maximus.core.engine.WindowsEngines.Delivery.NOT_ON_WINDOWS }
                .forEachIndexed { i, w ->
                    if (i > 0) SettingsDivider(inset = false)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(ltr(w.name), color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                            Text(ltr(w.note), color = colors.textMuted, fontSize = 12.sp, lineHeight = 16.sp)
                        }
                        SettingsStatusChip(S.ENGINE_NOT_ON_WINDOWS.t(lang), colors.textMuted)
                    }
                }
        }
    }

@Composable
private fun DiagnosticsSettingsPage(c: AppController, lang: String, onBack: () -> Unit, onOpenLogs: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_DIAGNOSTICS.t(lang), null, onBack) {
        var confirm by remember { mutableStateOf(false) }
        SettingsSectionLabel(AndroidStrings.UI_ENGINE.t(lang), first = true)
        SettingsGroup {
            SettingsNavRow(AndroidStrings.UI_LIVE_LOGS_TELEMETRY.t(lang), AndroidStrings.UI_CONNECTION_EVENTS_ENGINE_OUTPUT_AND.t(lang), Filled.Analytics, onClick = onOpenLogs)
            SettingsDivider()
            SettingsNavRow(S.WIZARD_RERUN.t(lang), S.WIZARD_HINT.t(lang), Filled.Bolt) { c.runWizard() }
        }
        SettingsSectionLabel(AndroidStrings.UI_ADVANCED.t(lang))
        SettingsGroup {
            SettingsNavRow(AndroidStrings.UI_RESET_ALL_SETTINGS.t(lang), AndroidStrings.UI_RESTORE_ROUTING_AND_ENGINE_SETTINGS.t(lang), Filled.RestartAlt,
                iconTint = AppTheme.colors.statusError, titleColor = AppTheme.colors.statusError) { confirm = true }
        }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = AppTheme.colors.surfaceCard,
            title = { Text(AndroidStrings.UI_RESET_ALL_SETTINGS.t(lang), color = AppTheme.colors.textPrimary) },
            text = { Text(S.RESET_CONFIRM.t(lang), color = AppTheme.colors.textSecondary) },
            confirmButton = { TextButton({ confirm = false; c.resetSettings() }) { Text(S.RESET.t(lang), color = AppTheme.colors.statusError) } },
            dismissButton = { TextButton({ confirm = false }) { Text(S.CANCEL.t(lang), color = AppTheme.colors.textSecondary) } },
        )
    }

@Composable
private fun WindowsSettingsPage(c: AppController, lang: String, onBack: () -> Unit) =
    SettingsPageScaffold(S.HUB_WINDOWS.t(lang), S.HUB_WINDOWS_SUB.t(lang), onBack) {
        val autostart by c.autostart.collectAsState()
        var helperTask by remember { mutableStateOf(false) }
        SettingsGroup {
            SettingsSwitchRow(S.AUTOSTART.t(lang), autostart, { c.setAutostart(it) }, null, Filled.RestartAlt)
            SettingsDivider()
            SettingsSwitchRow(S.HELPER_TASK.t(lang), helperTask, { helperTask = it; c.setHelperTask(it) }, null, Filled.Shield)
        }
        SettingsFootnote(S.UNSIGNED_NOTE.t(lang))
    }

@Composable
private fun AboutSettingsPage(lang: String, onBack: () -> Unit, onOpenTour: () -> Unit) =
    SettingsPageScaffold(AndroidStrings.UI_ABOUT_COMMUNITY.t(lang), null, onBack) {
        SettingsGroup {
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                AppLogo(52)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text("Maximus VPN", color = AppTheme.colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text(String.format(AndroidStrings.UI_VERSION.t(lang), ltr(BuildInfo.DISPLAY_VERSION)), color = AppTheme.colors.textMuted, fontSize = 13.sp)
                }
            }
            SettingsDivider(inset = false)
            SettingsInfoLine(AndroidStrings.UI_DEVELOPER.t(lang), "DrFXAi")
            SettingsInfoLine(S.PLATFORM.t(lang), S.BUILD_BADGE.t(lang))
            SettingsInfoLine(AndroidStrings.UI_ENGINES.t(lang), ltr("sing-box · Radiance · Psiphon · Shir o Khorshid"))
            SettingsInfoLine(AndroidStrings.UI_PROTOCOLS.t(lang), ltr("VLESS · VMess · Trojan · Shadowsocks · Hysteria2 · TUIC · WireGuard"))
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.height(10.dp))
        SettingsGroup {
            SettingsNavRow(AndroidStrings.UI_ARCHITECTURE_SECURITY_MODEL.t(lang), S.TOUR_ROW_SUB.t(lang), Filled.AutoAwesome, onClick = onOpenTour)
        }
        SettingsSectionLabel(AndroidStrings.UI_COMMUNITY.t(lang))
        SettingsGroup {
            SettingsNavRow("Telegram", AndroidStrings.UI_NEWS_UPDATES_AND_COMMUNITY.t(lang), leading = { LogoTile { com.example.ui.popups.TelegramLogo(size = 20.dp) } },
                trailing = { ExternalIcon() }) { Links.open(Links.TELEGRAM) }
            SettingsDivider()
            SettingsNavRow("YouTube", AndroidStrings.UI_TUTORIALS_AND_GUIDES.t(lang), leading = { LogoTile { com.example.ui.popups.YouTubeLogo(size = 20.dp) } },
                trailing = { ExternalIcon() }) { Links.open(Links.YOUTUBE) }
            SettingsDivider()
            SettingsNavRow("GitHub", AndroidStrings.UI_SOURCE_CODE_ISSUES_AND_CONTRIBUTIONS.t(lang), leading = { LogoTile { com.example.ui.popups.GitHubLogo(size = 20.dp) } },
                trailing = { ExternalIcon() }) { Links.open(Links.GITHUB) }
        }
    }

/** The community logos (the Android BrandIcons, shared source) on an elevated tile, as the Android About page. */
@Composable
private fun LogoTile(logo: @Composable () -> Unit) {
    Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(AppTheme.colors.surfaceElevated), contentAlignment = Alignment.Center) { logo() }
}
