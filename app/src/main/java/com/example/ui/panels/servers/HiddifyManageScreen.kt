package com.example.ui.panels.servers

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.panels.servers.panel.HiddifyAdminApi
import com.example.panels.servers.panel.HiddifyUsers
import com.example.ui.share.QrCodeImage

/**
 * The Hiddify panel inside Maximus: Users, Server, Protocols and Backup over Hiddify's admin API v2.
 * Everything that changes the panel asks first where it can't be undone (delete, restore, apply).
 */
@Composable
internal fun HiddifyManageScreen(
    ctl: HiddifyManagerController,
    state: HiddifyUiState,
    serverName: String,
    panelVersion: String?,
    onBack: () -> Unit,
    onOpenOfficial: () -> Unit,
    copy: (String) -> Unit
) {
    var creating by remember { mutableStateOf(false) }
    var openUser by remember { mutableStateOf<String?>(null) }
    val idle = state.busy.isBlank()

    ScreenFrame(
        title = stringResource(R.string.hd_title),
        subtitle = listOfNotNull(serverName, panelVersion?.let { stringResource(R.string.hd_panel_version, it) }).joinToString(" · "),
        onBack = onBack,
        leading = { IconTile(Icons.Rounded.Layers, 34.dp, accent = true) },
        actions = {
            IconButton(onClick = {
                when (state.tab) {
                    HiddifyTab.USERS -> ctl.refreshUsers()
                    HiddifyTab.SERVER -> ctl.refreshStats()
                    HiddifyTab.PROTOCOLS -> ctl.refreshProtocols()
                    HiddifyTab.BACKUP -> ctl.refreshBackups()
                }
            }, enabled = !state.loading) { Icon(Icons.Rounded.Refresh, stringResource(R.string.hd_refresh), tint = Sv.Text) }
            IconButton(onClick = onOpenOfficial) { Icon(Icons.AutoMirrored.Rounded.OpenInNew, stringResource(R.string.hd_open_official), tint = Sv.Text) }
        }
    ) {
        TabsRow(state.tab, ctl::selectTab)
        if (state.busy.isNotBlank()) Notice(state.busy)
        if (state.error.isNotBlank()) Notice(state.error, NoticeKind.ERROR)
        if (state.loading) Notice(stringResource(R.string.hd_loading))
        when (state.tab) {
            HiddifyTab.USERS -> UsersTab(ctl, state, idle, onNew = { creating = true }, onOpen = { openUser = it })
            HiddifyTab.SERVER -> ServerTab(ctl, state, idle)
            HiddifyTab.PROTOCOLS -> ProtocolsTab(ctl, state, idle)
            HiddifyTab.BACKUP -> BackupTab(ctl, state, idle, onOpenOfficial)
        }
    }

    if (creating) UserFormDialog(null, state.busy, onDismiss = { creating = false }) { name, days, gb, _, addToPhone ->
        ctl.createUser(name, days, gb, addToPhone) { creating = false; openUser = it.uuid }
    }
    val shownUser = openUser?.let { uuid -> state.page?.users?.firstOrNull { it.uuid == uuid } }
    if (shownUser != null) UserDialog(ctl, state, shownUser, copy) { openUser = null }
    state.restorePlan?.let { RestoreDialog(it, ctl) }
}

@Composable
private fun TabsRow(tab: HiddifyTab, onSelect: (HiddifyTab) -> Unit) {
    val labels = listOf(
        HiddifyTab.USERS to R.string.hd_tab_users, HiddifyTab.SERVER to R.string.hd_tab_server,
        HiddifyTab.PROTOCOLS to R.string.hd_tab_protocols, HiddifyTab.BACKUP to R.string.hd_tab_backup
    )
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Sv.Inset).padding(3.dp)) {
        labels.forEach { (t, res) ->
            val on = t == tab
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (on) Sv.Raised else Sv.Inset)
                    .clickable { onSelect(t) }.padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) { Text(stringResource(res), color = if (on) Sv.Text else Sv.Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
        }
    }
}

