package com.example.ui.subscription

import androidx.compose.ui.res.stringResource
import com.example.R
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.SecretRedactor
import com.example.data.model.SubscriptionInfo
import com.example.vpn.hub.FreeConfigList
import com.example.vpn.subscription.SubscriptionHealth
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Healthy = Color(0xFF34D399)
private val Failing = Color(0xFFF87171)

/** One colour per subscription, shared by its icon and its share of the node bar. */
private val SeriesColors = listOf(
    Color(0xFF8B7CF6), Color(0xFF38BDF8), Color(0xFF34D399), Color(0xFFFBBF24),
    Color(0xFFF472B6), Color(0xFF60A5FA), Color(0xFFA3E635), Color(0xFFFB923C)
)

@Composable
fun SubscriptionsScreen(
    viewModel: SubscriptionViewModel,
    modifier: Modifier = Modifier,
    onNavigateBack: (() -> Unit)? = null
) {
    val subscriptions by viewModel.subscriptionsList.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val healthVersion by viewModel.healthVersion.collectAsStateWithLifecycle()

    SubscriptionsContent(
        subscriptions = subscriptions,
        uiState = uiState,
        modifier = modifier,
        onNavigateBack = onNavigateBack,
        onAddClick = { viewModel.showAddDialog(true) },
        onAddSource = { name, url -> viewModel.addSubscription(name, url) },
        onSync = { viewModel.syncSubscription(it) },
        onSyncAll = { viewModel.syncAll() },
        onDelete = { viewModel.deleteSubscription(it) },
        onDismissMessages = { viewModel.clearMessages() },
        onPreset = { sub, preset -> viewModel.savePreset(sub, preset) },
        presetOf = { viewModel.preset(it) },
        healthOf = { healthVersion.let { _ -> viewModel.health(it) } },
        onEdit = { sub, name, url, auto, interval -> viewModel.editSubscription(sub, name, url, auto, interval) },
        userAgentOf = { viewModel.userAgent(it) },
        onEditWithAgent = { sub, name, url, auto, interval, ua -> viewModel.editSubscription(sub, name, url, auto, interval, ua) }
    )

    if (uiState.showAddDialog) {
        AddSubscriptionDialog(
            onDismiss = { viewModel.showAddDialog(false) },
            onAdd = { name, url, ua -> viewModel.addSubscription(name, url, ua) }
        )
    }
}

/**
 * Subscriptions get the whole page: an overview of where the nodes come from, one card per
 * subscription, and the free sources folded into one row at the bottom.
 */
