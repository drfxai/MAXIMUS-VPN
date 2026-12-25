package com.example.manager.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.manager.core.MmInstall
import com.example.manager.core.MmServer
import com.example.manager.install.MmCheck
import com.example.manager.install.MmInstallOptions
import com.example.manager.install.MmRecipe
import com.example.manager.install.MmSecrets

internal fun recipeSummary(r: MmRecipe): Int = when (r) {
    MmRecipe.SINGBOX -> R.string.mm_recipe_singbox
    MmRecipe.XRAY -> R.string.mm_recipe_xray
    MmRecipe.XUI -> R.string.mm_recipe_xui
    MmRecipe.MARZBAN -> R.string.mm_recipe_marzban
    MmRecipe.HIDDIFY -> R.string.mm_recipe_hiddify
    MmRecipe.DNSTT -> R.string.mm_recipe_dnstt
    MmRecipe.DOH -> R.string.mm_recipe_doh
}

internal fun groupTitle(g: MmRecipe.Group): Int = when (g) {
    MmRecipe.Group.PROTOCOL -> R.string.mm_group_protocols
    MmRecipe.Group.PANEL -> R.string.mm_group_panels
    MmRecipe.Group.DNS -> R.string.mm_group_dns
}

@Composable
internal fun checkText(c: MmCheck): String = when (c.code) {
    "os" -> stringResource(R.string.mm_chk_os, c.detail)
    "os_untested" -> stringResource(R.string.mm_chk_os_untested, c.detail)
    "os_unsupported" -> stringResource(R.string.mm_chk_os_unsupported, c.detail)
    "arch" -> stringResource(R.string.mm_chk_arch, c.detail)
    "arch_unsupported" -> stringResource(R.string.mm_chk_arch_unsupported, c.detail)
    "root" -> stringResource(R.string.mm_chk_root)
    "sudo" -> stringResource(R.string.mm_chk_sudo)
    "sudo_password_unsupported" -> stringResource(R.string.mm_chk_sudo_password)
    "no_root" -> stringResource(R.string.mm_chk_no_root)
    "ram" -> stringResource(R.string.mm_chk_ram, c.detail)
    "ram_unknown" -> stringResource(R.string.mm_chk_ram_unknown)
    "ram_low" -> stringResource(R.string.mm_chk_ram_low, c.detail)
    "ram_low_swap" -> stringResource(R.string.mm_chk_ram_low_swap, c.detail)
    "disk" -> stringResource(R.string.mm_chk_disk, c.detail)
    "disk_low" -> stringResource(R.string.mm_chk_disk_low, c.detail)
    "domain" -> stringResource(R.string.mm_chk_domain, c.detail)
    "domain_missing" -> stringResource(R.string.mm_chk_domain_missing)
    "port_busy" -> stringResource(R.string.mm_chk_port_busy, c.detail)
    "own_server" -> stringResource(R.string.mm_chk_own_server)
    "hiddify_2204" -> stringResource(R.string.mm_chk_hiddify_2204)
    "ufw_will_open" -> stringResource(R.string.mm_chk_ufw_will_open)
    "cloud_firewall" -> stringResource(R.string.mm_chk_cloud_firewall)
    else -> c.code
}

@Composable
private fun MmCheckRow(c: MmCheck) {
    val (mark, color) = when (c.level) {
        MmCheck.Level.OK -> "✓" to MmColors.Green
        MmCheck.Level.WARN -> "!" to MmColors.Amber
        MmCheck.Level.FAIL -> "✗" to MmColors.Red
    }
    Row(verticalAlignment = Alignment.Top) {
        Text(mark, color = color, fontWeight = FontWeight.Bold, modifier = Modifier.padding(end = 8.dp))
        Text(checkText(c), style = MaterialTheme.typography.bodySmall)
    }
}

