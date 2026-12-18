package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.log.LogLines
import com.drfxai.maximus.core.log.LogPrivacy
import com.drfxai.maximus.desktop.LogFiles
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.BuildInfo
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.desktop.ui.icons.Rounded
import com.example.ui.theme.AppTheme
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File

/** A page: the accent wash behind, a centred column of at most 760 dp. */
@Composable
internal fun Page(scroll: Boolean = true, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Box(Modifier.fillMaxSize().background(accentWash(AppTheme.colors.primary)), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 760.dp).fillMaxSize().then(if (scroll) Modifier.verticalScroll(rememberScrollState()) else Modifier)
                .padding(horizontal = 28.dp, vertical = 24.dp),
            content = content
        )
    }
}

/**
 * Connection: the Android method picker (ConfigFreeMethodPicker) for the methods this build has: Smart Connect, the
 * relay networks (Lantern, Psiphon over Lantern, Psiphon) and the user's personal configs.
 */
@Composable
fun ConnectionScreen(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    val colors = AppTheme.colors
    // The Android picker accent (HomeScreen ConfigFreeConnectButton), dark and light.
    val accent = if (colors.isDark) androidx.compose.ui.graphics.Color(0xFF70EFF3) else androidx.compose.ui.graphics.Color(0xFF00646D)
    fun pick(key: String) = c.updateSettings { it.copy(selection = key) }
    Page {
        PageHeader(S.NAV_ENGINES.t(lang), AndroidStrings.UI_CHOOSE_A_BUILT_IN_CONNECTION.t(lang))
        PickerGroupLabel(S.SMART.t(lang), S.RECOMMENDED.t(lang))
        PickerGroupCard {
            ConfigMethodRow(S.SMART.t(lang), S.SMART_HINT.t(lang), Filled.Bolt, colors.primary, settings.selection == "smart", { pick("smart") },
                badge = S.RECOMMENDED.t(lang) to true)
        }
        PickerGroupLabel(AndroidStrings.UI_PICKER_RELAY_NETWORKS.t(lang), AndroidStrings.UI_PICKER_RELAY_NETWORKS_HINT.t(lang))
        PickerGroupCard {
            // Phase A UX: plain label plus the engine's name ("Hard to block · Lantern"), as Android MethodCategory.title.
            ConfigMethodRow(plainTitle(AndroidStrings.METHOD_HARD_TO_BLOCK.t(lang), S.LANTERN.t(lang)), AndroidStrings.PICKER_DESC_RADIANCE.t(lang), Filled.Lightbulb, accent,
                settings.selection == EngineId.LANTERN.key, { pick(EngineId.LANTERN.key) }, badge = AndroidStrings.UI_PICKER_ENGINE.t(lang) to false)
            PickerDivider()
            ConfigMethodRow(plainTitle(AndroidStrings.METHOD_HARD_TO_BLOCK.t(lang), S.PSIPHON_OVER_LANTERN.t(lang)), AndroidStrings.PICKER_DESC_PSIPHON_RADIANCE.t(lang), Rounded.Layers, accent,
                settings.selection == EngineId.PSIPHON_OVER_LANTERN.key, { pick(EngineId.PSIPHON_OVER_LANTERN.key) })
            PickerDivider()
            ConfigMethodRow(plainTitle(AndroidStrings.METHOD_HARD_TO_BLOCK.t(lang), S.PSIPHON.t(lang)), AndroidStrings.PICKER_DESC_PSIPHON.t(lang) + " · " + S.USUALLY_BLOCKED.t(lang) + " · " + S.MANUAL_HINT.t(lang), Filled.Shield, accent,
                settings.selection == EngineId.PSIPHON.key, { pick(EngineId.PSIPHON.key) })
            PickerDivider()
            ConfigMethodRow(plainTitle(AndroidStrings.METHOD_HARD_TO_BLOCK.t(lang), S.SHIROKHORSHID.t(lang)), S.SHIROKHORSHID_DESC.t(lang) + " · " + S.USUALLY_BLOCKED.t(lang) + " · " + S.MANUAL_HINT.t(lang), Filled.Cloud, accent,
                settings.selection == EngineId.SHIROKHORSHID.key, { pick(EngineId.SHIROKHORSHID.key) })
            PickerDivider()
            ConfigMethodRow(plainTitle(AndroidStrings.METHOD_HARD_TO_BLOCK.t(lang), S.SHIROKHORSHID_OVER_LANTERN.t(lang)), S.SHIROKHORSHID_OVER_LANTERN_DESC.t(lang) + " · " + S.MANUAL_HINT.t(lang), Rounded.Layers, accent,
                settings.selection == EngineId.SHIROKHORSHID_OVER_LANTERN.key, { pick(EngineId.SHIROKHORSHID_OVER_LANTERN.key) })
        }
        // Downloadable engines (Android parity): Tor through Snowflake, Cloudflare WARP over MASQUE (usque) and Aether, once downloaded.
        val engines by c.engineStates.collectAsState()
        androidx.compose.runtime.LaunchedEffect(Unit) { c.refreshEngines() }
        PickerGroupLabel(S.DOWNLOADABLE_METHODS.t(lang), S.DOWNLOADABLE_HINT.t(lang))
        PickerGroupCard {
            listOf(Triple(EngineId.TOR, S.TOR, S.TOR_DESC), Triple(EngineId.MASQUE, S.MASQUE, S.MASQUE_DESC), Triple(EngineId.AETHER, S.AETHER, S.AETHER_DESC)).forEachIndexed { i, (e, name, desc) ->
                if (i > 0) PickerDivider()
                val installed = engines.firstOrNull { it.id == e.downloadable }?.installedVersion != null
                val note = if (installed) (if (e == EngineId.AETHER) aetherModeLabel(settings.aetherMode, lang) + " · " else "") + S.MANUAL_HINT.t(lang) else S.ENGINE_NOT_DOWNLOADED.t(lang) + " · " + S.DOWNLOADABLE_HINT.t(lang)
                ConfigMethodRow(name.t(lang), desc.t(lang) + " · " + note, if (e == EngineId.TOR) Filled.Security else Filled.Public,
                    if (installed) accent else colors.textMuted, settings.selection == e.key, if (installed) ({ pick(e.key) }) else null)
            }
        }
        PickerGroupLabel(S.CHAINS.t(lang), S.CHAINS_HINT.t(lang))
        PickerGroupCard {
            if (book.nodes.isEmpty()) ConfigMethodRow(S.CHAINS.t(lang), S.CHAIN_NEEDS_NODE.t(lang), Filled.Link, colors.textMuted, onClick = null)
            var first = true
            book.nodes.take(6).forEach { n ->
                listOf(EngineId.CHAIN_PSIPHON_NODE, EngineId.CHAIN_NODE_PSIPHON, EngineId.CHAIN_LANTERN_NODE).forEach { e ->
                    if (!first) PickerDivider(); first = false
                    val key = "${e.key}:${n.id}"
                    ConfigMethodRow(chainLabel(key, book.nodes, lang) ?: key, "${n.protocol.label} · " + S.MANUAL_HINT.t(lang), Filled.Link, accent,
                        settings.selection == key, { pick(key) })
                }
            }
        }
        PickerGroupLabel(AndroidStrings.METHOD_OWN_SERVER.t(lang), S.PERSONAL_CONFIGS.t(lang) + " · " + book.nodes.size)
        PickerGroupCard {
            if (book.nodes.isEmpty()) {
                ConfigMethodRow(S.PERSONAL_CONFIGS.t(lang), S.NO_NODES.t(lang), Filled.Dns, colors.textMuted, onClick = null)
            }
            book.nodes.forEachIndexed { i, n ->
                if (i > 0) PickerDivider()
                ConfigMethodRow(n.name, "${n.protocol.label}${udpNote(n, lang)} · ${nodeTestText(n, lang)}", Filled.Dns, colors.primary,
                    settings.selection == "node:${n.id}", { pick("node:${n.id}") }, chip = protocolChip(n))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** " · needs UDP" for a personal config that rides UDP (WireGuard, Hysteria2, TUIC, QUIC transport), else "". */
fun udpNote(n: Node, lang: String): String =
    if (com.drfxai.maximus.core.link.NodeTransport.needsUdp(n.protocol, n.outbound)) " · " + S.NEEDS_UDP.t(lang) else ""

fun protocolChip(n: Node): String = when (n.protocol.label) {
    "VLESS" -> "VL"; "VMess" -> "VM"; "Trojan" -> "TR"; "Shadowsocks" -> "SS"; "Hysteria2" -> "HY2"; "TUIC" -> "TU"; "WireGuard" -> "WG"
    else -> "SB"
}

/** Personal configs: paste box, import buttons, subscriptions and the list with test / connect / edit / delete. */
@Composable
fun NodesScreen(c: AppController, lang: String, onOpen: (Screen) -> Unit = {}, onEdit: (Node?) -> Unit = {}, onShare: (Node?) -> Unit = {}) {
    val book by c.book.collectAsState()
    val testing by c.testing.collectAsState()
    val testingAll by c.testingAll.collectAsState()
    val settings by c.settings.collectAsState()
    val colors = AppTheme.colors
    var input by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Node?>(null) }
    Page {
        PageHeader(S.NAV_NODES.t(lang), S.NODES_SUBTITLE.t(lang))
        Spacer(Modifier.height(4.dp))
        ConfigHubChips(lang, onImport = { onOpen(Screen.IMPORT) }, onSubscriptions = { onOpen(Screen.SUBSCRIPTIONS) },
            onBenchmark = { onOpen(Screen.BENCHMARK) }, onTop10 = { onOpen(Screen.TOP10) })
        Spacer(Modifier.height(8.dp))
        // Stage 3: the rest of the Android Nodes hub (add, scan, share, free configs, VIP, protocols).
        ConfigHubChips2(lang, freeOn = settings.freeConfigs, onAdd = { onEdit(null) }, onScan = { onOpen(Screen.SCAN) }, onShare = { onShare(null) },
            onFree = { onOpen(Screen.FREE) }, onVip = { onOpen(Screen.VIP) }, onProtocols = { onOpen(Screen.PROTOCOLS) })
        Spacer(Modifier.height(12.dp))
        MaximusCard(corner = 20.dp) {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().heightIn(min = 110.dp),
                placeholder = { Text(S.ADD_HINT.t(lang), fontSize = 13.sp, color = colors.textMuted) },
                shape = RoundedCornerShape(14.dp), textStyle = androidx.compose.material3.MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = colors.primary, unfocusedBorderColor = colors.borderMedium,
                    focusedContainerColor = colors.surfaceInput, unfocusedContainerColor = colors.surfaceInput, cursorColor = colors.primary))
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryButton(S.IMPORT.t(lang), Filled.Add, enabled = input.isNotBlank()) { c.import(input); input = "" }
                SecondaryButton(S.IMPORT_FILE.t(lang), Filled.FileOpen) {
                    val d = FileDialog(null as Frame?, S.IMPORT_FILE.t(lang), FileDialog.LOAD).apply { isVisible = true }
                    if (d.file != null) c.importFile(File(d.directory, d.file))
                }
                if (testingAll) SecondaryButton(AndroidStrings.UI_STOP.t(lang), Filled.Stop, accent = colors.statusError) { c.stopTestAll() }
                else SecondaryButton(S.TEST_ALL.t(lang), Filled.Speed, enabled = book.nodes.isNotEmpty()) { c.testAll() }
            }
            // Phase 3: the user's own TCP-only server (VLESS REALITY, VLESS/Trojan over WS or gRPC with TLS).
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton(S.PERSONAL_ADD.t(lang), Filled.Dns, enabled = input.isNotBlank()) { c.importPersonal(input); input = "" }
                SecondaryButton(S.PERSONAL_ADD_QR.t(lang), Filled.QrCodeScanner) {
                    val d = FileDialog(null as Frame?, S.PERSONAL_ADD_QR.t(lang), FileDialog.LOAD).apply { file = "*.png;*.jpg;*.jpeg;*.bmp;*.gif"; isVisible = true }
                    if (d.file != null) c.importQrImage(File(d.directory, d.file), personal = true)
                }
            }
            Text(S.PERSONAL_HINT.t(lang), fontSize = 12.sp, color = colors.textMuted, modifier = Modifier.padding(top = 6.dp))
        }
        if (book.subscriptions.isNotEmpty()) {
            PickerGroupLabel(S.SUBSCRIPTIONS.t(lang), book.subscriptions.size.toString())
            PickerGroupCard {
                ConfigMethodRow(AndroidStrings.UI_SUBSCRIPTIONS.t(lang),
                    String.format(S.SUBS_SUMMARY.t(lang), book.subscriptions.size, book.nodes.count { it.subscriptionId != null }) +
                        (book.subscriptions.count { it.lastError != null }.takeIf { it > 0 }?.let { " · " + String.format(AndroidStrings.UI_NEED_ATTENTION.t(lang), it) } ?: ""),
                    Filled.RssFeed, colors.primary, onClick = { onOpen(Screen.SUBSCRIPTIONS) }, trailing = { ForwardChevron() })
            }
        }
        PickerGroupLabel(S.PERSONAL_CONFIGS.t(lang), book.nodes.size.toString())
        PickerGroupCard {
            if (book.nodes.isEmpty()) ConfigMethodRow(S.PERSONAL_CONFIGS.t(lang), S.NO_NODES_HERE.t(lang), Filled.Dns, colors.textMuted, onClick = null)
            book.nodes.forEachIndexed { i, n ->
                if (i > 0) PickerDivider()
                val busy = n.id in testing
                val detail = buildString {
                    n.personalKind?.let { append(S.PERSONAL_BADGE.t(lang)).append(" · ").append(ltr(it)).append("\n") }
                    append(ltr("${n.protocol.label} · ${n.server}:${n.port}") + udpNote(n, lang) + " · ")
                    append(if (busy) S.TESTING.t(lang) else nodeTestText(n, lang))
                    n.lastError?.let { append("\n").append(it) }
                }
                ConfigMethodRow(n.name, detail, Filled.Dns, if (n.lastTestOk == false) colors.statusError else colors.primary,
                    selected = settings.selection == "node:${n.id}", onClick = null, chip = protocolChip(n), trailing = {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = colors.primary, strokeWidth = 2.dp)
                        else RoundIconButton(Filled.Speed, S.TEST.t(lang)) { c.test(n.id) }
                        RoundIconButton(Filled.PowerSettingsNew, S.CONNECT_THIS.t(lang), colors.statusConnected) {
                            c.updateSettings { it.copy(selection = "node:${n.id}") }; c.connect()
                        }
                        if (!n.link.isNullOrBlank()) RoundIconButton(Filled.Share, S3.SHARE.t(lang)) { onShare(n) }
                        RoundIconButton(Filled.Edit, S.EDIT.t(lang)) { if (n.link != null && com.drfxai.maximus.core.link.ConfigDraft.fromLink(n.link!!) != null) onEdit(n) else editing = n }
                        RoundIconButton(Filled.Delete, S.DELETE.t(lang), colors.statusError) { c.delete(n.id) }
                    })
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    editing?.let { n -> EditDialog(c, n, lang) { editing = null } }
}

@Composable
private fun EditDialog(c: AppController, n: Node, lang: String, close: () -> Unit) {
    val colors = AppTheme.colors
    var name by remember(n.id) { mutableStateOf(n.name) }
    var json by remember(n.id) { mutableStateOf(c.prettyOutbound(n)) }
    var error by remember(n.id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, containerColor = colors.surface, shape = RoundedCornerShape(24.dp),
        title = { Text(S.EDIT.t(lang), color = colors.textPrimary, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(S.NAME.t(lang)) }, singleLine = true, shape = RoundedCornerShape(12.dp))
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(json, { json = it; error = false }, Modifier.heightIn(min = 220.dp, max = 420.dp).width(560.dp), shape = RoundedCornerShape(12.dp),
                        label = { Text(S.OUTBOUND_JSON.t(lang)) }, textStyle = androidx.compose.material3.MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
                if (error) Text(S.INVALID_JSON.t(lang), color = colors.statusError)
            }
        },
        confirmButton = { PrimaryButton(S.SAVE.t(lang)) { if (c.saveEdit(n, name, json)) close() else error = true } },
        dismissButton = { TextButton(onClick = close) { Text(S.CANCEL.t(lang), color = colors.textSecondary) } })
}

