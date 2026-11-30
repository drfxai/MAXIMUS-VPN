package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.BuildInfo
import kotlinx.coroutines.delay
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File

enum class Screen(val label: S) { HOME(S.NAV_HOME), ENGINES(S.NAV_ENGINES), NODES(S.NAV_NODES), LOGS(S.NAV_LOGS), SETTINGS(S.NAV_SETTINGS) }

private val Accent = Color(0xFF4FD1C5)

@Composable
fun MaximusApp(c: AppController) {
    val lang by c.lang.collectAsState()
    var screen by remember { mutableStateOf(Screen.HOME) }
    val direction = if (lang == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr
    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, secondary = Accent)) {
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            Surface(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxSize()) {
                    NavigationRail {
                        Spacer(Modifier.height(12.dp))
                        Screen.entries.forEach { s ->
                            NavigationRailItem(selected = screen == s, onClick = { screen = s },
                                icon = { Text(s.label.t(lang).take(1), fontWeight = FontWeight.Bold) },
                                label = { Text(s.label.t(lang), fontSize = 11.sp) })
                        }
                    }
                    Column(Modifier.fillMaxSize().padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(S.APP_NAME.t(lang), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(10.dp))
                            Text(S.ALPHA_BADGE.t(lang), color = Accent, fontSize = 12.sp)
                        }
                        MessageBar(c, lang)
                        Spacer(Modifier.height(12.dp))
                        when (screen) {
                            Screen.HOME -> HomeScreen(c, lang)
                            Screen.ENGINES -> EnginesScreen(c, lang)
                            Screen.NODES -> NodesScreen(c, lang)
                            Screen.LOGS -> LogsScreen(c, lang)
                            Screen.SETTINGS -> SettingsScreen(c, lang)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageBar(c: AppController, lang: String) {
    val msg by c.message.collectAsState()
    val m = msg ?: return
    Card(Modifier.fillMaxWidth().padding(top = 8.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(m, Modifier.weight(1f), fontSize = 13.sp)
            TextButton(onClick = { c.message.value = null }) { Text("×") }
        }
    }
}

fun selectionLabel(sel: String, nodes: List<Node>, lang: String): String = when {
    sel == "smart" -> S.SMART.t(lang)
    sel.startsWith("node:") -> nodes.firstOrNull { it.id == sel.removePrefix("node:") }?.name ?: S.PERSONAL_CONFIGS.t(lang)
    else -> when (EngineId.fromKey(sel)) {
        EngineId.LANTERN -> S.LANTERN.t(lang)
        EngineId.PSIPHON_OVER_LANTERN -> S.PSIPHON_OVER_LANTERN.t(lang)
        EngineId.PSIPHON -> S.PSIPHON.t(lang)
        else -> sel
    }
}

@Composable
private fun HomeScreen(c: AppController, lang: String) {
    val status by c.status.collectAsState()
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    val busy by c.busy.collectAsState()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(1000); now = System.currentTimeMillis() } }
    val state = status?.state ?: TunnelState.IDLE
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stateText(state, lang), style = MaterialTheme.typography.titleLarge,
                    color = when (state) { TunnelState.CONNECTED -> Accent; TunnelState.FAILED, TunnelState.KILL_SWITCH -> Color(0xFFFF8A80); else -> Color.Unspecified })
                Text("${S.ENGINE.t(lang)}: ${status?.currentLabel ?: selectionLabel(settings.selection, book.nodes, lang)}")
                status?.exit?.let { e ->
                    Text("${S.EXIT_IP.t(lang)}: ${e.ip}")
                    Text("${S.COUNTRY.t(lang)}: ${e.country ?: "?"}${e.colo?.let { " ($it)" } ?: ""}")
                }
                if (state == TunnelState.CONNECTED) status?.connectedSinceMs?.let { since ->
                    val s = (now - since) / 1000
                    Text("${S.CONNECTED_FOR.t(lang)}: %d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60))
                }
                status?.failure?.let { f -> Text(failureText(f.code, lang) + if (f.detail.isNotEmpty()) " (${f.detail})" else "", color = Color(0xFFFF8A80)) }
                status?.cloudflare?.let { Text("${S.CF_STATE.t(lang)}: ${it.label}", fontSize = 12.sp) }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            when (state) {
                TunnelState.CONNECTED, TunnelState.KILL_SWITCH -> {
                    Button(onClick = { c.disconnect() }) { Text(S.DISCONNECT.t(lang)) }
                    if (state == TunnelState.CONNECTED) OutlinedButton(onClick = { c.verify() }) { Text(S.VERIFY.t(lang)) }
                }
                TunnelState.CONNECTING -> Button(onClick = { c.disconnect() }) { Text(S.CANCEL.t(lang)) }
                else -> Button(onClick = { c.connect() }, enabled = !busy) { Text(S.CONNECT.t(lang)) }
            }
        }
        if (status == null) Text(S.HELPER_NEEDED.t(lang), fontSize = 12.sp)
        val attempts = status?.attempts.orEmpty()
        if (attempts.isNotEmpty()) {
            Text(S.ATTEMPTS.t(lang), fontWeight = FontWeight.Bold)
            attempts.forEach { a ->
                Text("${if (a.ok) "✓" else "✗"} ${a.label} — ${a.seconds}s" + (a.failure?.let { " — " + failureText(it.code, lang) } ?: ""), fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun EnginesScreen(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    @Composable fun option(key: String, title: String, hint: String? = null) {
        Row(Modifier.fillMaxWidth().selectable(selected = settings.selection == key, onClick = { c.updateSettings { it.copy(selection = key) } }).padding(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = settings.selection == key, onClick = { c.updateSettings { it.copy(selection = key) } })
            Column { Text(title); if (hint != null) Text(hint, fontSize = 12.sp) }
        }
    }
    LazyColumn {
        item { option("smart", S.SMART.t(lang), S.SMART_HINT.t(lang)) }
        item { option(EngineId.LANTERN.key, S.LANTERN.t(lang)) }
        item { option(EngineId.PSIPHON_OVER_LANTERN.key, S.PSIPHON_OVER_LANTERN.t(lang)) }
        item { option(EngineId.PSIPHON.key, S.PSIPHON.t(lang), S.MANUAL_HINT.t(lang)) }
        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); Text(S.PERSONAL_CONFIGS.t(lang), fontWeight = FontWeight.Bold) }
        if (book.nodes.isEmpty()) item { Text(S.NO_NODES.t(lang), fontSize = 13.sp) }
        items(book.nodes, key = { it.id }) { n -> option("node:${n.id}", n.name, "${n.protocol.label} · ${nodeTestText(n, lang)}") }
    }
}

fun nodeTestText(n: Node, lang: String): String = when (n.lastTestOk) {
    null -> S.UNTESTED.t(lang)
    true -> "${n.lastLatencyMs} ms"
    false -> S.TEST_FAILED.t(lang)
}

@Composable
private fun NodesScreen(c: AppController, lang: String) {
    val book by c.book.collectAsState()
    val testing by c.testing.collectAsState()
    var input by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<Node?>(null) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth().heightIn(min = 100.dp), label = { Text(S.ADD_HINT.t(lang), fontSize = 12.sp) })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                Button(onClick = { c.import(input); input = "" }, enabled = input.isNotBlank()) { Text(S.IMPORT.t(lang)) }
                OutlinedButton(onClick = {
                    val d = FileDialog(null as Frame?, S.IMPORT_FILE.t(lang), FileDialog.LOAD).apply { isVisible = true }
                    if (d.file != null) c.importFile(File(d.directory, d.file))
                }) { Text(S.IMPORT_FILE.t(lang)) }
                OutlinedButton(onClick = { c.testAll() }, enabled = book.nodes.isNotEmpty()) { Text(S.TEST_ALL.t(lang)) }
            }
        }
        if (book.subscriptions.isNotEmpty()) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(S.SUBSCRIPTIONS.t(lang), fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(onClick = { c.refreshAll() }) { Text(S.REFRESH_ALL.t(lang)) }
                }
            }
            items(book.subscriptions, key = { "s" + it.id }) { s ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name)
                        Text("${book.nodes.count { it.subscriptionId == s.id }} · ${s.lastError ?: ""}", fontSize = 12.sp)
                    }
                    TextButton(onClick = { c.refresh(s.id) }) { Text(S.REFRESH.t(lang)) }
                    TextButton(onClick = { c.deleteSubscription(s.id) }) { Text(S.DELETE.t(lang)) }
                }
            }
        }
        item { HorizontalDivider(); Text(S.PERSONAL_CONFIGS.t(lang), fontWeight = FontWeight.Bold) }
        if (book.nodes.isEmpty()) item { Text(S.NO_NODES.t(lang), fontSize = 13.sp) }
        items(book.nodes, key = { it.id }) { n ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(n.name, fontWeight = FontWeight.SemiBold)
                        Text("${n.protocol.label} · ${n.server}:${n.port} · " + if (n.id in testing) S.TESTING.t(lang) else nodeTestText(n, lang), fontSize = 12.sp)
                        n.lastError?.let { Text(it, fontSize = 11.sp, color = Color(0xFFFF8A80)) }
                    }
                    TextButton(onClick = { c.test(n.id) }, enabled = n.id !in testing) { Text(S.TEST.t(lang)) }
                    TextButton(onClick = { c.updateSettings { it.copy(selection = "node:${n.id}") }; c.connect() }) { Text(S.CONNECT_THIS.t(lang)) }
                    TextButton(onClick = { editing = n }) { Text(S.EDIT.t(lang)) }
                    TextButton(onClick = { c.delete(n.id) }) { Text(S.DELETE.t(lang)) }
                }
            }
        }
    }
    editing?.let { n -> EditDialog(c, n, lang) { editing = null } }
}

