package com.example.ui.servers

import androidx.compose.ui.res.stringResource
import com.example.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material.icons.filled.NetworkPing
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.example.data.model.VlessProfile
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.panels.PanelType
import com.example.ui.components.ThemeToggleSwitch
import com.example.ui.theme.AppTheme
import com.example.ui.viewmodel.ServerSortOption
import com.example.ui.viewmodel.ServerViewModel
import com.example.ui.viewmodel.SettingsViewModel
import com.example.ui.viewmodel.VpnViewModel

@Composable
fun ServersScreen(
    serverViewModel: ServerViewModel,
    vpnViewModel: VpnViewModel,
    settingsViewModel: SettingsViewModel,
    onNavigateToAddServer: () -> Unit,
    onNavigateToImport: () -> Unit,
    onNavigateToSubscriptions: () -> Unit,
    onNavigateToBenchmark: () -> Unit,
    onNavigateToPanels: () -> Unit = {},
    onNavigateToProtocols: () -> Unit = {},
    onNavigateToFreeConfigs: () -> Unit = {},
    onNavigateToVip: () -> Unit = {},
    onNavigateToEditServer: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val serverList by serverViewModel.serverList.collectAsStateWithLifecycle()
    val searchQuery by serverViewModel.searchQuery.collectAsStateWithLifecycle()
    val onlyFavorites by serverViewModel.onlyFavorites.collectAsStateWithLifecycle()
    val sortOption by serverViewModel.sortOption.collectAsStateWithLifecycle()
    val isTestingAll by serverViewModel.isTestingAll.collectAsStateWithLifecycle()
    val testAllProgress by serverViewModel.testAllProgress.collectAsStateWithLifecycle()
    val testingStates by serverViewModel.serverTestingStates.collectAsStateWithLifecycle()

    val selectedProfileId by serverViewModel.selectedProfileId.collectAsStateWithLifecycle()
    val connectionState by vpnViewModel.connectionState.collectAsStateWithLifecycle()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    var shareProfile by remember { mutableStateOf<VlessProfile?>(null) }

    val managedPanels by serverViewModel.managedPanels.collectAsStateWithLifecycle()
    val selected3xuiPanel by serverViewModel.selected3xuiPanel.collectAsStateWithLifecycle()
    val isGenerating3xuiConfig by serverViewModel.isGenerating3xuiConfig.collectAsStateWithLifecycle()
    val lastGenerated3xuiResult by serverViewModel.lastGenerated3xuiResult.collectAsStateWithLifecycle()
    val showGeneratedDialog by serverViewModel.showGeneratedDialog.collectAsStateWithLifecycle()
    val generation3xuiError by serverViewModel.generation3xuiError.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        serverViewModel.refreshPanels()
    }
    val appSettings by com.example.RayApplication.instance.settingsRepository.settingsFlow.collectAsStateWithLifecycle()
    // Active VIP cuts the free configs entirely: only the VIP list shows.
    val vipRecord by com.example.vpn.subscription.VipAccounts.get(com.example.RayApplication.instance)
        .state.collectAsStateWithLifecycle()
    val vipActive = vipRecord.record?.isVipActive(System.currentTimeMillis()) == true
    val freeConfigsEnabled = appSettings.freeConfigsEnabled && !vipActive

    var showSortMenu by remember { mutableStateOf(false) }
    var showPingAllMenu by remember { mutableStateOf(false) }
    var confirmDeleteFree by remember { mutableStateOf(false) }
    var confirmRemoveDead by remember { mutableStateOf(false) }
    var confirmDedupe by remember { mutableStateOf(false) }
    val networkHealth by serverViewModel.networkHealth.collectAsStateWithLifecycle()
    val groupBySubscription by serverViewModel.groupBySubscription.collectAsStateWithLifecycle()
    val subscriptionNames by serverViewModel.subscriptionNames.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { serverViewModel.refreshNetworkHealth() }
    // Recomputed when a Ping All result arrives; only subscription/free nodes that really failed here.
    val unreachable = remember(testingStates, serverList, networkHealth) { serverViewModel.unreachableAfterTest() }
    val duplicateCount = remember(serverList) { serverViewModel.duplicates().size }
    val addedByYou = stringResource(R.string.ps_group_added_by_you)
    val subscriptionLabel = stringResource(R.string.ps_group_subscription)

    Box(modifier = modifier.fillMaxSize().testTag("servers_screen")) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            // Screen Title & Action Bar with Theme Toggle Switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.ui_proxy_nodes),
                        color = AppTheme.colors.textPrimary,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.ui_universal_nodes_configured, serverList.size),
                        color = AppTheme.colors.textSecondary,
                        fontSize = 12.sp
                    )
                }

                // Theme Toggle Switch at Top
                ThemeToggleSwitch(
                    isDark = settings.darkTheme,
                    onThemeChange = { isDark ->
                        settingsViewModel.setDarkTheme(isDark)
                    }
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Quick Hub Navigation Chips
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                item { VipChip(onClick = onNavigateToVip) }
                item {
                    HubChip(
                        icon = Icons.Default.Hub,
                        title = stringResource(R.string.ui_protocols),
                        onClick = onNavigateToProtocols
                    )
                }
                // Hidden while the user has free configs turned off in Settings.
                if (freeConfigsEnabled) item {
                    HubChip(
                        icon = Icons.Default.CloudDownload,
                        title = stringResource(R.string.ui_free_configs),
                        onClick = onNavigateToFreeConfigs
                    )
                }
                item {
                    HubChip(
                        icon = Icons.Default.FileDownload,
                        title = stringResource(R.string.ui_universal_import),
                        onClick = onNavigateToImport
                    )
                }
                item {
                    HubChip(
                        icon = Icons.Default.RssFeed,
                        title = stringResource(R.string.ui_subscriptions),
                        onClick = onNavigateToSubscriptions
                    )
                }
                item {
                    HubChip(
                        icon = Icons.Default.Speed,
                        title = stringResource(R.string.ui_benchmark_lab),
                        onClick = onNavigateToBenchmark
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 3X-UI Automatic Inbound Generator Card & Mobile Dropdown Interface
            ThreeXUiGeneratorCard(
                serverViewModel = serverViewModel,
                panels = managedPanels.filter { it.type == PanelType.XUI },
                selectedPanel = selected3xuiPanel,
                isGenerating = isGenerating3xuiConfig,
                lastResult = lastGenerated3xuiResult,
                showResultDialog = showGeneratedDialog,
                onConnectProfile = { profileId ->
                    serverList.firstOrNull { it.id == profileId }?.let { prof ->
                        serverViewModel.selectServer(prof)
                    }
                },
                onNavigateToPanels = onNavigateToPanels,
                generationError = generation3xuiError
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Nodes header: count and Ping All on one slim line
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.ui_all_nodes, serverList.size),
                    color = AppTheme.colors.textMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )

                Row(verticalAlignment = Alignment.CenterVertically) {
                // Only while downloaded free configs are in the list; VIP and imported ones are never touched.
                val freeCount = serverList.count { serverViewModel.isFreeConfig(it) }
                if (freeCount > 0) {
                    TextButton(
                        onClick = { confirmDeleteFree = true },
                        enabled = !isTestingAll,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(32.dp)
                            .testTag("delete_free_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.DeleteSweep,
                            contentDescription = "Delete Free",
                            tint = AppTheme.colors.statusError,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_delete_free), color = AppTheme.colors.statusError, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                Box {
                    TextButton(
                        // While a run is going the button stops it; otherwise it asks which test to run on every node.
                        onClick = { if (isTestingAll) serverViewModel.stopTestAll() else showPingAllMenu = true },
                        enabled = isTestingAll || serverList.isNotEmpty(),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(32.dp)
                            .testTag("test_all_servers_button")
                    ) {
                        if (isTestingAll) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                strokeWidth = 2.dp,
                                color = AppTheme.colors.primary
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_stop_2, testAllProgress.first, testAllProgress.second), color = AppTheme.colors.primary, fontSize = 12.sp)
                        } else {
                            Icon(
                                imageVector = Icons.Default.NetworkPing,
                                contentDescription = "Ping All",
                                tint = AppTheme.colors.primary,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_ping_all), color = AppTheme.colors.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    DropdownMenu(
                        expanded = showPingAllMenu,
                        onDismissRequest = { showPingAllMenu = false },
                        modifier = Modifier.background(AppTheme.colors.surfaceCard).testTag("ping_all_menu")
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ping_method_tcp), color = AppTheme.colors.textPrimary) },
                            leadingIcon = { Icon(Icons.Default.NetworkPing, contentDescription = null, tint = AppTheme.colors.primary) },
                            onClick = {
                                showPingAllMenu = false
                                serverViewModel.pingAll(com.example.vpn.ServerTester.PingMethod.TCP)
                            },
                            modifier = Modifier.testTag("ping_all_tcp")
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ping_method_real), color = AppTheme.colors.textPrimary) },
                            leadingIcon = { Icon(Icons.Default.Speed, contentDescription = null, tint = AppTheme.colors.primary) },
                            onClick = {
                                showPingAllMenu = false
                                serverViewModel.pingAll(com.example.vpn.ServerTester.PingMethod.REAL_DELAY)
                            },
                            modifier = Modifier.testTag("ping_all_real")
                        )
                    }
                }
                }
            }

            if (!isTestingAll && unreachable.isNotEmpty()) {
                TextButton(
                    onClick = { confirmRemoveDead = true },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.height(32.dp).testTag("remove_unreachable_button")
                ) {
                    Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = AppTheme.colors.statusWarning, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.ui_remove_unreachable, unreachable.size), color = AppTheme.colors.statusWarning, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }

            if (confirmRemoveDead) {
                val context = androidx.compose.ui.platform.LocalContext.current
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirmRemoveDead = false },
                    containerColor = AppTheme.colors.surfaceElevated,
                    icon = { Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = AppTheme.colors.statusWarning) },
                    title = { Text(stringResource(R.string.ui_remove_unreachable_nodes, unreachable.size), color = AppTheme.colors.textPrimary, fontWeight = FontWeight.Bold) },
                    text = {
                        Text(
                            "These subscription or free nodes carried no real request on this network in the last Ping All. " +
                                "Favourites, the selected node and configs you added yourself are kept. A subscription refresh can bring them back.",
                            color = AppTheme.colors.textSecondary
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                confirmRemoveDead = false
                                serverViewModel.removeUnreachable { n ->
                                    android.widget.Toast.makeText(context, context.getString(R.string.ui_removed_unreachable_nodes, n.toString()), android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.statusWarning),
                            modifier = Modifier.testTag("remove_unreachable_confirm")
                        ) { Text(stringResource(R.string.ui_remove), color = Color.Black, fontWeight = FontWeight.Bold) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmRemoveDead = false }) { Text(stringResource(R.string.ui_cancel), color = AppTheme.colors.primary) }
                    }
                )
            }

            if (confirmDedupe) {
                val context = androidx.compose.ui.platform.LocalContext.current
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirmDedupe = false },
                    containerColor = AppTheme.colors.surfaceElevated,
                    title = { Text(stringResource(R.string.ps_dedupe_title, duplicateCount), color = AppTheme.colors.textPrimary, fontWeight = FontWeight.Bold) },
                    text = {
                        Text(stringResource(R.string.ps_dedupe_body), color = AppTheme.colors.textSecondary)
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                confirmDedupe = false
                                serverViewModel.removeDuplicates { n ->
                                    android.widget.Toast.makeText(context, context.getString(R.string.ps_dedupe_done, n), android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.statusWarning),
                            modifier = Modifier.testTag("remove_duplicates_confirm")
                        ) { Text(stringResource(R.string.ui_remove), color = Color.Black, fontWeight = FontWeight.Bold) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDedupe = false }) { Text(stringResource(R.string.ui_cancel), color = AppTheme.colors.primary) }
                    }
                )
            }

            if (confirmDeleteFree) {
                val context = androidx.compose.ui.platform.LocalContext.current
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirmDeleteFree = false },
                    containerColor = AppTheme.colors.surfaceElevated,
                    icon = { Icon(Icons.Default.DeleteSweep, contentDescription = null, tint = AppTheme.colors.statusError) },
                    title = { Text(stringResource(R.string.ui_delete_all_free_configurations), color = AppTheme.colors.textPrimary, fontWeight = FontWeight.Bold) },
                    text = {
                        Text(
                            stringResource(R.string.ui_this_will_remove_all_downloaded),
                            color = AppTheme.colors.textSecondary
                        )
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                confirmDeleteFree = false
                                serverViewModel.deleteAllFree { n ->
                                    android.widget.Toast.makeText(context, context.getString(R.string.ui_deleted_free_configurations, n.toString()), android.widget.Toast.LENGTH_SHORT).show()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AppTheme.colors.statusError),
                            modifier = Modifier.testTag("delete_free_confirm")
                        ) { Text(stringResource(R.string.ui_delete_all), color = Color.Black, fontWeight = FontWeight.Bold) }
                    },
                    dismissButton = {
                        TextButton(onClick = { confirmDeleteFree = false }) { Text(stringResource(R.string.ui_cancel), color = AppTheme.colors.primary) }
                    }
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Search Bar & Filters (40dp high instead of the 56dp Material text field)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.foundation.text.BasicTextField(
                    value = searchQuery,
                    onValueChange = { serverViewModel.setSearchQuery(it) },
                    singleLine = true,
                    textStyle = androidx.compose.ui.text.TextStyle(color = AppTheme.colors.textPrimary, fontSize = 13.sp),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(AppTheme.colors.primary),
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .testTag("server_search_input"),
                    decorationBox = { inner ->
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(12.dp))
                                .background(AppTheme.colors.surfaceCard)
                                .border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(12.dp))
                                .padding(start = 10.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = null,
                                tint = AppTheme.colors.textMuted,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Box(modifier = Modifier.weight(1f)) {
                                if (searchQuery.isEmpty()) {
                                    Text(
                                        stringResource(R.string.ui_search_nodes_host_protocol),
                                        color = AppTheme.colors.textMuted,
                                        fontSize = 13.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                inner()
                            }
                            if (searchQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = { serverViewModel.setSearchQuery("") },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Clear,
                                        contentDescription = "Clear",
                                        tint = AppTheme.colors.textMuted,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                )

                Spacer(modifier = Modifier.width(8.dp))

                // Favorite Filter Toggle
                // Plain Box: IconButton would pad itself to 48dp and outgrow the 40dp search field.
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { serverViewModel.toggleFavoritesFilter() }
                        .background(
                            if (onlyFavorites) {
                                if (AppTheme.colors.isDark) Color(0xFF2E2410) else Color(0xFFFEF3C7)
                            } else AppTheme.colors.surfaceCard
                        )
                        .border(
                            1.dp,
                            if (onlyFavorites) AppTheme.colors.statusWarning.copy(alpha = 0.5f) else AppTheme.colors.borderSubtle,
                            RoundedCornerShape(12.dp)
                        )
                ) {
                    Icon(
                        imageVector = if (onlyFavorites) Icons.Default.Star else Icons.Outlined.StarBorder,
                        contentDescription = "Filter Favorites",
                        tint = if (onlyFavorites) AppTheme.colors.statusWarning else AppTheme.colors.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(modifier = Modifier.width(4.dp))

                // Sort Menu
                Box {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { showSortMenu = true }
                            .background(AppTheme.colors.surfaceCard)
                            .border(1.dp, AppTheme.colors.borderSubtle, RoundedCornerShape(12.dp))
                    ) {
                        Icon(
                            imageVector = Icons.Default.FilterList,
                            contentDescription = "Sort Options",
                            tint = AppTheme.colors.textSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    DropdownMenu(
                        expanded = showSortMenu,
                        onDismissRequest = { showSortMenu = false },
                        modifier = Modifier
                            .background(AppTheme.colors.surfaceCard)
                            .border(1.dp, AppTheme.colors.borderSubtle)
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_default_order), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.DEFAULT)
                                showSortMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ps_sort_best_here), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.BEST_HERE)
                                showSortMenu = false
                            },
                            modifier = Modifier.testTag("sort_best_here")
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(if (groupBySubscription) R.string.ps_ungroup_by_subscription else R.string.ps_group_by_subscription), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.toggleGroupBySubscription()
                                showSortMenu = false
                            },
                            modifier = Modifier.testTag("group_by_subscription")
                        )
                        if (duplicateCount > 0) DropdownMenuItem(
                            text = { Text(stringResource(R.string.ps_remove_duplicates, duplicateCount), color = AppTheme.colors.statusWarning) },
                            onClick = {
                                confirmDedupe = true
                                showSortMenu = false
                            },
                            modifier = Modifier.testTag("remove_duplicates")
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_highest_overall_score), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.SCORE)
                                showSortMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_lowest_latency_ping), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.LATENCY)
                                showSortMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_highest_download_speed), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.DOWNLOAD_SPEED)
                                showSortMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_highest_stability), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.STABILITY)
                                showSortMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_alphabetical_by_name), color = AppTheme.colors.textPrimary) },
                            onClick = {
                                serverViewModel.setSortOption(ServerSortOption.NAME)
                                showSortMenu = false
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Server List or Empty State
            if (serverList.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Outlined.Dns,
                            contentDescription = null,
                            tint = AppTheme.colors.textMuted,
                            modifier = Modifier.size(64.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = if (searchQuery.isNotBlank() || onlyFavorites) stringResource(R.string.ui_no_matching_nodes_found) else stringResource(R.string.ui_no_proxy_nodes_configured),
                            color = AppTheme.colors.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.ui_tap_universal_import_or_to),
                            color = AppTheme.colors.textSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 80.dp)
                ) {
                    val sections: List<Pair<String?, List<VlessProfile>>> = if (groupBySubscription) {
                        serverList.groupBy { p ->
                            val url = p.subscriptionUrl ?: p.sourceSubscription
                            if (url.isNullOrBlank()) addedByYou else subscriptionNames[url] ?: subscriptionLabel
                        }.toList()
                    } else listOf(null to serverList)
                    sections.forEach { (title, group) ->
                    if (title != null) item(key = "group_$title") {
                        val now = System.currentTimeMillis()
                        val workingIds = group.filter { com.example.vpn.health.ServerHealthBook.fresh(networkHealth[it.id], now)?.status ==
                            com.example.vpn.health.ServerHealthBook.Status.WORKING }.mapTo(HashSet()) { it.id }
                        val here = workingIds.size
                        val groupKey = group.firstNotNullOfOrNull { com.example.vpn.smart.SubscriptionGroup.key(it) }
                        val ctx = androidx.compose.ui.platform.LocalContext.current
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(if (here > 0) stringResource(R.string.ps_group_header_working, title, group.size, here) else stringResource(R.string.ps_group_header, title, group.size),
                                color = AppTheme.colors.textSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f))
                            if (groupKey != null && group.size > 1) {
                                Text(stringResource(R.string.ps_group_auto), color = AppTheme.colors.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clickable {
                                        val started = serverViewModel.autoConnectGroup(groupKey, group, workingIds)
                                        android.widget.Toast.makeText(ctx, ctx.getString(if (started) R.string.ps_group_auto_started else R.string.ps_group_auto_permission),
                                            android.widget.Toast.LENGTH_SHORT).show()
                                    }.padding(horizontal = 6.dp, vertical = 2.dp))
                            }
                        }
                    }
                    items(group, key = { it.id }) { profile ->
                        ServerItemCard(
                            networkHealth = networkHealth[profile.id],
                            profile = profile,
                            isSelected = profile.id == selectedProfileId,
                            isConnected = profile.id == selectedProfileId && connectionState.isConnected,
                            testingStatus = testingStates[profile.id],
                            onSelect = {
                                serverViewModel.selectServer(profile)
                            },
                            onConnectDirect = {
                                serverViewModel.selectServer(profile)
                            },
                            onToggleFavorite = {
                                serverViewModel.toggleFavorite(profile)
                            },
                            onTestPing = {
                                serverViewModel.pingServer(profile, com.example.vpn.ServerTester.PingMethod.REAL_DELAY)
                            },
                            onTcpPing = {
                                serverViewModel.pingServer(profile, com.example.vpn.ServerTester.PingMethod.TCP)
                            },
                            onDuplicate = {
                                serverViewModel.duplicateServer(profile)
                            },
                            onDelete = {
                                serverViewModel.deleteServer(profile.id)
                            },
                            onExportUri = {
                                serverViewModel.exportUri(it)
                            },
                            onShareOffline = { shareProfile = profile },
                            onEdit = if (profile.profileType == com.example.data.model.ProfileType.VLESS) {
                                { onNavigateToEditServer(profile.id) }
                            } else null
                        )
                    }
                    }
                }
            }
        }

        // Floating Action Button to Add Server
        FloatingActionButton(
            onClick = onNavigateToAddServer,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(20.dp)
                .testTag("add_server_fab"),
            containerColor = AppTheme.colors.primary,
            contentColor = AppTheme.colors.onPrimary,
            shape = CircleShape
        ) {
            Icon(
                imageVector = Icons.Default.Add,
                contentDescription = "Add Node",
                modifier = Modifier.size(28.dp)
            )
        }
    }

    shareProfile?.let { profile ->
        val context = androidx.compose.ui.platform.LocalContext.current
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        val allProfiles by androidx.compose.runtime.produceState(initialValue = serverList, profile) {
            value = com.example.RayApplication.instance.serverRepository.getAllProfilesOnce()
        }
        com.example.ui.share.ShareOfflineSheet(
            profile = profile,
            allProfiles = allProfiles,
            onCopy = { text ->
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(text))
                android.widget.Toast.makeText(context, context.getString(R.string.ui_copied), android.widget.Toast.LENGTH_SHORT).show()
            },
            onDismiss = { shareProfile = null }
        )
    }
}

/** The gold entry to the VIP section, first in the row. */
@Composable
private fun VipChip(onClick: () -> Unit) {
    val ink = androidx.compose.ui.graphics.Color(0xFF1A1205)
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                androidx.compose.ui.graphics.Brush.linearGradient(
                    listOf(androidx.compose.ui.graphics.Color(0xFFF7DFA0), androidx.compose.ui.graphics.Color(0xFFD4A651), androidx.compose.ui.graphics.Color(0xFF9C7230))
                )
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(imageVector = Icons.Default.WorkspacePremium, contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(6.dp))
        Text(text = "VIP", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold, color = ink)
    }
}

@Composable
private fun HubChip(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)),
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}
