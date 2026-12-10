package com.example.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.AppSettings
import com.example.data.model.ConnectionState
import com.example.data.model.ConnectionStatus
import com.example.ui.theme.AppTheme
import com.example.vpn.antisanction.AntiSanctionChain
import com.example.vpn.antisanction.AntiSanctionStore

/** Where "رفع تحریم سریع" stands, as the panel's chip and switch show it. */
enum class AscStage { SETUP, READY, CONNECTING, ON }

/** What the routing half of the panel draws. [forced]: GOD MODE / GHOST RIDER send everything through the tunnel. */
data class RoutingUi(val current: HomeRouting, val forced: Boolean)

/** What the anti-sanction half draws. [info] is the existing status line (path, exit, AI check) once set up. */
data class AscUi(val stage: AscStage, val info: String, val failed: Boolean)

interface HomePanelActions {
    fun chooseRouting(choice: HomeRouting) {}
    fun setAntiSanction(on: Boolean) {}
    fun openSetup() {}
}

object HomePanelPolicy {
    fun routing(settings: AppSettings): RoutingUi {
        val forced = HomeRoutingPolicy.forcedGlobal(settings)
        return RoutingUi(if (forced) HomeRouting.GLOBAL else HomeRoutingPolicy.of(settings.routingMode), forced)
    }

    /** The switch is "on" while the anti-sanction profile is the session (connecting or connected), as the old Disconnect button was shown. */
    fun stage(configured: Boolean, active: Boolean, connected: Boolean): AscStage = when {
        !configured -> AscStage.SETUP
        active && connected -> AscStage.ON
        active -> AscStage.CONNECTING
        else -> AscStage.READY
    }
}

/**
 * Home's one combined panel: routing (Global / Iran mode) on top, "رفع تحریم سریع" (AntiSanctionChain) below.
 * Same state and actions as the two cards it replaces; the switch is the old Connect / Disconnect.
 */
@Composable
fun HomeControlPanel(
    settings: AppSettings,
    state: ConnectionState,
    onChooseRouting: (HomeRouting) -> Unit,
    onConnect: () -> Unit,
    onStop: () -> Unit
) {
    val context = LocalContext.current
    val store = remember { AntiSanctionStore(context) }
    var configured by remember { mutableStateOf(store.subscriptionUrl != null) }
    var wizard by remember { mutableStateOf(false) }
    val status by AntiSanctionChain.status.collectAsState()
    val active = state.activeProfile?.id == AntiSanctionChain.PROFILE_ID && state.status != ConnectionStatus.DISCONNECTED
    val asc = AscUi(
        stage = HomePanelPolicy.stage(configured, active, state.isConnected),
        info = antiSanctionStatusLine(context, configured, active, state, status),
        failed = status.phase == AntiSanctionChain.Phase.FAILED && !active
    )
    val actions = remember(onChooseRouting, onConnect, onStop) {
        object : HomePanelActions {
            override fun chooseRouting(choice: HomeRouting) = onChooseRouting(choice)
            override fun setAntiSanction(on: Boolean) = if (on) onConnect() else onStop()
            override fun openSetup() { wizard = true }
        }
    }
    HomeControlPanelContent(HomePanelPolicy.routing(settings), asc, actions)
    if (wizard) AntiSanctionWizard(store, onDismiss = { wizard = false }, onReady = { connectNow ->
        configured = store.subscriptionUrl != null
        wizard = false
        if (connectNow && configured) onConnect()
    })
}

/** The panel drawn from plain values, so it can be shown and tested without a store or a tunnel. */
@Composable
fun HomeControlPanelContent(routing: RoutingUi, asc: AscUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier.fillMaxWidth().padding(top = 10.dp).clip(shape).background(c.surfaceCard)
            .border(1.dp, c.borderSubtle, shape).testTag("home_control_panel")
    ) {
        RoutingSection(routing, actions)
        HorizontalDivider(color = c.borderSubtle, thickness = 1.dp)
        AntiSanctionSection(asc, actions)
    }
}