@Composable
private fun EditDialog(c: AppController, n: Node, lang: String, close: () -> Unit) {
    var name by remember(n.id) { mutableStateOf(n.name) }
    var json by remember(n.id) { mutableStateOf(c.prettyOutbound(n)) }
    var error by remember(n.id) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close,
        title = { Text(S.EDIT.t(lang)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text(S.NAME.t(lang)) }, singleLine = true)
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(json, { json = it; error = false }, Modifier.heightIn(min = 220.dp, max = 420.dp).width(560.dp),
                        label = { Text(S.OUTBOUND_JSON.t(lang)) }, textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                }
                if (error) Text(S.INVALID_JSON.t(lang), color = Color(0xFFFF8A80))
            }
        },
        confirmButton = { Button(onClick = { if (c.saveEdit(n, name, json)) close() else error = true }) { Text(S.SAVE.t(lang)) } },
        dismissButton = { TextButton(onClick = close) { Text(S.CANCEL.t(lang)) } })
}

@Composable
private fun LogsScreen(c: AppController, lang: String) {
    val logs by c.logs.collectAsState()
    LaunchedEffect(Unit) { c.refreshLogs() }
    Column {
        Text(S.LOGS_TITLE.t(lang), fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(vertical = 6.dp)) {
            OutlinedButton(onClick = { c.refreshLogs() }) { Text(S.REFRESH.t(lang)) }
            OutlinedButton(onClick = { c.diagnostics() }) { Text(S.DIAGNOSTICS.t(lang)) }
            OutlinedButton(onClick = { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(logs.joinToString("\n")), null) }) { Text(S.COPY.t(lang)) }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            SelectionContainer {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(logs) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(c: AppController, lang: String) {
    val settings by c.settings.collectAsState()
    val autostart by c.autostart.collectAsState()
    var helperTask by remember { mutableStateOf(false) }
    @Composable fun toggle(text: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, Modifier.weight(1f)); Switch(value, onChange)
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(S.LANGUAGE.t(lang), fontWeight = FontWeight.Bold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(settings.language == "fa", { c.updateSettings { it.copy(language = "fa") } }); Text("فارسی")
            Spacer(Modifier.width(16.dp))
            RadioButton(settings.language == "en", { c.updateSettings { it.copy(language = "en") } }); Text("English")
        }
        HorizontalDivider()
        toggle(S.KILL_SWITCH.t(lang), settings.killSwitch) { v -> c.updateSettings { it.copy(killSwitch = v) } }
        toggle(S.NODES_IN_SMART.t(lang), settings.includeNodesInSmart) { v -> c.updateSettings { it.copy(includeNodesInSmart = v) } }
        toggle(S.AUTOSTART.t(lang), autostart) { c.setAutostart(it) }
        toggle(S.HELPER_TASK.t(lang), helperTask) { helperTask = it; c.setHelperTask(it) }
        HorizontalDivider()
        Text("${S.VERSION.t(lang)}: ${BuildInfo.VERSION}")
        Text(S.UNSIGNED_NOTE.t(lang), fontSize = 12.sp)
    }
}