@Composable
internal fun SubscriptionsContent(
    subscriptions: List<SubscriptionInfo>,
    uiState: SubscriptionsUiState,
    modifier: Modifier = Modifier,
    onNavigateBack: (() -> Unit)? = null,
    onAddClick: () -> Unit,
    onAddSource: (name: String, url: String) -> Unit,
    onSync: (SubscriptionInfo) -> Unit,
    onSyncAll: () -> Unit,
    onDelete: (SubscriptionInfo) -> Unit,
    onDismissMessages: () -> Unit,
    initialHubExpanded: Boolean = false,
    onPreset: (SubscriptionInfo, com.example.vpn.subscription.SubscriptionPreset) -> Unit = { _, _ -> },
    presetOf: (SubscriptionInfo) -> com.example.vpn.subscription.SubscriptionPreset = { com.example.vpn.subscription.SubscriptionPreset() },
    healthOf: (SubscriptionInfo) -> SubscriptionHealth.State = { SubscriptionHealth.State() },
    onEdit: (SubscriptionInfo, name: String, url: String, autoRefresh: Boolean, intervalMinutes: Int) -> Unit = { _, _, _, _, _ -> },
    /** The subscription's own User-Agent (null: the default); with [onEditWithAgent] the edit dialog can change it. */
    userAgentOf: (SubscriptionInfo) -> String? = { null },
    onEditWithAgent: ((SubscriptionInfo, name: String, url: String, autoRefresh: Boolean, intervalMinutes: Int, userAgent: String) -> Unit)? = null
) {
    var hubExpanded by remember { mutableStateOf(initialHubExpanded) }
    var pendingDelete by remember { mutableStateOf<SubscriptionInfo?>(null) }
    var pendingPreset by remember { mutableStateOf<SubscriptionInfo?>(null) }
    var pendingEdit by remember { mutableStateOf<SubscriptionInfo?>(null) }
    pendingEdit?.let { sub ->
        EditSubscriptionDialog(sub, userAgent = userAgentOf(sub), editAgent = onEditWithAgent != null, onDismiss = { pendingEdit = null }) { name, url, auto, interval, ua ->
            onEditWithAgent?.invoke(sub, name, url, auto, interval, ua) ?: onEdit(sub, name, url, auto, interval)
            pendingEdit = null
        }
    }
    pendingPreset?.let { sub ->
        SubscriptionPresetDialog(sub, presetOf(sub), onDismiss = { pendingPreset = null }) {
            onPreset(sub, it); pendingPreset = null
        }
    }

    Scaffold(
        modifier = modifier.testTag("subscriptions_screen"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onNavigateBack != null) {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("subscriptions_back_button")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                } else {
                    Spacer(Modifier.width(12.dp))
                }
                Text(
                    text = stringResource(R.string.ui_subscriptions),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (subscriptions.isNotEmpty()) {
                    TextButton(
                        onClick = onSyncAll,
                        enabled = !uiState.isSyncing,
                        modifier = Modifier.testTag("sync_all_subscriptions")
                    ) {
                        Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_update_all), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = onAddClick,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(16.dp),
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.ui_add_subscription), fontWeight = FontWeight.SemiBold) },
                modifier = Modifier.testTag("add_subscription_fab")
            )
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (subscriptions.isNotEmpty()) {
                item(key = "overview") { OverviewCard(subscriptions) }
            }

            val message = uiState.errorMessage ?: uiState.statusMessage
            if (message != null) {
                item(key = "banner") {
                    MessageBanner(text = message, isError = uiState.errorMessage != null, onDismiss = onDismissMessages)
                }
            }

            if (subscriptions.isEmpty()) {
                item(key = "empty") { EmptySubscriptions(onAddClick) }
            } else {
                item(key = "list_title") { SectionLabel("Your subscriptions") }
                items(subscriptions, key = { it.id }) { sub ->
                    SubscriptionCard(
                        subscription = sub,
                        color = colorFor(subscriptions.indexOf(sub)),
                        isSyncing = uiState.isSyncing && uiState.syncingSubscriptionId == sub.id,
                        syncEnabled = !uiState.isSyncing,
                        onSync = { onSync(sub) },
                        onDelete = { pendingDelete = sub },
                        onPreset = { pendingPreset = sub },
                        health = healthOf(sub),
                        onEdit = { pendingEdit = sub }
                    )
                }
            }

            item(key = "hub") {
                val hasFreeList = subscriptions.any { FreeConfigList.isList(it.url) || it.name == FreeConfigList.NAME }
                FreeSourcesSection(
                    expanded = hubExpanded,
                    onToggle = { hubExpanded = !hubExpanded },
                    offerFreeList = !hasFreeList && FreeConfigList.available(),
                    busy = uiState.isSyncing,
                    onAdd = onAddSource
                )
            }
        }
    }

    pendingDelete?.let { sub ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(stringResource(R.string.ui_delete_2, sub.name), fontWeight = FontWeight.SemiBold) },
            text = { Text(stringResource(R.string.ui_its_nodes_are_removed_from, sub.nodeCount)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDelete(sub)
                        pendingDelete = null
                    },
                    modifier = Modifier.testTag("confirm_delete_subscription")
                ) { Text(stringResource(R.string.ui_delete), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(stringResource(R.string.ui_cancel)) } }
        )
    }
}

private fun colorFor(index: Int): Color = SeriesColors[index.coerceAtLeast(0) % SeriesColors.size]

@Composable
private fun SurfaceCard(modifier: Modifier = Modifier, borderColor: Color? = null, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(1.dp, borderColor ?: MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
    ) { content() }
}