@Composable
private fun RoutingSection(routing: RoutingUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    Column(Modifier.padding(16.dp).testTag("home_routing_mode")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.home_routing_title).uppercase(), color = c.textSecondary, fontSize = 11.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp))
            RoutingSegmented(routing, actions)
        }
        TrafficBar(routing)
        if (routing.forced) Text(stringResource(R.string.home_routing_forced), color = c.textSecondary,
            fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun RoutingSegmented(routing: RoutingUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    // Plain selectable pills (no Material chip): CI's emulator (gfxstream/SwiftShader) died every time Home
    // came back with FilterChips on it (connection-workspace-ui, 2026-12-07); the same Home without them passed.
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(c.background)
            .border(1.dp, c.borderSubtle, RoundedCornerShape(50)).padding(3.dp).selectableGroup()
    ) {
        Segment(stringResource(R.string.home_routing_global), Icons.Outlined.Public, routing.current == HomeRouting.GLOBAL,
            !routing.forced, "home_routing_global") { actions.chooseRouting(HomeRouting.GLOBAL) }
        Segment(stringResource(R.string.home_routing_iran), Icons.Outlined.Place, routing.current == HomeRouting.IRAN,
            !routing.forced, "home_routing_iran") { actions.chooseRouting(HomeRouting.IRAN) }
    }
}

@Composable
private fun Segment(label: String, icon: ImageVector, selected: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val c = AppTheme.colors
    val bg by animateColorAsState(if (selected) c.textPrimary else Color.Transparent, label = "segmentBg")
    val fg by animateColorAsState(when {
        selected -> c.background
        !enabled -> c.textMuted
        else -> c.textSecondary
    }, label = "segmentFg")
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(bg)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Global: one bar, all traffic through the VPN. Iran mode: a short "direct" part, the rest through the VPN. */
@Composable
private fun TrafficBar(routing: RoutingUi) {
    val c = AppTheme.colors
    val iran = routing.current == HomeRouting.IRAN
    val direct by animateFloatAsState(if (iran) 0.3f else 0f, label = "directShare")
    val hint = stringResource(if (iran) R.string.home_routing_iran_hint else R.string.home_routing_global_hint)
    Column(Modifier.padding(top = 14.dp).semantics { contentDescription = hint }.testTag("home_routing_traffic")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (iran) R.string.home_routing_direct else R.string.home_routing_vpn),
                color = c.textSecondary, fontSize = 12.sp)
            Spacer(Modifier.width(10.dp))
            Row(Modifier.weight(1f).height(6.dp)) {
                if (direct > 0.01f) {
                    Box(Modifier.weight(direct).height(6.dp).clip(RoundedCornerShape(50)).background(c.statusConnected))
                    Spacer(Modifier.width(3.dp))
                }
                Box(Modifier.weight(1f - direct).height(6.dp).clip(RoundedCornerShape(50)).background(c.primary))
            }
            Spacer(Modifier.width(10.dp))
            Text(stringResource(if (iran) R.string.home_routing_vpn else R.string.home_routing_traffic_all),
                color = c.textSecondary, fontSize = 12.sp)
        }
        if (iran) Text(stringResource(R.string.home_routing_iran_split), color = c.textSecondary, fontSize = 11.sp,
            modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun AntiSanctionSection(asc: AscUi, actions: HomePanelActions) {
    Column(Modifier.padding(16.dp).testTag("home_anti_sanction")) {
        AntiSanctionHeader(asc, actions)
        if (asc.stage == AscStage.SETUP) {
            SetupSteps()
            StartSetupButton(actions)
        } else {
            AntiSanctionInfo(asc, actions)
        }
    }
}

@Composable
private fun AntiSanctionHeader(asc: AscUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    val amber = c.statusWarning
    Row(verticalAlignment = Alignment.Top) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(amber.copy(alpha = 0.12f))
                .border(1.dp, amber.copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Filled.Bolt, null, tint = amber, modifier = Modifier.size(22.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.asc_title), color = c.textPrimary, fontSize = 15.sp,
                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                StageChip(asc.stage)
            }
            Text(stringResource(R.string.asc_panel_desc), color = c.textSecondary, fontSize = 12.5.sp,
                lineHeight = 17.sp, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.width(8.dp))
        AntiSanctionSwitch(asc.stage, actions)
    }
}

