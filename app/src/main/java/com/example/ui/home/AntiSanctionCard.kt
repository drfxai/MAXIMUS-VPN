package com.example.ui.home

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.ui.theme.AppTheme
import com.example.vpn.antisanction.AiTrace
import com.example.vpn.antisanction.AntiSanctionChain
import com.example.vpn.antisanction.AntiSanctionRace
import com.example.vpn.antisanction.AntiSanctionStore
import com.example.vpn.antisanction.FreeSocksNodes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Home card of "رفع تحریم سریع" (AntiSanctionChain): one tap so only AI apps and sites use a clean, non-Iran, non-WARP
 * exit (the user's own FreeSocks key). The first tap opens a short wizard; afterwards the card connects at once and
 * shows the path in use, the exit country and the ChatGPT / Claude check.
 */
@Composable
fun AntiSanctionCard(state: ConnectionState, onConnect: () -> Unit, onStop: () -> Unit) {
    val context = LocalContext.current
    val store = remember { AntiSanctionStore(context) }
    var configured by remember { mutableStateOf(store.subscriptionUrl != null) }
    var wizard by remember { mutableStateOf(false) }
    val status by AntiSanctionChain.status.collectAsState()
    val active = state.activeProfile?.id == AntiSanctionChain.PROFILE_ID && state.status != ConnectionStatus.DISCONNECTED
    val c = AppTheme.colors
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp).testTag("home_anti_sanction"),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = c.surfaceElevated)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text("⚡ " + stringResource(R.string.asc_title), color = c.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.asc_subtitle), color = c.textSecondary, fontSize = 12.sp)
            Text(statusLine(context, configured, active, state, status), color = when {
                active && state.isConnected -> c.statusConnected
                status.phase == AntiSanctionChain.Phase.FAILED && !active -> c.statusError
                else -> c.textSecondary
            }, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp).testTag("home_anti_sanction_status"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 4.dp)) {
                if (active) TextButton(onClick = onStop, modifier = Modifier.testTag("home_anti_sanction_stop")) {
                    Text(stringResource(R.string.asc_stop))
                } else TextButton(onClick = { if (configured) onConnect() else wizard = true },
                    modifier = Modifier.testTag("home_anti_sanction_connect")) {
                    Text(stringResource(if (configured) R.string.asc_connect else R.string.asc_setup))
                }
                if (configured && !active) TextButton(onClick = { wizard = true }) { Text(stringResource(R.string.asc_change)) }
            }
        }
    }
    if (wizard) AntiSanctionWizard(store, onDismiss = { wizard = false }, onReady = { connectNow ->
        configured = store.subscriptionUrl != null
        wizard = false
        if (connectNow && configured) onConnect()
    })
}

private fun statusLine(context: Context, configured: Boolean, active: Boolean, state: ConnectionState, s: AntiSanctionChain.Status): String {
    if (!configured) return context.getString(R.string.asc_status_setup)
    if (active && !state.isConnected) return context.getString(R.string.asc_status_connecting)
    if (active || s.phase == AntiSanctionChain.Phase.CONNECTED) {
        val path = when (s.path) {
            AntiSanctionRace.Path.DIRECT -> context.getString(R.string.asc_path_direct)
            AntiSanctionRace.Path.CHAIN -> context.getString(R.string.asc_path_chain)
            AntiSanctionRace.Path.PSIPHON -> context.getString(R.string.asc_path_psiphon)
            AntiSanctionRace.Path.PSIPHON_EXIT -> context.getString(R.string.asc_path_psiphon_exit)
            null -> ""
        }
        fun mark(v: AiTrace.Verdict?) = if (v == AiTrace.Verdict.OK) "✓" else "✗"
        val country = s.country?.let { com.example.data.model.ConnectionRoute.exitName(it) ?: it } ?: "?"
        val prefix = context.getString(if (active) R.string.asc_status_connected else R.string.asc_status_last)
        return "● $prefix · $path · $country · ChatGPT ${mark(s.chatgpt)} · Claude ${mark(s.claude)}"
    }
    if (s.phase == AntiSanctionChain.Phase.FAILED) return context.getString(R.string.asc_status_failed) +
        (s.reason?.let { " (${reasonText(context, it)})" } ?: "")
    return context.getString(R.string.asc_status_ready)
}

private fun reasonText(context: Context, reason: String): String = when (reason) {
    AiTrace.Verdict.IRAN.name -> context.getString(R.string.asc_reason_iran)
    AiTrace.Verdict.WARP.name -> context.getString(R.string.asc_reason_warp)
    AiTrace.Verdict.UNSUPPORTED.name -> context.getString(R.string.asc_reason_unsupported)
    AiTrace.Verdict.NO_ANSWER.name -> context.getString(R.string.asc_reason_no_answer)
    else -> reason.take(140)
}

