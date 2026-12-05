package com.example.manager.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.R
import com.example.manager.core.MmAuth
import com.example.manager.core.MmHostKeys
import com.example.manager.core.MmKeys
import com.example.manager.core.MmServer
import com.example.manager.core.MmValidation

/** Where Maximus Manager is: its own small back stack, so it needs nothing from the host screen. */
internal sealed class MmRoute {
    data object Home : MmRoute()
    data class Edit(val serverId: String?) : MmRoute()
    data class Dashboard(val serverId: String) : MmRoute()
    data class Logs(val serverId: String) : MmRoute()
    data class Terminal(val serverId: String) : MmRoute()
    data class Install(val serverId: String) : MmRoute()
    data object Cloudflare : MmRoute()
}

/** The entry card the Servers & Panels screen shows. */
@Composable
fun MaximusManagerEntryCard(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    MmCard(modifier.clickable(onClick = onOpen)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(12.dp), color = MmColors.Gold.copy(alpha = 0.15f)) {
                Icon(Icons.Default.Dns, null, tint = MmColors.Gold, modifier = Modifier.padding(10.dp).size(22.dp))
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(stringResource(R.string.mm_title), fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.mm_entry_subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
        }
    }
}

@Composable
fun MaximusManagerScreen(onBack: () -> Unit) {
    val vm: MaximusManagerViewModel = viewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var stack by remember { mutableStateOf(listOf<MmRoute>(MmRoute.Home)) }
    val route = stack.last()
    fun push(r: MmRoute) { stack = stack + r }
    fun pop() { if (stack.size > 1) stack = stack.dropLast(1) else onBack() }
    BackHandler { pop() }

    LaunchedEffect(state.message) {
        state.message?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        when (route) {
            MmRoute.Home -> MmHome(state, onBack = ::pop, onAdd = { push(MmRoute.Edit(null)) }, onOpen = { push(MmRoute.Dashboard(it)) },
                onCloudflare = { push(MmRoute.Cloudflare) }, onAlerts = vm::setAlerts)
            is MmRoute.Edit -> MmEditServer(vm, state, vm.server(route.serverId), onDone = ::pop)
            is MmRoute.Dashboard -> {
                val server = vm.server(route.serverId)
                if (server == null) pop() else MmDashboard(vm, state, server, onBack = ::pop,
                    onEdit = { push(MmRoute.Edit(server.id)) }, onLogs = { push(MmRoute.Logs(server.id)) },
                    onTerminal = { push(MmRoute.Terminal(server.id)) }, onDeleted = ::pop,
                    onInstall = { push(MmRoute.Install(server.id)) })
            }
            is MmRoute.Logs -> MmLogs(vm, state, route.serverId, onBack = { vm.stopLogs(); pop() })
            is MmRoute.Terminal -> MmTerminal(vm, state, route.serverId, onBack = { vm.closeTerminal(); pop() })
            MmRoute.Cloudflare -> MmCloudflareScreen(vm, state, onBack = ::pop)
            is MmRoute.Install -> {
                val server = vm.server(route.serverId)
                if (server == null) pop() else MmInstallScreen(vm, state, server, onBack = { if (!state.installing) { vm.clearInstall(); pop() } })
            }
        }
    }

    state.trust?.let { t -> MmTrustDialog(t, onTrust = vm::confirmTrust, onCancel = vm::cancelTrust) }
    state.keyChanged?.let { k -> MmKeyChangedDialog(k, onTrustNew = vm::trustChangedKey, onDismiss = vm::dismissKeyChanged) }
}

@Composable
internal fun MmStatusLine(state: MmUiState, onDismiss: () -> Unit) {
    if (state.busy) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.busyLabel.isNotBlank()) Text(state.busyLabel, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 4.dp))
        }
    }
    state.error?.let { err ->
        Surface(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), shape = RoundedCornerShape(12.dp), color = MmColors.Red.copy(alpha = 0.12f)) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Warning, null, tint = MmColors.Red)
                Text(err, Modifier.weight(1f).padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.mm_ok)) }
            }
        }
    }
}

