package com.example.ui.tunnels

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.vpn.tunnels.CarrierType
import com.example.vpn.tunnels.TunnelHealth
import com.example.vpn.tunnels.TunnelItem
import com.example.ui.theme.AppTheme

/** What a confirmation dialog will run once the owner agrees (relay actions that change the server). */
private data class Pending(val title: String, val body: String, val action: () -> Unit)

/**
 * The Tunnels tab (build 229): overall health, the live path (device → relay → carrier → exit), every tunnel on the
 * phone and, for the owner, the relay autopilot's paths, with start / stop / restart, pin, park, tests, logs and
 * copy / share. Server actions ask first and run over the owner's pinned SSH session.
 */
@Composable
fun TunnelsScreen(viewModel: TunnelsViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var pending by remember { mutableStateOf<Pending?>(null) }
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }

    DisposableEffect(viewModel) {
        viewModel.startAutoRefresh()
        onDispose { viewModel.stopAutoRefresh() }
    }
    LaunchedEffect(state.message) {
        state.message?.let { snackbar.showSnackbar(it); viewModel.dismissMessage() }
    }

    fun copy(text: String) {
        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
        cm?.setPrimaryClip(android.content.ClipData.newPlainText("MAXIMUS", text))
    }
    fun share(text: String) {
        runCatching {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
        }
    }

    val confirmPark = stringResource(R.string.tunnels_confirm_park)
    val confirmUnit = stringResource(R.string.tunnels_confirm_unit)
    val confirmTitle = stringResource(R.string.tunnels_confirm_title)

    Scaffold(
        containerColor = AppTheme.colors.background,
        snackbarHost = { SnackbarHost(snackbar) }
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(pad).testTag("tunnels_screen"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.tunnels_title), color = AppTheme.colors.textPrimary, fontSize = 24.sp,
                            fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.tunnels_subtitle), color = AppTheme.colors.textSecondary, fontSize = 13.sp)
                    }
                    IconButton(onClick = { viewModel.testAll() }, enabled = !state.testing, modifier = Modifier.testTag("tunnels_test_all")) {
                        Icon(Icons.Default.Speed, stringResource(R.string.tunnels_test_all), tint = AppTheme.colors.primary)
                    }
                }
            }
            item { HealthCard(state.health, state.testing, state.relay.autopilot?.tierName, state.relay.autopilot?.switchesLastHour) }
            item { PathDiagramCard(state.path) }

            item { SectionTitle(stringResource(R.string.tunnels_section_phone), state.phone.size) }
            if (state.phone.isEmpty()) item { EmptyCard(stringResource(R.string.tunnels_empty_phone)) }
            items(state.phone, key = { it.id }) { item ->
                TunnelCard(
                    item = item, samples = item.profileId?.let { viewModel.phoneSamples(it) }.orEmpty(),
                    expanded = expanded == item.id, onToggle = { expanded = if (expanded == item.id) null else item.id },
                    busy = false,
                    actions = buildList {
                        if (item.current) {
                            add(Act(Icons.Default.Stop, R.string.tunnels_stop) { viewModel.stop() })
                            add(Act(Icons.Default.RestartAlt, R.string.tunnels_restart) { viewModel.restart() })
                        } else add(Act(Icons.Default.PlayArrow, R.string.tunnels_start) { viewModel.start(item.id) })
                        add(Act(if (item.pinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                            if (item.pinned) R.string.tunnels_unpin else R.string.tunnels_pin) { viewModel.togglePin(item.id) })
                        add(Act(Icons.Default.PauseCircle, if (item.parked) R.string.tunnels_unpark else R.string.tunnels_park) {
                            viewModel.togglePark(item.id) })
                        if (!item.current) add(Act(Icons.Default.Speed, R.string.tunnels_test) { viewModel.testOne(item.id) })
                        add(Act(Icons.Default.ContentCopy, R.string.tunnels_copy) { viewModel.configText(item.id)?.let(::copy) })
                        add(Act(Icons.Default.Share, R.string.tunnels_share) { viewModel.configText(item.id)?.let(::share) })
                    }
                )
            }

            item { SectionTitle(stringResource(R.string.tunnels_section_relay), state.relayItems.size) }
            if (!state.relay.ownerConfigured) {
                item { EmptyCard(stringResource(R.string.tunnels_relay_owner_only)) }
            } else {
                item {
                    RelayHeader(state.relay, onSelect = viewModel::selectRelay,
                        onRefresh = { viewModel.refreshRelayNow() },
                        onBulkAll = { viewModel.relayBulk(null) }, onLogs = { viewModel.relayLogs(null) })
                }
                items(state.relayItems, key = { it.id }) { item ->
                    TunnelCard(
                        item = item, samples = viewModel.relaySamples(item.name),
                        expanded = expanded == item.id, onToggle = { expanded = if (expanded == item.id) null else item.id },
                        busy = state.busy.any { it.endsWith(":${item.name}") },
                        actions = buildList {
                            add(Act(if (item.pinned) Icons.Default.PushPin else Icons.Outlined.PushPin,
                                if (item.pinned) R.string.tunnels_unpin else R.string.tunnels_pin) { viewModel.relayPin(item.id) })
                            add(Act(Icons.Default.PauseCircle, if (item.parked) R.string.tunnels_unpark else R.string.tunnels_park) {
                                if (item.parked) viewModel.relayPark(item.id)
                                else pending = Pending(confirmTitle, confirmPark.format(item.name)) { viewModel.relayPark(item.id) }
                            })
                            add(Act(Icons.Default.Speed, R.string.tunnels_bulk_test) { viewModel.relayBulk(item.id) })
                            if (item.unit != null) {
                                add(Act(Icons.Default.RestartAlt, R.string.tunnels_restart) {
                                    pending = Pending(confirmTitle, confirmUnit.format("restart", item.unit)) { viewModel.relayUnit(item.id, "restart") }
                                })
                                add(Act(if (item.status == TunnelItem.Status.CRASH || item.status == TunnelItem.Status.DOWN) Icons.Default.PlayArrow
                                    else Icons.Default.Stop, if (item.status == TunnelItem.Status.CRASH || item.status == TunnelItem.Status.DOWN)
                                    R.string.tunnels_start else R.string.tunnels_stop) {
                                    val verb = if (item.status == TunnelItem.Status.CRASH || item.status == TunnelItem.Status.DOWN) "start" else "stop"
                                    pending = Pending(confirmTitle, confirmUnit.format(verb, item.unit)) { viewModel.relayUnit(item.id, verb) }
                                })
                            }
                            add(Act(Icons.Default.Description, R.string.tunnels_logs) { viewModel.relayLogs(item.id) })
                            add(Act(Icons.Default.ContentCopy, R.string.tunnels_copy) { copy(relaySummary(item)) })
                        }
                    )
                }
            }

            item { ChannelCard(state.channel, onSave = viewModel::saveChannel, onRefresh = viewModel::refreshChannel) }
            item { XDriveCard(state.xdriveDirect, onToggle = viewModel::setXdriveDirect, onImport = viewModel::importXDrive) }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    pending?.let { p ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(p.title, color = AppTheme.colors.textPrimary) },
            text = { Text(p.body, color = AppTheme.colors.textSecondary) },
            confirmButton = { TextButton(onClick = { p.action(); pending = null }, modifier = Modifier.testTag("tunnels_confirm")) {
                Text(stringResource(R.string.tunnels_confirm)) } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(R.string.tunnels_cancel)) } },
            containerColor = AppTheme.colors.surfaceCard
        )
    }
    state.logs?.let { logs ->
        AlertDialog(
            onDismissRequest = viewModel::closeLogs,
            title = { Text(logs.title, color = AppTheme.colors.textPrimary, fontFamily = FontFamily.Monospace, fontSize = 15.sp) },
            text = {
                Column(Modifier.heightIn(max = 420.dp)) {
                    if (logs.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    SelectionContainer {
                        Column(Modifier.verticalScroll(rememberScrollState()).background(AppTheme.colors.consoleBackground, RoundedCornerShape(10.dp))
                            .padding(10.dp)) {
                            (logs.lines.ifEmpty { listOf(stringResource(R.string.tunnels_no_log)) }).takeLast(200).forEach { line ->
                                Text(line, color = AppTheme.colors.consoleText, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, lineHeight = 14.sp)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { copy(logs.lines.joinToString("\n")) }) { Text(stringResource(R.string.tunnels_copy)) }
                    TextButton(onClick = viewModel::closeLogs) { Text(stringResource(R.string.tunnels_close)) }
                }
            },
            containerColor = AppTheme.colors.surfaceCard
        )
    }
}

private fun relaySummary(i: TunnelItem): String = buildString {
    append(i.name).append(" · ").append(i.carrier.label).append(" · ").append(i.status.code)
    i.latencyMs?.let { append(" · ttfb ").append(it).append(" ms") }
    i.throughputBps?.let { append(" · ").append(formatRate(it)) }
    i.unit?.let { append(" · unit ").append(it) }
    i.lastError?.let { append("\n").append(it) }
}

private data class Act(val icon: ImageVector, val label: Int, val action: () -> Unit)

@Composable
private fun SectionTitle(title: String, count: Int) {
    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title.uppercase(), color = AppTheme.colors.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.background(AppTheme.colors.surfacePill, RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp)) {
            Text("$count", color = AppTheme.colors.textSecondary, fontSize = 11.sp)
        }
    }
}

