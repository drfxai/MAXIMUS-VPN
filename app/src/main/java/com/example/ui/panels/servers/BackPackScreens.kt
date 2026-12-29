package com.example.ui.panels.servers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Backpack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.panels.servers.ServerLocation
import com.example.panels.servers.tunnel.BackPackPreset
import com.example.panels.servers.tunnel.BackPackRole
import com.example.panels.servers.tunnel.BackPackScripts
import com.example.panels.servers.tunnel.BackPackStatus
import com.example.panels.servers.tunnel.BackPackTransport

// ------------------------------------------------------------------ models

enum class BackPackStage { EDIT, RUNNING, DONE, FAILED }

/** The BackPack screen: a new tunnel, or the installed one of [iranId] in [role] when [existing]. */
data class BackPackFormUi(
    val iranRows: List<ServerRowUi>,
    val abroadRows: List<ServerRowUi>,
    val iranId: String? = null,
    val abroadId: String? = null,
    val role: BackPackRole = BackPackRole.MAIN,
    val transport: BackPackTransport = BackPackTransport.DEFAULT,
    val preset: BackPackPreset = BackPackPreset.DEFAULT,
    val tunnelPortText: String = "",
    val portsText: String = "",
    val existing: Boolean = false,
    val stage: BackPackStage = BackPackStage.EDIT,
    val currentStep: Int = 0,
    val log: List<String> = emptyList(),
    val error: String = "",
    val status: BackPackStatus? = null,
    val busy: String = "",
    val logs: List<String>? = null,
    /** PROXY protocol v2 on the forwarded ports (BackPackSpec.proxyProtocol); opt-in. */
    val proxyProtocol: Boolean = false,
    /** The pair has a Maximus Tunnel exit, so this link gets a phone profile (and failover on BACKUP). */
    val tunnelExit: Boolean = false
)

/** One BackPack tunnel as the Tunnel tab lists it. */
data class BackPackCardUi(
    val iranId: String,
    val role: BackPackRole,
    val iranName: String,
    val abroadName: String,
    val transport: String,
    val preset: String,
    val tunnelPort: Int,
    val ports: String,
    val health: Health
)

data class BackPackActions(
    val onBack: () -> Unit = {},
    val onChange: (BackPackFormUi) -> Unit = {},
    val onInstall: () -> Unit = {},
    val onCheck: () -> Unit = {},
    val onLogs: () -> Unit = {},
    val onRemove: () -> Unit = {}
)

@Composable
private fun roleTitle(role: BackPackRole) = when (role) {
    BackPackRole.MAIN -> stringResource(R.string.ui_bp_role_main)
    BackPackRole.BACKUP -> stringResource(R.string.ui_bp_role_backup)
}

@Composable
private fun healthText(h: Health) = when (h) {
    Health.ONLINE -> stringResource(R.string.ui_bp_online)
    Health.OFFLINE -> stringResource(R.string.ui_bp_offline)
    else -> stringResource(R.string.ui_bp_checking)
}

// ------------------------------------------------------------------ Tunnel tab section

@Composable
internal fun BackPackSection(cards: List<BackPackCardUi>, canAdd: Boolean, onOpen: (String, BackPackRole) -> Unit, onNew: () -> Unit) {
    SectionLabel(stringResource(R.string.ui_bp_section)) {
        if (canAdd) TextAction(stringResource(R.string.ui_bp_new), onNew, icon = Icons.Rounded.Add)
    }
    if (cards.isEmpty()) {
        Text(stringResource(R.string.ui_bp_section_hint), color = Sv.Dim, fontSize = 12.sp, lineHeight = 17.sp, modifier = Modifier.padding(horizontal = 2.dp))
        return
    }
    GroupCard {
        Rows(cards, dividerStart = 58.dp) { c ->
            ListRow(
                "${c.iranName} → ${c.abroadName}",
                subtitle = "${roleTitle(c.role)} · ${c.transport} · ${c.preset} · ${stringResource(R.string.ui_bp_port_short, c.tunnelPort)}",
                leading = { IconTile(Icons.Rounded.Backpack, 32.dp) },
                trailing = {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(healthColor(c.health)))
                    Spacer(Modifier.width(6.dp))
                    Text(healthText(c.health), color = Sv.Muted, fontSize = 12.sp)
                },
                onClick = { onOpen(c.iranId, c.role) }
            )
        }
    }
}

// ------------------------------------------------------------------ BackPack screen

