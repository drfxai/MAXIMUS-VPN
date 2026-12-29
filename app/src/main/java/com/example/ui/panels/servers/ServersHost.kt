package com.example.ui.panels.servers

import androidx.compose.ui.res.stringResource
import com.example.R
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import com.example.panels.servers.ServerToolCatalog
import com.example.panels.servers.panel.HiddifyScripts

/** Toasts, haptics and panel reloads from [ServersViewModel] events. Call once while the Panels screen is shown. */
@Composable
internal fun ServersEffects(vm: ServersViewModel, onPanelsChanged: () -> Unit) {
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    LaunchedEffect(vm) {
        vm.events.collect { e ->
            when (e) {
                is ServersEvent.Message -> Toast.makeText(context, e.text, Toast.LENGTH_SHORT).show()
                ServersEvent.Success -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                ServersEvent.PanelsChanged -> onPanelsChanged()
            }
        }
    }
}

/** The Servers tab: My Servers list with live reachability. */
@Composable
internal fun ServersTabHost(vm: ServersViewModel, state: ServersState, onInstallCenter: () -> Unit, onTunnel: () -> Unit = {}) {
    LaunchedEffect(state.servers.size) { vm.refreshReach() }
    MyServersTab(vm.rows(), onAdd = { vm.openAdd() }, onOpen = vm::openDetail, onInstallCenter = onInstallCenter,
        tunnels = vm.tunnel.tabUi().tunnels.size, onTunnel = onTunnel)
}

/** The Tunnel tab: Maximus Tunnel between a server in Iran and one abroad. */
@Composable
internal fun TunnelTabHost(
    vm: ServersViewModel,
    state: ServersState,
    // Passed so the tab recomposes when a tunnel's status changes.
    @Suppress("UNUSED_PARAMETER") tunnelState: TunnelState,
    onServers: () -> Unit
) {
    LaunchedEffect(state.servers.size) { vm.tunnel.checkAll(); vm.tunnel.checkAllBackPack() }
    TunnelTab(vm.tunnel.tabUi(), TunnelActions(
        onSetup = { vm.tunnel.openSetup() },
        onOpen = vm.tunnel::openDetail,
        onAddServer = { onServers(); vm.openAdd() },
        onBackPack = { vm.tunnel.openBackPack() },
        onOpenBackPack = { id, role -> vm.tunnel.openBackPack(id, role) }
    ))
}

/** The Install tab: the tool catalog plus suggestions for the user's servers. */
@Composable
internal fun InstallTabHost(
    vm: ServersViewModel,
    @Suppress("UNUSED_PARAMETER") state: ServersState,
    onPsiphonServer: () -> Unit = {}
) {
    InstallCenterTab(
        tools = ServerToolCatalog.all,
        installedOn = vm.installedCounts(),
        advice = vm.advice(),
        onOpen = { if (it == ServerToolCatalog.MAXIMUS_TUNNEL) vm.tunnel.openSetup() else vm.openWizard(it) },
        onAdvice = { if (it.toolId == ServerToolCatalog.MAXIMUS_TUNNEL) vm.tunnel.openSetup() else vm.openWizard(it.toolId, it.serverId) },
        onPsiphonServer = onPsiphonServer
    )
}

private sealed interface Confirm {
    data class Uninstall(val serverId: String, val toolId: String) : Confirm
    data class UpdateHiddify(val serverId: String) : Confirm
    data class Remove(val serverId: String) : Confirm
    data class PasswordOff(val serverId: String) : Confirm
    data class RemoveTunnel(val iranId: String) : Confirm
    data class Reseed(val iranId: String) : Confirm
    data class DisableEch(val serverId: String) : Confirm
    data object RemoveBackPack : Confirm
    data class RestartTunnel(val iranId: String) : Confirm
    data class RestoreServerBackup(val serverId: String, val name: String) : Confirm
    data class DeleteServerBackup(val serverId: String, val name: String) : Confirm
}

/**
 * Full-screen pages over the Panels tabs (Add server, install wizard, server page).
 * Returns false when nothing is open so the caller draws its tabs.
 */