/** Total nodes, and a bar that shows how much of them each subscription brings. */
@Composable
private fun OverviewCard(subscriptions: List<SubscriptionInfo>) {
    val total = subscriptions.sumOf { it.nodeCount }
    val failing = subscriptions.count { it.lastError != null }
    val lastUpdate = subscriptions.maxOfOrNull { it.lastUpdated } ?: 0L

    SurfaceCard {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_total_nodes), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = "%,d".format(total),
                        fontSize = 32.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = "${subscriptions.size} ${if (subscriptions.size == 1) "subscription" else "subscriptions"}",
                        fontSize = 12.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (failing > 0) stringResource(R.string.ui_need_attention, failing) else if (lastUpdate > 0) stringResource(R.string.ui_updated_ago, timeAgo(lastUpdate)) else stringResource(R.string.ui_not_updated_yet),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (failing > 0) Failing else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Share of nodes per subscription.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.outline),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (total > 0) {
                    subscriptions.forEachIndexed { i, sub ->
                        if (sub.nodeCount > 0) {
                            Box(
                                Modifier
                                    .weight(sub.nodeCount.toFloat())
                                    .fillMaxHeight()
                                    .background(colorFor(i))
                            )
                        }
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                subscriptions.forEachIndexed { i, sub ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(colorFor(i)))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            sub.name,
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (total > 0) "${(sub.nodeCount * 100f / total).toInt()}%" else "—",
                            fontSize = 12.5.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(title: String) {
    Text(
        text = title.uppercase(),
        fontSize = 11.5.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.8.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 8.dp)
    )
}

@Composable
private fun MessageBanner(text: String, isError: Boolean, onDismiss: () -> Unit) {
    val tint = if (isError) Failing else Healthy
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(tint.copy(alpha = 0.10f))
            .padding(start = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (isError) Icons.Default.ErrorOutline else Icons.Default.CheckCircle,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(10.dp))
        Text(text = text, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        IconButton(onClick = onDismiss) {
            Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
    }
}

@Composable
private fun SubscriptionCard(
    subscription: SubscriptionInfo,
    color: Color,
    isSyncing: Boolean,
    syncEnabled: Boolean,
    onSync: () -> Unit,
    onDelete: () -> Unit,
    onPreset: () -> Unit = {},
    health: SubscriptionHealth.State = SubscriptionHealth.State(),
    onEdit: () -> Unit = {}
) {
    val failing = subscription.lastError != null
    SurfaceCard(
        modifier = Modifier.testTag("subscription_card_${subscription.id}"),
        borderColor = if (failing) Failing.copy(alpha = 0.4f) else null
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(color.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = subscription.name.trim().take(1).uppercase().ifBlank { "#" },
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = color
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = subscription.name,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = displayHost(subscription.url),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = "%,d".format(subscription.nodeCount),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (subscription.nodeCount > 0) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("nodes", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        SubscriptionHealthBlock(subscription, health, isSyncing, onRetry = onSync, onEdit = onEdit)

        HorizontalDivider(color = MaterialTheme.colorScheme.outline)

        Row(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val statusColor = when {
                failing -> Failing
                subscription.lastUpdated > 0 -> Healthy
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
            Spacer(Modifier.width(8.dp))
            Text(
                text = statusLine(subscription, isSyncing),
                fontSize = 12.5.sp,
                color = if (failing && !isSyncing) Failing else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onSync,
                enabled = syncEnabled,
                modifier = Modifier.testTag("sync_subscription_${subscription.id}")
            ) {
                if (isSyncing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Update", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                }
            }
            IconButton(onClick = onDelete, modifier = Modifier.testTag("delete_subscription_${subscription.id}")) {
                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
            health.supportUrl?.let { link ->
                val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
                TextButton(onClick = { runCatching { uriHandler.openUri(link) } }, modifier = Modifier.testTag("support_subscription_${subscription.id}")) {
                    Text(stringResource(R.string.sub_support))
                }
            }
            TextButton(onClick = onPreset, enabled = syncEnabled) { Text(stringResource(R.string.ui_preset)) }
            TextButton(onClick = onEdit, enabled = syncEnabled, modifier = Modifier.testTag("edit_subscription_${subscription.id}")) { Text(stringResource(R.string.ps_sub_edit)) }
        }
    }
}

/**
 * Usage and expiry the panel reported (subscription-userinfo), the last sync's result, and a broken link: a badge with
 * the last error, when the next automatic try is, and Retry / Edit.
 */
@Composable
private fun SubscriptionHealthBlock(
    subscription: SubscriptionInfo,
    health: SubscriptionHealth.State,
    syncing: Boolean,
    onRetry: () -> Unit,
    onEdit: () -> Unit
) {
    val now = System.currentTimeMillis()
    val usage = health.usage
    val usageText = usage?.let { usageLine(it) }
    val expiryText = usage?.let { expiryLine(it, now) }
    val result = health.lastFound?.let { found ->
        health.lastAdded?.let { stringResource(R.string.ps_sub_last_update_new, found, it) } ?: stringResource(R.string.ps_sub_last_update, found)
    }
    if (usageText == null && expiryText == null && result == null && !health.broken && health.failures == 0) return
    Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp).testTag("subscription_health_${subscription.id}")) {
        if (usage != null && !usage.unlimited) {
            val total = usage.total ?: 0L
            val fraction = if (total > 0) ((usage.used ?: 0L).toFloat() / total).coerceIn(0f, 1f) else 0f
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(3.dp))
                    .background(if (fraction >= 0.9f) Failing else Healthy))
            }
            Spacer(Modifier.height(6.dp))
        }
        listOfNotNull(usageText, expiryText).joinToString(" · ").takeIf { it.isNotEmpty() }?.let {
            Text(it, fontSize = 12.sp,
                color = if (usage != null && SubscriptionHealth.exhausted(usage, now)) Failing else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        result?.takeIf { health.failures == 0 }?.let {
            Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        if (health.failures > 0 && !syncing) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.clip(RoundedCornerShape(6.dp)).background(Failing.copy(alpha = 0.16f)).padding(horizontal = 8.dp, vertical = 3.dp)) {
                    Text(stringResource(if (health.broken) R.string.ps_sub_broken else R.string.ps_sub_failing), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = Failing,
                        modifier = Modifier.testTag("subscription_broken_${subscription.id}"))
                }
                Spacer(Modifier.width(8.dp))
                val wait = (health.nextRetryAt - now).coerceAtLeast(0L)
                Text(
                    text = if (wait <= 0) stringResource(R.string.ps_sub_failures_after_connect, health.failures)
                        else stringResource(R.string.ps_sub_failures_next_try, health.failures, duration(wait)),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
            health.lastError?.let {
                Text(SecretRedactor.redact(it), fontSize = 12.sp, color = Failing, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (health.broken) Text(stringResource(R.string.ps_sub_broken_hint, health.lastCode?.toString() ?: "?"),
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row {
                TextButton(onClick = onRetry, modifier = Modifier.testTag("retry_subscription_${subscription.id}")) { Text(stringResource(R.string.ps_sub_retry_now)) }
                TextButton(onClick = onEdit) { Text(stringResource(R.string.ps_sub_edit_link)) }
            }
        }
    }
}

@Composable
private fun duration(ms: Long): String {
    val min = ms / 60_000L
    return when {
        min < 1 -> stringResource(R.string.ps_duration_under_minute)
        min < 60 -> stringResource(R.string.ps_duration_minutes, min.toInt())
        min < 48 * 60 -> stringResource(R.string.ps_duration_hours, (min / 60).toInt())
        else -> (min / (24 * 60)).toInt().let {
            androidx.compose.ui.platform.LocalContext.current.resources.getQuantityString(R.plurals.ps_duration_days, it, it)
        }
    }
}

/** Localized form of [SubscriptionHealth.usageLine]. */
@Composable
private fun usageLine(u: SubscriptionHealth.Usage): String? {
    val used = u.used
    return when {
        u.unlimited && used == null -> null
        u.unlimited -> stringResource(R.string.ps_usage_unlimited, SubscriptionHealth.bytes(used!!))
        else -> stringResource(R.string.ps_usage_of_total, SubscriptionHealth.bytes(used ?: 0L),
            SubscriptionHealth.bytes(u.total!!), SubscriptionHealth.bytes(u.remaining ?: 0L))
    }
}

/** Localized form of [SubscriptionHealth.expiryLine]. */
@Composable
private fun expiryLine(u: SubscriptionHealth.Usage, now: Long): String? {
    val at = u.expiresAtMs ?: return null
    val res = androidx.compose.ui.platform.LocalContext.current.resources
    val days = ((at - now) / 86_400_000L).toInt()
    return when {
        at <= now -> ((now - at) / 86_400_000L).toInt().let {
            if (it <= 0) stringResource(R.string.ps_expired_today) else res.getQuantityString(R.plurals.ps_expired_days_ago, it, it)
        }
        days <= 0 -> stringResource(R.string.ps_expires_today)
        else -> res.getQuantityString(R.plurals.ps_expires_in_days, days, days)
    }
}

@Composable
private fun EditSubscriptionDialog(
    subscription: SubscriptionInfo,
    userAgent: String? = null,
    editAgent: Boolean = false,
    onDismiss: () -> Unit,
    onSave: (name: String, url: String, autoRefresh: Boolean, intervalMinutes: Int, userAgent: String) -> Unit
) {
    var agent by remember { mutableStateOf(userAgent.orEmpty()) }
    var name by remember { mutableStateOf(subscription.name) }
    var url by remember { mutableStateOf((listOf(subscription.url) + subscription.mirrors).joinToString("\n")) }
    var auto by remember { mutableStateOf(subscription.autoRefresh) }
    var interval by remember { mutableStateOf(subscription.refreshIntervalMinutes) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ps_sub_edit_title), fontWeight = FontWeight.Bold) },
        text = {
            Column {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text(stringResource(R.string.ui_name)) },
                    modifier = Modifier.fillMaxWidth().testTag("edit_sub_name"))
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(value = url, onValueChange = { url = it }, label = { Text(stringResource(R.string.ps_sub_link_mirrors)) },
                    modifier = Modifier.fillMaxWidth().testTag("edit_sub_url"))
                if (editAgent) {
                    Spacer(Modifier.height(10.dp))
                    UserAgentField(agent) { agent = it }
                }
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { auto = !auto }) {
                    androidx.compose.material3.Switch(checked = auto, onCheckedChange = { auto = it })
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.ps_sub_update_automatically))
                }
                if (auto) {
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.ps_sub_every), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SubscriptionHealth.INTERVAL_CHOICES.forEach { m ->
                            val selected = m == interval
                            Box(
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceVariant)
                                    .clickable { interval = m }
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Text(if (m < 1440) stringResource(R.string.ps_duration_hours, m / 60) else stringResource(R.string.ps_interval_days_short, m / 1440), fontSize = 12.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(name, url, auto, interval, agent) }, enabled = url.isNotBlank(), modifier = Modifier.testTag("save_edit_sub")) {
                Text(stringResource(R.string.ui_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel)) } }
    )
}