@Composable
private fun Pill(text: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(16.dp)).background(if (on) Sv.AccentSoft else Sv.Raised)
            .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 6.dp)
    ) { Text(text, color = if (on) Sv.Blue else Sv.Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
}

// ------------------------------------------------------------------ users

@Composable
private fun UsersTab(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean, onNew: () -> Unit, onOpen: (String) -> Unit) {
    val page = state.page
    val counts = HiddifyUsers.counts(page?.users.orEmpty(), state.nowMs)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.hd_users_summary, counts.total, counts.online), color = Sv.Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
        PrimaryButton(stringResource(R.string.hd_new_user), onNew, icon = Icons.Rounded.Add, compact = true,
            enabled = idle && page != null && page.canAdd && !page.readOnly)
    }
    if (page?.readOnly == true) Notice(stringResource(R.string.hd_read_only), NoticeKind.WARN)
    else if (page != null && !page.canAdd) Notice(stringResource(R.string.hd_cannot_add), NoticeKind.WARN)
    BulkUsersBar(ctl, state, idle)
    SvField(state.query, ctl::setQuery, stringResource(R.string.hd_search))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(
            HiddifyUsers.Filter.ALL to stringResource(R.string.hd_filter_all),
            HiddifyUsers.Filter.ONLINE to "${stringResource(R.string.hd_filter_online)} ${counts.online}",
            HiddifyUsers.Filter.ACTIVE to "${stringResource(R.string.hd_filter_active)} ${counts.active}",
            HiddifyUsers.Filter.DISABLED to "${stringResource(R.string.hd_filter_disabled)} ${counts.disabled}",
            HiddifyUsers.Filter.EXPIRED to "${stringResource(R.string.hd_filter_expired)} ${counts.expired}",
            HiddifyUsers.Filter.NO_DATA to "${stringResource(R.string.hd_filter_no_data)} ${counts.noData}"
        ).forEach { (f, label) -> Pill(label, state.filter == f) { ctl.setFilter(f) } }
    }
    val users = ctl.visibleUsers()
    if (page != null && users.isEmpty()) Notice(stringResource(R.string.hd_no_users))
    if (users.isNotEmpty()) GroupCard {
        Rows(users.take(500)) { u ->
            if (state.selecting) UserRow(u, state.nowMs, leading = { SelectBox(u.uuid in state.selected) { ctl.toggleSelected(u.uuid) } }) { ctl.toggleSelected(u.uuid) }
            else UserRow(u, state.nowMs) { onOpen(u.uuid) }
        }
    }
}

@Composable
private fun StatusBadge(u: HiddifyAdminApi.User, nowMs: Long) {
    when {
        u.status == "disabled" -> Badge(stringResource(R.string.hd_off), Tone.NEUTRAL)
        u.status == "expired" -> Badge(stringResource(R.string.hd_expired), Tone.BAD)
        u.status == "no_data" -> Badge(stringResource(R.string.hd_no_data), Tone.WARN)
        u.online(nowMs) -> Badge(stringResource(R.string.hd_online), Tone.GOOD, dot = true)
        else -> Badge(daysText(u), Tone.NEUTRAL)
    }
}

@Composable
private fun daysText(u: HiddifyAdminApi.User): String = when {
    !u.started -> stringResource(R.string.hd_not_started_days, u.packageDays)
    u.remainingDays < 0 -> stringResource(R.string.hd_expired)
    else -> stringResource(R.string.hd_days_left, u.remainingDays)
}

@Composable
private fun UserRow(u: HiddifyAdminApi.User, nowMs: Long, leading: (@Composable () -> Unit)? = null, onClick: () -> Unit) {
    ListRow(
        u.name,
        subtitle = stringResource(R.string.hd_usage, HiddifyUsers.gb(u.usageGb), HiddifyUsers.gb(u.limitGb)) +
            " · " + daysText(u),
        caption = { Meter((u.usageFraction * 100).toInt(), Modifier.padding(top = 4.dp)) },
        titleColor = if (u.status == "active") Sv.Text else Sv.Muted,
        leading = leading,
        trailing = { StatusBadge(u, nowMs) },
        onClick = onClick
    )
}