@Composable
internal fun ServersOverlay(
    vm: ServersViewModel,
    state: ServersState,
    onOpenPanel: (String) -> Unit,
    onInstallCenter: () -> Unit
): Boolean {
    val clipboard = LocalClipboardManager.current
    var regionHopServer by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    var quickHiddify by remember { mutableStateOf<String?>(null) }
    var telegramHiddify by remember { mutableStateOf<String?>(null) }
    var enableEch by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    val copy: (String) -> Unit = {
        clipboard.setText(AnnotatedString(it))
        Toast.makeText(context, context.getString(R.string.ui_copied), Toast.LENGTH_SHORT).show()
    }

    val tunnelState by vm.tunnel.state.collectAsState()
    if (tunnelState.route != TunnelRoute.None) {
        TunnelOverlay(vm, tunnelState, copy) { confirm = it }
    ConfirmHost(vm, confirm) { confirm = null }
        return true
    }

    when (val route = state.route) {
        ServersRoute.None -> return false
        ServersRoute.Add -> {
            BackHandler { vm.close() }
            AddServerScreen(state.add, AddServerActions(vm::changeAdd, vm::continueAdd, vm::trustAdd, vm::close))
        }
        ServersRoute.Wizard -> {
            val w = state.wizard ?: return false
            BackHandler { vm.wizardBack() }
            InstallWizardScreen(
                w,
                WizardActions(
                    onBack = vm::wizardBack,
                    onPickServer = vm::pickServer,
                    onChange = vm::changeWizard,
                    onNext = vm::wizardNext,
                    onRandomPort = vm::randomPort,
                    onCheckDns = vm::checkDns,
                    onProvisionDns = vm::provisionDns,
                    onInstall = vm::install,
                    onTest = vm::wizardTest,
                    onCopy = copy,
                    onOpenServer = vm::openServerFromWizard,
                    onDone = vm::close,
                    onRetry = vm::retry
                )
            )
        }
        is ServersRoute.Detail -> {
            val ui = vm.detailUi(route.id) ?: return false
            val id = route.id
            BackHandler { vm.close() }
            ServerDetailScreen(
                ui,
                ServerDetailActions(
                    onBack = vm::close,
                    onRegionHop = { regionHopServer = id },
                    onRefresh = { vm.refresh(id) },
                    onSignIn = { vm.openAdd(id) },
                    onKeyLogin = { vm.addKeyLogin(id) },
                    onPasswordLogin = { off -> if (off) confirm = Confirm.PasswordOff(id) else vm.setPasswordLogin(id, false) },
                    onTest = { vm.test(id, it) },
                    onRestart = { vm.restart(id, it) },
                    onLogs = { vm.logs(id, it) },
                    onRotatePort = { vm.rotatePort(id, it) },
                    onRotateKey = { vm.rotateKey(id, it) },
                    onOpenPanel = { toolId ->
                        if (toolId == ServerToolCatalog.HIDDIFY) {
                            vm.openHiddifyAdmin(id) { url ->
                                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    .onFailure {
                                        android.widget.Toast.makeText(context, context.getString(R.string.ui_could_not_open_hiddify_in), android.widget.Toast.LENGTH_LONG).show()
                                    }
                            }
                        } else vm.panelIdFor(id)?.let { pid -> vm.close(); onOpenPanel(pid) }
                    },
                    onBackup = { vm.backup(id, it) },
                    onUpdate = { confirm = Confirm.UpdateHiddify(id) },
                    onStart = { vm.setRunning(id, it, true) },
                    onStop = { vm.setRunning(id, it, false) },
                    onImportHiddify = { vm.importHiddify(id) },
                    onQuickHiddify = { quickHiddify = id },
                    onImportHiddifyConfigs = { vm.importSavedHiddify(id) },
                    onHiddifyTelegram = { telegramHiddify = id },
                    onManageHiddify = { vm.openHiddifyPanel(id) },
                    onDismissFound = { vm.dismissFound(id) },
                    onCopy = copy,
                    onUninstall = { confirm = Confirm.Uninstall(id, it) },
                    onInstall = { vm.openWizard(it, id) },
                    onInstallCenter = { vm.close(); onInstallCenter() },
                    onRemove = { confirm = Confirm.Remove(id) },
                    onOpenTunnel = { vm.tunnelIranIdFor(id)?.let { tid -> vm.close(); vm.tunnel.openDetail(tid) } },
                    onEnableEch = { enableEch = id to vm.echSuggestions() },
                    onRotateEch = { vm.rotateEch(id) },
                    onEchRotation = { vm.cycleEchRotation(id) },
                    onDisableEch = { confirm = Confirm.DisableEch(id) }
                )
            )
        }
        is ServersRoute.Hiddify -> {
            val id = route.id
            val server = state.servers.firstOrNull { it.id == id } ?: return false
            val hs by vm.hiddifyPanel.state.collectAsState()
            BackHandler { vm.closeHiddifyPanel() }
            HiddifyManageScreen(
                vm.hiddifyPanel, hs, server.displayName,
                panelVersion = server.facts?.hiddifyVersion?.ifBlank { null }
                    ?: server.tool(ServerToolCatalog.HIDDIFY)?.settings?.get(com.example.panels.servers.panel.HiddifyPanelProvider.K_VERSION),
                onBack = vm::closeHiddifyPanel,
                onOpenOfficial = {
                    vm.openHiddifyAdmin(id) { url ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                            .onFailure { Toast.makeText(context, context.getString(R.string.ui_could_not_open_hiddify_in), Toast.LENGTH_LONG).show() }
                    }
                },
                copy = copy
            )
        }
    }
    quickHiddify?.let { id -> HiddifyQuickDialog(vm, id, state.busy.isNotBlank()) { quickHiddify = null } }
    enableEch?.let { (id, suggestions) ->
        EnableEchDialog(suggestions, state.busy.isNotBlank(), state.busy, state.error,
            onConfirm = { outer, create -> vm.enableEch(id, outer, create) { enableEch = null } },
            onDismiss = { enableEch = null })
    }
    telegramHiddify?.let { id -> HiddifyTelegramDialog(vm, id, state.busy.isNotBlank(), copy) { telegramHiddify = null } }
    regionHopServer?.let { id ->
        com.example.ui.panels.RegionHopDialog(vm, state, id) { regionHopServer = null }
    }
    ConfirmHost(vm, confirm) { confirm = null }
    return true
}