private fun statusLine(sub: SubscriptionInfo, syncing: Boolean): String {
    if (syncing) return "Updating…"
    sub.lastError?.let { return "Update failed · $it" }
    if (sub.lastUpdated <= 0) return "Not updated yet"
    val time = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(sub.lastUpdated))
    val mirrors = if (sub.mirrors.isNotEmpty()) " · ${sub.mirrors.size} mirrors" else ""
    return "Active · $time$mirrors"
}

@Composable
private fun EmptySubscriptions(onAddClick: () -> Unit) {
    SurfaceCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.RssFeed, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.ui_no_subscriptions_yet), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.ui_paste_a_provider_link_or),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAddClick, shape = RoundedCornerShape(12.dp)) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.ui_add_subscription), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun FreeSourcesSection(
    expanded: Boolean,
    onToggle: () -> Unit,
    offerFreeList: Boolean,
    busy: Boolean,
    onAdd: (name: String, url: String) -> Unit
) {
    val sources = buildList {
        if (offerFreeList) {
            add(
                FreeConfigSource(
                    id = "maximus_free",
                    name = FreeConfigList.NAME,
                    description = "The signed MAXIMUS list, tested every 6 hours.",
                    protocols = "Recommended",
                    url = FreeConfigList.URL
                )
            )
        }
        addAll(FreeConfigHubSources.sources)
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionLabel("Free sources")
        SurfaceCard {
            // A larger frame than the subscription cards (about 1.4×) so the free sources stand out.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 20.dp, vertical = 22.dp)
                    .testTag("free_config_hub_toggle"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Healthy.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Hub, contentDescription = null, tint = Healthy, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_free_config_hub), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.ui_public_sources_checked_before_import, sources.size),
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column {
                    sources.forEach { source ->
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 20.dp, end = 18.dp, top = 17.dp, bottom = 17.dp)
                                .testTag("free_config_source_${source.id}"),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(source.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurface)
                                    if (source.id == "maximus_free") {
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            stringResource(R.string.ui_recommended),
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Healthy,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(Healthy.copy(alpha = 0.12f))
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = if (source.id == "maximus_free") source.description else "${source.description} ${source.protocols}.",
                                    fontSize = 13.5.sp,
                                    lineHeight = 19.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            IconButton(
                                onClick = { onAdd(source.name, source.url) },
                                enabled = !busy,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                                    .testTag("add_free_config_${source.id}")
                            ) {
                                Icon(Icons.Default.Add, contentDescription = "Add ${source.name}", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(26.dp))
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                    Text(
                        text = stringResource(R.string.ui_public_relays_are_not_trusted),
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp)
                    )
                }
            }
        }
    }
}