/** Create ([user] null) or edit a user. Days and traffic are validated as Hiddify does. */
@Composable
private fun UserFormDialog(
    user: HiddifyAdminApi.User?,
    busy: String,
    onDismiss: () -> Unit,
    onSave: (name: String, days: Int, gb: Double, mode: String, addToPhone: Boolean) -> Unit
) {
    var name by remember { mutableStateOf(user?.name ?: "") }
    var days by remember { mutableStateOf((user?.packageDays ?: 30).toString()) }
    var gb by remember { mutableStateOf(user?.limitGb?.let { if (it % 1.0 == 0.0) it.toLong().toString() else it.toString() } ?: "50") }
    var mode by remember { mutableStateOf(user?.mode ?: "no_reset") }
    var addToPhone by remember { mutableStateOf(false) }
    val d = HiddifyUsers.parseDays(days)
    val g = HiddifyUsers.parseGb(gb)
    val nameOk = name.trim().isNotEmpty() && name.trim().length <= 80
    AlertDialog(
        onDismissRequest = { if (busy.isBlank()) onDismiss() },
        containerColor = Sv.Card,
        title = { Text(stringResource(if (user == null) R.string.hd_new_user else R.string.hd_edit), color = Sv.Text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SvField(name, { name = it.take(80) }, stringResource(R.string.hd_user_name))
                SvField(days, { days = it.take(6) }, stringResource(R.string.hd_days), keyboard = KeyboardType.Number,
                    supporting = if (d == null) stringResource(R.string.hd_days_hint) else null)
                SvField(gb, { gb = it.take(10) }, stringResource(R.string.hd_quota), keyboard = KeyboardType.Decimal,
                    supporting = if (g == null) stringResource(R.string.hd_quota_hint) else null)
                if (user != null) {
                    Text(stringResource(R.string.hd_reset_mode), color = Sv.Muted, fontSize = 13.sp)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("no_reset" to R.string.hd_mode_no_reset, "daily" to R.string.hd_mode_daily,
                            "weekly" to R.string.hd_mode_weekly, "monthly" to R.string.hd_mode_monthly)
                            .forEach { (m, res) -> Pill(stringResource(res), mode == m) { mode = m } }
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { addToPhone = !addToPhone }) {
                        Checkbox(addToPhone, { addToPhone = it }, colors = CheckboxDefaults.colors(checkedColor = Sv.Accent))
                        Text(stringResource(R.string.hd_add_to_phone), color = Sv.TextSoft, fontSize = 13.sp)
                    }
                }
                if (busy.isNotBlank()) Text(busy, color = Sv.Muted, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = busy.isBlank() && nameOk && d != null && g != null,
                onClick = { onSave(name.trim(), d!!, g!!, mode, addToPhone) }) {
                Text(stringResource(if (user == null) R.string.hd_create else R.string.hd_save), color = Sv.Blue)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = busy.isBlank()) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
}

@Composable
private fun UserDialog(ctl: HiddifyManagerController, state: HiddifyUiState, user: HiddifyAdminApi.User, copy: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var qr by remember { mutableStateOf<Pair<String, String>?>(null) }
    val idle = state.busy.isBlank()
    val links = ctl.links(user)
    val share: (String) -> Unit = { text ->
        runCatching {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Sv.Card,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(user.name, color = Sv.Text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                StatusBadge(user, state.nowMs)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.hd_usage, HiddifyUsers.gb(user.usageGb), HiddifyUsers.gb(user.limitGb)),
                    color = Sv.TextSoft, fontSize = 14.sp)
                Meter((user.usageFraction * 100).toInt())
                Text(daysText(user) + (user.expireDate?.take(10)?.let { " · $it" } ?: ""), color = Sv.Muted, fontSize = 13.sp)
                if (state.error.isNotBlank()) Text(state.error, color = Sv.Red, fontSize = 12.sp)
                if (state.busy.isNotBlank()) Text(state.busy, color = Sv.Muted, fontSize = 12.sp)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    TextAction(stringResource(R.string.hd_edit), { editing = true }, enabled = idle)
                    TextAction(stringResource(if (user.enable) R.string.hd_turn_off else R.string.hd_turn_on), { ctl.setEnabled(user, !user.enable) }, enabled = idle)
                    TextAction(stringResource(R.string.hd_reset_usage), { ctl.resetUsage(user) }, enabled = idle)
                    TextAction(stringResource(R.string.hd_reset_days), { ctl.resetDays(user) }, enabled = idle)
                    TextAction(stringResource(R.string.hd_delete), { confirmDelete = true }, Sv.Red, enabled = idle)
                }
                SectionLabel(stringResource(R.string.hd_links))
                val domains = state.page?.linkDomains.orEmpty()
                if (domains.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    domains.forEach { dmn -> Pill(dmn.label, state.linkBase == dmn.base) { ctl.setLinkBase(dmn.base) } }
                }
                if (links == null) Text(stringResource(R.string.hd_no_link_domain), color = Sv.Amber, fontSize = 13.sp)
                else {
                    listOf(
                        R.string.hd_link_hiddify to links.hiddifyApp, R.string.hd_link_auto to links.auto,
                        R.string.hd_link_sub to links.sub, R.string.hd_link_sub64 to links.sub64,
                        R.string.hd_link_singbox to links.singbox, R.string.hd_link_clash to links.clashMeta,
                        R.string.hd_link_page to links.page
                    ).forEach { (res, link) ->
                        val label = stringResource(res)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(label, color = Sv.TextSoft, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1)
                            TextAction(stringResource(R.string.hd_copy), { copy(link) })
                            TextAction(stringResource(R.string.hd_share), { share(link) })
                            TextAction(stringResource(R.string.hd_qr), { qr = label to link })
                        }
                    }
                    GhostButton(stringResource(R.string.hd_add_phone), { ctl.addUserToPhone(user) }, Modifier.fillMaxWidth(), compact = true)
                    TunnelLinksSection(ctl, state, user, copy, share) { label, link -> qr = label to link }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.hd_close), color = Sv.Blue) } }
    )
    if (editing) UserFormDialog(user, state.busy, onDismiss = { editing = false }) { name, days, gb, mode, _ ->
        val edit = HiddifyAdminApi.UserEdit(
            name = name.takeIf { it != user.name }, packageDays = days.takeIf { it != user.packageDays },
            limitGb = gb.takeIf { it != user.limitGb }, mode = mode.takeIf { it != user.mode })
        if (edit == HiddifyAdminApi.UserEdit()) editing = false
        else ctl.updateUser(user.uuid, edit, "${name} saved") { editing = false }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        containerColor = Sv.Card,
        title = { Text(stringResource(R.string.hd_delete_user_q, user.name), color = Sv.Text) },
        text = { Text(stringResource(R.string.hd_delete_user_body), color = Sv.Muted) },
        confirmButton = { TextButton(onClick = { confirmDelete = false; ctl.deleteUser(user, onDismiss) }) { Text(stringResource(R.string.hd_delete), color = Sv.Red) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
    qr?.let { (label, link) ->
        AlertDialog(
            onDismissRequest = { qr = null },
            containerColor = Sv.Card,
            title = { Text(label, color = Sv.Text) },
            text = {
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(androidx.compose.ui.graphics.Color.White).padding(14.dp),
                    contentAlignment = Alignment.Center) { QrCodeImage(link, Modifier.size(240.dp)) }
            },
            confirmButton = { TextButton(onClick = { qr = null }) { Text(stringResource(R.string.hd_close), color = Sv.Blue) } }
        )
    }
}

// ------------------------------------------------------------------ server

@Composable
private fun ServerTab(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean) {
    WarpEndpointCard(ctl, state, idle)
    val s = state.stats ?: return
    fun pct(used: Double, total: Double) = if (total <= 0) 0 else ((used / total) * 100).toInt()
    GroupCard {
        StatRow(stringResource(R.string.hd_server_cpu), String.format(java.util.Locale.US, "%.0f%% · %d CPU · load %.2f", s.cpuPercent, s.cpus, s.load1), s.cpuPercent.toInt())
        RowDivider()
        StatRow(stringResource(R.string.hd_server_ram), "${HiddifyUsers.gb(s.ramUsedGb)} / ${HiddifyUsers.gb(s.ramTotalGb)}", pct(s.ramUsedGb, s.ramTotalGb))
        RowDivider()
        StatRow(stringResource(R.string.hd_server_disk), "${HiddifyUsers.gb(s.diskUsedGb)} / ${HiddifyUsers.gb(s.diskTotalGb)}", pct(s.diskUsedGb, s.diskTotalGb))
        RowDivider()
        StatRow(stringResource(R.string.hd_server_hiddify), HiddifyUsers.gb(s.hiddifyUsedGb), null)
        RowDivider()
        StatRow(stringResource(R.string.hd_server_net), HiddifyUsers.gb(s.netTotalGb), null)
        RowDivider()
        StatRow(stringResource(R.string.hd_server_conn), "${s.connections} · ${stringResource(R.string.hd_server_ips, s.uniqueIps)}", null)
    }
    val counts = HiddifyUsers.counts(state.page?.users.orEmpty(), state.nowMs)
    if (state.page != null) Notice(stringResource(R.string.hd_users_summary, counts.total, counts.online))
}

@Composable
private fun StatRow(title: String, value: String, percent: Int?) {
    ListRow(title, subtitle = value, subtitleMono = true,
        caption = if (percent != null) ({ Meter(percent, Modifier.padding(top = 4.dp)) }) else null)
}

// ------------------------------------------------------------------ protocols

@Composable
private fun ProtocolsTab(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean) {
    Notice(stringResource(R.string.hd_proto_note))
    state.pendingApply?.let { mode ->
        var confirm by remember { mutableStateOf(false) }
        Notice(stringResource(if (mode == "reinstall") R.string.hd_reinstall_needed else R.string.hd_apply_needed), NoticeKind.WARN)
        PrimaryButton(stringResource(R.string.hd_apply), { confirm = true }, Modifier.fillMaxWidth(), enabled = idle)
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = Sv.Card,
            title = { Text(stringResource(R.string.hd_apply_title), color = Sv.Text) },
            text = { Text(stringResource(if (mode == "reinstall") R.string.hd_reinstall_needed else R.string.hd_apply_needed), color = Sv.Muted) },
            confirmButton = { TextButton(onClick = { confirm = false; ctl.applyNow() }) { Text(stringResource(R.string.hd_apply), color = Sv.Blue) } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
        )
    }
    val list = state.protocols ?: return
    MinimalSetCard(ctl, state, idle)
    if (state.protocolEdits.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PrimaryButton(stringResource(R.string.hd_proto_save), ctl::saveProtocols, Modifier.weight(1f), enabled = idle, compact = true)
        GhostButton(stringResource(R.string.hd_proto_discard), ctl::discardProtocols, Modifier.weight(1f), enabled = idle, compact = true)
    }
    list.groupBy { it.category.ifBlank { "other" } }.forEach { (category, items) ->
        SectionLabel(category.replace('_', ' ').replaceFirstChar { it.uppercase() })
        GroupCard {
            Rows(items) { p ->
                val on = state.protocolEdits[p.key] ?: p.enabled
                ListRow(p.label, subtitle = if (p.key in state.protocolEdits) "• ${p.key}" else p.key, subtitleMono = true,
                    trailing = {
                        Switch(on, { ctl.toggleProtocol(p.key, it) }, enabled = idle,
                            colors = SwitchDefaults.colors(checkedTrackColor = Sv.Accent))
                    })
            }
        }
    }
}

// ------------------------------------------------------------------ backup

@Composable
private fun BackupTab(ctl: HiddifyManagerController, state: HiddifyUiState, idle: Boolean, onOpenOfficial: () -> Unit) {
    val context = LocalContext.current
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) ctl.saveBackupToPhone { context.contentResolver.openOutputStream(uri) }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val bytes = runCatching {
                context.contentResolver.openInputStream(uri)?.use { s ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = s.read(buf)
                        if (n < 0) break
                        if (out.size() + n > HiddifyAdminApi.MAX_PHONE_BACKUP_BYTES) return@use null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }.getOrNull()
            if (bytes != null) ctl.planRestore(null, bytes)
        }
    }
    Notice(stringResource(R.string.hd_backup_note), NoticeKind.WARN)
    PrimaryButton(stringResource(R.string.hd_backup_save), { exporter.launch("hiddify-backup.json") }, Modifier.fillMaxWidth(), enabled = idle)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GhostButton(stringResource(R.string.hd_backup_make), ctl::makeServerBackup, Modifier.weight(1f), enabled = idle, compact = true)
        GhostButton(stringResource(R.string.hd_backup_restore_file), { importer.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            Modifier.weight(1f), enabled = idle, compact = true)
    }
    TelegramBotCard(ctl, state, idle, onOpenOfficial)
    SectionLabel(stringResource(R.string.hd_backup_server_list))
    val files = state.backups ?: return
    if (files.isEmpty()) Notice(stringResource(R.string.hd_backup_none))
    else GroupCard {
        Rows(files.take(60)) { f ->
            ListRow(f.name.removeSuffix(".json").replace("__", " ").replace('_', '-'), subtitle = HiddifyUsers.gb(f.size / 1024.0 / 1024.0 / 1024.0),
                subtitleMono = true, trailing = { TextAction(stringResource(R.string.hd_restore), { ctl.planRestore(f.name, null) }, enabled = idle) })
        }
    }
}

