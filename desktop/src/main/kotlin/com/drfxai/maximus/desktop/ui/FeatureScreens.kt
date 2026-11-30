package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.finder.ConfigFinder
import com.drfxai.maximus.core.ipc.ConnectionMode
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.net.PublicIp
import com.drfxai.maximus.core.net.TrafficFormat
import com.drfxai.maximus.core.routing.RouteAction
import com.drfxai.maximus.core.routing.RoutingRules
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme

@Composable
private fun Field(value: String, onChange: (String) -> Unit, placeholder: String, minHeight: Int = 52, mono: Boolean = false) {
    val colors = AppTheme.colors
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth().heightIn(min = minHeight.dp),
        placeholder = { Text(placeholder, fontSize = 12.5.sp, color = colors.textMuted) },
        shape = RoundedCornerShape(14.dp),
        textStyle = androidx.compose.material3.MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary, fontFamily = if (mono) FontFamily.Monospace else null),
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = colors.primary, unfocusedBorderColor = colors.borderMedium,
            focusedContainerColor = colors.surfaceInput, unfocusedContainerColor = colors.surfaceInput, cursorColor = colors.primary))
}

@Composable
fun Chip(text: String, selected: Boolean, flag: String? = null, onClick: () -> Unit) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Row(Modifier.clip(shape).background(if (selected) c.primary else c.surfaceElevated).border(1.dp, if (selected) c.primary else c.borderSubtle, shape)
        .clickable(onClick = onClick).padding(horizontal = 11.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (flag != null) { CountryFlag(flag, 12); Spacer(Modifier.width(6.dp)) }
        Text(text, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = if (selected) c.onPrimary else c.textLight, maxLines = 1)
    }
}

// ---------------------------------------------------------------- Home additions

/** Public IP card: flag, address, city and network of the exit, as seen from outside. */
@Composable
fun PublicIpCard(ip: PublicIp?, status: HelperStatus?, lang: String, onRefresh: () -> Unit) {
    if (status?.state != TunnelState.CONNECTED) return
    val c = AppTheme.colors
    MaximusCard(corner = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CountryFlag(ip?.countryCode ?: status.exit?.country, 24)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(S.PUBLIC_IP.t(lang), color = c.textSecondary, fontSize = 12.sp)
                Text(ltr(ip?.ip ?: status.exit?.ip ?: "…"), color = c.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
                val line = listOfNotNull(ip?.city, ip?.country ?: status.exit?.country, ip?.asn?.let { a -> ltr(a + (ip.org?.let { " · $it" } ?: "")) }).joinToString(" · ")
                if (line.isNotEmpty()) Text(line, color = c.textSecondary, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            RoundIconButton(Filled.Refresh, S.REFRESH.t(lang)) { onRefresh() }
        }
    }
}

/** Connection duration and live up/down totals (sing-box stats), plus the LAN gateway address when on. */
@Composable
fun StatsCard(status: HelperStatus?, lang: String) {
    if (status?.state != TunnelState.CONNECTED) return
    val c = AppTheme.colors
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(status.connectedSinceMs) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(1000) } }
    MaximusCard(corner = 16.dp) {
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Stat(S.DURATION.t(lang), ltr(TrafficFormat.duration(now - (status.connectedSinceMs ?: now))), Filled.Timer)
            Stat(S.UPLOAD.t(lang), ltr(TrafficFormat.bytes(status.uploadBytes ?: 0)), Filled.Speed)
            Stat(S.DOWNLOAD.t(lang), ltr(TrafficFormat.bytes(status.downloadBytes ?: 0)), Filled.Speed)
            Spacer(Modifier.weight(1f))
            StatusChip(if (status.mode == ConnectionMode.SYSTEM_PROXY) S.MODE_PROXY.t(lang) else "TUN", c.primary)
        }
        status.gatewayAddress?.let {
            Spacer(Modifier.height(8.dp))
            Text("${S.GATEWAY_ADDRESS.t(lang)}: ${ltr(it)}", color = c.textLight, fontSize = 12.5.sp)
        }
    }
}

@Composable
private fun Stat(label: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    val c = AppTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, size = 30); Spacer(Modifier.width(8.dp))
        Column {
            Text(label, color = c.textSecondary, fontSize = 11.5.sp)
            Text(value, color = c.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace)
        }
    }
}

// ---------------------------------------------------------------- Config finder (+ clean IPs)