@Composable
internal fun BackPackScreen(ui: BackPackFormUi, actions: BackPackActions) {
    val running = ui.stage == BackPackStage.RUNNING
    ScreenFrame(
        title = stringResource(R.string.ui_bp_title),
        subtitle = "${roleTitle(ui.role)} · ${ui.transport.title} · ${ui.preset.title}",
        onBack = actions.onBack,
        leading = { IconTile(Icons.Rounded.Backpack, 34.dp, accent = true) },
        actions = {
            if (ui.existing && !running) androidx.compose.material3.IconButton(onClick = actions.onCheck) {
                Icon(Icons.Rounded.NetworkCheck, stringResource(R.string.ui_bp_check), tint = Sv.TextSoft)
            }
        }
    ) {
        if (ui.existing) StatusCard(ui)
        if (ui.busy.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 2.dp)) {
            CircularProgressIndicator(Modifier.size(14.dp), color = Sv.Blue, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(ui.busy, color = Sv.Muted, fontSize = 13.sp)
        }
        when (ui.stage) {
            BackPackStage.RUNNING -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = Sv.Blue, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.ui_bp_running, ui.currentStep.coerceAtLeast(1), 4), color = Sv.TextSoft, fontSize = 14.sp)
                }
                LogCard(ui.log, initiallyOpen = true, title = stringResource(R.string.ui_logs))
                return@ScreenFrame
            }
            BackPackStage.DONE -> Notice(stringResource(R.string.ui_bp_done), if (ui.status?.online == true) NoticeKind.OK else NoticeKind.WARN)
            BackPackStage.FAILED -> Notice(ui.error.ifBlank { stringResource(R.string.ui_bp_failed) }, NoticeKind.ERROR)
            BackPackStage.EDIT -> if (ui.error.isNotBlank()) Notice(ui.error, NoticeKind.ERROR)
        }
        if (ui.stage != BackPackStage.EDIT && ui.log.isNotEmpty()) LogCard(ui.log, title = stringResource(R.string.ui_logs))

        if (!ui.existing) {
            ServerPick(stringResource(R.string.ui_entrance_in_iran), ServerLocation.IRAN, ui.iranRows, ui.iranId) { actions.onChange(ui.copy(iranId = it)) }
            ServerPick(stringResource(R.string.ui_exit_abroad), ServerLocation.ABROAD, ui.abroadRows, ui.abroadId) { actions.onChange(ui.copy(abroadId = it)) }
            SectionLabel(stringResource(R.string.ui_bp_role))
            GroupCard {
                Rows(BackPackRole.entries.toList(), dividerStart = 14.dp) { r ->
                    ListRow(roleTitle(r),
                        subtitle = if (r == BackPackRole.MAIN) stringResource(R.string.ui_bp_role_main_sub) else stringResource(R.string.ui_bp_role_backup_sub),
                        trailing = { Dot(r == ui.role) }, onClick = { actions.onChange(ui.copy(role = r)) })
                }
            }
        }

        SectionLabel(stringResource(R.string.ui_bp_transport))
        GroupCard {
            Rows(BackPackTransport.entries.toList(), dividerStart = 14.dp) { t ->
                ListRow(t.title, subtitle = transportHint(t), trailing = { Dot(t == ui.transport) },
                    onClick = { actions.onChange(ui.copy(transport = t)) })
            }
        }

        SectionLabel(stringResource(R.string.ui_bp_preset))
        GroupCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Sv.Inset).border(1.dp, Sv.CardBorder, RoundedCornerShape(10.dp)).padding(3.dp)) {
                    BackPackPreset.entries.forEach { p ->
                        val on = p == ui.preset
                        Box(
                            Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(8.dp)).background(if (on) Sv.Raised else Color.Transparent)
                                .clickable { actions.onChange(ui.copy(preset = p)) },
                            contentAlignment = Alignment.Center
                        ) { Text(p.title, color = if (on) Sv.Text else Sv.Muted, fontSize = 13.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal) }
                    }
                }
                Text(stringResource(R.string.ui_bp_preset_hint), color = Sv.Muted, fontSize = 12.sp, lineHeight = 17.sp)
            }
        }

        SectionLabel(stringResource(R.string.ui_bp_ports))
        GroupCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(ui.tunnelPortText, { v -> actions.onChange(ui.copy(tunnelPortText = v.filter { it.isDigit() }.take(5))) },
                    label = { Text(stringResource(R.string.ui_bp_tunnel_port)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(ui.portsText, { actions.onChange(ui.copy(portsText = it)) },
                    label = { Text(stringResource(R.string.ui_bp_ports)) }, minLines = 2, modifier = Modifier.fillMaxWidth())
                Text(stringResource(R.string.ui_bp_ports_hint), color = Sv.Muted, fontSize = 12.sp, lineHeight = 17.sp)
            }
        }
        if (ui.transport == BackPackTransport.PCK) Notice(stringResource(R.string.ui_bp_pck_notice), NoticeKind.WARN)
        SectionLabel(stringResource(R.string.ui_bp_options))
        GroupCard {
            ListRow(stringResource(R.string.ui_bp_proxy_protocol), subtitle = stringResource(R.string.ui_bp_proxy_protocol_sub), trailing = {
                androidx.compose.material3.Switch(ui.proxyProtocol, { actions.onChange(ui.copy(proxyProtocol = it)) },
                    colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = Sv.Accent, uncheckedTrackColor = Sv.Raised, uncheckedBorderColor = Sv.CardBorder))
            })
        }
        if (ui.proxyProtocol) Notice(stringResource(R.string.ui_bp_proxy_protocol_notice), NoticeKind.WARN)
        else if (ui.tunnelExit) Notice(stringResource(if (ui.role == BackPackRole.BACKUP) R.string.ui_bp_failover_notice else R.string.ui_bp_profile_notice))
        Notice(stringResource(R.string.ui_bp_firewall_notice))

        PrimaryButton(
            if (ui.existing) stringResource(R.string.ui_bp_update) else stringResource(R.string.ui_bp_install),
            actions.onInstall, Modifier.fillMaxWidth(), Icons.Rounded.Backpack,
            enabled = ui.iranId != null && ui.abroadId != null && ui.busy.isBlank()
        )

        if (ui.existing) {
            SectionLabel(stringResource(R.string.ui_bp_manage))
            GroupCard {
                ListRow(stringResource(R.string.ui_logs), subtitle = stringResource(R.string.ui_iran_server_last_40_lines),
                    leading = { IconTile(Icons.AutoMirrored.Rounded.Subject, 32.dp) }, trailing = { Chevron() }, onClick = actions.onLogs)
                RowDivider(58.dp)
                ListRow(stringResource(R.string.ui_bp_remove), subtitle = stringResource(R.string.ui_bp_remove_sub), titleColor = Sv.Red,
                    leading = { IconTile(Icons.Rounded.Delete, 32.dp) }, onClick = actions.onRemove, enabled = ui.busy.isBlank())
            }
            ui.logs?.let { LogCard(it, initiallyOpen = true, title = stringResource(R.string.ui_logs)) }
        }
        Text(stringResource(R.string.ui_bp_credit, BackPackScripts.VERSION), color = Sv.Dim, fontSize = 11.sp, lineHeight = 15.sp,
            modifier = Modifier.padding(horizontal = 2.dp))
    }
}

