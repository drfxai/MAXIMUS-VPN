package com.example.manager.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.manager.core.MmAuth
import com.example.manager.core.MmCommands
import com.example.manager.core.MmFacts
import com.example.manager.core.MmInstall
import com.example.manager.core.MmKeys
import com.example.manager.core.MmServer

private sealed class MmConfirm {
    data object Reboot : MmConfirm()
    data object Upgrade : MmConfirm()
    data object SshPort : MmConfirm()
    data object Swap : MmConfirm()
    data object Firewall : MmConfirm()
    data object KeyLogin : MmConfirm()
    data class Restart(val unit: String) : MmConfirm()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MmDashboard(
    vm: MaximusManagerViewModel,
    state: MmUiState,
    server: MmServer,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onLogs: () -> Unit,
    onTerminal: () -> Unit,
    onDeleted: () -> Unit,
    onInstall: () -> Unit = {},
    extraSections: @Composable () -> Unit = {}
) {
    val facts = state.facts[server.id]
    var confirm by remember { mutableStateOf<MmConfirm?>(null) }
    LaunchedEffect(server.id) { if (facts == null) vm.refresh(server.id) }

    MmTopBar(server.name, "${server.username}@${server.host}:${server.port}", onBack = onBack) {
        IconButton(onClick = { vm.refresh(server.id) }, enabled = server.id !in state.factsLoading) { Icon(Icons.Default.Refresh, stringResource(R.string.mm_refresh)) }
        IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, stringResource(R.string.mm_edit_server)) }
    }
    MmStatusLine(state.copy(busy = state.busy || server.id in state.factsLoading), vm::dismiss)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (facts == null) {
            MmCard { Text(stringResource(R.string.mm_loading_server), style = MaterialTheme.typography.bodySmall) }
        } else {
            MmCard(title = stringResource(R.string.mm_system)) {
                MmKeyValue(stringResource(R.string.mm_os), facts.os.pretty.ifBlank { facts.os.id })
                if (!facts.os.supportedUbuntu) Text(stringResource(R.string.mm_os_unsupported), color = MmColors.Amber, style = MaterialTheme.typography.labelSmall)
                MmKeyValue(stringResource(R.string.mm_kernel), "${facts.kernel} · ${facts.arch}")
                MmKeyValue(stringResource(R.string.mm_uptime), mmUptime(facts.uptimeSec))
                MmKeyValue(stringResource(R.string.mm_load), "%.2f · %d CPU".format(facts.load1, facts.cpus))
                MmKeyValue(stringResource(R.string.mm_access), when (facts.privilege) {
                    "root" -> stringResource(R.string.mm_access_root); "sudo", "sudo-password" -> stringResource(R.string.mm_access_sudo); else -> stringResource(R.string.mm_access_none)
                })
                if (facts.rebootRequired) Text(stringResource(R.string.mm_reboot_required), color = MmColors.Amber, style = MaterialTheme.typography.labelSmall)
                facts.upgrades?.let { if (it > 0) Text(stringResource(R.string.mm_upgrades_available, it, facts.securityUpgrades ?: 0), color = MmColors.Amber, style = MaterialTheme.typography.labelSmall) }
            }
            MmCard(title = stringResource(R.string.mm_usage)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    MmMeter(stringResource(R.string.mm_cpu), facts.cpuPercent, stringResource(R.string.mm_cores, facts.cpus), Modifier.weight(1f))
                    MmMeter(stringResource(R.string.mm_ram), facts.mem.usedPercent, "${mmBytes(facts.mem.availableKb * 1024)} / ${mmBytes(facts.mem.totalKb * 1024)}", Modifier.weight(1f))
                    MmMeter(stringResource(R.string.mm_disk), facts.disk.usedPercent, "${mmBytes(facts.disk.freeBytes)} / ${mmBytes(facts.disk.totalBytes)}", Modifier.weight(1f))
                }
                facts.net.take(3).forEach { n ->
                    MmKeyValue(n.iface, "↓ ${mmBytes(n.rxPerSec)}/s  ↑ ${mmBytes(n.txPerSec)}/s  ·  Σ ${mmBytes(n.rxBytes)} / ${mmBytes(n.txBytes)}", mono = true)
                }
            }
            MmCard(title = stringResource(R.string.mm_firewall), trailing = {
                MmPill(when { !facts.ufw.installed -> stringResource(R.string.mm_ufw_missing); facts.ufw.active -> stringResource(R.string.mm_on); else -> stringResource(R.string.mm_off) },
                    if (facts.ufw.active) MmColors.Green else MmColors.Amber)
            }) {
                facts.ufw.rules.take(20).forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!facts.ufw.active) OutlinedButton(onClick = { confirm = MmConfirm.Firewall }) { Text(stringResource(R.string.mm_ufw_enable)) }
                    else OutlinedButton(onClick = { vm.runAction(server.id, "ufw disable", MmCommands.ufwDisable()) }) { Text(stringResource(R.string.mm_ufw_disable)) }
                }
                MmPortRule { allow, port, proto -> vm.runAction(server.id, "ufw ${if (allow) "allow" else "deny"} $port${proto.suffix}", MmCommands.ufwRule(allow, port, proto)) }
            }
            MmCard(title = stringResource(R.string.mm_open_ports)) {
                facts.ports.filter { it.public }.take(40).forEach { p ->
                    MmKeyValue("${p.port}/${p.proto}", "${p.address} ${p.process}".trim(), mono = true)
                }
                if (facts.ports.none { it.public }) Text(stringResource(R.string.mm_none), style = MaterialTheme.typography.bodySmall)
            }
            MmCard(title = stringResource(R.string.mm_services_count, facts.services.size)) {
                facts.failed.forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("✗ ${s.unit}", color = MmColors.Red, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { confirm = MmConfirm.Restart(s.unit) }) { Text(stringResource(R.string.mm_restart)) }
                    }
                }
                var showAll by remember { mutableStateOf(false) }
                (if (showAll) facts.services else facts.services.take(8)).forEach { s ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.unit, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                            if (s.description.isNotBlank()) Text(s.description, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        TextButton(onClick = { confirm = MmConfirm.Restart(s.unit) }) { Text(stringResource(R.string.mm_restart)) }
                    }
                }
                if (facts.services.size > 8) TextButton(onClick = { showAll = !showAll }) {
                    Text(stringResource(if (showAll) R.string.mm_show_less else R.string.mm_show_all))
                }
            }
            MmCard(title = stringResource(R.string.mm_actions)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = onInstall, label = { Text(stringResource(R.string.mm_install_title), fontWeight = FontWeight.SemiBold) })
                    AssistChip(onClick = { confirm = MmConfirm.Upgrade }, label = { Text(stringResource(R.string.mm_update_packages)) })
                    AssistChip(onClick = { vm.runAction(server.id, "Enable BBR", MmCommands.enableBbr()) }, enabled = !facts.bbr,
                        label = { Text(stringResource(if (facts.bbr) R.string.mm_bbr_on else R.string.mm_enable_bbr)) })
                    AssistChip(onClick = { confirm = MmConfirm.Swap }, enabled = !facts.swapOn,
                        label = { Text(stringResource(if (facts.swapOn) R.string.mm_swap_on else R.string.mm_add_swap)) })
                    AssistChip(onClick = { confirm = MmConfirm.SshPort }, label = { Text(stringResource(R.string.mm_change_ssh_port)) })
                    if (server.auth == MmAuth.PASSWORD) AssistChip(onClick = { confirm = MmConfirm.KeyLogin }, label = { Text(stringResource(R.string.mm_use_key_login)) })
                    AssistChip(onClick = onLogs, label = { Text(stringResource(R.string.mm_live_logs)) })
                    AssistChip(onClick = onTerminal, label = { Text(stringResource(R.string.mm_terminal)) })
                    AssistChip(onClick = { confirm = MmConfirm.Reboot }, label = { Text(stringResource(R.string.mm_reboot), color = MmColors.Red) })
                }
            }
        }
        server.installs.forEach { install -> MmInstallResult(vm, server, install, health = installHealth(install, facts)) }
        extraSections()
        if (state.actionLog.isNotEmpty()) {
            MmCard(title = stringResource(R.string.mm_output), trailing = { TextButton(onClick = vm::clearActionLog) { Text(stringResource(R.string.mm_clear)) } }) {
                MmMono(state.actionLog.takeLast(80))
            }
        }
    }

    when (val c = confirm) {
        null -> {}
        MmConfirm.Reboot -> MmConfirmDialog(stringResource(R.string.mm_reboot), stringResource(R.string.mm_reboot_body), danger = true,
            onYes = { confirm = null; vm.reboot(server.id) }, onNo = { confirm = null })
        MmConfirm.Upgrade -> MmConfirmDialog(stringResource(R.string.mm_update_packages), stringResource(R.string.mm_update_body),
            onYes = { confirm = null; vm.runAction(server.id, "apt upgrade", MmCommands.aptUpgrade(), 40 * 60_000L) }, onNo = { confirm = null })
        MmConfirm.Firewall -> MmConfirmDialog(stringResource(R.string.mm_ufw_enable), stringResource(R.string.mm_ufw_enable_body, server.port),
            onYes = { confirm = null; vm.runAction(server.id, "ufw enable", MmCommands.ufwEnable(server.port)) }, onNo = { confirm = null })
        is MmConfirm.Restart -> MmConfirmDialog(stringResource(R.string.mm_restart), stringResource(R.string.mm_restart_body, c.unit),
            onYes = { confirm = null; vm.runAction(server.id, "restart ${c.unit}", MmCommands.service(c.unit, "restart")) }, onNo = { confirm = null })
        MmConfirm.Swap -> MmNumberDialog(stringResource(R.string.mm_add_swap), stringResource(R.string.mm_swap_body), initial = "1024", range = 256..16_384,
            onYes = { mb -> confirm = null; vm.runAction(server.id, "swap ${mb}MB", MmCommands.swap(mb)) }, onNo = { confirm = null })
        MmConfirm.SshPort -> MmNumberDialog(stringResource(R.string.mm_change_ssh_port), stringResource(R.string.mm_ssh_port_body), initial = "", range = 1024..65535,
            onYes = { p -> confirm = null; vm.changeSshPort(server.id, p) }, onNo = { confirm = null })
        MmConfirm.KeyLogin -> MmConfirmDialog(stringResource(R.string.mm_use_key_login), stringResource(R.string.mm_key_login_body),
            onYes = { confirm = null; runCatching { vm.generateKey(MmKeys.Type.ED25519) }.onSuccess { vm.switchToKey(server.id, it) } }, onNo = { confirm = null })
    }
}