/** The link's host, which tells subscriptions apart without showing tokens in the path or query. */
private fun displayHost(url: String): String =
    runCatching { java.net.URI(url.trim()).host }.getOrNull()?.removePrefix("www.")
        ?: SecretRedactor.redact(url)

private fun timeAgo(millis: Long, now: Long = System.currentTimeMillis()): String {
    val minutes = ((now - millis) / 60_000L).coerceAtLeast(0)
    return when {
        minutes < 1 -> "moments"
        minutes < 60 -> "${minutes}m"
        minutes < 60 * 24 -> "${minutes / 60}h"
        else -> "${minutes / (60 * 24)}d"
    }
}

@Composable
private fun SubscriptionPresetDialog(
    subscription: SubscriptionInfo,
    initial: com.example.vpn.subscription.SubscriptionPreset,
    onDismiss: () -> Unit,
    onApply: (com.example.vpn.subscription.SubscriptionPreset) -> Unit
) {
    var core by remember(subscription.id) { mutableStateOf(initial.core) }
    var countries by remember(subscription.id) { mutableStateOf(initial.excludedCountries.sorted().joinToString(",")) }
    val codes = countries.split(',', ' ', ';').map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
    val valid = codes.all { it.matches(Regex("[A-Z]{2}")) } && codes.size <= 250
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.ui_subscription_preset)) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.ui_applies_to_current_nodes_and))
            for ((choice, label) in listOf(null to "Keep imported core", com.example.data.model.EngineType.XRAY to "Xray default",
                com.example.data.model.EngineType.SING_BOX to "Prefer sing-box when compatible")) {
                TextButton(onClick = { core = choice }) { Text((if (core == choice) "✓ " else "") + label) }
            }
            OutlinedTextField(value = countries, onValueChange = { if (it.length <= 1000) countries = it },
                label = { Text(stringResource(R.string.ui_exclude_countries_from_auto_select)) }, placeholder = { Text("US, DE, RU") }, isError = !valid)
            Text(stringResource(R.string.ui_country_codes_only_unknown_locations), fontSize = 12.sp)
        }
    }, confirmButton = { TextButton(onClick = { onApply(com.example.vpn.subscription.SubscriptionPreset(core, codes)) }, enabled = valid) { Text(stringResource(R.string.ui_apply)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel)) } })
}