@Composable
fun FinderScreen(c: AppController, lang: String) {
    val results by c.finderResults.collectAsState()
    val running by c.finderRunning.collectAsState()
    val progress by c.finderProgress.collectAsState()
    val settings by c.settings.collectAsState()
    val clean by c.cleanIps.collectAsState()
    val cleanRunning by c.cleanRunning.collectAsState()
    val colors = AppTheme.colors
    var country by remember { mutableStateOf<String?>(null) }
    var sort by remember { mutableStateOf(ConfigFinder.Sort.LATENCY) }
    var maxLatency by remember { mutableStateOf<Long?>(null) }
    var sources by remember { mutableStateOf(settings.finderSources.joinToString("\n")) }
    Page {
        PageHeader(S.NAV_FINDER.t(lang), S.FINDER_SUBTITLE.t(lang))
        MaximusCard(corner = 20.dp) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!running) PrimaryButton(S.FINDER_START.t(lang), Filled.PlayArrow) { c.startFinder() }
                else SecondaryButton(S.FINDER_STOP.t(lang), Filled.Stop, accent = colors.statusError) { c.stopFinder() }
                SecondaryButton(S.FINDER_RETEST.t(lang), Filled.Refresh, enabled = !running && results.isNotEmpty()) { c.retestFinder() }
                Spacer(Modifier.weight(1f))
                if (running) Text(ltr("${progress.first}/${progress.second}"), color = colors.textSecondary, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
            }
            if (running && progress.second > 0) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(progress = { progress.first.toFloat() / progress.second }, Modifier.fillMaxWidth(), color = colors.primary, trackColor = colors.surfaceElevated)
            }
            Spacer(Modifier.height(10.dp))
            Text(S.FINDER_UNTRUSTED.t(lang), color = colors.statusWarning, fontSize = 12.sp)
        }
        PickerGroupLabel(S.FINDER_RESULTS.t(lang), ConfigFinder.view(results.values, null, null, sort).size.toString())
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(S.ALL_COUNTRIES.t(lang), country == null) { country = null }
            ConfigFinder.countries(results.values).forEach { (cc, n) -> Chip("$cc · $n", country == cc, flag = cc) { country = cc } }
            Spacer(Modifier.width(12.dp))
            Chip(S.SORT_LATENCY.t(lang), sort == ConfigFinder.Sort.LATENCY) { sort = ConfigFinder.Sort.LATENCY }
            Chip(S.SORT_COUNTRY.t(lang), sort == ConfigFinder.Sort.COUNTRY) { sort = ConfigFinder.Sort.COUNTRY }
            listOf(null, 300L, 800L, 1500L).forEach { ms -> Chip(ms?.let { "≤ ${it} ms" } ?: "${S.MAX_LATENCY.t(lang)}: ∞", maxLatency == ms) { maxLatency = ms } }
        }
        val shown = ConfigFinder.view(results.values, country, maxLatency, sort)
        PickerGroupCard {
            if (shown.isEmpty()) ConfigMethodRow(S.FINDER_RESULTS.t(lang), S.FINDER_NONE.t(lang), Filled.Public, colors.textMuted, onClick = null)
            shown.take(200).forEachIndexed { i, r ->
                if (i > 0) PickerDivider()
                ConfigMethodRow(r.name, ltr("${r.latencyMs ?: "?"} ms · ${r.country ?: "?"} · ${r.source}"), Filled.Public, colors.primary,
                    onClick = null, chip = r.link.substringBefore("://").uppercase().take(3), trailing = {
                        CountryFlag(r.country, 18)
                        Spacer(Modifier.width(10.dp))
                        RoundIconButton(Filled.Add, S.FINDER_ADD.t(lang)) { c.addFound(r.key) }
                    })
            }
        }
        PickerGroupLabel(S.FINDER_SOURCES.t(lang), if (settings.finderSources.isEmpty()) "${ConfigFinder.defaultChannels().size}" else "${settings.finderSources.size}")
        MaximusCard(corner = 20.dp) {
            Text(S.FINDER_SOURCES_HINT.t(lang), color = colors.textSecondary, fontSize = 12.5.sp)
            Spacer(Modifier.height(8.dp))
            Field(sources, { sources = it }, "tg:channel_name\nhttps://example.com/sub.txt", minHeight = 90, mono = true)
            Spacer(Modifier.height(8.dp))
            PrimaryButton(S.SAVE.t(lang), Filled.Check) {
                c.updateSettings { st -> st.copy(finderSources = sources.lines().map { it.trim() }.filter { ConfigFinder.Source(it).valid }.take(ConfigFinder.MAX_SOURCES)) }
            }
        }
        PickerGroupLabel(S.CLEAN_IP_TITLE.t(lang), if (clean.isNotEmpty()) clean.size.toString() else null)
        MaximusCard(corner = 20.dp) {
            Text(S.CLEAN_IP_HINT.t(lang), color = colors.textSecondary, fontSize = 12.5.sp)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!cleanRunning) PrimaryButton(S.CLEAN_IP_SCAN.t(lang), Filled.Speed) { c.startCleanIps() }
                else SecondaryButton(S.FINDER_STOP.t(lang), Filled.Stop, accent = colors.statusError) { c.stopCleanIps() }
                SecondaryButton(S.CLEAN_IP_USE.t(lang), Filled.Cloud, enabled = clean.isNotEmpty()) { c.useCleanIpsForCdnEdge() }
                if (cleanRunning) CircularProgressIndicator(Modifier.size(18.dp), color = colors.primary, strokeWidth = 2.dp)
            }
            clean.take(10).forEach { p ->
                Text(ltr("${p.ip}   ${p.handshakeMs} ms"), color = colors.textLight, fontSize = 13.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(top = 4.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

// ---------------------------------------------------------------- Routing

@Composable
fun RoutingScreen(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val r = settings.routing
    val colors = AppTheme.colors
    fun text(a: RouteAction) = r.rules.filter { it.action == a }.joinToString("\n") { it.match }
    var direct by remember { mutableStateOf(text(RouteAction.DIRECT)) }
    var proxy by remember { mutableStateOf(text(RouteAction.PROXY)) }
    var block by remember { mutableStateOf(text(RouteAction.BLOCK)) }
    var apps by remember { mutableStateOf(r.appBypass.joinToString("\n")) }
    var invalid by remember { mutableStateOf<List<String>>(emptyList()) }
    Page {
        PageHeader(S.NAV_ROUTING.t(lang), S.ROUTING_SUBTITLE.t(lang))
        PickerGroupCard {
            SwitchRow(S.IRAN_DIRECT.t(lang), r.iranDirect, { v -> c.updateSettings { it.copy(routing = it.routing.copy(iranDirect = v)) } }, S.IRAN_DIRECT_HINT.t(lang), Filled.Language)
            GroupDivider()
            SwitchRow(S.PING_DIRECT.t(lang), r.pingDirect, { v -> c.updateSettings { it.copy(routing = it.routing.copy(pingDirect = v)) } }, null, Filled.Speed)
        }
        Text(S.RULES_HINT.t(lang), color = colors.textSecondary, fontSize = 12.5.sp, modifier = Modifier.padding(top = 14.dp, start = 4.dp, end = 4.dp))
        PickerGroupLabel(S.RULES_BLOCK.t(lang)); Field(block, { block = it }, "ads.example.com", 70, mono = true)
        PickerGroupLabel(S.RULES_DIRECT.t(lang)); Field(direct, { direct = it }, "bank.example\n10.0.0.0/8", 70, mono = true)
        PickerGroupLabel(S.RULES_PROXY.t(lang)); Field(proxy, { proxy = it }, "keyword:google", 70, mono = true)
        PickerGroupLabel(S.APP_BYPASS.t(lang), if (settings.mode == ConnectionMode.TUN) null else S.MODE_TUN.t(lang))
        Text(S.APP_BYPASS_HINT.t(lang), color = colors.textSecondary, fontSize = 12.5.sp, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
        Field(apps, { apps = it }, "steam.exe", 60, mono = true)
        if (invalid.isNotEmpty()) Text(String.format(S.RULES_INVALID.t(lang), invalid.joinToString(", ")), color = colors.statusError, fontSize = 12.5.sp, modifier = Modifier.padding(top = 8.dp))
        Spacer(Modifier.height(10.dp))
        PrimaryButton(S.SAVE_RULES.t(lang), Filled.Check) {
            val parts = listOf(RouteAction.BLOCK to block, RouteAction.DIRECT to direct, RouteAction.PROXY to proxy).map { (a, t) -> RoutingRules.parseLines(t, a) }
            val appList = apps.lines().map { it.trim() }.filter { it.isNotEmpty() }
            invalid = parts.flatMap { it.second } + appList.filter { RoutingRules.appName(it) == null }
            c.updateSettings { st -> st.copy(routing = st.routing.copy(rules = parts.flatMap { it.first }, appBypass = appList.mapNotNull(RoutingRules::appName).distinct())) }
        }
        Spacer(Modifier.height(16.dp))
    }
}

// ---------------------------------------------------------------- Settings additions

@Composable
fun FeatureSettings(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val update by c.update.collectAsState()
    val updateState by c.updateState.collectAsState()
    val colors = AppTheme.colors
    PickerGroupLabel(S.MODE_GROUP.t(lang))
    PickerGroupCard {
        ConfigMethodRow(S.MODE_TUN.t(lang), S.MODE_TUN_HINT.t(lang), Filled.Shield, colors.primary, settings.mode == ConnectionMode.TUN,
            { c.updateSettings { it.copy(mode = ConnectionMode.TUN) } })
        PickerDivider()
        ConfigMethodRow(S.MODE_PROXY.t(lang), S.MODE_PROXY_HINT.t(lang), Filled.Public, colors.primary, settings.mode == ConnectionMode.SYSTEM_PROXY,
            { c.updateSettings { it.copy(mode = ConnectionMode.SYSTEM_PROXY) } })
        PickerDivider()
        SwitchRow(S.PREFLIGHT.t(lang), settings.preflight, { v -> c.updateSettings { it.copy(preflight = v) } }, S.PREFLIGHT_HINT.t(lang), Filled.CheckCircle)
        GroupDivider()
        SwitchRow(S.QUALITY_SMART.t(lang), settings.qualitySmart, { v -> c.updateSettings { it.copy(qualitySmart = v) } }, S.QUALITY_SMART_HINT.t(lang), Filled.Speed)
    }
    PickerGroupLabel(S.ENGINE_OPTIONS.t(lang))
    MaximusCard(corner = 20.dp) {
        Text(S.PSIPHON_COUNTRY.t(lang), color = colors.textSecondary, fontSize = 12.5.sp)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip(S.PSIPHON_COUNTRY_ANY.t(lang), settings.psiphonRegion.isEmpty()) { c.updateSettings { it.copy(psiphonRegion = "") } }
            listOf("DE", "NL", "FR", "GB", "US", "CA", "SE", "FI", "AT", "CH", "SG", "JP").forEach { cc ->
                Chip(cc, settings.psiphonRegion == cc, flag = cc) { c.updateSettings { it.copy(psiphonRegion = cc) } }
            }
        }
        Text(S.CDN_EDGE.t(lang), color = colors.textSecondary, fontSize = 12.5.sp)
        var ips by remember { mutableStateOf(settings.cdnEdgeIps) }
        var sni by remember { mutableStateOf(settings.cdnEdgeSni) }
        LaunchedEffect(settings.cdnEdgeIps) { ips = settings.cdnEdgeIps }
        Spacer(Modifier.height(6.dp))
        Field(ips, { ips = it }, "104.16.0.0/13 172.64.1.1", mono = true)
        Text(S.CDN_EDGE_HINT.t(lang), color = colors.textMuted, fontSize = 11.5.sp, modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
        Field(sni, { sni = it }, S.CDN_SNI.t(lang), mono = true)
        Spacer(Modifier.height(8.dp))
        val err = com.drfxai.maximus.core.engine.PsiphonConfig.parseCdnEdge(ips, sni).exceptionOrNull()?.message
        if (err != null) Text(err, color = colors.statusError, fontSize = 12.sp)
        PrimaryButton(S.SAVE.t(lang), Filled.Check, enabled = err == null) { c.updateSettings { it.copy(cdnEdgeIps = ips.trim(), cdnEdgeSni = sni.trim()) } }
    }
    PickerGroupLabel(S.GATEWAY_GROUP.t(lang))
    PickerGroupCard {
        SwitchRow(S.GATEWAY.t(lang), settings.gatewayEnabled, { v -> c.updateSettings { it.copy(gatewayEnabled = v) } }, S.GATEWAY_HINT.t(lang), Filled.Hub)
        if (settings.gatewayEnabled) {
            GroupDivider()
            val addr = remember { com.drfxai.maximus.desktop.helper.LanGateway.address() }
            InfoRow(S.GATEWAY_ADDRESS.t(lang), ltr("${addr ?: "?"}:${settings.gatewayPort}") + " · SOCKS5 / HTTP", Filled.Link)
        }
    }
    PickerGroupLabel(S.UPDATES.t(lang))
    PickerGroupCard {
        SwitchRow(S.AUTO_UPDATES.t(lang), settings.checkUpdates, { v -> c.updateSettings { it.copy(checkUpdates = v) } }, S.UPDATE_VERIFY_NOTE.t(lang), Filled.Notifications)
        GroupDivider()
        InfoRow(update?.let { String.format(S.UPDATE_AVAILABLE.t(lang), ltr("V" + it.version)) } ?: S.CHECK_UPDATES.t(lang),
            when { updateState == "none" -> S.UPDATE_NONE.t(lang); updateState != null -> updateState; else -> null }, Filled.Refresh) {
            if (update != null) PrimaryButton(S.UPDATE_INSTALL.t(lang), Filled.PlayArrow) { c.installUpdate() }
            else SecondaryButton(S.CHECK_UPDATES.t(lang), Filled.Refresh) { c.checkUpdate() }
        }
        GroupDivider()
        InfoRow(S.WIZARD_RERUN.t(lang), null, Filled.Bolt) { SecondaryButton(S.WIZARD_TITLE.t(lang), Filled.Bolt) { c.runWizard() } }
    }
}

// ---------------------------------------------------------------- Quick-start wizard

@Composable
fun WizardDialog(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val advice by c.wizard.collectAsState()
    val running by c.wizardRunning.collectAsState()
    val colors = AppTheme.colors
    LaunchedEffect(Unit) { if (!settings.wizardDone && advice == null && !running) c.runWizard() }
    if (advice == null && !running) return
    if (settings.wizardDone && advice == null) return
    AlertDialog(onDismissRequest = { c.skipWizard() }, containerColor = colors.surfaceCard,
        title = { Text(S.WIZARD_TITLE.t(lang), color = colors.textPrimary, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(S.WIZARD_INTRO.t(lang), color = colors.textSecondary, fontSize = 13.sp)
                val a = advice
                if (a == null) Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = colors.primary, strokeWidth = 2.dp); Spacer(Modifier.width(10.dp))
                    Text(S.WIZARD_RUNNING.t(lang), color = colors.textLight)
                } else {
                    Text(if (lang == "fa") a.reasonFa else a.reasonEn, color = colors.textPrimary, fontSize = 14.sp)
                    Text("${selectionLabel(a.selection, emptyList(), lang)} · ${if (a.mode == com.drfxai.maximus.core.net.NetworkWizard.Mode.TUN) S.MODE_TUN.t(lang) else S.MODE_PROXY.t(lang)}",
                        color = colors.primary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                }
            }
        },
        confirmButton = { PrimaryButton(S.WIZARD_APPLY.t(lang), enabled = advice != null) { c.applyWizard() } },
        dismissButton = { TextButton(onClick = { c.skipWizard() }) { Text(S.WIZARD_SKIP.t(lang), color = colors.textSecondary) } })
}

/** Log line source, e.g. "[psiphon]" -> "psiphon". */
fun logSource(line: String): String = Regex("\\[([A-Za-z0-9_-]{2,24})]").find(line)?.groupValues?.get(1) ?: "app"


private val flagCache = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<androidx.compose.ui.graphics.painter.Painter>>()

/**
 * A country flag (flag-icons 7.5.0, MIT, 4:3 SVG; Windows has no flag emoji), or the ISO code in a small badge when
 * there is no flag for it.
 */
@Composable
fun CountryFlag(code: String?, height: Int = 14) {
    val cc = code?.trim()?.lowercase()?.takeIf { it.length == 2 && it.all { ch -> ch in 'a'..'z' } }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val painter = cc?.let { k ->
        flagCache.getOrPut(k) {
            java.util.Optional.ofNullable(runCatching {
                AppController::class.java.getResourceAsStream("/flags/$k.svg")?.use { androidx.compose.ui.res.loadSvgPainter(it, density) }
            }.getOrNull())
        }.orElse(null)
    }
    val shape = RoundedCornerShape(3.dp)
    if (painter != null) androidx.compose.foundation.Image(painter, cc.uppercase(),
        Modifier.size(width = (height * 4 / 3).dp, height = height.dp).clip(shape), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
    else Text(cc?.uppercase() ?: "—", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = AppTheme.colors.textLight,
        modifier = Modifier.clip(shape).background(AppTheme.colors.surfaceElevated).padding(horizontal = 4.dp, vertical = 1.dp))
}