@Composable
private fun EmptyCard(text: String) {
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceCard), shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(18.dp))) {
        Text(text, color = AppTheme.colors.textSecondary, fontSize = 13.sp, modifier = Modifier.padding(16.dp))
    }
}

@Composable
private fun levelColor(level: TunnelHealth.Level): Color = when (level) {
    TunnelHealth.Level.HEALTHY -> AppTheme.colors.statusConnected
    TunnelHealth.Level.DEGRADED -> AppTheme.colors.statusWarning
    TunnelHealth.Level.DOWN -> AppTheme.colors.statusError
    TunnelHealth.Level.NONE -> AppTheme.colors.textMuted
}

@Composable
private fun statusColor(s: TunnelItem.Status): Color = when (s) {
    TunnelItem.Status.RUNNING -> AppTheme.colors.statusConnected
    TunnelItem.Status.STANDBY, TunnelItem.Status.IDLE -> AppTheme.colors.primary
    TunnelItem.Status.TESTING -> AppTheme.colors.metricDownload
    TunnelItem.Status.DEGRADED, TunnelItem.Status.QUARANTINED, TunnelItem.Status.PARKED -> AppTheme.colors.statusWarning
    TunnelItem.Status.CRASH, TunnelItem.Status.DOWN -> AppTheme.colors.statusError
}