@Composable
private fun AddSubscriptionDialog(
    onDismiss: () -> Unit,
    onAdd: (String, String, String?) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var agent by remember { mutableStateOf("") }
    // What was entered decides the action: an address is added as a subscription, config links are imported as nodes.
    val detected = com.example.vpn.subscription.SubscriptionLink.detect(url)
    // An app import link or an address inside a message is still a subscription (SubscriptionInput.target).
    val pastedTarget = remember(url) { com.example.vpn.subscription.SubscriptionInput.target(url) }
    val isConfigs = detected is com.example.vpn.subscription.SubscriptionLink.Detected.Configs && pastedTarget == null
    val isRefused = detected is com.example.vpn.subscription.SubscriptionLink.Detected.Refused
    val isSubscription = url.isNotBlank() && !isConfigs && !isRefused

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.ui_add_subscription_2), fontWeight = FontWeight.Bold)
        },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.ui_provider_name_optional)) },
                    placeholder = { Text(stringResource(R.string.ui_e_g_my_premium_proxy)) },
                    modifier = Modifier.fillMaxWidth().testTag("sub_name_input")
                )

                Spacer(modifier = Modifier.height(10.dp))

                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.ui_subscription_https_url)) },
                    placeholder = { Text("https://example.com/api/v1/client/subscribe?token=...") },
                    isError = isRefused,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("sub_url_input")
                )
                val hint = when {
                    isRefused -> R.string.sub_detected_refused
                    isConfigs -> R.string.sub_detected_configs
                    isSubscription -> R.string.sub_detected_subscription
                    else -> null
                }
                if (hint != null) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(stringResource(hint), fontSize = 12.sp, modifier = Modifier.testTag("sub_detected_hint"),
                        color = if (isRefused) Failing else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (isSubscription) {
                    Spacer(modifier = Modifier.height(10.dp))
                    UserAgentField(agent) { agent = it }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onAdd(name, url, agent.ifBlank { null }) },
                enabled = url.isNotBlank() && !isRefused,
                modifier = Modifier.testTag("confirm_add_sub_button")
            ) {
                Text(stringResource(if (isConfigs) R.string.sub_import_configs else R.string.ui_add_sync))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_cancel))
            }
        }
    )
}