@Composable
private fun TunnelOverlay(vm: ServersViewModel, st: TunnelState, copy: (String) -> Unit, ask: (Confirm) -> Unit) {
    val t = vm.tunnel
    when (val route = st.route) {
        TunnelRoute.None -> Unit
        TunnelRoute.Setup -> {
            val ui = st.setup ?: return
            BackHandler { t.back() }
            TunnelSetupScreen(ui, TunnelActions(
                onBack = t::back, onPickIran = t::pickIran, onPickAbroad = t::pickAbroad, onNext = t::next,
                onChange = t::change, onInstall = t::install, onRetry = t::retry, onDone = t::close,
                onOpenTunnel = t::openFromSetup, onTest = t::testSetup, onCopy = copy
            ))
        }
        is TunnelRoute.Detail -> {
            val id = route.iranId
            val ui = t.detailUi(id) ?: return
            BackHandler { t.close() }
            TunnelDetailScreen(ui, TunnelActions(
                onBack = t::close, onCheck = { t.check(id) }, onTest = { t.test(id) }, onCopy = copy,
                onReseed = { ask(Confirm.Reseed(id)) }, onRestart = { t.restart(id) }, onLogs = { t.logs(id) },
                onEdit = { t.openSetup(id) }, onRemove = { ask(Confirm.RemoveTunnel(id)) },
                onBackPack = { t.openBackPack(id) }, onDashboard = { t.openDashboard(id) }
            ))
        }
        is TunnelRoute.Dashboard -> {
            val id = route.iranId
            val dash by t.dashboard.state.collectAsState()
            val ui = t.detailUi(id) ?: return
            BackHandler { t.closeDashboard() }
            TunnelDashboardScreen(ui, dash, t.dashboard, DashActions(
                onBack = t::closeDashboard, onCheck = { t.check(id) }, onCopy = copy,
                onRestart = { ask(Confirm.RestartTunnel(id)) }, onReseed = { ask(Confirm.Reseed(id)) },
                onUpdate = { t.dashboard.close(); t.openSetup(id) }, onRemove = { ask(Confirm.RemoveTunnel(id)) },
                onTogglePath = { tr -> t.togglePath(id, tr) },
                onRestoreServerBackup = { sid, name -> ask(Confirm.RestoreServerBackup(sid, name)) },
                onDeleteServerBackup = { sid, name -> ask(Confirm.DeleteServerBackup(sid, name)) },
                onBackPack = { role -> t.dashboard.close(); t.openBackPack(id, role) },
                onReplace = { side, newId, removeOld -> t.replaceServer(id, side, newId, removeOld) }
            ))
        }
        TunnelRoute.BackPack -> {
            val ui = st.backpack ?: return
            BackHandler { t.closeBackPack() }
            BackPackScreen(ui, BackPackActions(
                onBack = t::closeBackPack, onChange = t::changeBackPack, onInstall = t::installBackPack,
                onCheck = { ui.iranId?.let { t.checkBackPack(it, ui.role) } }, onLogs = t::backPackLogs,
                onRemove = { ask(Confirm.RemoveBackPack) }
            ))
        }
    }
}