@Composable
private fun MmPortRule(onApply: (Boolean, Int, MmCommands.Proto) -> Unit) {
    var port by remember { mutableStateOf("") }
    var proto by remember { mutableStateOf(MmCommands.Proto.TCP) }
    val p = port.toIntOrNull()?.takeIf { it in 1..65535 }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(stringResource(R.string.mm_field_port)) }, singleLine = true,
            modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MmCommands.Proto.values().forEach { pr ->
                FilterChip(proto == pr, { proto = pr }, label = { Text(if (pr == MmCommands.Proto.BOTH) "tcp+udp" else pr.suffix.removePrefix("/")) })
            }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = p != null, onClick = { onApply(true, p!!, proto) }) { Text(stringResource(R.string.mm_allow)) }
        OutlinedButton(enabled = p != null, onClick = { onApply(false, p!!, proto) }) { Text(stringResource(R.string.mm_deny)) }
    }
}

@Composable
internal fun MmConfirmDialog(title: String, body: String, danger: Boolean = false, onYes: () -> Unit, onNo: () -> Unit) = AlertDialog(
    onDismissRequest = onNo,
    title = { Text(title) },
    text = { Text(body) },
    confirmButton = { TextButton(onClick = onYes) { Text(stringResource(R.string.mm_continue), color = if (danger) MmColors.Red else MaterialTheme.colorScheme.primary) } },
    dismissButton = { TextButton(onClick = onNo) { Text(stringResource(R.string.mm_cancel)) } }
)