@Composable
private fun MmHome(state: MmUiState, onBack: () -> Unit, onAdd: () -> Unit, onOpen: (String) -> Unit, onCloudflare: () -> Unit, onAlerts: (Boolean) -> Unit) {
    MmTopBar(stringResource(R.string.mm_title), stringResource(R.string.mm_home_subtitle), onBack = onBack)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        state.storeError?.let { Text(it, color = MmColors.Red, style = MaterialTheme.typography.bodySmall) }
        Text(stringResource(R.string.mm_my_servers), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        if (state.servers.isEmpty()) {
            MmCard {
                Text(stringResource(R.string.mm_no_servers_title), fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.mm_no_servers_body), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        state.servers.forEach { s ->
            val f = state.facts[s.id]
            MmCard(Modifier.clickable { onOpen(s.id) }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.name, fontWeight = FontWeight.SemiBold)
                        Text("${s.username}@${s.host}:${s.port}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (f != null) Text(f.os.pretty.ifBlank { f.os.id }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (s.installs.isNotEmpty()) MmPill(stringResource(R.string.mm_installs_count, s.installs.size), MmColors.Gold)
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                }
            }
        }
        Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Add, null); Spacer(Modifier.size(6.dp)); Text(stringResource(R.string.mm_add_server))
        }
        Text(stringResource(R.string.mm_cf_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        MmCard(Modifier.clickable(onClick = onCloudflare)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.mm_cf_entry), fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.mm_cf_subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.cfDeploys.isNotEmpty()) MmPill(stringResource(R.string.mm_installs_count, state.cfDeploys.size), MmColors.Gold)
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
            }
        }
        MmCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.mm_alerts), fontWeight = FontWeight.SemiBold)
                    Text(stringResource(R.string.mm_alerts_body), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val context = LocalContext.current
                val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
                Switch(checked = state.alertsOn, onCheckedChange = { on ->
                    if (on && android.os.Build.VERSION.SDK_INT >= 33 && androidx.core.content.ContextCompat.checkSelfPermission(context,
                            android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                        ask.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    }
                    onAlerts(on)
                })
            }
        }
        Text(stringResource(R.string.mm_security_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun MmEditServer(vm: MaximusManagerViewModel, state: MmUiState, existing: MmServer?, onDone: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var name by rememberSaveable { mutableStateOf(existing?.name.orEmpty()) }
    var host by rememberSaveable { mutableStateOf(existing?.host.orEmpty()) }
    var port by rememberSaveable { mutableStateOf((existing?.port ?: 22).toString()) }
    var user by rememberSaveable { mutableStateOf(existing?.username ?: "root") }
    var useKey by rememberSaveable { mutableStateOf(existing?.auth == MmAuth.KEY) }
    var password by remember { mutableStateOf(existing?.password.orEmpty()) }
    var privateKey by remember { mutableStateOf(existing?.privateKey.orEmpty()) }
    var publicKey by remember { mutableStateOf(existing?.publicKey.orEmpty()) }
    var keyError by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val hostOk = MmValidation.host(host) != null
    val portOk = MmValidation.port(port) != null
    val userOk = MmValidation.username(user) != null
    val secretOk = if (useKey) privateKey.isNotBlank() else password.isNotBlank()

    val draftId = rememberSaveable { existing?.id ?: java.util.UUID.randomUUID().toString() }
    // Saving finishes when the view model reports a successful sign-in for this server.
    LaunchedEffect(state.lastSavedId) { if (state.lastSavedId == draftId) { vm.consumeSaved(); onDone() } }

    MmTopBar(stringResource(if (existing == null) R.string.mm_add_server else R.string.mm_edit_server), onBack = onDone)
    MmStatusLine(state, vm::dismiss)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(name, { name = it }, label = { Text(stringResource(R.string.mm_field_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(host, { host = it.trim() }, label = { Text(stringResource(R.string.mm_field_host)) }, singleLine = true, isError = host.isNotBlank() && !hostOk, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text(stringResource(R.string.mm_field_port)) }, singleLine = true, isError = !portOk,
                modifier = Modifier.weight(0.4f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedTextField(user, { user = it.trim() }, label = { Text(stringResource(R.string.mm_field_user)) }, singleLine = true, isError = !userOk, modifier = Modifier.weight(0.6f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!useKey, { useKey = false }, label = { Text(stringResource(R.string.mm_auth_password)) })
            FilterChip(useKey, { useKey = true }, label = { Text(stringResource(R.string.mm_auth_key)) })
        }
        if (!useKey) {
            OutlinedTextField(password, { password = it }, label = { Text(stringResource(R.string.mm_field_password)) }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    runCatching { vm.generateKey(MmKeys.Type.ED25519) }.onSuccess { privateKey = it.privateKeyPem; publicKey = it.publicKeyLine; keyError = null }
                        .onFailure { keyError = it.message }
                }) { Text(stringResource(R.string.mm_generate_ed25519)) }
                OutlinedButton(onClick = {
                    runCatching { vm.generateKey(MmKeys.Type.ECDSA_P256) }.onSuccess { privateKey = it.privateKeyPem; publicKey = it.publicKeyLine; keyError = null }
                        .onFailure { keyError = it.message }
                }) { Text(stringResource(R.string.mm_generate_ecdsa)) }
            }
            OutlinedTextField(if (privateKey.isBlank()) "" else stringResource(R.string.mm_private_key_hidden), {
                privateKey = it; publicKey = MmKeys.publicLineOf(it).orEmpty(); keyError = if (publicKey.isBlank()) "" else null
            }, label = { Text(stringResource(R.string.mm_field_private_key)) }, minLines = 2, maxLines = 4, modifier = Modifier.fillMaxWidth(),
                readOnly = privateKey.isNotBlank())
            if (privateKey.isNotBlank()) TextButton(onClick = { privateKey = ""; publicKey = "" }) { Text(stringResource(R.string.mm_clear_key)) }
            if (keyError != null) Text(stringResource(R.string.mm_key_invalid), color = MmColors.Red, style = MaterialTheme.typography.bodySmall)
            if (publicKey.isNotBlank()) MmCard(title = stringResource(R.string.mm_public_key)) {
                Text(publicKey, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                Text(stringResource(R.string.mm_public_key_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { clipboard.setText(AnnotatedString(publicKey)) }) { Text(stringResource(R.string.mm_copy)) }
            }
        }
        Button(
            enabled = hostOk && portOk && userOk && secretOk && !state.busy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val draft = (existing ?: MmServer(id = draftId, name = "", host = "")).copy(
                    name = name.trim().ifBlank { host.trim() }, host = MmValidation.host(host)!!, port = MmValidation.port(port)!!,
                    username = user.trim(), auth = if (useKey) MmAuth.KEY else MmAuth.PASSWORD,
                    password = if (useKey) "" else password, privateKey = if (useKey) privateKey else "", publicKey = if (useKey) publicKey else ""
                )
                vm.checkHostKey(draft)
            }
        ) { Text(stringResource(R.string.mm_check_and_save)) }
        Text(stringResource(R.string.mm_tofu_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (existing != null) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.mm_remove_server), color = MmColors.Red) }
        }
    }
    if (confirmDelete && existing != null) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.mm_remove_server)) },
        text = { Text(stringResource(R.string.mm_remove_server_body, existing.name)) },
        confirmButton = { TextButton(onClick = { confirmDelete = false; vm.delete(existing.id); onDone() }) { Text(stringResource(R.string.mm_remove), color = MmColors.Red) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.mm_cancel)) } }
    )
}