/** The User-Agent a subscription is fetched with; empty means the v2rayN-compatible default. */
@Composable
private fun UserAgentField(value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter { c -> c.code in 0x20..0x7E }.take(com.example.vpn.subscription.SubscriptionLink.MAX_USER_AGENT)) },
        label = { Text(stringResource(R.string.sub_user_agent)) },
        placeholder = { Text(com.example.vpn.subscription.SubscriptionLink.DEFAULT_USER_AGENT) },
        singleLine = true,
        supportingText = { Text(stringResource(R.string.sub_user_agent_hint, com.example.vpn.subscription.SubscriptionLink.DEFAULT_USER_AGENT)) },
        modifier = Modifier.fillMaxWidth().testTag("sub_user_agent_input")
    )
}


private data class FreeConfigSource(
    val id: String,
    val name: String,
    val description: String,
    val protocols: String,
    val url: String
)

private object FreeConfigHubSources {
    val sources = listOf(
        FreeConfigSource(
            id = "patterniha",
            name = "Patterniha Free Configs",
            description = "Aggregated and tested public configurations; upstream refreshes the list automatically.",
            protocols = "VLESS • VMess • Trojan • Shadowsocks",
            url = "https://raw.githubusercontent.com/patterniha/Free-Configs/main/configs.txt"
        ),
        FreeConfigSource(
            id = "whitedns",
            name = "WhiteDNS Public",
            description = "Public Mihomo catalogue used by the WhiteVPN ecosystem.",
            protocols = "Mihomo/Clash • VLESS • VMess • Trojan • Shadowsocks",
            url = "https://raw.githubusercontent.com/iampedii/whitedns-sub/main/mihomo.yaml"
        ),
        FreeConfigSource(
            id = "vify_vless",
            name = "Vify Public VLESS",
            description = "Vify's currently alive public VLESS subscription feed.",
            protocols = "VLESS",
            url = "https://raw.githubusercontent.com/Mr-Meshky/vify/main/configs/alive/vless.txt"
        )
    )
}