@Composable
private fun MmNumberDialog(title: String, body: String, initial: String, range: IntRange, onYes: (Int) -> Unit, onNo: () -> Unit) {
    var value by remember { mutableStateOf(initial) }
    val n = value.toIntOrNull()?.takeIf { it in range }
    AlertDialog(
        onDismissRequest = onNo,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(body)
                OutlinedTextField(value, { value = it.filter(Char::isDigit).take(5) }, singleLine = true, isError = value.isNotBlank() && n == null,
                    supportingText = { Text("${range.first}–${range.last}") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
        },
        confirmButton = { TextButton(enabled = n != null, onClick = { onYes(n!!) }) { Text(stringResource(R.string.mm_continue)) } },
        dismissButton = { TextButton(onClick = onNo) { Text(stringResource(R.string.mm_cancel)) } }
    )
}

@Composable
internal fun MmLogs(vm: MaximusManagerViewModel, state: MmUiState, serverId: String, onBack: () -> Unit) {
    var unit by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    DisposableEffect(Unit) { onDispose { vm.stopLogs() } }
    LaunchedEffect(state.logLines.size) { if (state.logLines.isNotEmpty()) list.scrollToItem(state.logLines.size - 1) }
    MmTopBar(stringResource(R.string.mm_live_logs), vm.server(serverId)?.name, onBack = onBack)
    MmStatusLine(state.copy(busy = false), vm::dismiss)
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(unit, { unit = it.trim() }, label = { Text(stringResource(R.string.mm_logs_unit_hint)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.logsFollowing) OutlinedButton(onClick = vm::stopLogs) { Text(stringResource(R.string.mm_stop)) }
            else {
                Button(onClick = { vm.startLogs(serverId, unit.ifBlank { null }, follow = true) }) { Text(stringResource(R.string.mm_follow)) }
                OutlinedButton(onClick = { vm.startLogs(serverId, unit.ifBlank { null }, follow = false) }) { Text(stringResource(R.string.mm_last_200)) }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
            items(state.logLines) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp) }
        }
    }
}

