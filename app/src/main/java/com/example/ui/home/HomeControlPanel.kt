package com.example.ui.home

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
import com.example.vpn.antisanction.AiTrace
import com.example.vpn.antisanction.AntiSanctionChain
import com.example.vpn.antisanction.AntiSanctionStore

/** Where "رفع تحریم سریع" stands, as the panel's switch shows it. */
enum class AscStage { SETUP, READY, CONNECTING, ON }

/** One AI service's check through the clean exit, as its chip colours it (same rules as [AntiSanctionChain.marks]). */
enum class ServiceMark(val glyph: String) { OK("✓"), FAIL("✗"), UNKNOWN("?"), NO_DATA("⚠") }

/** What the routing half of the panel draws. [forced]: GOD MODE / GHOST RIDER send everything through the tunnel. */
data class RoutingUi(val current: HomeRouting, val forced: Boolean)

/**
 * What the anti-sanction half draws. [info] is the existing status line (path, exit) once set up; [stepsDone] the setup
 * progress (0..3) the ring shows; [services] ChatGPT, Claude, Gemini marks while it is the connected session, else null.
 */
data class AscUi(
    val stage: AscStage,
    val info: String,
    val failed: Boolean,
    val stepsDone: Int = if (stage == AscStage.SETUP) 0 else 3,
    val services: List<ServiceMark>? = null
)

interface HomePanelActions {
    fun chooseRouting(choice: HomeRouting) {}
    fun setAntiSanction(on: Boolean) {}
    /** Opens the setup wizard at [step] (0 intro / get key, 1 paste key, 2 connect and test); null: its own default. */
    fun openSetup(step: Int? = null) {}
}

object HomePanelPolicy {
    const val SETUP_STEPS = 3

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

    /**
     * Setup steps done, from the wizard's saved state: 1 = reached "get your free key", 2 = key saved, 3 = a session
     * through the clean exit came up once. Pure.
     */
    fun stepsDone(configured: Boolean, keyStepReached: Boolean, verified: Boolean): Int = when {
        !configured -> if (keyStepReached) 1 else 0
        !verified -> 2
        else -> SETUP_STEPS
    }

    /** The wizard step "Continue setup" opens: the first step not done yet. */
    fun wizardStep(stepsDone: Int): Int = stepsDone.coerceIn(0, SETUP_STEPS - 1)

    /** Per-service marks, the same rules as [AntiSanctionChain.marks]: "no data" turns every chip into a warning. Pure. */
    fun services(s: AntiSanctionChain.Status): List<ServiceMark> {
        fun mark(v: AiTrace.Verdict?, unchecked: ServiceMark = ServiceMark.FAIL) = when {
            s.dataOk == false -> ServiceMark.NO_DATA
            v == null -> unchecked
            v == AiTrace.Verdict.OK -> ServiceMark.OK
            else -> ServiceMark.FAIL
        }
        return listOf(mark(s.chatgpt), mark(s.claude), mark(s.gemini, unchecked = ServiceMark.UNKNOWN))
    }
}

