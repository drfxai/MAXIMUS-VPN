package com.example.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.theme.AppTheme
import com.example.vpn.agent.AiAgent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Settings → Connection → Failover: the on-device AI agent's row (what it learned, in one line). */
@Composable
internal fun AiAgentRow(onClick: () -> Unit) {
    val status by AiAgent.status.collectAsState()
    val s = status
    SettingsNavRow(
        title = stringResource(R.string.ui_device_agent),
        subtitle = if (s == null || (s.networks.isEmpty() && s.eventsAppended == 0L)) stringResource(R.string.ui_device_agent_nothing)
            else stringResource(R.string.ui_device_agent_summary, s.networks.size, s.eventsAppended.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()),
        icon = Icons.Default.AutoAwesome,
        onClick = onClick
    )
}

/** What the agent learned (best path per network), its last self-heal actions, its memory, and backup buttons. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AiAgentSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by AiAgent.status.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { AiAgent.export(context, uri) }
            message = r?.let { context.getString(R.string.ui_device_agent_exported, it) } ?: context.getString(R.string.ui_device_agent_failed)
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val r = withContext(Dispatchers.IO) { AiAgent.import(context, uri) }
            message = r?.let { context.getString(R.string.ui_device_agent_imported, it) } ?: context.getString(R.string.ui_device_agent_failed)
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = AppTheme.colors.surfaceCard
    ) {
        SheetTitle(stringResource(R.string.ui_device_agent), stringResource(R.string.ui_device_agent_sheet_subtitle))
        Column(
            Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(start = 20.dp, end = 20.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val s = status
            Heading(stringResource(R.string.ui_device_agent_best_paths))
            val nets = s?.networks.orEmpty().filter { it.bestArm != null }.take(8)
            if (nets.isEmpty()) Line(stringResource(R.string.ui_device_agent_nothing))
            nets.forEach { n ->
                Line(com.example.vpn.netaware.NetworkAware.label(n.network) + ": " + stringResource(R.string.ui_device_agent_best_line,
                    armLabel(n.bestArm!!), ((n.bestRate ?: 0.0) * 100).toInt(), n.attempts) +
                    (n.avgKbps?.let { " · ${it / 8} KB/s" } ?: ""))
            }
            Heading(stringResource(R.string.ui_device_agent_heals))
            val heals = s?.heals.orEmpty().take(6)
            if (heals.isEmpty()) Line(stringResource(R.string.ui_device_agent_no_heals))
            heals.forEach { h ->
                val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(h.at))
                Line("$time · ${h.action.why} → ${h.result}")
            }
            if (s != null) {
                Line(stringResource(R.string.ui_device_agent_memory, bytes(s.hotBytes), bytes(s.archivedBytes), s.archivedSegments,
                    s.policyVersion, s.quarantined))
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { exporter.launch("maximus-agent-memory.zip") }, shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f)) { Text(stringResource(R.string.ui_device_agent_export)) }
                OutlinedButton(onClick = { importer.launch(arrayOf("application/zip", "application/octet-stream")) },
                    shape = RoundedCornerShape(12.dp), modifier = Modifier.weight(1f)) { Text(stringResource(R.string.ui_device_agent_import)) }
            }
            message?.let { Line(it) }
        }
    }
}

@Composable
private fun Heading(text: String) =
    Text(text, color = AppTheme.colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))

@Composable
private fun Line(text: String) = Text(text, color = AppTheme.colors.textMuted, fontSize = 12.5.sp, lineHeight = 17.sp)

/** "ECH over CDN · xhttp · fragment" from an arm key. */
private fun armLabel(key: String): String {
    val arm = com.example.vpn.agent.AgentArm.parse(key)
    return listOfNotNull(com.example.vpn.autopilot.PathKind.byCode(arm.kind)?.label ?: arm.kind, arm.transport,
        "fragment".takeIf { arm.fragment }, "mux".takeIf { arm.mux }, "SNI pool".takeIf { arm.sniPool }).joinToString(" · ")
}

private fun bytes(n: Long): String = when {
    n < 0 -> "?"
    n < 1024 -> "$n B"
    n < 1024L * 1024 -> "${n / 1024} KB"
    else -> "%.1f MB".format(java.util.Locale.US, n / 1048576.0)
}
