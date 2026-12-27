package com.example.ui.panels.servers

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Subject
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SyncAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Upload
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.panels.servers.tunnel.BackPackRole
import com.example.panels.servers.tunnel.PathState
import com.example.panels.servers.tunnel.ServerMetrics
import com.example.panels.servers.tunnel.TunnelAlertLogic
import com.example.panels.servers.tunnel.TunnelBackup
import com.example.panels.servers.tunnel.TunnelConfigs
import com.example.panels.servers.tunnel.TunnelOps
import com.example.panels.servers.tunnel.TunnelTransport
import com.example.panels.servers.tunnel.TunnelWeb
import java.text.DateFormat
import java.util.Date
import java.util.Locale

data class DashActions(
    val onBack: () -> Unit = {},
    val onCheck: () -> Unit = {},
    val onCopy: (String) -> Unit = {},
    val onRestart: () -> Unit = {},
    val onReseed: () -> Unit = {},
    val onUpdate: () -> Unit = {},
    val onRemove: () -> Unit = {},
    val onTogglePath: (TunnelTransport) -> Unit = {},
    val onRestoreServerBackup: (String, String) -> Unit = { _, _ -> },
    val onDeleteServerBackup: (String, String) -> Unit = { _, _ -> },
    val onBackPack: (BackPackRole) -> Unit = {},
    /** Replace the server on one side with another (side, new server id, remove from the old one). */
    val onReplace: (com.example.panels.servers.ServerLocation, String, Boolean) -> Unit = { _, _, _ -> }
)

private val switchColors @Composable get() =
    SwitchDefaults.colors(checkedTrackColor = Sv.Accent, uncheckedTrackColor = Sv.Raised, uncheckedBorderColor = Sv.CardBorder)

internal fun bitsText(bps: Long?): String = when {
    bps == null -> "—"
    bps >= 1_000_000 -> "%.1f Mbps".format(Locale.US, bps / 1_000_000.0)
    bps >= 1_000 -> "%.0f kbps".format(Locale.US, bps / 1_000.0)
    else -> "$bps bps"
}

private fun timeText(epochSec: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochSec * 1000))

/** A line chart of [values] (gaps where null) with a soft fill, scaled to its own maximum. */
@Composable
internal fun SparkChart(values: List<Float?>, color: Color, modifier: Modifier = Modifier, height: Dp = 64.dp) {
    Canvas(modifier.fillMaxWidth().height(height)) {
        val pts = values.filterNotNull()
        if (values.size < 2 || pts.isEmpty()) {
            drawLine(Sv.Divider, Offset(0f, size.height - 1), Offset(size.width, size.height - 1), 1.dp.toPx())
            return@Canvas
        }
        val max = (pts.maxOrNull() ?: 1f).coerceAtLeast(1f)
        val step = size.width / (values.size - 1)
        fun y(v: Float) = size.height - 2.dp.toPx() - (v / max) * (size.height - 6.dp.toPx())
        var line = Path()
        var fill = Path()
        var open = false
        var startX = 0f
        var lastX = 0f
        fun flush() {
            if (!open) return
            fill.lineTo(lastX, size.height); fill.lineTo(startX, size.height); fill.close()
            drawPath(fill, color.copy(alpha = 0.12f))
            drawPath(line, color, style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round))
            line = Path(); fill = Path(); open = false
        }
        values.forEachIndexed { i, v ->
            val x = i * step
            if (v == null) { flush(); return@forEachIndexed }
            if (!open) { line.moveTo(x, y(v)); fill.moveTo(x, size.height); fill.lineTo(x, y(v)); startX = x; open = true }
            else { line.lineTo(x, y(v)); fill.lineTo(x, y(v)) }
            lastX = x
        }
        flush()
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier = Modifier, color: Color = Sv.Text) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, color = Sv.Muted, fontSize = 11.sp, maxLines = 1)
        Text(value, color = color, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun MeterRow(label: String, percent: Int, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, color = Sv.Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(detail, color = Sv.TextSoft, fontSize = 12.sp, fontFamily = Mono)
        }
        Meter(percent)
    }
}

