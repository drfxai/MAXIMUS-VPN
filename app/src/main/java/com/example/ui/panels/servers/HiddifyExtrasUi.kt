package com.example.ui.panels.servers

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.panels.servers.panel.HiddifyAdminApi
import com.example.panels.servers.panel.HiddifyBulk
import com.example.panels.servers.panel.HiddifyProtocolAdvisor
import com.example.panels.servers.panel.HiddifyUsers
import com.example.panels.servers.panel.HiddifyWarp

// ------------------------------------------------------------------ protocols: minimal set advisor

/** "Fewer ports, less fingerprint": what is on, the suggested minimal set, one confirmed tap to turn off the rest. */
@Composable
internal fun MinimalSetCard(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean) {
    val switches = state.protocols ?: return
    val advice = HiddifyProtocolAdvisor.advise(switches)
    var confirm by remember { mutableStateOf(false) }
    val labels = switches.associate { it.key to it.label }
    SectionLabel(stringResource(R.string.hdx_min_title))
    SvCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.hdx_min_on_now, advice.onNow.size), color = Sv.TextSoft, fontSize = 13.sp)
            listOf(
                HiddifyProtocolAdvisor.Role.REALITY to R.string.hdx_min_role_reality,
                HiddifyProtocolAdvisor.Role.CDN to R.string.hdx_min_role_cdn,
                HiddifyProtocolAdvisor.Role.UDP to R.string.hdx_min_role_udp
            ).forEach { (role, res) ->
                val key = advice.keep[role]
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(res), color = Sv.Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    if (key != null) Badge(labels[key] ?: key, Tone.GOOD) else Badge(stringResource(R.string.hdx_min_missing), Tone.WARN)
                }
            }
            when {
                advice.minimal -> Notice(stringResource(R.string.hdx_min_already), NoticeKind.OK)
                else -> {
                    Text(stringResource(R.string.hdx_min_suggest, advice.turnOff.size), color = Sv.TextSoft, fontSize = 13.sp)
                    Text(advice.turnOff.joinToString(" · ") { it.label }, color = Sv.Muted, fontSize = 12.sp)
                    PrimaryButton(stringResource(R.string.hdx_min_apply, advice.turnOff.size), { confirm = true }, Modifier.fillMaxWidth(),
                        enabled = idle && state.protocolEdits.isEmpty(), compact = true)
                }
            }
            if (HiddifyProtocolAdvisor.Role.UDP in advice.missing) Text(stringResource(R.string.hdx_min_udp_hint), color = Sv.Muted, fontSize = 12.sp)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        containerColor = Sv.Card,
        title = { Text(stringResource(R.string.hdx_min_confirm_title, advice.turnOff.size), color = Sv.Text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.hdx_min_confirm_body), color = Sv.Muted, fontSize = 13.sp)
                advice.turnOff.forEach { Text("• ${it.label}  (${it.key})", color = Sv.TextSoft, fontSize = 13.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { confirm = false; ctl.applyMinimalSet() }) { Text(stringResource(R.string.hdx_min_turn_off), color = Sv.Red) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
}

// ------------------------------------------------------------------ users: bulk actions

@Composable
internal fun BulkUsersBar(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean) {
    var creating by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<HiddifyAdminApi.BulkAction?>(null) }
    val page = state.page ?: return
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
        TextAction(stringResource(if (state.selecting) R.string.hdx_bulk_done else R.string.hdx_bulk_select), { ctl.setSelecting(!state.selecting) }, enabled = idle)
        TextAction(stringResource(R.string.hdx_bulk_create), { creating = true }, enabled = idle && page.canAdd && !page.readOnly)
        if (state.selecting) TextAction(stringResource(R.string.hdx_bulk_all_shown), ctl::selectAllShown, enabled = idle)
    }
    if (state.selecting) {
        val n = state.selected.size
        Text(stringResource(R.string.hdx_bulk_selected, n), color = Sv.Muted, fontSize = 13.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            listOf(
                HiddifyAdminApi.BulkAction.ADD_DAYS to R.string.hdx_bulk_add_days, HiddifyAdminApi.BulkAction.ADD_GB to R.string.hdx_bulk_add_gb,
                HiddifyAdminApi.BulkAction.ENABLE to R.string.hd_turn_on, HiddifyAdminApi.BulkAction.DISABLE to R.string.hd_turn_off,
                HiddifyAdminApi.BulkAction.DELETE to R.string.hd_delete
            ).forEach { (a, res) ->
                TextAction(stringResource(res), { pending = a }, if (a == HiddifyAdminApi.BulkAction.DELETE) Sv.Red else Sv.Blue, enabled = idle && n > 0)
            }
        }
    }
    pending?.let { action -> BulkConfirmDialog(action, state.selected.size, onDismiss = { pending = null }) { days, gb -> pending = null; ctl.bulk(action, days, gb) } }
    if (creating) BulkCreateDialog(state.busy, onDismiss = { creating = false }) { prefix, count, days, gb ->
        ctl.bulkCreate(prefix, count, days, gb) { creating = false }
    }
}