@Composable
private fun MmTrustDialog(t: MmTrustPrompt, onTrust: () -> Unit, onCancel: () -> Unit) = AlertDialog(
    onDismissRequest = onCancel,
    title = { Text(stringResource(R.string.mm_trust_title)) },
    text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.mm_trust_body, t.draft.host, t.draft.port))
            Text(t.keyType, style = MaterialTheme.typography.labelSmall)
            Text(t.fingerprint, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Text(stringResource(R.string.mm_trust_hint), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    },
    confirmButton = { Button(onClick = onTrust) { Text(stringResource(R.string.mm_trust_connect)) } },
    dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.mm_cancel)) } }
)

@Composable
private fun MmKeyChangedDialog(k: MmKeyChangedPrompt, onTrustNew: () -> Unit, onDismiss: () -> Unit) {
    var sure by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Warning, null, tint = MmColors.Red) },
        title = { Text(stringResource(R.string.mm_key_changed_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.mm_key_changed_body))
                Text(stringResource(R.string.mm_key_was, MmHostKeys.short(k.stored)), fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text(stringResource(R.string.mm_key_now, MmHostKeys.short(k.presented)), fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = MmColors.Red)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { sure = !sure }) {
                    androidx.compose.material3.Checkbox(sure, { sure = it })
                    Text(stringResource(R.string.mm_key_changed_confirm), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(enabled = sure, onClick = onTrustNew) { Text(stringResource(R.string.mm_trust_new_key), color = MmColors.Red) } },
        dismissButton = { Button(onClick = onDismiss) { Text(stringResource(R.string.mm_keep_blocked)) } }
    )
}