@Composable
private fun ServerCard(title: String, m: ServerMetrics?, rate: Pair<Long?, Long?>?) {
    SvCard(padding = 14.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, color = Sv.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            if (m == null) { Text(stringResource(R.string.tp_no_answer), color = Sv.Red, fontSize = 13.sp); return@Column }
            MeterRow(stringResource(R.string.tp_cpu), m.cpuPercent, "${m.cpuPercent}% · ${m.cores}×")
            MeterRow(stringResource(R.string.tp_ram), m.memPercent, "${m.memPercent}% · ${bytesText(m.memTotalKb * 1024)}")
            MeterRow(stringResource(R.string.tp_disk), m.diskPercent, "${bytesText(m.diskFreeKb * 1024)} " + stringResource(R.string.tp_free))
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Stat(stringResource(R.string.tp_load), m.load.joinToString(" ") { "%.2f".format(Locale.US, it) }, Modifier.weight(1f))
                Stat(stringResource(R.string.tp_uptime), uptimeText(m.uptimeSec), Modifier.weight(1f))
            }
            if (rate != null) Text("↓ ${bitsText(rate.first)}  ↑ ${bitsText(rate.second)}", color = Sv.TextSoft, fontSize = 12.sp, fontFamily = Mono)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TunnelDashboardScreen(ui: TunnelDetailUi, st: TunnelDashState, ctl: TunnelDashboardController, actions: DashActions) {
    val context = LocalContext.current
    val spec = ctl.spec()
    var exportId by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf<TunnelBackup.Header?>(null) }
    var deleting by remember { mutableStateOf<TunnelBackup.Header?>(null) }
    var webConfirmPublic by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf<com.example.panels.servers.ServerLocation?>(null) }
    var alertsOn by remember { mutableStateOf(TunnelAlerts.enabled(context)) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = exportId
        exportId = null
        if (uri != null && id != null) {
            val text = ctl.exportText(id) ?: return@rememberLauncherForActivityResult
            runCatching { context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } }
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val text = runCatching {
                context.contentResolver.openInputStream(uri)?.use { s -> s.readBytes().takeIf { it.size < 4 * 1024 * 1024 }?.toString(Charsets.UTF_8) }
            }.getOrNull()
            if (text != null) ctl.importText(text)
        }
    }

    ScreenFrame(
        title = stringResource(R.string.tp_dashboard),
        subtitle = "${ui.card.iranName} → ${ui.card.abroadName}",
        onBack = actions.onBack,
        leading = { IconTile(Icons.Rounded.NetworkCheck, 34.dp, accent = true) },
        actions = {
            if (st.loading) CircularProgressIndicator(Modifier.padding(12.dp).size(18.dp), color = Sv.Blue, strokeWidth = 2.dp)
            else IconButton(onClick = ctl::refresh) { Icon(Icons.Rounded.Refresh, stringResource(R.string.tp_refresh), tint = Sv.TextSoft) }
        }
    ) {
        if (st.busy.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(14.dp), color = Sv.Blue, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp)); Text(st.busy, color = Sv.Muted, fontSize = 13.sp)
        }
        if (st.error.isNotBlank()) Notice(st.error, NoticeKind.ERROR)
        if (ui.error.isNotBlank()) Notice(ui.error, NoticeKind.ERROR)
        val m = st.metrics
        val rates = st.history.throughput()

        // ---------------------------------------------------------- overview
        SvCard(padding = 14.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Stat(stringResource(R.string.tp_latency), m?.balancerMs?.let { "$it ms" } ?: "—", Modifier.weight(1f),
                        if (m != null && m.balancerMs == null) Sv.Red else Sv.Text)
                    Stat(stringResource(R.string.tp_throughput), bitsText(rates.lastOrNull()?.second), Modifier.weight(1f))
                    Stat(stringResource(R.string.tp_paths_ok), ui.card.working?.let { "$it/${ui.card.total}" } ?: "—", Modifier.weight(1f))
                }
                Text(stringResource(R.string.tp_latency_history), color = Sv.Muted, fontSize = 11.sp)
                SparkChart(st.history.samples.map { it.balancerMs?.toFloat() }, Sv.Blue)
                Text(stringResource(R.string.tp_throughput_history), color = Sv.Muted, fontSize = 11.sp)
                SparkChart(rates.map { it.second?.toFloat() }, Sv.Green)
                val pick = m?.balancerPick
                if (pick != null) Text(stringResource(R.string.tp_in_use, pick), color = Sv.TextSoft, fontSize = 12.sp, fontFamily = Mono)
                if (m?.balancerPick == TunnelConfigs.BP_TAG || m?.failover?.startsWith("on") == true) Notice(stringResource(R.string.tp_failover_active), NoticeKind.WARN)
            }
        }

        // ---------------------------------------------------------- paths
        SectionLabel(stringResource(R.string.tp_paths)) { TextAction(stringResource(R.string.tp_check_now), actions.onCheck, enabled = !ui.checking, icon = Icons.Rounded.NetworkCheck) }
        GroupCard {
            Rows(ui.paths, 14.dp) { p ->
                val tag = if (p.transport in TunnelTransport.ROTATING && p.port != null) TunnelConfigs.pathTag(p.transport, p.port) else p.transport.tagPrefix
                val series = st.history.pathSeries(tag).map { it?.toFloat() }
                val traffic = m?.traffic?.get(tag)?.let(::trafficText) ?: p.traffic
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(when (p.state) { PathState.ROUTE_VERIFIED -> Health.ONLINE; null -> Health.CHECKING; else -> Health.OFFLINE })
                        Spacer(Modifier.width(8.dp))
                        Text(transportShort(p.transport) + (p.port?.let { " · $it" } ?: "") + if (p.previous) " · " + stringResource(R.string.tp_previous_port) else "",
                            color = Sv.Text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        if (tag == m?.balancerPick) Badge(stringResource(R.string.tp_badge_in_use), Tone.GOOD)
                        Spacer(Modifier.width(6.dp))
                        Text(p.latencyMs?.let { "$it ms" } ?: "—", color = Sv.TextSoft, fontSize = 13.sp, fontFamily = Mono)
                    }
                    if (series.size >= 2) SparkChart(series, Sv.Blue, height = 28.dp)
                    if (traffic != null) Text(traffic, color = Sv.Muted, fontSize = 12.sp, fontFamily = Mono)
                }
            }
        }
        SectionLabel(stringResource(R.string.tp_ways))
        GroupCard {
            Rows(TunnelTransport.entries.toList(), 14.dp) { t ->
                ListRow(transportShort(t), subtitle = t.detail, trailing = {
                    Switch(spec != null && t in spec.transports, { actions.onTogglePath(t) }, colors = switchColors, enabled = st.busy.isBlank())
                })
            }
        }
        Text(stringResource(R.string.tp_ways_hint), color = Sv.Dim, fontSize = 12.sp)

        // ---------------------------------------------------------- servers
        SectionLabel(stringResource(R.string.tp_servers))
        val samples = st.history.samples
        val net = samples.zipWithNext { a, b ->
            val dt = (b.t - a.t) / 1000.0
            if (a.iranRx != null && b.iranRx != null && a.iranTx != null && b.iranTx != null && dt in 1.0..3600.0 && b.iranRx >= a.iranRx && b.iranTx >= a.iranTx)
                ((b.iranRx - a.iranRx) * 8 / dt).toLong() to ((b.iranTx - a.iranTx) * 8 / dt).toLong() else null
        }.lastOrNull()
        ServerCard(stringResource(R.string.tp_iran_server, ui.card.iranName), m?.iran, net ?: (null to null))
        ServerCard(stringResource(R.string.tp_abroad_server, ui.card.abroadName), m?.abroad, null)

        // ---------------------------------------------------------- watchdog and rotation
        SectionLabel(stringResource(R.string.tp_watch_rotation))
        GroupCard {
            val w = m?.watch ?: ui.watch
            ListRow(stringResource(R.string.ui_tunnel_watchdog), subtitle = when {
                !ui.watchOn -> stringResource(R.string.tp_watch_off)
                w?.ok == true -> stringResource(R.string.ui_tunnel_watch_passing, w.restarts)
                w?.ok == false -> stringResource(R.string.ui_tunnel_watch_failing, w.fails, w.restarts)
                else -> stringResource(R.string.ui_tunnel_watch_waiting)
            }, leading = { IconTile(Icons.Rounded.NetworkCheck, 32.dp) })
            m?.watchEvents?.takeIf { it.isNotEmpty() }?.let { ev ->
                RowDivider(58.dp)
                ListRow(stringResource(R.string.tp_restarts), subtitle = ev.takeLast(5).reversed().joinToString("\n") { timeText(it) }, subtitleMono = true,
                    leading = { IconTile(Icons.Rounded.RestartAlt, 32.dp) })
            }
            RowDivider(58.dp)
            ListRow(rotationLabel(ui.rotationHours), subtitle = listOfNotNull(
                m?.rotatedAt?.let { stringResource(R.string.tp_last_rotation, timeText(it)) }, ui.nextChangeText).joinToString("\n"),
                leading = { IconTile(Icons.Rounded.Shuffle, 32.dp) },
                trailing = if (ui.rotationHours > 0) { { TextAction(stringResource(R.string.tp_rotate_now), actions.onReseed, enabled = st.busy.isBlank()) } } else null)
        }

        // ---------------------------------------------------------- speed test
        SectionLabel(stringResource(R.string.tp_speed_test))
        SvCard(padding = 14.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.tp_speed_hint), color = Sv.Muted, fontSize = 12.sp, lineHeight = 17.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TunnelOps.SPEED_SIZES.forEach { size ->
                        val on = st.speedSize == size
                        Box(Modifier.clip(RoundedCornerShape(8.dp)).background(if (on) Sv.AccentSoft else Sv.Raised)
                            .then(Modifier).padding(0.dp)) {
                            TextAction("${size / 1_000_000} MB", { ctl.change(st.copy(speedSize = size)) }, color = if (on) Sv.Blue else Sv.Muted)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.tp_speed_per_path), color = Sv.TextSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Switch(st.speedPerPath, { ctl.change(st.copy(speedPerPath = it)) }, colors = switchColors)
                }
                PrimaryButton(if (st.speedRunning) stringResource(R.string.tp_speed_running) else stringResource(R.string.tp_speed_run),
                    ctl::speedTest, Modifier.fillMaxWidth(), Icons.Rounded.Speed, enabled = !st.speedRunning)
                st.speed?.forEach { r ->
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Sv.Inset).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(if (r.target == "balancer") stringResource(R.string.tp_speed_balancer) else r.target, color = Sv.Text, fontSize = 13.sp, fontFamily = Mono)
                        if (r.error != null) Text(stringResource(R.string.tp_speed_failed, r.error ?: ""), color = Sv.Red, fontSize = 12.sp)
                        else {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Stat(stringResource(R.string.tp_down), bitsText(r.downBps), Modifier.weight(1f))
                                Stat(stringResource(R.string.tp_up), bitsText(r.upBps), Modifier.weight(1f))
                            }
                            Text(stringResource(R.string.tp_speed_latency, r.idleMs?.toString() ?: "—", r.loadedMs?.toString() ?: "—"), color = Sv.Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // ---------------------------------------------------------- web panel
        SectionLabel(stringResource(R.string.tp_web_panel))
        GroupCard {
            val on = spec?.webPanel == true
            ListRow(stringResource(R.string.tp_web_panel), subtitle = when {
                !on -> stringResource(R.string.tp_web_off)
                m != null && !m.webActive -> stringResource(R.string.tp_web_not_running)
                spec?.webPublic == true -> stringResource(R.string.tp_web_public_on, spec.webPort)
                else -> stringResource(R.string.tp_web_local_on)
            }, leading = { IconTile(Icons.Rounded.Web, 32.dp) }, trailing = {
                Switch(on, { ctl.setWeb(it, spec?.webPublic == true, false) }, colors = switchColors, enabled = st.busy.isBlank())
            })
            if (on && spec != null) {
                RowDivider(58.dp)
                ListRow(stringResource(R.string.tp_web_open), subtitle = if (spec.webPublic) TunnelWeb.url(spec, ctl.iran()?.host.orEmpty())
                    else st.webLocalPort?.let { stringResource(R.string.tp_web_forwarded, it) } ?: stringResource(R.string.tp_web_open_sub),
                    leading = { IconTile(Icons.Rounded.OpenInBrowser, 32.dp) }, onClick = ctl::openWeb, enabled = st.busy.isBlank())
                RowDivider(58.dp)
                ListRow(stringResource(R.string.tp_web_token), subtitle = st.webToken ?: "••••••••••••••••", subtitleMono = true,
                    leading = { IconTile(Icons.Rounded.Tune, 32.dp) }, trailing = {
                        Row {
                            TextAction(if (st.webToken == null) stringResource(R.string.tp_show) else stringResource(R.string.ui_hide), { ctl.revealToken(st.webToken == null) })
                            IconButton(onClick = { actions.onCopy(spec.webToken) }) { Icon(Icons.Rounded.ContentCopy, stringResource(R.string.tp_copy), tint = Sv.Muted) }
                        }
                    })
                RowDivider(58.dp)
                val iranHost = ctl.iran()?.host.orEmpty()
                val sshUser = ctl.iran()?.username ?: "root"
                val sshPort = ctl.iran()?.sshPort ?: 22
                if (!spec.webPublic) {
                    val cmd = TunnelWeb.sshCommand(spec, iranHost, sshPort, sshUser)
                    ListRow(stringResource(R.string.tp_web_from_computer), subtitle = cmd, subtitleMono = true,
                        leading = { IconTile(Icons.AutoMirrored.Rounded.Subject, 32.dp) },
                        trailing = { IconButton(onClick = { actions.onCopy(cmd) }) { Icon(Icons.Rounded.ContentCopy, stringResource(R.string.tp_copy), tint = Sv.Muted) } })
                } else {
                    ListRow(stringResource(R.string.tp_web_cert), subtitle = spec.webCertSha256.ifBlank { "—" }, subtitleMono = true,
                        leading = { IconTile(Icons.Rounded.Tune, 32.dp) })
                    val qr = remember(spec.webToken, spec.webPort) {
                        runCatching { com.example.ui.share.qrBitmap(TunnelWeb.url(spec, iranHost) + "#t=" + spec.webToken) }.getOrNull()
                    }
                    if (qr != null) Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                        Image(qr, stringResource(R.string.tp_web_qr), Modifier.size(180.dp).clip(RoundedCornerShape(10.dp)).background(Color.White).padding(8.dp))
                    }
                }
                RowDivider(58.dp)
                ListRow(stringResource(R.string.tp_web_public), subtitle = stringResource(R.string.tp_web_public_sub), trailing = {
                    Switch(spec.webPublic, { if (it) webConfirmPublic = true else ctl.setWeb(true, false, false) }, colors = switchColors, enabled = st.busy.isBlank())
                })
                RowDivider(58.dp)
                ListRow(stringResource(R.string.tp_web_new_token), subtitle = stringResource(R.string.tp_web_new_token_sub),
                    leading = { IconTile(Icons.Rounded.Refresh, 32.dp) }, onClick = { ctl.setWeb(true, spec.webPublic, true) }, enabled = st.busy.isBlank())
            }
        }

        // ---------------------------------------------------------- logs
        SectionLabel(stringResource(R.string.ui_logs))
        SvCard(padding = 12.dp) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    TunnelOps.LogSource.entries.forEach { src ->
                        val on = st.logSource == src
                        TextAction(logLabel(src), { ctl.change(st.copy(logSource = src)) }, color = if (on) Sv.Blue else Sv.Muted)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.tp_logs_abroad), color = Sv.TextSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Switch(st.logAbroad, { ctl.change(st.copy(logAbroad = it)) }, colors = switchColors)
                }
                GhostButton(if (st.logsLoading) stringResource(R.string.tp_loading) else stringResource(R.string.tp_logs_load), ctl::loadLogs,
                    Modifier.fillMaxWidth(), Icons.AutoMirrored.Rounded.Subject, enabled = !st.logsLoading)
            }
        }
        st.logs?.let { LogCard(it, initiallyOpen = true, title = logLabel(st.logSource)) }

        // ---------------------------------------------------------- backups
        SectionLabel(stringResource(R.string.tp_backups))
        GroupCard {
            ListRow(stringResource(R.string.tp_backup_create), subtitle = stringResource(R.string.tp_backup_create_sub),
                leading = { IconTile(Icons.Rounded.Backup, 32.dp) }, onClick = { creating = true }, enabled = st.busy.isBlank())
            RowDivider(58.dp)
            ListRow(stringResource(R.string.tp_backup_import), subtitle = stringResource(R.string.tp_backup_import_sub),
                leading = { IconTile(Icons.Rounded.Download, 32.dp) }, onClick = { importer.launch(arrayOf("*/*")) })
            st.phoneBackups.forEach { b ->
                RowDivider(58.dp)
                ListRow(b.label, subtitle = "${b.pair}\n${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(b.createdAt))} · " +
                    if (b.mode == TunnelBackup.Mode.PASSPHRASE) stringResource(R.string.tp_backup_mode_pass) else stringResource(R.string.tp_backup_mode_phone),
                    leading = { IconTile(Icons.Rounded.Restore, 32.dp) }, trailing = {
                        Row {
                            IconButton(onClick = { restoring = b }) { Icon(Icons.Rounded.Restore, stringResource(R.string.tp_restore), tint = Sv.Blue) }
                            IconButton(onClick = { exportId = b.id; exporter.launch("maximus-tunnel-${b.createdAt}${TunnelBackup.EXTENSION}") }) {
                                Icon(Icons.Rounded.Upload, stringResource(R.string.tp_export), tint = Sv.Muted)
                            }
                            IconButton(onClick = { deleting = b }) { Icon(Icons.Rounded.Delete, stringResource(R.string.tp_delete), tint = Sv.Red) }
                        }
                    })
            }
        }
        listOfNotNull(ctl.iran(), ctl.abroad()).forEach { server ->
            val list = st.serverBackups[server.id]
            GroupCard {
                ListRow(stringResource(R.string.tp_server_backups, server.displayName), subtitle = when {
                    server.id in st.backupsLoading -> stringResource(R.string.tp_loading)
                    list == null -> stringResource(R.string.tp_server_backups_sub)
                    list.isEmpty() -> stringResource(R.string.tp_server_backups_none)
                    else -> stringResource(R.string.tp_server_backups_count, list.size)
                }, leading = { IconTile(Icons.Rounded.Backup, 32.dp) }, trailing = {
                    Row {
                        TextAction(stringResource(R.string.tp_list), { ctl.loadServerBackups(server.id) })
                        TextAction(stringResource(R.string.tp_backup_now), { ctl.createServerBackup(server.id) }, enabled = st.busy.isBlank())
                    }
                })
                list?.forEach { b ->
                    RowDivider(58.dp)
                    ListRow(b.name, subtitle = "${bytesText(b.sizeBytes)} · ${timeText(b.time)}", subtitleMono = true, trailing = {
                        Row {
                            IconButton(onClick = { actions.onRestoreServerBackup(server.id, b.name) }) { Icon(Icons.Rounded.Restore, stringResource(R.string.tp_restore), tint = Sv.Blue) }
                            IconButton(onClick = { actions.onDeleteServerBackup(server.id, b.name) }) { Icon(Icons.Rounded.Delete, stringResource(R.string.tp_delete), tint = Sv.Red) }
                        }
                    })
                }
            }
        }

        // ---------------------------------------------------------- alerts
        SectionLabel(stringResource(R.string.ta_section))
        GroupCard {
            ListRow(stringResource(R.string.ta_switch), subtitle = stringResource(R.string.ta_switch_sub, TunnelAlertLogic.THRESHOLD),
                leading = { IconTile(Icons.Rounded.NotificationsActive, 32.dp) }, trailing = {
                    Switch(alertsOn, { alertsOn = it; TunnelAlerts.setEnabled(context, it) }, colors = switchColors)
                })
        }

        // ---------------------------------------------------------- actions
        SectionLabel(stringResource(R.string.tp_manage))
        GroupCard {
            ListRow(stringResource(R.string.tr_replace_iran), subtitle = stringResource(R.string.tr_replace_sub),
                leading = { IconTile(Icons.Rounded.SwapHoriz, 32.dp) }, onClick = { replacing = com.example.panels.servers.ServerLocation.IRAN }, enabled = st.busy.isBlank())
            RowDivider(58.dp)
            ListRow(stringResource(R.string.tr_replace_abroad), subtitle = stringResource(R.string.tr_replace_sub),
                leading = { IconTile(Icons.Rounded.SwapHoriz, 32.dp) }, onClick = { replacing = com.example.panels.servers.ServerLocation.ABROAD }, enabled = st.busy.isBlank())
            RowDivider(58.dp)
            ListRow(stringResource(R.string.ui_restart), subtitle = stringResource(R.string.ui_both_servers),
                leading = { IconTile(Icons.Rounded.RestartAlt, 32.dp) }, onClick = actions.onRestart, enabled = st.busy.isBlank())
            RowDivider(58.dp)
            ListRow(stringResource(R.string.tp_update), subtitle = stringResource(R.string.ui_ways_across_rotation_camouflage_new),
                leading = { IconTile(Icons.Rounded.Tune, 32.dp) }, onClick = actions.onUpdate)
            ctl.backPackRoles().forEach { role ->
                RowDivider(58.dp)
                ListRow(stringResource(if (role == BackPackRole.MAIN) R.string.tp_backpack_main else R.string.tp_backpack_backup), subtitle = stringResource(R.string.tp_backpack_sub),
                    leading = { IconTile(Icons.Rounded.SyncAlt, 32.dp) }, onClick = { actions.onBackPack(role) })
            }
            RowDivider(58.dp)
            ListRow(stringResource(R.string.ui_remove_tunnel), subtitle = stringResource(R.string.ui_stops_it_on_both_servers), titleColor = Sv.Red,
                leading = { IconTile(Icons.Rounded.Delete, 32.dp) }, onClick = actions.onRemove, enabled = st.busy.isBlank())
        }
    }

    if (creating) CreateBackupDialog(onDismiss = { creating = false }) { label, pass -> creating = false; ctl.createPhoneBackup(label, pass) }
    restoring?.let { b ->
        RestoreBackupDialog(b, onDismiss = { restoring = null }) { pass -> restoring = null; ctl.restorePhoneBackup(b.id, pass) }
    }
    deleting?.let { b ->
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = Sv.Card,
            title = { Text(stringResource(R.string.tp_delete_backup_q), color = Sv.Text) },
            text = { Text(b.label + " · " + b.pair, color = Sv.Muted) },
            confirmButton = { TextButton(onClick = { ctl.deletePhoneBackup(b.id); deleting = null }) { Text(stringResource(R.string.tp_delete), color = Sv.Red) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.tp_cancel), color = Sv.Muted) } })
    }
    replacing?.let { side ->
        ReplaceServerDialog(side, ctl.replaceCandidates(side), onDismiss = { replacing = null }) { id, removeOld ->
            replacing = null; actions.onReplace(side, id, removeOld)
        }
    }
    if (webConfirmPublic) AlertDialog(onDismissRequest = { webConfirmPublic = false }, containerColor = Sv.Card,
        title = { Text(stringResource(R.string.tp_web_public_q), color = Sv.Text) },
        text = { Text(stringResource(R.string.tp_web_public_text), color = Sv.Muted) },
        confirmButton = { TextButton(onClick = { webConfirmPublic = false; ctl.setWeb(true, true, false) }) { Text(stringResource(R.string.tp_web_public_go), color = Sv.Amber) } },
        dismissButton = { TextButton(onClick = { webConfirmPublic = false }) { Text(stringResource(R.string.tp_cancel), color = Sv.Muted) } })
}