@Composable
private fun AntiSanctionWizard(store: AntiSanctionStore, onDismiss: () -> Unit, onReady: (connectNow: Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(if (store.subscriptionUrl == null) 0 else 1) }
    var input by remember { mutableStateOf(store.subscriptionUrl.orEmpty()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var restDirect by remember { mutableStateOf(store.restDirect) }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.Default) { runCatching { decodeQrImage(context, uri) }.getOrNull() }
            if (text == null) message = context.getString(R.string.asc_qr_none) else input = text
        }
    }
    fun save() {
        when (val kind = FreeSocksNodes.classify(input)) {
            FreeSocksNodes.Input.AccountNumber -> { message = context.getString(R.string.asc_account_number); return }
            FreeSocksNodes.Input.Invalid -> { message = context.getString(R.string.asc_invalid_url); return }
            is FreeSocksNodes.Input.Subscription -> {
                busy = true
                message = context.getString(R.string.asc_fetching)
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            com.example.RayApplication.instance.subscriptionManager.addAndSyncSubscription("FreeSocks · " +
                                AntiSanctionChain.NAME, kind.url)
                        }.getOrNull()
                    }
                    busy = false
                    if (result == null || (!result.isSuccess && result.totalFound == 0)) {
                        message = context.getString(R.string.asc_fetch_failed, result?.errorMessage ?: "?")
                    } else {
                        store.subscriptionUrl = com.example.vpn.subscription.SubscriptionSources.parseInput(kind.url).first
                        store.restDirect = restDirect
                        message = context.getString(R.string.asc_fetched, result.totalFound)
                        step = 2
                    }
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.asc_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("anti_sanction_wizard")) {
                when (step) {
                    0 -> {
                        Text(stringResource(R.string.asc_wizard_intro), fontSize = 13.sp)
                        Text(stringResource(R.string.asc_wizard_free_tier, FreeSocksNodes.FREE_TIER_GB, FreeSocksNodes.FREE_TIER_DAYS),
                            fontSize = 12.sp, color = AppTheme.colors.textSecondary)
                    }
                    1 -> {
                        Text(stringResource(R.string.asc_wizard_get_key), fontSize = 13.sp)
                        TextButton(onClick = { openSite(context) }) { Text(stringResource(R.string.asc_open_site)) }
                        Text(stringResource(R.string.asc_open_site_hint), fontSize = 11.sp, color = AppTheme.colors.textSecondary)
                        OutlinedTextField(value = input, onValueChange = { input = it; message = null }, singleLine = false,
                            label = { Text(stringResource(R.string.asc_sub_label)) }, modifier = Modifier.fillMaxWidth().testTag("anti_sanction_sub"))
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(onClick = { clipboardText(context)?.let { input = it; message = null } }) { Text(stringResource(R.string.asc_paste)) }
                            TextButton(onClick = { pickImage.launch("image/*") }) { Text(stringResource(R.string.asc_qr_image)) }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(checked = restDirect, onCheckedChange = { restDirect = it })
                            Text(stringResource(R.string.asc_rest_direct), fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp))
                        }
                    }
                    else -> Text(stringResource(R.string.asc_wizard_test), fontSize = 13.sp)
                }
                message?.let { Text(it, fontSize = 12.sp, color = AppTheme.colors.textSecondary) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                when (step) {
                    0 -> step = 1
                    1 -> save()
                    else -> onReady(true)
                }
            }) { Text(stringResource(when (step) { 0 -> R.string.asc_next; 1 -> R.string.asc_save; else -> R.string.asc_connect_test })) }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { if (step == 2) onReady(false) else onDismiss() }) {
                Text(stringResource(if (step == 2) R.string.asc_later else R.string.asc_cancel))
            }
        }
    )
}

/**
 * Opens FreeSocks' site in the phone's browser. When the app is connected (any engine), the browser goes through that
 * working path, which is how the site opens on a network that blocks it.
 */
private fun openSite(context: Context) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FreeSocksNodes.SITE)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

private fun clipboardText(context: Context): String? = runCatching {
    val cm = context.getSystemService(android.content.ClipboardManager::class.java)
    cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
}.getOrNull()

/** The text of a QR code in a picture (a screenshot of FreeSocks' key page), or null. */
private fun decodeQrImage(context: Context, uri: Uri): String? {
    val bitmap = context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) } ?: return null
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    val source = com.google.zxing.RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
    return runCatching {
        com.google.zxing.MultiFormatReader().decode(com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))).text
    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
}