@Composable
private fun BulkConfirmDialog(action: HiddifyAdminApi.BulkAction, count: Int, onDismiss: () -> Unit, onConfirm: (Int, Double) -> Unit) {
    var amount by remember { mutableStateOf(if (action == HiddifyAdminApi.BulkAction.ADD_DAYS) "30" else "10") }
    val needsDays = action == HiddifyAdminApi.BulkAction.ADD_DAYS
    val needsGb = action == HiddifyAdminApi.BulkAction.ADD_GB
    val days = if (needsDays) HiddifyUsers.parseDays(amount)?.takeIf { it <= HiddifyBulk.MAX_ADD_DAYS } else 0
    val gb = if (needsGb) HiddifyUsers.parseGb(amount) else 0.0
    val title = when (action) {
        HiddifyAdminApi.BulkAction.ADD_DAYS -> R.string.hdx_bulk_add_days_q
        HiddifyAdminApi.BulkAction.ADD_GB -> R.string.hdx_bulk_add_gb_q
        HiddifyAdminApi.BulkAction.ENABLE -> R.string.hdx_bulk_enable_q
        HiddifyAdminApi.BulkAction.DISABLE -> R.string.hdx_bulk_disable_q
        HiddifyAdminApi.BulkAction.DELETE -> R.string.hdx_bulk_delete_q
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Sv.Card,
        title = { Text(stringResource(title, count), color = Sv.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (needsDays) SvField(amount, { amount = it.take(5) }, stringResource(R.string.hd_days), keyboard = KeyboardType.Number,
                    supporting = if (days == null) stringResource(R.string.hdx_bulk_days_hint) else null)
                if (needsGb) SvField(amount, { amount = it.take(10) }, stringResource(R.string.hd_quota), keyboard = KeyboardType.Decimal,
                    supporting = if (gb == null) stringResource(R.string.hd_quota_hint) else null)
                if (action == HiddifyAdminApi.BulkAction.DELETE) Text(stringResource(R.string.hdx_bulk_delete_body), color = Sv.Muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = days != null && gb != null, onClick = { onConfirm(days ?: 0, gb ?: 0.0) }) {
                Text(stringResource(if (action == HiddifyAdminApi.BulkAction.DELETE) R.string.hd_delete else R.string.hdx_bulk_go),
                    color = if (action == HiddifyAdminApi.BulkAction.DELETE) Sv.Red else Sv.Blue)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
}

@Composable
private fun BulkCreateDialog(busy: String, onDismiss: () -> Unit, onCreate: (String, Int, Int, Double) -> Unit) {
    var prefix by remember { mutableStateOf("") }
    var count by remember { mutableStateOf("10") }
    var days by remember { mutableStateOf("30") }
    var gb by remember { mutableStateOf("50") }
    val n = count.trim().toIntOrNull()?.takeIf { it in 1..HiddifyBulk.MAX_CREATE }
    val d = HiddifyUsers.parseDays(days)
    val g = HiddifyUsers.parseGb(gb)
    val p = prefix.trim().takeIf { it.isNotEmpty() && it.length <= HiddifyBulk.MAX_PREFIX }
    val example = if (p != null && n != null) HiddifyBulk.names(p, n).let { if (it.size == 1) it[0] else "${it.first()} … ${it.last()}" } else null
    AlertDialog(
        onDismissRequest = { if (busy.isBlank()) onDismiss() },
        containerColor = Sv.Card,
        title = { Text(stringResource(R.string.hdx_bulk_create), color = Sv.Text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SvField(prefix, { prefix = it.take(HiddifyBulk.MAX_PREFIX) }, stringResource(R.string.hdx_bulk_prefix),
                    supporting = example?.let { stringResource(R.string.hdx_bulk_names, it) })
                SvField(count, { count = it.take(4) }, stringResource(R.string.hdx_bulk_count), keyboard = KeyboardType.Number,
                    supporting = if (n == null) stringResource(R.string.hdx_bulk_count_hint, HiddifyBulk.MAX_CREATE) else null)
                SvField(days, { days = it.take(6) }, stringResource(R.string.hd_days), keyboard = KeyboardType.Number,
                    supporting = if (d == null) stringResource(R.string.hd_days_hint) else null)
                SvField(gb, { gb = it.take(10) }, stringResource(R.string.hd_quota), keyboard = KeyboardType.Decimal,
                    supporting = if (g == null) stringResource(R.string.hd_quota_hint) else null)
                if (busy.isNotBlank()) Text(busy, color = Sv.Muted, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = busy.isBlank() && p != null && n != null && d != null && g != null, onClick = { onCreate(p!!, n!!, d!!, g!!) }) {
                Text(stringResource(R.string.hd_create), color = Sv.Blue)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = busy.isBlank()) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
}

@Composable
internal fun SelectBox(on: Boolean, onToggle: () -> Unit) {
    Checkbox(on, { onToggle() }, colors = CheckboxDefaults.colors(checkedColor = Sv.Accent))
}

// ------------------------------------------------------------------ user links: DNS tunnel (last resort)

/** Shown only when the panel lists DNS-tunnel links for this user. */
@Composable
internal fun TunnelLinksSection(ctl: HiddifyManagerController, state: HiddifyUiState, user: HiddifyAdminApi.User,
                                copy: (String) -> Unit, share: (String) -> Unit, onQr: (String, String) -> Unit) {
    val page = ctl.links(user)?.page ?: return
    LaunchedEffect(page) { ctl.loadTunnelLinks(user) }
    val list = state.tunnelLinks[page].orEmpty()
    if (list.isEmpty()) return
    SectionLabel(stringResource(R.string.hdx_tunnel_title))
    Text(stringResource(R.string.hdx_tunnel_note), color = Sv.Muted, fontSize = 12.sp)
    list.forEach { t ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${t.name} · ${t.protocol}", color = Sv.TextSoft, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1)
            TextAction(stringResource(R.string.hd_copy), { copy(t.link) })
            TextAction(stringResource(R.string.hd_share), { share(t.link) })
            TextAction(stringResource(R.string.hd_qr), { onQr(t.name, t.link) })
        }
    }
}

// ------------------------------------------------------------------ backup: Telegram bot guide

@Composable
internal fun TelegramBotCard(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean, onOpenOfficial: () -> Unit) {
    val context = LocalContext.current
    var setting by remember { mutableStateOf(false) }
    val t = state.telegram ?: return
    SectionLabel(stringResource(R.string.hdx_tg_title))
    SvCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Badge(stringResource(if (t.bot) R.string.hdx_tg_bot_on else R.string.hdx_tg_bot_off), if (t.bot) Tone.GOOD else Tone.WARN, dot = true)
                Badge(stringResource(if (t.connected) R.string.hdx_tg_me_on else R.string.hdx_tg_me_off), if (t.connected) Tone.GOOD else Tone.NEUTRAL, dot = true)
            }
            when {
                !t.bot -> {
                    Text(stringResource(R.string.hdx_tg_steps), color = Sv.TextSoft, fontSize = 13.sp)
                    PrimaryButton(stringResource(R.string.hdx_tg_enter_token), { setting = true }, Modifier.fillMaxWidth(), enabled = idle, compact = true)
                    GhostButton(stringResource(R.string.hdx_tg_open_botfather), {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/BotFather"))) }
                    }, Modifier.fillMaxWidth(), compact = true)
                }
                !t.connected -> {
                    Text(stringResource(R.string.hdx_tg_connect_steps), color = Sv.TextSoft, fontSize = 13.sp)
                    val link = ctl.telegramConnectLink()
                    if (link != null) PrimaryButton(stringResource(R.string.hdx_tg_connect), {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                    }, Modifier.fillMaxWidth(), compact = true)
                    else GhostButton(stringResource(R.string.hdx_tg_connect_official), onOpenOfficial, Modifier.fillMaxWidth(), compact = true)
                    Text(stringResource(R.string.hdx_tg_connect_note), color = Sv.Muted, fontSize = 12.sp)
                    TextAction(stringResource(R.string.hdx_tg_change_token), { setting = true }, enabled = idle)
                }
                else -> {
                    Text(stringResource(R.string.hdx_tg_ready), color = Sv.TextSoft, fontSize = 13.sp)
                    GhostButton(stringResource(R.string.hdx_tg_send_now), ctl::sendBackupToTelegram, Modifier.fillMaxWidth(), enabled = idle, compact = true)
                    TextAction(stringResource(R.string.hdx_tg_change_token), { setting = true }, enabled = idle)
                }
            }
        }
    }
    if (setting) TokenDialog(state.busy, onDismiss = { setting = false }) { token -> ctl.setTelegramToken(token) { setting = false } }
}

@Composable
private fun TokenDialog(busy: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var token by remember { mutableStateOf("") }
    val ok = token.trim().matches(HiddifyAdminApi.BOT_TOKEN)
    AlertDialog(
        onDismissRequest = { if (busy.isBlank()) onDismiss() },
        containerColor = Sv.Card,
        title = { Text(stringResource(R.string.hdx_tg_enter_token), color = Sv.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SvField(token, { token = it.take(64) }, stringResource(R.string.hdx_tg_token), secret = true, mono = true,
                    supporting = if (token.isNotBlank() && !ok) stringResource(R.string.hdx_tg_token_bad) else stringResource(R.string.hdx_tg_token_note))
                if (busy.isNotBlank()) Text(busy, color = Sv.Muted, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(enabled = ok && busy.isBlank(), onClick = { onSave(token.trim()) }) { Text(stringResource(R.string.hd_save), color = Sv.Blue) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = busy.isBlank()) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
}

// ------------------------------------------------------------------ server: WARP endpoint (MASQUE)

/** Hiddify's server-side WARP: which endpoint it dials, and trying working ones (scan winners) on the server. */
@Composable
internal fun WarpEndpointCard(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean) {
    if (!ctl.warpAvailable) return
    LaunchedEffect(state.serverId) { if (state.warp == null) ctl.refreshWarp() }
    val w = state.warp
    var text by remember(w?.engine) { mutableStateOf(w?.let { HiddifyWarp.defaults(it.engine).joinToString(", ") }.orEmpty()) }
    SectionLabel(stringResource(R.string.hdx_warp_title), trailing = {
        TextAction(stringResource(R.string.hdx_warp_refresh), ctl::refreshWarp, enabled = idle && !state.warpLoading)
    })
    SvCard {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (w == null) {
                Text(stringResource(if (state.warpLoading) R.string.hdx_warp_reading else R.string.hdx_warp_unknown), color = Sv.Muted, fontSize = 13.sp)
            } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Badge(when (w.engine) {
                    HiddifyWarp.Engine.USQUE -> "MASQUE (usque)"
                    HiddifyWarp.Engine.WIREGUARD -> "WireGuard"
                    HiddifyWarp.Engine.NONE -> stringResource(R.string.hdx_warp_none)
                }, if (w.engine == HiddifyWarp.Engine.NONE) Tone.NEUTRAL else Tone.ACCENT)
                Badge(stringResource(if (w.working) R.string.hdx_warp_working else R.string.hdx_warp_not_working),
                    if (w.working) Tone.GOOD else if (w.serviceActive) Tone.BAD else Tone.NEUTRAL, dot = true)
            }
            if (w.endpoint.isNotBlank()) Text(stringResource(R.string.hdx_warp_endpoint, w.endpoint), color = Sv.TextSoft, fontSize = 13.sp)
            when {
                w.engine == HiddifyWarp.Engine.NONE -> Text(stringResource(R.string.hdx_warp_off_note), color = Sv.Muted, fontSize = 12.sp)
                !w.serviceActive -> Text(stringResource(R.string.hdx_warp_off_note), color = Sv.Muted, fontSize = 12.sp)
                else -> {
                    Text(stringResource(R.string.hdx_warp_try_note), color = Sv.Muted, fontSize = 12.sp)
                    SvField(text, { text = it.take(200) }, stringResource(R.string.hdx_warp_candidates), mono = true,
                        supporting = stringResource(R.string.hdx_warp_candidates_hint, HiddifyWarp.candidates(text).size, HiddifyWarp.MAX_CANDIDATES))
                    PrimaryButton(stringResource(R.string.hdx_warp_try), { ctl.tryWarpEndpoints(text) }, Modifier.fillMaxWidth(),
                        enabled = idle && HiddifyWarp.candidates(text).isNotEmpty(), compact = true)
                }
            }
            state.warpOutcome?.let { o ->
                o.attempts.forEach { a ->
                    Text("${a.ip} · ${if (a.ok) "OK" else "×"} · ${a.millis / 1000}s", color = if (a.ok) Sv.TextSoft else Sv.Muted, fontSize = 12.sp)
                }
                if (o.reverted) Notice(stringResource(R.string.hdx_warp_reverted), NoticeKind.WARN)
                o.winner?.let { Notice(stringResource(R.string.hdx_warp_kept, it), NoticeKind.OK) }
            }
            }
        }
    }
}
