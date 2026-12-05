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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.manager.cloud.MmCloudflare
import com.example.manager.cloud.MmPanelHealth
import com.example.manager.core.MmCloudflareDeploy
import com.example.panels.CloudflareTokenHelper

/** Maximus-Panel on the user's own Cloudflare account: token, deploy, update, health. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MmCloudflareScreen(vm: MaximusManagerViewModel, state: MmUiState, onBack: () -> Unit) {
    val context = LocalContext.current
    LaunchedEffect(state.cfTokenSaved) { if (state.cfTokenSaved && state.cfAccounts.isEmpty()) vm.cfLoadAccounts() }
    MmTopBar(stringResource(R.string.mm_cf_title), stringResource(R.string.mm_cf_subtitle), onBack = onBack)
    MmStatusLine(state, vm::dismiss)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Cloudflare's terms come first, before any token or deploy: the account-wide risk is the user's to accept.
        MmCfTermsCard()
        if (!state.cfTokenSaved) {
            var token by remember { mutableStateOf("") }
            MmCard(title = stringResource(R.string.mm_cf_token)) {
                Text(stringResource(R.string.mm_cf_token_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { runCatching { CloudflareTokenHelper.openOneClickTokenUrl(context) } }) { Text(stringResource(R.string.mm_cf_create_token)) }
                OutlinedTextField(token, { token = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.mm_cf_token)) }, visualTransformation = PasswordVisualTransformation())
                Button(onClick = { vm.cfSaveToken(token) }, enabled = token.length >= 30 && !state.busy) { Text(stringResource(R.string.mm_cf_save_token)) }
                Text(stringResource(R.string.mm_security_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            MmCard(title = stringResource(R.string.mm_cf_token), trailing = { MmPill(stringResource(R.string.mm_cf_token_saved), MmColors.Green) }) {
                TextButton(onClick = vm::cfForgetToken) { Text(stringResource(R.string.mm_cf_forget_token), color = MmColors.Red) }
            }
            MmCfDeployForm(vm, state)
        }
        state.cfDeploys.forEach { d -> MmCfDeployCard(vm, d, state.cfHealth[d.url], state.busy) }
        if (state.cfLog.isNotEmpty()) MmCard(title = stringResource(R.string.mm_output)) { MmMono(state.cfLog) }
        Text(stringResource(R.string.mm_cf_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Cloudflare's Self-Serve Subscription Agreement §2.2.1(j) (no VPN or similar proxy services) and the account-wide risk. */
@Composable
private fun MmCfTermsCard() {
    val context = LocalContext.current
    MmCard(title = stringResource(R.string.mm_cf_tos_title)) {
        Text(stringResource(R.string.mm_cf_tos_body), style = MaterialTheme.typography.bodySmall, color = MmColors.Amber)
        TextButton(onClick = {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(CLOUDFLARE_TERMS)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }) { Text(stringResource(R.string.mm_cf_tos_read)) }
    }
}

private const val CLOUDFLARE_TERMS = "https://www.cloudflare.com/terms/"

@Composable
private fun MmCfDeployForm(vm: MaximusManagerViewModel, state: MmUiState) {
    var chosen by remember(state.cfAccounts) { mutableStateOf(state.cfAccounts.firstOrNull()) }
    var name by remember { mutableStateOf("maximus-panel") }
    // Deploy stays off until the user accepts the Cloudflare terms risk for this account.
    var acceptedTerms by remember(chosen) { mutableStateOf(false) }
    MmCard(title = stringResource(R.string.mm_cf_new_panel)) {
        state.cfAccounts.forEach { a ->
            Row(Modifier.fillMaxWidth().clickable { chosen = a }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(chosen == a, { chosen = a })
                Text(a.name.ifBlank { a.id }, style = MaterialTheme.typography.bodyMedium)
            }
        }
        OutlinedTextField(name, { name = it.trim().lowercase() }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.mm_cf_worker_name)) }, isError = !MmCloudflare.SCRIPT.matches(name))
        Row(Modifier.fillMaxWidth().clickable { acceptedTerms = !acceptedTerms }.testTag("mm_cf_accept_terms"), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(acceptedTerms, { acceptedTerms = it })
            Text(stringResource(R.string.mm_cf_tos_accept), style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = { chosen?.let { vm.cfDeploy(it, name) } },
            enabled = chosen != null && acceptedTerms && MmCloudflare.SCRIPT.matches(name) && !state.busy) {
            Text(stringResource(R.string.mm_cf_deploy))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MmCfDeployCard(vm: MaximusManagerViewModel, d: MmCloudflareDeploy, health: MmPanelHealth?, busy: Boolean) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var reveal by remember(d.scriptName) { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    MmCard(title = d.scriptName, trailing = {
        when (health?.ok) { true -> MmPill(stringResource(R.string.mm_running), MmColors.Green); false -> MmPill(stringResource(R.string.mm_stopped), MmColors.Red); null -> {} }
    }) {
        MmKeyValue(stringResource(R.string.mm_cf_account), d.accountName.ifBlank { d.accountId })
        MmKeyValue(stringResource(R.string.mm_cf_version), d.version + (health?.version?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""))
        Text(d.url, fontFamily = FontFamily.Monospace, fontSize = 11.sp)
        if (health != null && !health.ok) Text(MmHealthAlerts.panelProblem(context, health.cfError, health.httpCode), color = MmColors.Red, style = MaterialTheme.typography.bodySmall)
        if (health?.ok == true && !health.setupDone && d.setupKey.isNotBlank()) Text(stringResource(R.string.mm_cf_setup_hint), color = MmColors.Amber, style = MaterialTheme.typography.labelSmall)
        if (d.setupKey.isNotBlank()) {
            if (reveal) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("SETUP_KEY: ${d.setupKey}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { clipboard.setText(AnnotatedString(d.setupKey)) }) { Text(stringResource(R.string.mm_copy)) }
            } else TextButton(onClick = { reveal = true }) { Text(stringResource(R.string.mm_show_credentials)) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(d.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                label = { Text(stringResource(R.string.mm_open_panel)) })
            AssistChip(onClick = { vm.cfCheck(d) }, enabled = !busy, label = { Text(stringResource(R.string.mm_check)) })
            AssistChip(onClick = { vm.cfUpdate(d) }, enabled = !busy, label = { Text(stringResource(R.string.mm_cf_update), fontWeight = FontWeight.SemiBold) })
            AssistChip(onClick = { confirmForget = true }, label = { Text(stringResource(R.string.mm_remove), color = MmColors.Red) })
        }
    }
    if (confirmForget) MmConfirmDialog(stringResource(R.string.mm_remove), stringResource(R.string.mm_cf_forget_body, d.scriptName),
        onYes = { confirmForget = false; vm.cfForget(d) }, onNo = { confirmForget = false })
}