@Composable
private fun ConfirmHost(vm: ServersViewModel, confirm: Confirm?, dismiss: () -> Unit) {
    when (val c = confirm) {
        null -> Unit
        is Confirm.Uninstall -> ConfirmDialog(
            stringResource(R.string.ui_remove_2, toolTitle(c.toolId)),
            if (c.toolId == ServerToolCatalog.HIDDIFY) stringResource(R.string.ui_permanently_deletes_hiddify_services_its)
            else if (c.toolId in ServerToolCatalog.DNS_TUNNELS)
                stringResource(R.string.ui_permanently_stops_and_removes_this)
            else stringResource(R.string.ui_it_is_stopped_and_deleted),
            "Remove", { vm.uninstall(c.serverId, c.toolId) }, dismiss
        )
        is Confirm.UpdateHiddify -> ConfirmDialog(
            stringResource(R.string.ui_update_hiddify_to, HiddifyScripts.VERSION),
            "The app makes a backup on the server first, then runs Hiddify's official installer. The panel and its " +
                "configs are down while it runs, which can take 30 minutes.",
            "Update", { vm.updateHiddify(c.serverId) }, dismiss, Sv.Blue
        )
        is Confirm.Remove -> ConfirmDialog(
            stringResource(R.string.ui_forget_this_server_2),
            stringResource(R.string.ui_the_app_forgets_its_sign),
            "Forget", { vm.remove(c.serverId) }, dismiss
        )
        is Confirm.PasswordOff -> ConfirmDialog(
            stringResource(R.string.ui_turn_password_login_off),
            stringResource(R.string.ui_only_this_phone_s_key),
            "Turn off", { vm.setPasswordLogin(c.serverId, true) }, dismiss
        )
        is Confirm.RemoveTunnel -> ConfirmDialog(
            stringResource(R.string.ui_remove_this_tunnel),
            stringResource(R.string.ui_it_is_stopped_and_deleted_2),
            "Remove", { vm.tunnel.remove(c.iranId) }, dismiss
        )
        is Confirm.DisableEch -> ConfirmDialog(
            stringResource(R.string.ui_server_ech_turn_off_q),
            stringResource(R.string.ui_server_ech_turn_off_text),
            stringResource(R.string.ui_server_ech_off_action), { vm.disableEch(c.serverId) }, dismiss
        )
        Confirm.RemoveBackPack -> ConfirmDialog(
            stringResource(R.string.ui_bp_remove_q),
            stringResource(R.string.ui_bp_remove_sub),
            "Remove", { vm.tunnel.removeBackPack() }, dismiss
        )
        is Confirm.Reseed -> ConfirmDialog(
            stringResource(R.string.ui_move_the_ports_now),
            stringResource(R.string.ui_both_servers_switch_to_new),
            "Move", { vm.tunnel.reseed(c.iranId) }, dismiss
        )
        is Confirm.RestartTunnel -> ConfirmDialog(
            stringResource(R.string.tp_restart_q), stringResource(R.string.tp_restart_text),
            stringResource(R.string.ui_restart), { vm.tunnel.restart(c.iranId) }, dismiss, Sv.Blue
        )
        is Confirm.RestoreServerBackup -> ConfirmDialog(
            stringResource(R.string.tp_restore_server_q), stringResource(R.string.tp_restore_server_text, c.name),
            stringResource(R.string.tp_restore), { vm.tunnel.dashboard.restoreServerBackup(c.serverId, c.name) }, dismiss, Sv.Amber
        )
        is Confirm.DeleteServerBackup -> ConfirmDialog(
            stringResource(R.string.tp_delete_backup_q), c.name,
            stringResource(R.string.tp_delete), { vm.tunnel.dashboard.deleteServerBackup(c.serverId, c.name) }, dismiss
        )
    }
}

@Composable
private fun ConfirmDialog(title: String, text: String, action: String, onConfirm: () -> Unit, onDismiss: () -> Unit, actionColor: Color = Sv.Red) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Sv.Card,
        title = { Text(title, color = Sv.Text) },
        text = { Text(text, color = Sv.Muted) },
        confirmButton = { TextButton(onClick = { onConfirm(); onDismiss() }) { Text(action, color = actionColor) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel), color = Sv.Muted) } }
    )
}
