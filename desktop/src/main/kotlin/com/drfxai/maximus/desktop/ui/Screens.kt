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
    val accent = androidx.compose.ui.graphics.Color(0xFF70EFF3) // Android picker accent (dark)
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
            ConfigMethodRow(S.LANTERN.t(lang), AndroidStrings.PICKER_DESC_RADIANCE.t(lang), Filled.Lightbulb, accent,
                settings.selection == EngineId.LANTERN.key, { pick(EngineId.LANTERN.key) }, badge = AndroidStrings.UI_PICKER_ENGINE.t(lang) to false)
            PickerDivider()
            ConfigMethodRow(S.PSIPHON_OVER_LANTERN.t(lang), AndroidStrings.PICKER_DESC_PSIPHON_RADIANCE.t(lang), Rounded.Layers, accent,
                settings.selection == EngineId.PSIPHON_OVER_LANTERN.key, { pick(EngineId.PSIPHON_OVER_LANTERN.key) })
            PickerDivider()
            ConfigMethodRow(S.PSIPHON.t(lang), AndroidStrings.PICKER_DESC_PSIPHON.t(lang) + " · " + S.MANUAL_HINT.t(lang), Filled.Shield, accent,
                settings.selection == EngineId.PSIPHON.key, { pick(EngineId.PSIPHON.key) })
            PickerDivider()
            ConfigMethodRow(S.SHIROKHORSHID.t(lang), S.SHIROKHORSHID_DESC.t(lang) + " · " + S.MANUAL_HINT.t(lang), Filled.Cloud, accent,
                settings.selection == EngineId.SHIROKHORSHID.key, { pick(EngineId.SHIROKHORSHID.key) })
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
        PickerGroupLabel(S.PERSONAL_CONFIGS.t(lang), book.nodes.size.toString())
        PickerGroupCard {
            if (book.nodes.isEmpty()) {
                ConfigMethodRow(S.PERSONAL_CONFIGS.t(lang), S.NO_NODES.t(lang), Filled.Dns, colors.textMuted, onClick = null)
            }
            book.nodes.forEachIndexed { i, n ->
                if (i > 0) PickerDivider()
                ConfigMethodRow(n.name, "${n.protocol.label} · ${nodeTestText(n, lang)}", Filled.Dns, colors.primary,
                    settings.selection == "node:${n.id}", { pick("node:${n.id}") }, chip = protocolChip(n))
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

fun protocolChip(n: Node): String = when (n.protocol.label) {
    "VLESS" -> "VL"; "VMess" -> "VM"; "Trojan" -> "TR"; "Shadowsocks" -> "SS"; "Hysteria2" -> "HY2"; "TUIC" -> "TU"; "WireGuard" -> "WG"
    else -> "SB"
}

/** Personal configs: paste box, import buttons, subscriptions and the list with test / connect / edit / delete. */
@Composable
fun NodesScreen(c: AppController, lang: String) {
    val book by c.book.collectAsState()
    val testing by c.testing.collectAsState()
    val settings by c.settings.collectAsState()
    val colors = AppTheme.colors
    var input by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Node?>(null) }
    Page {
        PageHeader(S.NAV_NODES.t(lang), S.NODES_SUBTITLE.t(lang))
        Spacer(Modifier.height(8.dp))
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
                SecondaryButton(S.TEST_ALL.t(lang), Filled.Speed, enabled = book.nodes.isNotEmpty()) { c.testAll() }
            }
        }
        if (book.subscriptions.isNotEmpty()) {
            PickerGroupLabel(S.SUBSCRIPTIONS.t(lang), book.subscriptions.size.toString())
            PickerGroupCard {
                book.subscriptions.forEachIndexed { i, s ->
                    if (i > 0) PickerDivider()
                    ConfigMethodRow(s.name, "${book.nodes.count { it.subscriptionId == s.id }} · ${s.lastError ?: S.UP_TO_DATE.t(lang)}", Filled.RssFeed,
                        colors.primary, onClick = null, trailing = {
                            RoundIconButton(Filled.Refresh, S.REFRESH.t(lang)) { c.refresh(s.id) }
                            RoundIconButton(Filled.Delete, S.DELETE.t(lang), colors.statusError) { c.deleteSubscription(s.id) }
                        })
                }
            }
            Row(Modifier.padding(top = 8.dp)) { SecondaryButton(S.REFRESH_ALL.t(lang), Filled.Refresh) { c.refreshAll() } }
        }
        PickerGroupLabel(S.PERSONAL_CONFIGS.t(lang), book.nodes.size.toString())
        PickerGroupCard {
            if (book.nodes.isEmpty()) ConfigMethodRow(S.PERSONAL_CONFIGS.t(lang), S.NO_NODES_HERE.t(lang), Filled.Dns, colors.textMuted, onClick = null)
            book.nodes.forEachIndexed { i, n ->
                if (i > 0) PickerDivider()
                val busy = n.id in testing
                val detail = buildString {
                    append(ltr("${n.protocol.label} · ${n.server}:${n.port}") + " · ")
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
                        RoundIconButton(Filled.Edit, S.EDIT.t(lang)) { editing = n }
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

/** Logs: the Android console card (consoleBackground, monospace) with refresh, diagnostics and copy. */
@Composable
fun LogsScreen(c: AppController, lang: String) {
    val all by c.logs.collectAsState()
    val colors = AppTheme.colors
    var group by remember { mutableStateOf<String?>(null) }
    var live by remember { mutableStateOf(true) }
    LaunchedEffect(live) { c.refreshLogs(); while (live) { kotlinx.coroutines.delay(2000); c.refreshLogs() } }
    val groups = all.groupingBy { logSource(it) }.eachCount().entries.sortedByDescending { it.value }.map { it.key to it.value }
    val logs = if (group == null) all else all.filter { logSource(it) == group }
    Page(scroll = false) {
        PageHeader(S.NAV_LOGS.t(lang), S.LOGS_TITLE.t(lang)) {
            Chip("● " + S.LOG_LIVE.t(lang), live) { live = !live }
            Spacer(Modifier.width(8.dp))
            RoundIconButton(Filled.Refresh, S.REFRESH.t(lang)) { c.refreshLogs() }
            Spacer(Modifier.width(8.dp))
            RoundIconButton(Filled.BugReport, S.DIAGNOSTICS.t(lang)) { c.diagnostics() }
            Spacer(Modifier.width(8.dp))
            RoundIconButton(Filled.ContentCopy, S.COPY.t(lang)) {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(logs.joinToString("\n")), null)
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Chip("${S.LOG_ALL.t(lang)} · ${all.size}", group == null) { group = null }
            groups.forEach { (g, n) -> Chip("$g · $n", group == g) { group = g } }
        }
        val shape = RoundedCornerShape(16.dp)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize().clip(shape).background(colors.consoleBackground).border(1.dp, colors.borderSubtle, shape).padding(14.dp)) {
                    if (logs.isEmpty()) item { Text("—", color = colors.textMuted, fontFamily = FontFamily.Monospace, fontSize = 12.sp) }
                    items(logs) { line ->
                        val tint = when {
                            line.contains("error", true) || line.contains("fail", true) -> colors.statusError
                            line.contains("warn", true) -> colors.statusWarning
                            line.contains("verified", true) || line.contains("connected", true) -> colors.statusConnected
                            else -> colors.textLight
                        }
                        Text(line, color = tint, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                }
            }
        }
    }
}

/** Settings: the Android Settings groups (20 dp rounded, icon tiles, switches, choice rows with the filled check). */
@Composable
fun SettingsScreen(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val autostart by c.autostart.collectAsState()
    var helperTask by remember { mutableStateOf(false) }
    val colors = AppTheme.colors
    Page {
        PageHeader(S.NAV_SETTINGS.t(lang), null)
        PickerGroupLabel(S.LANGUAGE.t(lang))
        PickerGroupCard {
            ConfigMethodRow("فارسی", "Persian · راست‌به‌چپ", Filled.Language, colors.primary, settings.language == "fa", { c.updateSettings { it.copy(language = "fa") } }, chip = "FA")
            PickerDivider()
            ConfigMethodRow("English", "انگلیسی · left to right", Filled.Language, colors.primary, settings.language == "en", { c.updateSettings { it.copy(language = "en") } }, chip = "EN")
        }
        PickerGroupLabel(S.CONNECTION_GROUP.t(lang))
        PickerGroupCard {
            SwitchRow(S.KILL_SWITCH.t(lang), settings.killSwitch, { v -> c.updateSettings { it.copy(killSwitch = v) } }, S.KILL_SWITCH_HINT.t(lang), Filled.Lock)
            GroupDivider()
            SwitchRow(S.NODES_IN_SMART.t(lang), settings.includeNodesInSmart, { v -> c.updateSettings { it.copy(includeNodesInSmart = v) } }, null, Filled.Bolt)
        }
        PickerGroupLabel(S.WINDOWS_GROUP.t(lang))
        PickerGroupCard {
            SwitchRow(S.AUTOSTART.t(lang), autostart, { c.setAutostart(it) }, null, Filled.RestartAlt)
            GroupDivider()
            SwitchRow(S.HELPER_TASK.t(lang), helperTask, { helperTask = it; c.setHelperTask(it) }, null, Filled.Shield)
        }
        PickerGroupLabel(S.ABOUT.t(lang))
        PickerGroupCard {
            InfoRow("${S.APP_NAME.t(lang)} ${ltr(BuildInfo.DISPLAY_VERSION)}", S.UNSIGNED_NOTE.t(lang), Filled.Info) { AppMark(36.dp) }
        }
        FeatureSettings(c, lang)
        Spacer(Modifier.height(16.dp))
    }
}