/**
 * Logs: the Android DiagnosticsScreen (title, end-to-end and DNS tests, ENGINE TELEMETRY actions, the telemetry grid,
 * subsystem health, filter chips with counts, search + copy + clear, the console). Desktop additions: the redacted log
 * file can be saved (zip or .txt) or sent (copied as a file, folder opened). Every line is redacted before it is shown.
 */
@Composable
fun LogsScreen(c: AppController, lang: String) {
    val raw by c.logs.collectAsState()
    val status by c.status.collectAsState()
    val tunnelTest by c.tunnelTest.collectAsState()
    val tunnelTestRunning by c.tunnelTestRunning.collectAsState()
    val dnsPath by c.dnsTest.collectAsState()
    val dnsTestRunning by c.dnsTestRunning.collectAsState()
    val colors = AppTheme.colors
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf<LogLines.Category?>(null) }
    var showReport by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { c.refreshLogs(); while (true) { kotlinx.coroutines.delay(2000); c.refreshLogs() } }
    val logs = remember(raw) { LogPrivacy.redactAll(raw, LogFiles.identity) }
    val cats = remember(logs) { logs.map { LogLines.categories(it) } }
    val connected = status?.state == TunnelState.CONNECTED
    // Preview renders (ImageComposeScene on the main thread) must not scroll from a LaunchedEffect: that effect resumes on
    // the Swing dispatcher and measures the list concurrently with the scene's render (performMeasureAndLayout during layout).
    val preview = LocalPreviewMode.current
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = if (preview) maxOf(0, logs.size - 1) else 0)

    if (showReport) ReportErrorDialog(lang, { showReport = false }) { title, desc ->
        c.reportIssue(title, desc); c.message.value = AndroidStrings.UI_ERROR_REPORT_SUBMITTED_LOGGED_TO.t(lang); showReport = false
    }

    Page(scroll = false) {
        Column {
            Text(AndroidStrings.UI_DIAGNOSTICS_TELEMETRY.t(lang), color = colors.textPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text(AndroidStrings.UI_REAL_TIME_ENGINE_LOGS_ERROR.t(lang), color = colors.textSecondary, fontSize = 12.sp)
        }
        Spacer(Modifier.height(6.dp))
        DiagButton(if (tunnelTestRunning) AndroidStrings.UI_TESTING_TUNNELED_INTERNET.t(lang) else AndroidStrings.UI_TEST_END_TO_END_VPN.t(lang),
            enabled = !tunnelTestRunning, bold = true) { c.testTunnel() }
        tunnelTest?.let { (ok, text) ->
            Text(ltr(text), color = if (ok) colors.statusConnected else colors.statusError, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(10.dp))
        DiagButton(if (dnsTestRunning) AndroidStrings.UI_TESTING_VPN_DNS.t(lang) else AndroidStrings.UI_TEST_DNS_PATH_LEAK_STATUS.t(lang),
            enabled = connected && !dnsTestRunning) { c.testDnsPath() }
        Text(S.LOG_DNS_HINT.t(lang), color = colors.textSecondary, fontSize = 11.sp)
        dnsPath?.let { Text(ltr(it), color = colors.textSecondary, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp)) }
        Spacer(Modifier.height(10.dp))

        Text(AndroidStrings.UI_ENGINE_TELEMETRY.t(lang), color = colors.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            letterSpacing = if (lang == "fa") 0.sp else 1.sp)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiagActionButton(AndroidStrings.UI_REPORT_ERROR.t(lang), Filled.BugReport, colors.statusError, outlined = true, modifier = Modifier.weight(1f)) { showReport = true }
            DiagActionButton(S.LOG_EXPORT_FILE.t(lang), Filled.SaveAlt, colors.primary, outlined = false, modifier = Modifier.weight(1f)) {
                saveLogDialog()?.let { f -> c.exportLogs(f) { ok -> c.message.value = (if (ok) S.LOG_SAVED else S.LOG_EXPORT_FAILED).t(lang) } }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiagActionButton(AndroidStrings.UI_COPY_FULL_REPORT.t(lang), Filled.ContentCopy, colors.primary, outlined = true, modifier = Modifier.weight(1f)) {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(c.fullReport()), null)
                c.message.value = AndroidStrings.UI_FULL_REPORT_COPIED_TO_CLIPBOARD.t(lang)
            }
            DiagActionButton(S.LOG_SHARE_FILE.t(lang), Filled.Share, colors.primary, outlined = true, modifier = Modifier.weight(1f)) {
                c.shareLogs { ok -> c.message.value = (if (ok) S.LOG_SHARE_READY else S.LOG_EXPORT_FAILED).t(lang) }
            }
        }
        Spacer(Modifier.height(10.dp))

        // Telemetry grid (Android: VpnService, Core Engine, Tunnel IP / Active Node, Latency, Privacy Mode).
        val gridShape = RoundedCornerShape(14.dp)
        Column(Modifier.fillMaxWidth().clip(gridShape).background(colors.surfaceCard).border(1.dp, colors.borderSubtle, gridShape).padding(14.dp)) {
            val tun = connected && status?.mode != com.drfxai.maximus.core.ipc.ConnectionMode.SYSTEM_PROXY
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GridCell(S.LOG_HELPER.t(lang), if (connected) S.LOG_ACTIVE.t(lang) else S.LOG_IDLE.t(lang), if (connected) colors.statusConnected else colors.textMuted, Modifier.weight(1f))
                GridCell(AndroidStrings.UI_CORE_ENGINE.t(lang), if (connected) "sing-box" else S.LOG_STANDBY.t(lang), if (connected) colors.primary else colors.textMuted, Modifier.weight(1f))
                GridCell(AndroidStrings.UI_TUNNEL_IP.t(lang), if (tun) "172.19.0.1" else S.LOG_NONE.t(lang), colors.textPrimary, Modifier.weight(1f))
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GridCell(AndroidStrings.UI_ACTIVE_NODE.t(lang), status?.currentLabel?.takeIf { connected } ?: S.LOG_DISCONNECTED.t(lang), colors.textPrimary, Modifier.weight(1f))
                val ms = status?.exit?.latencyMs?.takeIf { connected && it > 0 }
                GridCell(AndroidStrings.UI_LATENCY.t(lang), ms?.let { "${it}ms" } ?: "N/A", if ((ms ?: 999) < 200) colors.statusConnected else colors.statusWarning, Modifier.weight(1f))
                GridCell(AndroidStrings.UI_PRIVACY_MODE.t(lang), S.LOG_REDACTED.t(lang), colors.statusConnected, Modifier.weight(1f))
            }
        }
        Spacer(Modifier.height(8.dp))

        // Subsystem health bar with Run Audit (adds the diagnostic summary to the log).
        val barShape = RoundedCornerShape(12.dp)
        Row(Modifier.fillMaxWidth().clip(barShape).background(colors.surfaceElevated).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.HealthAndSafety, null, tint = colors.primary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Column {
                    Text(AndroidStrings.UI_SUBSYSTEM_HEALTH.t(lang), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                    val engine = (status?.state ?: TunnelState.IDLE).name
                    Text(AndroidStrings.UI_UI_ENGINE.t(lang).replace("%1\$s", "OK").replace("%2\$s", engine), fontSize = 10.sp, color = colors.textSecondary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(Modifier.clip(RoundedCornerShape(8.dp)).clickable { c.runAudit() }.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.CheckCircle, null, tint = colors.primary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(AndroidStrings.UI_RUN_AUDIT.t(lang), fontSize = 11.sp, color = colors.primary, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(10.dp))

        // Filter chips with live counts.
        val chips = listOf<Pair<LogLines.Category?, String>>(null to S.LOG_ALL.t(lang), LogLines.Category.ERRORS to S.LOG_FILTER_ERRORS.t(lang),
            LogLines.Category.VPN to S.LOG_FILTER_VPN.t(lang), LogLines.Category.SERVER to S.LOG_FILTER_SERVER.t(lang), LogLines.Category.UI to S.LOG_FILTER_UI.t(lang))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            chips.forEach { (cat, label) ->
                val n = if (cat == null) logs.size else cats.count { cat in it }
                val sel = filter == cat
                val shape = RoundedCornerShape(8.dp)
                Box(Modifier.clip(shape).background(if (sel) colors.primary.copy(alpha = 0.2f) else colors.surfaceCard)
                    .border(1.dp, if (sel) colors.primary else colors.borderSubtle, shape).clickable { filter = cat }.padding(horizontal = 10.dp, vertical = 6.dp)) {
                    Text("$label (${ltr(n.toString())})", color = if (sel) colors.primary else colors.textMuted, fontSize = 10.sp,
                        fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
                }
            }
        }
        Spacer(Modifier.height(8.dp))

        // Search + copy + clear.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val shape = RoundedCornerShape(10.dp)
            Box(Modifier.weight(1f).height(42.dp).clip(shape).background(colors.surfaceCard).border(1.dp, colors.borderSubtle, shape).padding(horizontal = 10.dp),
                contentAlignment = Alignment.CenterStart) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.Search, null, tint = colors.textMuted, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) Text(AndroidStrings.UI_SEARCH_LOGS_TRACES.t(lang), color = colors.textMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BasicTextField(query, { query = it }, singleLine = true, textStyle = TextStyle(color = colors.textPrimary, fontSize = 12.sp, fontFamily = MaximusFont),
                            cursorBrush = SolidColor(colors.primary), modifier = Modifier.fillMaxWidth())
                    }
                    if (query.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Icon(Filled.Clear, "Clear search", tint = colors.textMuted, modifier = Modifier.size(16.dp).clickable { query = "" })
                    }
                }
            }
            SquareIconButton(Filled.ContentCopy, S.COPY.t(lang), colors.primary) {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(logs.joinToString("\n")), null)
                c.message.value = AndroidStrings.UI_LOGS_COPIED_TO_CLIPBOARD.t(lang)
            }
            SquareIconButton(Filled.Delete, "Clear logs", colors.statusError) { c.clearLogs() }
        }
        Spacer(Modifier.height(8.dp))

        val display = remember(logs, cats, query, filter) {
            logs.indices.filter { i -> (query.isBlank() || logs[i].contains(query, ignoreCase = true)) && (filter == null || filter in cats[i]) }.map { logs[it] }
        }
        LaunchedEffect(display.size) { if (!preview && display.isNotEmpty()) listState.scrollToItem(display.size - 1) }
        val shape = RoundedCornerShape(14.dp)
        Box(Modifier.fillMaxWidth().weight(1f).clip(shape).background(colors.consoleBackground).border(1.dp, colors.borderSubtle, shape)) {
            if (display.isEmpty()) {
                Text(if (query.isNotBlank() || filter != null) AndroidStrings.UI_NO_LOGS_MATCHING_CURRENT_FILTER.t(lang) else AndroidStrings.UI_NO_LOG_ENTRIES_CAPTURED_YET.t(lang),
                    color = colors.textMuted, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(16.dp))
            } else CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                SelectionContainer {
                    LazyColumn(Modifier.fillMaxSize().padding(12.dp), state = listState, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        items(display) { line ->
                            Text(line, color = logTone(line), fontSize = 11.sp, fontFamily = FontFamily.Monospace, lineHeight = 15.sp)
                        }
                    }
                }
            }
        }
    }
}