/** The installer catalog for one server, its options, preflight, live log and result. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MmInstallScreen(vm: MaximusManagerViewModel, state: MmUiState, server: MmServer, onBack: () -> Unit) {
    var chosen by remember { mutableStateOf<MmRecipe?>(null) }
    val facts = state.facts[server.id]
    LaunchedEffect(server.id) { if (facts == null) vm.refresh(server.id) }
    MmTopBar(stringResource(R.string.mm_install_title), server.name, onBack = { if (chosen != null && !state.installing) { chosen = null; vm.clearInstall() } else onBack() })
    MmStatusLine(state.copy(busy = state.busy && !state.installing), vm::dismiss)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val recipe = chosen
        if (recipe == null) {
            MmRecipe.Group.values().forEach { g ->
                Text(stringResource(groupTitle(g)), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                MmRecipe.values().filter { it.group == g }.forEach { r ->
                    val installed = server.installs.any { it.kind == r.name }
                    MmCard(Modifier.clickable { chosen = r; vm.clearInstall() }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(r.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            if (installed) MmPill(stringResource(R.string.mm_installed), MmColors.Green)
                        }
                        Text(stringResource(recipeSummary(r)), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Text(stringResource(R.string.mm_install_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            MmCard(title = recipe.title) { Text(stringResource(recipeSummary(recipe)), style = MaterialTheme.typography.bodySmall) }
            val result = state.installResult
            if (result == null && !state.installing) {
                var options by remember(recipe) { mutableStateOf(defaultOptions(recipe, server, state)) }
                MmOptionsForm(recipe, options) { options = it }
                MmCard(title = stringResource(R.string.mm_preflight)) {
                    if (state.preflight.isEmpty()) Text(stringResource(R.string.mm_preflight_hint), style = MaterialTheme.typography.bodySmall)
                    state.preflight.forEach { MmCheckRow(it) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.preflight(server.id, recipe, options) }, enabled = !state.busy) { Text(stringResource(R.string.mm_check)) }
                        Button(onClick = { vm.install(server.id, recipe, options) },
                            enabled = !state.busy && state.preflight.isNotEmpty() && state.preflight.none { it.level == MmCheck.Level.FAIL } && state.preflightFor == recipe) {
                            Text(stringResource(R.string.mm_install))
                        }
                    }
                }
            }
            if (state.installing || state.installLog.isNotEmpty()) {
                MmCard(title = stringResource(R.string.mm_install_progress)) {
                    if (state.installing) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.installStep > 0) Text(stringResource(R.string.mm_install_step, state.installStep), style = MaterialTheme.typography.labelMedium)
                    MmMono(state.installLog.takeLast(60))
                }
            }
            if (result != null) MmInstallResult(vm, server, result, revealSecrets = true)
        }
    }
}

private fun defaultOptions(recipe: MmRecipe, server: MmServer, state: MmUiState): MmInstallOptions {
    val busy = state.facts[server.id]?.ports?.map { it.port }?.toSet().orEmpty()
    val reality = if (443 in busy) MmSecrets.port(20_000..40_000, busy) else 443
    return when (recipe) {
        MmRecipe.SINGBOX -> MmInstallOptions(realityPort = reality, hysteria2Port = MmSecrets.port(20_000..40_000, busy + reality))
        else -> MmInstallOptions(realityPort = reality, dohPort = if (443 in busy) 8443 else 443)
    }
}

@Composable
private fun MmPortField(label: String, value: Int?, enabled: Boolean, onToggle: ((Boolean) -> Unit)?, onChange: (Int?) -> Unit) {
    var text by remember(value) { mutableStateOf(value?.toString().orEmpty()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (onToggle != null) Checkbox(enabled, onToggle)
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(text, { t -> text = t.filter(Char::isDigit).take(5); onChange(text.toIntOrNull()?.takeIf { it in 1..65535 }) },
            enabled = enabled, singleLine = true, modifier = Modifier.weight(0.6f), label = { Text(stringResource(R.string.mm_field_port)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
}

@Composable
private fun MmOptionsForm(recipe: MmRecipe, o: MmInstallOptions, onChange: (MmInstallOptions) -> Unit) {
    MmCard(title = stringResource(R.string.mm_options)) {
        when (recipe) {
            MmRecipe.SINGBOX -> {
                MmPortField("VLESS REALITY (TCP)", o.realityPort.takeIf { it > 0 }, o.realityPort > 0, { on -> onChange(o.copy(realityPort = if (on) 443 else 0)) }) { onChange(o.copy(realityPort = it ?: 0)) }
                MmPortField("Hysteria2 (UDP)", o.hysteria2Port, o.hysteria2Port != null, { on -> onChange(o.copy(hysteria2Port = if (on) MmSecrets.port() else null)) }) { onChange(o.copy(hysteria2Port = it)) }
                MmPortField("TUIC v5 (UDP)", o.tuicPort, o.tuicPort != null, { on -> onChange(o.copy(tuicPort = if (on) MmSecrets.port() else null)) }) { onChange(o.copy(tuicPort = it)) }
                MmPortField("Trojan (TCP)", o.trojanPort, o.trojanPort != null, { on -> onChange(o.copy(trojanPort = if (on) 8443 else null)) }) { onChange(o.copy(trojanPort = it)) }
                if (o.realityPort > 0) MmSniField(o) { onChange(it) }
            }
            MmRecipe.XRAY, MmRecipe.XUI, MmRecipe.MARZBAN -> {
                MmPortField("VLESS REALITY (TCP)", o.realityPort, true, null) { onChange(o.copy(realityPort = it ?: 0)) }
                MmSniField(o) { onChange(it) }
                if (recipe.supportsPq) MmPqOptions(o, onChange)
                else Text(stringResource(R.string.mm_pq_marzban), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            MmRecipe.HIDDIFY -> Text(stringResource(R.string.mm_hiddify_options), style = MaterialTheme.typography.bodySmall)
            MmRecipe.DNSTT -> {
                OutlinedTextField(o.domain, { onChange(o.copy(domain = it.trim().lowercase())) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.mm_field_tunnel_domain)) })
                Text(stringResource(R.string.mm_dnstt_ns_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            MmRecipe.DOH -> {
                OutlinedTextField(o.domain, { onChange(o.copy(domain = it.trim().lowercase())) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.mm_field_doh_domain)) })
                MmPortField("DoH (HTTPS)", o.dohPort, true, null) { onChange(o.copy(dohPort = it ?: 443)) }
                MmPortField("DoT", o.dotPort, o.dotPort != null, { on -> onChange(o.copy(dotPort = if (on) 853 else null)) }) { onChange(o.copy(dotPort = it)) }
                Text(stringResource(R.string.mm_doh_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** VLESS Encryption (on by default, with the warning that clients without it cannot connect) and ML-DSA-65. */