@Composable
private fun StatusCard(ui: BackPackFormUi) {
    val s = ui.status
    val health = when {
        s == null -> Health.CHECKING
        s.online -> Health.ONLINE
        else -> Health.OFFLINE
    }
    GroupCard {
        ListRow(
            healthText(health),
            subtitle = when {
                s == null -> ""
                s.online -> s.peer.ifBlank { stringResource(R.string.ui_bp_online) }
                !s.active -> stringResource(R.string.ui_bp_not_running)
                else -> s.state
            },
            subtitleMono = s?.online == true,
            leading = { Box(Modifier.size(10.dp).clip(CircleShape).background(healthColor(health))) }
        )
    }
}

@Composable
private fun transportHint(t: BackPackTransport) = when (t) {
    BackPackTransport.TCP -> stringResource(R.string.ui_bp_t_tcp)
    BackPackTransport.TCPMUX -> stringResource(R.string.ui_bp_t_tcpmux)
    BackPackTransport.STEALTH -> stringResource(R.string.ui_bp_t_stealth)
    BackPackTransport.WSMUX -> stringResource(R.string.ui_bp_t_wsmux)
    BackPackTransport.KCP -> stringResource(R.string.ui_bp_t_kcp)
    BackPackTransport.PCK -> stringResource(R.string.ui_bp_t_pck)
}

@Composable
private fun ServerPick(title: String, location: ServerLocation, rows: List<ServerRowUi>, selected: String?, onPick: (String) -> Unit) {
    SectionLabel(title)
    GroupCard {
        if (rows.isEmpty()) {
            ListRow(if (location == ServerLocation.IRAN) stringResource(R.string.ui_no_server_in_iran) else stringResource(R.string.ui_no_server_abroad),
                subtitle = stringResource(R.string.ui_add_one_in_the_servers), leading = { FlagIcon(location, height = 14.dp) })
        }
        Rows(rows, dividerStart = 50.dp) { row ->
            val usable = row.health != Health.SIGN_IN
            ListRow(
                row.name,
                subtitle = if (usable) row.host else stringResource(R.string.ui_sign_in_to_this_server),
                subtitleMono = usable,
                leading = { Box(Modifier.width(24.dp), contentAlignment = Alignment.Center) { FlagIcon(location, height = 14.dp) } },
                trailing = { Dot(row.id == selected) },
                enabled = usable,
                onClick = { onPick(row.id) }
            )
        }
    }
}

@Composable
private fun Dot(on: Boolean) {
    Box(
        Modifier.size(20.dp).clip(CircleShape).background(if (on) Sv.Accent else Color.Transparent)
            .border(1.5.dp, if (on) Sv.Accent else Sv.CardBorder, CircleShape),
        contentAlignment = Alignment.Center
    ) { if (on) Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(12.dp)) }
}