@Composable
private fun statusLabel(s: TunnelItem.Status): String = stringResource(when (s) {
    TunnelItem.Status.RUNNING -> R.string.tunnels_status_running
    TunnelItem.Status.STANDBY -> R.string.tunnels_status_standby
    TunnelItem.Status.DEGRADED -> R.string.tunnels_status_degraded
    TunnelItem.Status.TESTING -> R.string.tunnels_status_testing
    TunnelItem.Status.QUARANTINED -> R.string.tunnels_status_quarantined
    TunnelItem.Status.PARKED -> R.string.tunnels_status_parked
    TunnelItem.Status.CRASH -> R.string.tunnels_status_crash
    TunnelItem.Status.DOWN -> R.string.tunnels_status_down
    TunnelItem.Status.IDLE -> R.string.tunnels_status_idle
})

@Composable
private fun HealthCard(h: TunnelHealth, testing: Boolean, tier: String?, switches: Int?) {
    val color = levelColor(h.level)
    Card(
        colors = CardDefaults.cardColors(containerColor = Color.Transparent), shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth().testTag("tunnels_health")
    ) {
        Box(Modifier.background(Brush.linearGradient(listOf(AppTheme.colors.primaryContainer.copy(alpha = 0.55f), AppTheme.colors.surfaceCard)),
            RoundedCornerShape(22.dp)).border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(22.dp)).padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
                    val track = AppTheme.colors.borderMedium
                    Canvas(Modifier.fillMaxSize()) {
                        val stroke = Stroke(width = 9.dp.toPx(), cap = StrokeCap.Round)
                        drawArc(track, 135f, 270f, false, style = stroke)
                        drawArc(color, 135f, 270f * (h.score / 100f), false, style = stroke)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("${h.score}", color = AppTheme.colors.textPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Text("/100", color = AppTheme.colors.textMuted, fontSize = 10.sp)
                    }
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(when (h.level) {
                        TunnelHealth.Level.HEALTHY -> R.string.tunnels_health_healthy
                        TunnelHealth.Level.DEGRADED -> R.string.tunnels_health_degraded
                        TunnelHealth.Level.DOWN -> R.string.tunnels_health_down
                        TunnelHealth.Level.NONE -> R.string.tunnels_health_none
                    }), color = color, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Pill(stringResource(R.string.tunnels_count_running, h.running), AppTheme.colors.statusConnected)
                        Pill(stringResource(R.string.tunnels_count_standby, h.standby), AppTheme.colors.primary)
                        if (h.impaired > 0) Pill(stringResource(R.string.tunnels_count_impaired, h.impaired), AppTheme.colors.statusWarning)
                    }
                    if (tier != null || switches != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.tunnels_relay_tier, tier ?: "-", switches ?: 0), color = AppTheme.colors.textSecondary, fontSize = 12.sp)
                    }
                }
            }
        }
        if (testing) LinearProgressIndicator(Modifier.fillMaxWidth(), color = AppTheme.colors.primary)
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    Box(Modifier.background(color.copy(alpha = 0.14f), RoundedCornerShape(50)).border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(50))
        .padding(horizontal = 8.dp, vertical = 3.dp)) {
        Text(text, color = color, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun PathDiagramCard(p: PathDiagram) {
    val transition = rememberInfiniteTransition(label = "path")
    val phase by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart), label = "flow")
    val pulse by transition.animateFloat(0.55f, 1f, infiniteRepeatable(tween(1100), RepeatMode.Reverse), label = "pulse")
    val live = p.live
    val active = if (live) AppTheme.colors.statusConnected else AppTheme.colors.textMuted
    val nodeFill = AppTheme.colors.surfaceElevated
    val primary = AppTheme.colors.primary
    val labels = listOf(
        stringResource(R.string.tunnels_node_device),
        if (p.viaRelay) (p.relayName ?: stringResource(R.string.tunnels_node_relay)) else stringResource(R.string.tunnels_node_direct),
        p.carrier?.label ?: "—",
        stringResource(R.string.tunnels_node_exit)
    )
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceCard), shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(20.dp)).testTag("tunnels_path")) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.tunnels_live_path), color = AppTheme.colors.textPrimary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Box(Modifier.size(8.dp).background(active.copy(alpha = if (live) pulse else 0.6f), CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(if (live) R.string.tunnels_path_live else R.string.tunnels_path_idle), color = active, fontSize = 12.sp)
            }
            Spacer(Modifier.height(14.dp))
            Canvas(Modifier.fillMaxWidth().height(44.dp)) {
                val n = 4
                val r = 13.dp.toPx()
                val y = size.height / 2
                val xs = (0 until n).map { r + it * (size.width - 2 * r) / (n - 1) }
                for (i in 0 until n - 1) {
                    val from = Offset(xs[i] + r, y)
                    val to = Offset(xs[i + 1] - r, y)
                    val path = Path().apply { moveTo(from.x, from.y); lineTo(to.x, to.y) }
                    drawPath(path, if (live) active.copy(alpha = 0.85f) else active.copy(alpha = 0.4f),
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round,
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 9f), phase = if (live) -phase * 42f else 0f)))
                    if (live) {
                        val t = (phase + i * 0.33f) % 1f
                        drawCircle(active, radius = 3.5.dp.toPx(), center = Offset(from.x + (to.x - from.x) * t, y))
                    }
                }
                xs.forEachIndexed { i, x ->
                    drawCircle(nodeFill, r, Offset(x, y))
                    drawCircle(if (i == 2) primary else active, r, Offset(x, y), style = Stroke(2.5.dp.toPx()))
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(Modifier.fillMaxWidth()) {
                labels.forEachIndexed { i, label ->
                    Text(label, color = if (i == 2) primary else AppTheme.colors.textSecondary, fontSize = 11.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        textAlign = when (i) { 0 -> androidx.compose.ui.text.style.TextAlign.Start; 3 -> androidx.compose.ui.text.style.TextAlign.End
                            else -> androidx.compose.ui.text.style.TextAlign.Center })
                }
            }
            p.carrierTag?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = AppTheme.colors.textMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }
}