@Composable
private fun MmPqOptions(o: MmInstallOptions, onChange: (MmInstallOptions) -> Unit) {
    MmSwitchRow(stringResource(R.string.mm_pq_vless_enc), o.vlessEncryption) { onChange(o.copy(vlessEncryption = it)) }
    Text(stringResource(if (o.vlessEncryption) R.string.mm_pq_vless_enc_on else R.string.mm_pq_vless_enc_off), style = MaterialTheme.typography.labelSmall,
        color = if (o.vlessEncryption) MmColors.Amber else MaterialTheme.colorScheme.onSurfaceVariant)
    MmSwitchRow(stringResource(R.string.mm_pq_mldsa), o.mldsa65) { onChange(o.copy(mldsa65 = it)) }
    Text(stringResource(R.string.mm_pq_mldsa_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun MmSwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun MmSniField(o: MmInstallOptions, onChange: (MmInstallOptions) -> Unit) {
    OutlinedTextField(o.realitySni, { onChange(o.copy(realitySni = it.trim().lowercase())) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.mm_field_reality_sni)) })
}

/** An install's links, credentials and buttons. Secrets are shown only when [revealSecrets] (right after install) or after a tap. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MmInstallResult(vm: MaximusManagerViewModel, server: MmServer, install: MmInstall, revealSecrets: Boolean = false, health: Boolean? = null) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var reveal by remember(install.id) { mutableStateOf(revealSecrets) }
    var confirmRemove by remember { mutableStateOf(false) }
    MmCard(title = install.title, trailing = {
        when (health) { true -> MmPill(stringResource(R.string.mm_running), MmColors.Green); false -> MmPill(stringResource(R.string.mm_stopped), MmColors.Red); null -> {} }
    }) {
        if (install.ports.isNotEmpty()) MmKeyValue(stringResource(R.string.mm_ports), install.ports.joinToString("  "), mono = true)
        if (revealSecrets) Text(stringResource(R.string.mm_shown_once), color = MmColors.Amber, style = MaterialTheme.typography.labelSmall)
        val shown = listOf("username", "password", "adminUrl", "doh", "dot", "pubkey", "domain").mapNotNull { k -> install.secrets[k]?.takeIf { it.isNotBlank() }?.let { k to it } }
        if (shown.isNotEmpty()) {
            if (reveal) shown.forEach { (k, v) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("$k: $v", fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { clipboard.setText(AnnotatedString(v)) }) { Text(stringResource(R.string.mm_copy)) }
                }
            } else TextButton(onClick = { reveal = true }) { Text(stringResource(R.string.mm_show_credentials)) }
        }
        if (!install.secrets["vlessEncryption"].isNullOrBlank()) Text(stringResource(R.string.mm_pq_result_enc), color = MmColors.Amber, style = MaterialTheme.typography.labelSmall)
        if (!install.secrets["mldsa65Verify"].isNullOrBlank()) Text(stringResource(R.string.mm_pq_result_mldsa), style = MaterialTheme.typography.labelSmall)
        if (install.kind == MmRecipe.DNSTT.name) Text(stringResource(R.string.mm_dnstt_after, install.secrets["domain"].orEmpty(), server.host), style = MaterialTheme.typography.labelSmall)
        install.links.forEach { link ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (reveal) link else link.substringBefore("://") + "://…" + link.substringAfterLast('#', ""), fontFamily = FontFamily.Monospace, fontSize = 10.sp,
                    maxLines = 3, modifier = Modifier.weight(1f))
                TextButton(onClick = { clipboard.setText(AnnotatedString(link)) }) { Text(stringResource(R.string.mm_copy)) }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (install.links.isNotEmpty()) {
                AssistChip(onClick = { vm.importLinks(install.links) }, label = { Text(stringResource(R.string.mm_add_to_my_servers)) })
                AssistChip(onClick = { clipboard.setText(AnnotatedString(com.example.manager.install.MmClientLinks.subscription(install.links))) },
                    label = { Text(stringResource(R.string.mm_copy_subscription)) })
            }
            if (install.panelUrl.startsWith("http://127.0.0.1")) AssistChip(onClick = {
                vm.openPanel(server.id, install) { url -> runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            }, label = { Text(stringResource(R.string.mm_open_panel)) })
            else if (install.panelUrl.startsWith("https://")) AssistChip(onClick = {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(install.panelUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }, label = { Text(stringResource(R.string.mm_open_panel)) })
            AssistChip(onClick = { confirmRemove = true }, label = { Text(stringResource(R.string.mm_uninstall), color = MmColors.Red) })
        }
    }
    if (confirmRemove) MmConfirmDialog(stringResource(R.string.mm_uninstall), stringResource(R.string.mm_uninstall_body, install.title), danger = true,
        onYes = { confirmRemove = false; vm.uninstall(server.id, install) }, onNo = { confirmRemove = false })
}