@Composable
private fun logLabel(src: TunnelOps.LogSource): String = stringResource(when (src) {
    TunnelOps.LogSource.TUNNEL -> R.string.tp_log_tunnel
    TunnelOps.LogSource.WATCHDOG -> R.string.ui_tunnel_watchdog
    TunnelOps.LogSource.ROTATION -> R.string.tp_log_rotation
    TunnelOps.LogSource.WEB -> R.string.tp_web_panel
    TunnelOps.LogSource.BACKPACK -> R.string.tp_log_backpack
})

@Composable
private fun CreateBackupDialog(onDismiss: () -> Unit, onCreate: (String, CharArray?) -> Unit) {
    var label by remember { mutableStateOf("") }
    var usePass by remember { mutableStateOf(true) }
    var pass by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    val ok = !usePass || (pass.length >= TunnelBackup.MIN_PASSPHRASE && pass == again)
    AlertDialog(onDismissRequest = onDismiss, containerColor = Sv.Card,
        title = { Text(stringResource(R.string.tp_backup_create), color = Sv.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SvField(label, { label = it.take(80) }, stringResource(R.string.tp_backup_label))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.tp_backup_use_pass), color = Sv.TextSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Switch(usePass, { usePass = it }, colors = switchColors)
                }
                if (usePass) {
                    SvField(pass, { pass = it }, stringResource(R.string.tp_passphrase), secret = true)
                    SvField(again, { again = it }, stringResource(R.string.tp_passphrase_again), secret = true,
                        supporting = stringResource(R.string.tp_passphrase_hint, TunnelBackup.MIN_PASSPHRASE))
                } else Text(stringResource(R.string.tp_backup_phone_only), color = Sv.Muted, fontSize = 12.sp, lineHeight = 17.sp)
            }
        },
        confirmButton = { TextButton(onClick = { onCreate(label, if (usePass) pass.toCharArray() else null) }, enabled = ok) { Text(stringResource(R.string.tp_save), color = if (ok) Sv.Blue else Sv.Dim) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.tp_cancel), color = Sv.Muted) } })
}