/** The Android console colours per line. */
@Composable
private fun logTone(line: String): androidx.compose.ui.graphics.Color {
    val c = AppTheme.colors
    return when (LogLines.tone(line)) {
        LogLines.Tone.REPORT -> androidx.compose.ui.graphics.Color(0xFF38BDF8)
        LogLines.Tone.FATAL -> androidx.compose.ui.graphics.Color(0xFFFF3366)
        LogLines.Tone.ERROR -> c.statusError
        LogLines.Tone.WARN -> c.statusWarning
        LogLines.Tone.CONFIG -> c.metricDownload
        LogLines.Tone.TUNNEL -> c.primary
        LogLines.Tone.SERVER -> androidx.compose.ui.graphics.Color(0xFF818CF8)
        LogLines.Tone.UI -> androidx.compose.ui.graphics.Color(0xFFFBBF24)
        LogLines.Tone.PLAIN -> if (c.isDark) c.textSecondary else androidx.compose.ui.graphics.Color(0xFF94A3B8)
    }
}

/** Full-width 40 dp test button (Android: surfaceElevated, primary 12 sp text). */
@Composable
private fun DiagButton(text: String, enabled: Boolean, bold: Boolean = false, onClick: () -> Unit) {
    val c = AppTheme.colors
    androidx.compose.material3.Button(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(10.dp),
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = c.surfaceElevated, disabledContainerColor = c.surfaceElevated.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth().height(40.dp)) {
        Text(text, color = if (enabled) c.primary else c.primary.copy(alpha = 0.45f), fontSize = 12.sp, fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 42 dp action button: outlined (Report Error, Copy) or filled surfaceElevated (Export), icon 15 dp, 12 sp bold. */
@Composable
private fun DiagActionButton(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, tint: androidx.compose.ui.graphics.Color, outlined: Boolean,
                             modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = AppTheme.colors
    val pad = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 6.dp)
    val content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        Icon(icon, null, tint = tint, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
    if (outlined) androidx.compose.material3.OutlinedButton(onClick, modifier.height(42.dp), shape = RoundedCornerShape(10.dp), contentPadding = pad,
        border = androidx.compose.foundation.BorderStroke(1.dp, c.borderMedium),
        colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(contentColor = tint), content = content)
    else androidx.compose.material3.Button(onClick, modifier.height(42.dp), shape = RoundedCornerShape(10.dp), contentPadding = pad,
        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = c.surfaceElevated), content = content)
}

@Composable
private fun GridCell(title: String, value: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier) {
    Column(modifier) {
        Text(title, color = AppTheme.colors.textMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(2.dp))
        Text(value, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SquareIconButton(icon: androidx.compose.ui.graphics.vector.ImageVector, description: String, tint: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(10.dp)
    Box(Modifier.size(42.dp).clip(shape).background(c.surfaceCard).border(1.dp, c.borderSubtle, shape).clickable(onClickLabel = description, onClick = onClick),
        contentAlignment = Alignment.Center) { Icon(icon, description, tint = tint, modifier = Modifier.size(18.dp)) }
}

/** Report Error (Android ReportIssueDialog): a title and a description, kept in the log as [REPORT]. */
@Composable
private fun ReportErrorDialog(lang: String, onDismiss: () -> Unit, onSubmit: (String, String) -> Unit) {
    val c = AppTheme.colors
    var title by remember { mutableStateOf("") }
    var desc by remember { mutableStateOf("") }
    val fieldColors = OutlinedTextFieldDefaults.colors(focusedBorderColor = c.primary, unfocusedBorderColor = c.borderSubtle,
        focusedTextColor = c.textPrimary, unfocusedTextColor = c.textPrimary)
    AlertDialog(onDismissRequest = onDismiss, containerColor = c.surfaceCard,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.BugReport, null, tint = c.statusError, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(AndroidStrings.UI_REPORT_AN_ERROR.t(lang), color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(Modifier.width(460.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(AndroidStrings.UI_SUBMIT_ERROR_DETAILS_FOR_UI.t(lang), fontSize = 12.sp, color = c.textSecondary)
                OutlinedTextField(title, { title = it }, label = { Text(AndroidStrings.UI_ISSUE_TITLE.t(lang), fontSize = 11.sp) },
                    placeholder = { Text(AndroidStrings.UI_E_G_HANDSHAKE_FAILED_SCREEN.t(lang), fontSize = 11.sp) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(), colors = fieldColors)
                OutlinedTextField(desc, { desc = it }, label = { Text(AndroidStrings.UI_DESCRIPTION_ERROR_LOG.t(lang), fontSize = 11.sp) },
                    placeholder = { Text(AndroidStrings.UI_DESCRIBE_WHAT_HAPPENED_OR_PASTE.t(lang), fontSize = 11.sp) }, minLines = 2, maxLines = 3,
                    modifier = Modifier.fillMaxWidth(), colors = fieldColors)
            }
        },
        confirmButton = { PrimaryButton(AndroidStrings.UI_SUBMIT_REPORT.t(lang), enabled = title.isNotBlank()) { onSubmit(title.trim(), desc.trim()) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AndroidStrings.UI_CANCEL.t(lang), color = c.textMuted) } })
}

/** Windows Save dialog for the log file; a name ending in .txt saves one text file, anything else a zip. */
private fun saveLogDialog(): java.io.File? {
    val d = FileDialog(null as Frame?, "MAXIMUS VPN", FileDialog.SAVE)
    d.directory = LogFiles.shareDir().absolutePath
    d.file = com.drfxai.maximus.core.log.LogExport.defaultName(java.time.LocalDateTime.now())
    d.setFilenameFilter { _, name -> name.endsWith(".zip", true) || name.endsWith(".txt", true) }
    d.isVisible = true
    val name = d.file ?: return null
    val fixed = if (name.endsWith(".zip", true) || name.endsWith(".txt", true)) name else "$name.zip"
    return java.io.File(d.directory, fixed)
}



/** The picker row title under a plain label: "Hard to block · Lantern" (Android MethodCategory.title). */
internal fun plainTitle(label: String, engine: String): String = if (engine.isBlank() || engine == label) label else "$label · $engine"

/** True only while the test preview renderer draws screens off-window; screens skip effects that would race its render. */
val LocalPreviewMode = androidx.compose.runtime.staticCompositionLocalOf { false }

/** Settings > Anti-censorship > Aether carrier: the label of one [com.drfxai.maximus.core.engine.AetherLaunch.MODES] entry. */
fun aetherModeLabel(mode: String, lang: String): String = when (mode) {
    "h3" -> S.AETHER_MODE_H3
    "h2" -> S.AETHER_MODE_H2
    "h3-via" -> S.AETHER_MODE_VIA
    "wireguard" -> S.AETHER_MODE_WG
    "gool" -> S.AETHER_MODE_GOOL
    else -> S.AETHER_MODE_AUTO
}.t(lang)