@Composable
private fun TunnelCard(item: TunnelItem, samples: List<Long>, expanded: Boolean, onToggle: () -> Unit, busy: Boolean, actions: List<Act>) {
    val sc = statusColor(item.status)
    val border = if (item.current) sc.copy(alpha = 0.6f) else AppTheme.colors.borderSubtle
    Card(colors = CardDefaults.cardColors(containerColor = if (item.current) AppTheme.colors.surfaceCardHighlight else AppTheme.colors.surfaceCard),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, border, RoundedCornerShape(18.dp)).animateContentSize().testTag("tunnel_card_${item.id}")) {
        Column(Modifier.clickable(onClick = onToggle).padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(10.dp).background(sc, CircleShape))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(item.name, color = AppTheme.colors.textPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        if (item.pinned) {
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.Default.PushPin, null, tint = AppTheme.colors.primary, modifier = Modifier.size(14.dp))
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Pill(statusLabel(item.status), sc)
                        Pill(item.carrier.label, if (item.carrier.domestic) AppTheme.colors.primary else AppTheme.colors.metricDownload)
                    }
                }
                Sparkline(samples, sc, Modifier.width(72.dp).height(30.dp))
                Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = AppTheme.colors.textSecondary)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Metric(stringResource(R.string.tunnels_latency), item.latencyMs?.let { "$it ms" } ?: "—")
                Metric(stringResource(R.string.tunnels_throughput), item.throughputBps?.let(::formatRate) ?: "—")
                Metric(stringResource(R.string.tunnels_uptime), item.uptimeS?.let(::formatDuration) ?: "—")
                item.quarantineLeftS?.let { Metric(stringResource(R.string.tunnels_quarantine), formatDuration(it), AppTheme.colors.statusWarning) }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp), color = AppTheme.colors.primary)
            AnimatedVisibility(visible = expanded) {
                Column {
                    item.lastError?.let {
                        Spacer(Modifier.height(10.dp))
                        Text(stringResource(R.string.tunnels_last_error), color = AppTheme.colors.textSecondary, fontSize = 11.sp)
                        Text(it, color = AppTheme.colors.statusError, fontSize = 12.sp, fontFamily = FontFamily.Monospace, maxLines = 4,
                            overflow = TextOverflow.Ellipsis)
                    }
                    item.reliability?.let {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.tunnels_reliability, (it * 100).toInt()), color = AppTheme.colors.textSecondary, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        actions.forEach { a ->
                            val label = stringResource(a.label)
                            FilterChip(selected = false, onClick = a.action, label = { Text(label, fontSize = 12.sp) },
                                leadingIcon = { Icon(a.icon, null, modifier = Modifier.size(16.dp)) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Metric(label: String, value: String, color: Color = AppTheme.colors.textPrimary) {
    Column {
        Text(label, color = AppTheme.colors.textMuted, fontSize = 10.sp)
        Text(value, color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun Sparkline(samples: List<Long>, color: Color, modifier: Modifier) {
    Canvas(modifier) {
        if (samples.size < 2) {
            drawLine(color.copy(alpha = 0.25f), Offset(0f, size.height - 2), Offset(size.width, size.height - 2), strokeWidth = 2f)
            return@Canvas
        }
        val max = (samples.maxOrNull() ?: 1L).coerceAtLeast(1L).toFloat()
        val step = size.width / (samples.size - 1)
        val line = Path()
        val fill = Path()
        samples.forEachIndexed { i, v ->
            val x = i * step
            val y = size.height - (v / max) * (size.height - 4) - 2
            if (i == 0) { line.moveTo(x, y); fill.moveTo(x, size.height); fill.lineTo(x, y) } else { line.lineTo(x, y); fill.lineTo(x, y) }
        }
        fill.lineTo(size.width, size.height); fill.close()
        drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.35f), Color.Transparent)))
        drawPath(line, color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
private fun RelayHeader(relay: RelayUi, onSelect: (String) -> Unit, onRefresh: () -> Unit, onBulkAll: () -> Unit, onLogs: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceCard), shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(18.dp)).testTag("tunnels_relay")) {
        Column(Modifier.padding(14.dp)) {
            if (relay.servers.size > 1) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    relay.servers.forEach { (id, name) ->
                        FilterChip(selected = id == relay.selectedId, onClick = { onSelect(id) }, label = { Text(name) })
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(relay.servers.firstOrNull { it.first == relay.selectedId }?.second ?: "", color = AppTheme.colors.textPrimary,
                        fontWeight = FontWeight.SemiBold)
                    val line = when {
                        relay.error != null -> relay.error
                        relay.service == null -> stringResource(R.string.tunnels_relay_reading)
                        relay.stale -> stringResource(R.string.tunnels_relay_stale)
                        else -> stringResource(R.string.tunnels_relay_service, relay.service, relay.autopilot?.current ?: "-",
                            relay.autopilot?.pin ?: "-")
                    }
                    Text(line, color = if (relay.error != null || relay.stale) AppTheme.colors.statusWarning else AppTheme.colors.textSecondary,
                        fontSize = 12.sp)
                }
                IconButton(onClick = onRefresh, enabled = !relay.loading) { Icon(Icons.Default.Refresh, stringResource(R.string.tunnels_refresh)) }
            }
            if (relay.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = false, onClick = onBulkAll, label = { Text(stringResource(R.string.tunnels_bulk_all)) },
                    leadingIcon = { Icon(Icons.Default.Speed, null, modifier = Modifier.size(16.dp)) })
                FilterChip(selected = false, onClick = onLogs, label = { Text(stringResource(R.string.tunnels_logs)) },
                    leadingIcon = { Icon(Icons.Default.Description, null, modifier = Modifier.size(16.dp)) })
            }
        }
    }
}

@Composable
private fun ChannelCard(channel: ChannelUi, onSave: (String, String) -> Unit, onRefresh: () -> Unit) {
    var dns by rememberSaveable(channel.settings.dnsName) { mutableStateOf(channel.settings.dnsName) }
    var drive by rememberSaveable(channel.settings.driveId) { mutableStateOf(channel.settings.driveId) }
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceCard), shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(18.dp)).testTag("tunnels_channel")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.tunnels_channel_title), color = AppTheme.colors.textPrimary, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.tunnels_channel_body), color = AppTheme.colors.textSecondary, fontSize = 12.sp)
            OutlinedTextField(dns, { dns = it }, singleLine = true, label = { Text(stringResource(R.string.tunnels_channel_dns)) },
                modifier = Modifier.fillMaxWidth())
            OutlinedTextField(drive, { drive = it }, singleLine = true, label = { Text(stringResource(R.string.tunnels_channel_drive)) },
                modifier = Modifier.fillMaxWidth())
            val st = channel.status
            if (st.lastAt > 0) {
                Text(if (st.error.isBlank()) stringResource(R.string.tunnels_channel_ok, st.lastSequence, st.source, st.imported)
                    else st.error, color = if (st.error.isBlank()) AppTheme.colors.statusConnected else AppTheme.colors.statusWarning,
                    fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (channel.running) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { onSave(dns, drive) }) { Text(stringResource(R.string.tunnels_save)) }
                TextButton(onClick = onRefresh, enabled = !channel.running && channel.settings.configured) {
                    Text(stringResource(R.string.tunnels_channel_fetch)) }
            }
        }
    }
}