/**
 * Home's one combined panel (design D, compact): routing (Global / Iran mode) as two chips on top, "رفع تحریم سریع"
 * (AntiSanctionChain) below with its setup progress ring, switch, AI service chips and setup button.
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
    var keyStepReached by remember { mutableStateOf(store.setupStep >= 1) }
    var verified by remember { mutableStateOf(store.verified || store.lastGood(null) != null) }
    var wizardStep by remember { mutableStateOf<Int?>(null) }
    var wizard by remember { mutableStateOf(false) }
    val status by AntiSanctionChain.status.collectAsState()
    val active = state.activeProfile?.id == AntiSanctionChain.PROFILE_ID && state.status != ConnectionStatus.DISCONNECTED
    val stage = HomePanelPolicy.stage(configured, active, state.isConnected)
    LaunchedEffect(stage) {
        if (stage == AscStage.ON && !verified) { store.verified = true; verified = true }
    }
    val asc = AscUi(
        stage = stage,
        info = antiSanctionStatusLine(context, configured, active, state, status, withMarks = stage != AscStage.ON),
        failed = status.phase == AntiSanctionChain.Phase.FAILED && !active,
        stepsDone = HomePanelPolicy.stepsDone(configured, keyStepReached, verified),
        services = if (stage == AscStage.ON) HomePanelPolicy.services(status) else null
    )
    val actions = remember(onChooseRouting, onConnect, onStop) {
        object : HomePanelActions {
            override fun chooseRouting(choice: HomeRouting) = onChooseRouting(choice)
            override fun setAntiSanction(on: Boolean) = if (on) onConnect() else onStop()
            override fun openSetup(step: Int?) { wizardStep = step; wizard = true }
        }
    }
    HomeControlPanelContent(HomePanelPolicy.routing(settings), asc, actions)
    if (wizard) AntiSanctionWizard(store, startStep = wizardStep, onDismiss = {
        keyStepReached = store.setupStep >= 1
        wizard = false
    }, onReady = { connectNow ->
        configured = store.subscriptionUrl != null
        keyStepReached = store.setupStep >= 1
        wizard = false
        if (connectNow && configured) onConnect()
    })
}

private val VioletDark = Color(0xFFA78BFA)
private val VioletLight = Color(0xFF7C3AED)
private val Gold = Color(0xFFFFCC33)
private val OnGold = Color(0xFF16130A)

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
        HorizontalDivider(color = c.borderSubtle, thickness = 1.dp, modifier = Modifier.padding(horizontal = 16.dp))
        AntiSanctionSection(asc, actions)
    }
}

@Composable
private fun RoutingSection(routing: RoutingUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 14.dp).testTag("home_routing_mode")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.home_routing_title).uppercase(), color = c.textSecondary, fontSize = 11.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp))
            if (!routing.forced) Text(stringResource(R.string.home_routing_tap_to_switch), color = c.textMuted,
                fontSize = 11.5.sp, maxLines = 1)
        }
        // Plain selectable boxes (no Material chip): CI's emulator (gfxstream/SwiftShader) died every time Home
        // came back with FilterChips on it (connection-workspace-ui, 2026-12-07); the same Home without them passed.
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(top = 10.dp).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val enabled = !routing.forced
            RouteChip(stringResource(R.string.home_routing_global), stringResource(R.string.home_routing_global_sub),
                stringResource(R.string.home_routing_global_hint), Icons.Outlined.Public, flag = false,
                selected = routing.current == HomeRouting.GLOBAL, enabled = enabled, tag = "home_routing_global",
                modifier = Modifier.weight(1f).fillMaxHeight()) { actions.chooseRouting(HomeRouting.GLOBAL) }
            RouteChip(stringResource(R.string.home_routing_iran), stringResource(R.string.home_routing_iran_sub),
                stringResource(R.string.home_routing_iran_hint), Icons.Outlined.Place, flag = true,
                selected = routing.current == HomeRouting.IRAN, enabled = enabled, tag = "home_routing_iran",
                modifier = Modifier.weight(1f).fillMaxHeight()) { actions.chooseRouting(HomeRouting.IRAN) }
        }
        if (routing.forced) Text(stringResource(R.string.home_routing_forced), color = c.textSecondary,
            fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun RouteChip(
    title: String, sub: String, hint: String, icon: ImageVector, flag: Boolean, selected: Boolean, enabled: Boolean,
    tag: String, modifier: Modifier, onClick: () -> Unit
) {
    val c = AppTheme.colors
    val shape = RoundedCornerShape(14.dp)
    val violet = if (c.isDark) VioletDark else VioletLight
    val border by animateColorAsState(if (selected) violet else c.borderMedium.copy(alpha = 0.7f), label = "routeBorder")
    val bg = if (selected) {
        if (c.isDark) Brush.linearGradient(listOf(Color(0xFF2A2045), Color(0xFF1A1530)))
        else Brush.linearGradient(listOf(Color(0xFFF3EEFF), Color(0xFFE9E1FE)))
    } else Brush.linearGradient(listOf(c.background, c.background))
    val fg = when {
        !enabled && !selected -> c.textMuted
        else -> c.textPrimary
    }
    Column(
        modifier.clip(shape).background(bg).border(if (selected) 1.5.dp else 1.dp, border, shape)
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = "$title. $hint" }
            .padding(horizontal = 12.dp, vertical = 10.dp).testTag(tag)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(title, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 3.dp)) {
            if (flag) {
                IranFlag()
                Spacer(Modifier.width(5.dp))
            }
            Text(sub, color = c.textSecondary, fontSize = 11.sp, lineHeight = 14.sp)
        }
    }
}

/** A small drawn flag (emoji flags are missing on some phones): green, white, red. */
@Composable
private fun IranFlag() {
    Column(Modifier.size(width = 14.dp, height = 10.dp).clip(RoundedCornerShape(2.dp))) {
        Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xFF239F40)))
        Box(Modifier.fillMaxWidth().weight(1f).background(Color.White))
        Box(Modifier.fillMaxWidth().weight(1f).background(Color(0xFFDA0000)))
    }
}

@Composable
private fun AntiSanctionSection(asc: AscUi, actions: HomePanelActions) {
    Column(Modifier.padding(16.dp).testTag("home_anti_sanction")) {
        AntiSanctionHeader(asc, actions)
        ServiceChips(asc.services)
        if (asc.stage != AscStage.SETUP) AntiSanctionInfo(asc, actions)
        if (asc.stepsDone < HomePanelPolicy.SETUP_STEPS) SetupButton(asc.stepsDone, actions)
    }
}

@Composable
private fun AntiSanctionHeader(asc: AscUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    val gold = if (c.isDark) Gold else c.statusWarning
    Row(verticalAlignment = Alignment.CenterVertically) {
        SetupRing(asc.stepsDone)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Bolt, null, tint = gold, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.asc_title), color = c.textPrimary, fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold)
            }
            Text(stringResource(R.string.asc_panel_sub), color = c.textSecondary, fontSize = 12.5.sp,
                lineHeight = 17.sp, modifier = Modifier.padding(top = 2.dp))
        }
        Spacer(Modifier.width(8.dp))
        AntiSanctionSwitch(asc.stage, actions)
    }
}