@Composable
private fun StageChip(stage: AscStage) {
    val c = AppTheme.colors
    val (label, color) = when (stage) {
        AscStage.SETUP -> R.string.asc_chip_setup to c.statusWarning
        AscStage.READY -> R.string.asc_chip_ready to c.primary
        AscStage.CONNECTING -> R.string.asc_chip_connecting to c.statusWarning
        AscStage.ON -> R.string.asc_chip_on to c.statusConnected
    }
    Text(stringResource(label), color = color, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 3.dp).testTag("home_anti_sanction_chip"))
}

/** On = the anti-sanction profile is the session (connecting or connected); off until it is set up. */
@Composable
private fun AntiSanctionSwitch(stage: AscStage, actions: HomePanelActions) {
    val c = AppTheme.colors
    val title = stringResource(R.string.asc_title)
    Switch(
        checked = stage == AscStage.ON || stage == AscStage.CONNECTING,
        onCheckedChange = { actions.setAntiSanction(it) },
        enabled = stage != AscStage.SETUP,
        colors = SwitchDefaults.colors(
            checkedTrackColor = c.statusWarning, checkedThumbColor = c.background,
            uncheckedTrackColor = c.surfacePill, uncheckedThumbColor = c.textSecondary, uncheckedBorderColor = c.borderMedium,
            disabledUncheckedTrackColor = c.surfaceCardHighlight, disabledUncheckedThumbColor = c.textFaint,
            disabledUncheckedBorderColor = c.borderSubtle
        ),
        modifier = Modifier.semantics { contentDescription = title }.testTag("home_anti_sanction_switch")
    )
}

@Composable
private fun SetupSteps() {
    // Same height for all three, so a title that wraps (Russian) does not leave the others short.
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(top = 14.dp)) {
        SetupStep(1, R.string.asc_step_key, current = true, modifier = Modifier.weight(1f).fillMaxHeight())
        SetupStep(2, R.string.asc_step_paste, current = false, modifier = Modifier.weight(1f).fillMaxHeight())
        SetupStep(3, R.string.asc_step_connect, current = false, modifier = Modifier.weight(1f).fillMaxHeight())
    }
}

@Composable
private fun SetupStep(n: Int, title: Int, current: Boolean, modifier: Modifier) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(12.dp)
    val border = if (current) c.statusWarning.copy(alpha = 0.55f) else Color.Transparent
    Column(
        modifier.clip(shape).background(if (current) c.statusWarning.copy(alpha = 0.10f) else c.surfaceCardHighlight)
            .border(1.dp, border, shape).padding(10.dp).testTag("home_anti_sanction_step_$n")
    ) {
        Text(stringResource(R.string.asc_step_label, n), color = c.textSecondary, fontSize = 11.sp, maxLines = 1)
        Text(stringResource(title), color = c.textPrimary, fontSize = 12.5.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun StartSetupButton(actions: HomePanelActions) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp).height(46.dp).clip(shape).border(1.5.dp, c.statusWarning, shape)
            .clickable(role = Role.Button) { actions.openSetup() }.testTag("home_anti_sanction_setup"),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically
    ) {
        Text(stringResource(R.string.asc_start_setup), color = c.statusWarning, fontSize = 14.5.sp,
            fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.width(6.dp))
        Icon(Icons.AutoMirrored.Filled.ArrowForward, null, tint = c.statusWarning, modifier = Modifier.size(18.dp))
    }
}

/** Once set up: the existing status line (path · exit · ChatGPT / Claude check) and "Change key". */
@Composable
private fun AntiSanctionInfo(asc: AscUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(asc.info, color = when {
            asc.stage == AscStage.ON -> c.statusConnected
            asc.failed -> c.statusError
            else -> c.textSecondary
        }, fontSize = 12.sp, textAlign = TextAlign.Start, modifier = Modifier.weight(1f).testTag("home_anti_sanction_status"))
        if (asc.stage == AscStage.READY) TextButton(onClick = { actions.openSetup() },
            modifier = Modifier.testTag("home_anti_sanction_change")) {
            Text(stringResource(R.string.asc_change), fontSize = 12.sp)
        }
    }
}