@Composable
private fun XDriveCard(on: Boolean, onToggle: (Boolean) -> Unit, onImport: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    Card(colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceCard), shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, AppTheme.colors.statusWarning.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
            .testTag("tunnels_xdrive")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.tunnels_xdrive_title), color = AppTheme.colors.textPrimary, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(8.dp))
                        Pill(stringResource(R.string.tunnels_experimental), AppTheme.colors.statusWarning)
                    }
                    Text(stringResource(R.string.tunnels_xdrive_body), color = AppTheme.colors.textSecondary, fontSize = 12.sp)
                }
                Switch(checked = on, onCheckedChange = onToggle, modifier = Modifier.testTag("tunnels_xdrive_switch"))
            }
            if (on) {
                OutlinedTextField(text, { text = it }, label = { Text(stringResource(R.string.tunnels_xdrive_paste)) },
                    modifier = Modifier.fillMaxWidth(), maxLines = 4)
                TextButton(onClick = { onImport(text); text = "" }, enabled = text.isNotBlank()) { Text(stringResource(R.string.tunnels_xdrive_import)) }
            }
        }
    }
}

internal fun formatRate(bitsPerSecond: Long): String = when {
    bitsPerSecond >= 1_000_000_000 -> "%.1f Gb/s".format(java.util.Locale.US, bitsPerSecond / 1e9)
    bitsPerSecond >= 1_000_000 -> "%.1f Mb/s".format(java.util.Locale.US, bitsPerSecond / 1e6)
    bitsPerSecond >= 1_000 -> "%.0f kb/s".format(java.util.Locale.US, bitsPerSecond / 1e3)
    else -> "$bitsPerSecond b/s"
}

internal fun formatDuration(seconds: Long): String = when {
    seconds >= 86_400 -> "${seconds / 86_400}d ${(seconds % 86_400) / 3600}h"
    seconds >= 3600 -> "${seconds / 3600}h ${(seconds % 3600) / 60}m"
    seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
    else -> "${seconds}s"
}