/** Setup progress: an arc per step done; full with a check once set up. */
@Composable
private fun SetupRing(done: Int) {
    val c = AppTheme.colors
    val complete = done >= HomePanelPolicy.SETUP_STEPS
    val gold = if (c.isDark) Gold else c.statusWarning
    val color = if (complete) c.statusConnected else gold
    val track = c.borderMedium.copy(alpha = 0.6f)
    val sweep by animateFloatAsState(done.coerceIn(0, HomePanelPolicy.SETUP_STEPS) / HomePanelPolicy.SETUP_STEPS.toFloat(),
        label = "setupRing")
    val description = stringResource(R.string.asc_setup_progress, done.coerceIn(0, HomePanelPolicy.SETUP_STEPS))
    Box(
        Modifier.size(44.dp).clearAndSetSemantics { contentDescription = description }.testTag("home_anti_sanction_ring"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(Modifier.fillMaxSize().padding(3.dp)) {
            val stroke = 4.5.dp.toPx()
            drawArc(track, 0f, 360f, useCenter = false, style = Stroke(stroke))
            // A dot at the start when nothing is done yet, as in the mockup.
            val angle = if (sweep <= 0.001f) 1f else 360f * sweep
            drawArc(color, -90f, angle, useCenter = false, style = Stroke(stroke, cap = StrokeCap.Round))
        }
        if (complete) Icon(Icons.Filled.Check, null, tint = color, modifier = Modifier.size(18.dp))
        else Text("$done/${HomePanelPolicy.SETUP_STEPS}", color = c.textPrimary, fontSize = 12.sp,
            fontWeight = FontWeight.ExtraBold, maxLines = 1)
    }
}

/** On = the anti-sanction profile is the session (connecting or connected); off until it is set up. */
@Composable
private fun AntiSanctionSwitch(stage: AscStage, actions: HomePanelActions) {
    val c = AppTheme.colors
    val title = stringResource(R.string.asc_title)
    val state = stringResource(when (stage) {
        AscStage.SETUP -> R.string.asc_chip_setup
        AscStage.READY -> R.string.asc_chip_ready
        AscStage.CONNECTING -> R.string.asc_chip_connecting
        AscStage.ON -> R.string.asc_chip_on
    })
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
        modifier = Modifier.semantics { contentDescription = title; stateDescription = state }
            .testTag("home_anti_sanction_switch")
    )
}

/** ChatGPT · Claude · Gemini · Other apps untouched; coloured by each service's check while it is the connected session. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ServiceChips(services: List<ServiceMark>?) {
    val names = listOf("ChatGPT", "Claude", "Gemini")
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("home_anti_sanction_services")
    ) {
        names.forEachIndexed { i, name -> ServiceChip(name, services?.getOrNull(i), "home_anti_sanction_service_$i") }
        ServiceChip(stringResource(R.string.asc_others_untouched), null, "home_anti_sanction_service_others")
    }
}

@Composable
private fun ServiceChip(label: String, mark: ServiceMark?, tag: String) {
    val c = AppTheme.colors
    val color = when (mark) {
        ServiceMark.OK -> c.statusConnected
        ServiceMark.FAIL -> c.statusError
        ServiceMark.NO_DATA -> c.statusWarning
        ServiceMark.UNKNOWN, null -> c.textSecondary
    }
    val bg = if (mark == null || mark == ServiceMark.UNKNOWN) c.surfaceCardHighlight else color.copy(alpha = 0.13f)
    Text(if (mark == null) label else "$label ${mark.glyph}", color = color, fontSize = 11.sp, maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(bg).padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag(tag))
}

@Composable
private fun SetupButton(done: Int, actions: HomePanelActions) {
    val shape = RoundedCornerShape(14.dp)
    val label = if (done <= 0) stringResource(R.string.asc_setup_cta)
    else stringResource(R.string.asc_setup_continue, done + 1)
    Box(
        Modifier.fillMaxWidth().padding(top = 14.dp).height(48.dp).clip(shape).background(Gold)
            .clickable(role = Role.Button) { actions.openSetup(HomePanelPolicy.wizardStep(done)) }
            .testTag("home_anti_sanction_setup"),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = OnGold, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 12.dp))
    }
}

/** Once set up: the existing status line (path · exit, or the failure reason) and "Change key". */
@Composable
private fun AntiSanctionInfo(asc: AscUi, actions: HomePanelActions) {
    val c = AppTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(asc.info, color = when {
            asc.stage == AscStage.ON && asc.services?.contains(ServiceMark.NO_DATA) == true -> c.statusWarning
            asc.stage == AscStage.ON -> c.statusConnected
            asc.failed -> c.statusError
            else -> c.textSecondary
        }, fontSize = 12.sp, textAlign = TextAlign.Start, modifier = Modifier.weight(1f).testTag("home_anti_sanction_status"))
        if (asc.stage == AscStage.READY) TextButton(onClick = { actions.openSetup(1) },
            modifier = Modifier.testTag("home_anti_sanction_change")) {
            Text(stringResource(R.string.asc_change), fontSize = 12.sp)
        }
    }
}