@Composable
internal fun MmTerminal(vm: MaximusManagerViewModel, state: MmUiState, serverId: String, onBack: () -> Unit) {
    var input by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(serverId) { vm.openTerminal(serverId) }
    DisposableEffect(Unit) { onDispose { vm.closeTerminal() } }
    LaunchedEffect(state.terminal.size) { if (state.terminal.isNotEmpty()) list.scrollToItem(state.terminal.size - 1) }
    MmTopBar(stringResource(R.string.mm_terminal), vm.server(serverId)?.name, onBack = onBack) {
        if (!state.terminalOpen) TextButton(onClick = { vm.openTerminal(serverId) }) { Text(stringResource(R.string.mm_reconnect)) }
    }
    MmStatusLine(state.copy(busy = false), vm::dismiss)
    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp), state = list) {
            items(state.terminal) { Text(it, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp, softWrap = true) }
        }
        val keys = listOf("Tab" to "\t", "Ctrl+C" to "\u0003", "Ctrl+D" to "\u0004", "Ctrl+Z" to "\u001a", "Ctrl+L" to "\u000c", "Esc" to "\u001b",
            "↑" to "\u001b[A", "↓" to "\u001b[B", "←" to "\u001b[D", "→" to "\u001b[C", "|" to "|", "~" to "~", "/" to "/", "-" to "-")
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            keys.forEach { (label, seq) -> AssistChip(onClick = { vm.terminalSend(seq) }, label = { Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium) }) }
        }
        OutlinedTextField(
            value = input, onValueChange = { input = it }, singleLine = true,
            placeholder = { Text(stringResource(R.string.mm_terminal_hint)) },
            modifier = Modifier.fillMaxWidth().padding(8.dp),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, keyboardType = KeyboardType.Ascii),
            keyboardActions = KeyboardActions(onSend = { vm.terminalSend(input + "\n"); input = "" }),
            trailingIcon = { TextButton(onClick = { vm.terminalSend(input + "\n"); input = "" }) { Text(stringResource(R.string.mm_send)) } }
        )
    }
}

/** Whether every unit of [install] is running, from the last server read; null before the first read. */
internal fun installHealth(install: MmInstall, facts: MmFacts?): Boolean? {
    if (facts == null || install.units.isEmpty()) return null
    fun name(u: String) = u.removeSuffix(".service")
    val running = facts.services.map { name(it.unit) }.toSet()
    val failed = facts.failed.map { name(it.unit) }.toSet()
    return install.units.all { name(it) in running && name(it) !in failed }
}