@Composable
private fun RestoreDialog(plan: HiddifyRestorePlan, ctl: HiddifyManagerController) {
    var settings by remember { mutableStateOf(false) }
    var users by remember { mutableStateOf(true) }
    var domains by remember { mutableStateOf(false) }
    val s = plan.summary
    AlertDialog(
        onDismissRequest = ctl::cancelRestore,
        containerColor = Sv.Card,
        title = { Text(stringResource(R.string.hd_restore_title), color = Sv.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.hd_restore_summary, s.users, s.admins, s.domains, s.settings), color = Sv.TextSoft, fontSize = 13.sp)
                Text(stringResource(R.string.hd_restore_body), color = Sv.Muted, fontSize = 13.sp)
                listOf(
                    Triple(R.string.hd_restore_users, users) { v: Boolean -> users = v },
                    Triple(R.string.hd_restore_domains, domains) { v: Boolean -> domains = v },
                    Triple(R.string.hd_restore_settings, settings) { v: Boolean -> settings = v }
                ).forEach { (res, value, set) ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { set(!value) }) {
                        Checkbox(value, set, colors = CheckboxDefaults.colors(checkedColor = Sv.Accent))
                        Text(stringResource(res), color = Sv.TextSoft, fontSize = 14.sp)
                    }
                }
                if (settings && s.adminPathChanges) Text(stringResource(R.string.hd_restore_path_warn), color = Sv.Amber, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = settings || users || domains,
                onClick = { ctl.runRestore(HiddifyAdminApi.RestoreOptions(settings, users, domains)) }) {
                Text(stringResource(R.string.hd_restore), color = Sv.Red)
            }
        },
        dismissButton = { TextButton(onClick = ctl::cancelRestore) { Text(stringResource(R.string.hd_cancel), color = Sv.Muted) } }
    )
}