@Composable
private fun RestoreBackupDialog(b: TunnelBackup.Header, onDismiss: () -> Unit, onRestore: (CharArray?) -> Unit) {
    var pass by remember { mutableStateOf("") }
    val needsPass = b.mode == TunnelBackup.Mode.PASSPHRASE
    AlertDialog(onDismissRequest = onDismiss, containerColor = Sv.Card,
        title = { Text(stringResource(R.string.tp_restore_q), color = Sv.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.tp_restore_text, b.pair), color = Sv.Muted, fontSize = 13.sp, lineHeight = 18.sp)
                if (needsPass) SvField(pass, { pass = it }, stringResource(R.string.tp_passphrase), secret = true)
            }
        },
        confirmButton = { TextButton(onClick = { onRestore(if (needsPass) pass.toCharArray() else null) }, enabled = !needsPass || pass.isNotEmpty()) {
            Text(stringResource(R.string.tp_restore), color = Sv.Blue) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.tp_cancel), color = Sv.Muted) } })
}

@Composable
private fun ReplaceServerDialog(side: com.example.panels.servers.ServerLocation, candidates: List<com.example.panels.servers.ManagedServer>,
                                onDismiss: () -> Unit, onReplace: (String, Boolean) -> Unit) {
    var picked by remember { mutableStateOf(candidates.singleOrNull()?.id) }
    var removeOld by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = Sv.Card,
        title = { Text(stringResource(if (side == com.example.panels.servers.ServerLocation.IRAN) R.string.tr_replace_iran else R.string.tr_replace_abroad), color = Sv.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.tr_replace_text), color = Sv.Muted, fontSize = 13.sp, lineHeight = 18.sp)
                if (candidates.isEmpty()) Text(stringResource(R.string.tr_replace_none), color = Sv.Amber, fontSize = 13.sp, lineHeight = 18.sp)
                candidates.forEach { s ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (picked == s.id) Sv.AccentSoft else Sv.Raised)
                        .padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(s.displayName, color = Sv.Text, fontSize = 14.sp)
                            Text(s.host, color = Sv.Muted, fontSize = 12.sp, fontFamily = Mono)
                        }
                        TextAction(if (picked == s.id) "✓" else stringResource(R.string.tr_pick), { picked = s.id })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.tr_remove_old), color = Sv.TextSoft, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Switch(removeOld, { removeOld = it }, colors = switchColors)
                }
            }
        },
        confirmButton = { TextButton(onClick = { picked?.let { onReplace(it, removeOld) } }, enabled = picked != null) {
            Text(stringResource(R.string.tr_replace_go), color = if (picked != null) Sv.Amber else Sv.Dim) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.tp_cancel), color = Sv.Muted) } })
}
