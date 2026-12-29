package com.example.ui.vip

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.WorkspacePremium
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ui.freeconfigs.FreeConfigsUiState
import com.example.ui.freeconfigs.FreeNode
import com.example.ui.freeconfigs.NodeHealth
import com.example.ui.vip.VipFormat.CardState
import java.util.Locale

/** Everything the VIP screen can ask for; the screen itself holds no state beyond what is on screen. */
class VipActions(
    val onBack: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onTestAll: () -> Unit = {},
    val onStopTest: () -> Unit = {},
    val onConnect: (FreeNode) -> Unit = {},
    val onDisconnect: () -> Unit = {},
    val onDismissMessage: () -> Unit = {},
    /** An activation code, or a recovery code (MXR-…) that moves an account to this phone. */
    val onSubmitCode: (String) -> Unit = {},
    /** Remove one of the account's other devices by id. */
    val onRemoveDevice: (String) -> Unit = {},
    /** Reload the device list and the live store (the buy panel opening). */
    val onRefreshAccount: () -> Unit = {},
    /** Create an in-app purchase order for a plan id and payment method. */
    val onBuy: (String, String) -> Unit = { _, _ -> },
    /** Create a gift order for a friend (one-time code, valid 30 days). */
    /** Gift order; recipient account id is optional (empty = shareable one-time code). */
    val onBuyGift: (String, String, String) -> Unit = { _, _, _ -> },
    /** Claim the current order with the payment's transaction hash. */
    val onClaimOrder: (String) -> Unit = {},
    /** "اتصال اولیه": fetch the VIP list once through the bootstrap connection (only offered when it can run). */
    val onBootstrap: () -> Unit = {},
    /** The one-time 72-hour test (POST /vip/trial). */
    val onClaimTrial: () -> Unit = {},
    /** The map's World / Europe / America chips. */
    val onMapRegion: (VipMapRegion) -> Unit = {}
)

@Composable
internal fun rememberVipLocale(): Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()

private val MAP_HEIGHT = 336.dp
private val PEEK_HEIGHT = 88.dp

/**
 * The VIP tab: a map of the server locations, two columns of location cards, the floating "Connect VIP" button
 * and the gold VIP card as a bottom sheet (collapsed strip, full card when opened).
 */
@Composable
fun VipContent(state: VipUiState, c: VipPalette, actions: VipActions, initialSheetOpen: Boolean = false) {
    val locale = rememberVipLocale()
    val persian = locale.language == "fa"
    val listState = rememberLazyListState()
    var sheetOpen by rememberSaveable { mutableStateOf(initialSheetOpen) }
    var fabShown by remember { mutableStateOf(true) }
    val hideOnScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -4f) fabShown = false else if (available.y > 4f) fabShown = true
                return Offset.Zero
            }
        }
    }
    val density = LocalDensity.current
    val collapsedBar by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > with(density) { 240.dp.toPx() } }
    }

    Box(Modifier.fillMaxSize().background(c.bg).nestedScroll(hideOnScroll)) {
        if (c.dark) Box(
            Modifier.fillMaxWidth().height(320.dp).background(
                Brush.radialGradient(listOf(c.gold.copy(alpha = 0.14f), Color.Transparent))
            )
        )
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = PEEK_HEIGHT + 56.dp + 40.dp)
        ) {
            if (state.testing) {
                item(key = "bar") { AppBar(c, solid = true, onBack = actions.onBack) }
                item(key = "stats") { StatsChips(c, state, persian) }
                item(key = "test") { TestPanel(c, state, persian, actions.onStopTest) }
            } else {
                item(key = "map") { MapHero(c, state, persian, locale, actions) }
            }
            // With no servers on the phone the real reason of the last failed refresh is shown above the empty
            // state too, never hidden behind the help card.
            if (state.total == 0 && !state.syncing && !state.loading) {
                (state.message ?: state.syncError)?.let { m -> item(key = "empty-reason") { Message(c, m, actions.onDismissMessage) } }
            }
            when {
                state.total == 0 && (state.syncing || state.loading) -> item(key = "empty") {
                    EmptyCard(c, stringResource(R.string.ui_opening_vip), stringResource(R.string.ui_getting_the_vip_servers), busy = true)
                }
                // No servers and every VIP address failed: the first-connection offer or the Telegram help, never a blank list.
                state.total == 0 && state.emptyStep == com.example.vpn.subscription.VipBootstrap.Step.OFFER_BOOTSTRAP -> item(key = "empty") {
                    EmptyCard(
                        c, stringResource(R.string.vip_list_unreachable_title), stringResource(R.string.vip_bootstrap_body),
                        action = stringResource(R.string.vip_bootstrap_action), onAction = actions.onBootstrap
                    )
                }
                state.total == 0 && state.emptyStep == com.example.vpn.subscription.VipBootstrap.Step.HELP -> item(key = "empty") {
                    HelpCard(c, state.telegramUrl, onCode = { sheetOpen = true }, onRetry = actions.onRefresh)
                }
                state.total == 0 -> item(key = "empty") {
                    EmptyCard(
                        c, stringResource(R.string.ui_no_vip_servers_yet),
                        state.syncError?.let { stringResource(R.string.vip_list_download_failed, it) } ?: stringResource(R.string.vip_servers_appear),
                        action = stringResource(R.string.ui_try_again), onAction = actions.onRefresh
                    )
                }
                else -> {
                    if (!state.testing) item(key = "section") { SectionRow(c, state, persian, locale, actions) }
                    if (!state.testing && state.account.trialOffered) item(key = "trial") {
                        TrialBanner(c, state.account.store?.trial3Hours ?: 72, persian) { sheetOpen = true }
                    }
                    state.message?.let { m -> item(key = "message") { Message(c, m, actions.onDismissMessage) } }
                    items(state.rows.chunked(2), key = { row -> row.first().profile.id }) { row ->
                        Row(Modifier.padding(horizontal = 20.dp, vertical = 4.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { node ->
                                LocationCard(node, VipFormat.cardState(node, state), c, persian, locale, Modifier.weight(1f)) { actions.onConnect(node) }
                            }
                            if (row.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        AnimatedVisibility(!state.testing && collapsedBar, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
            AppBar(c, solid = true, onBack = actions.onBack)
        }

        // A fade behind the floating button so cards do not show through it.
        Box(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(PEEK_HEIGHT + 120.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, c.bg.copy(alpha = 0.92f), c.bg)))
        )

        val fabWanted = !state.testing && (state.connectedHere || state.connectingHere || state.best != null)
        AnimatedVisibility(
            fabWanted && (fabShown || state.connectedHere),
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = PEEK_HEIGHT + 16.dp),
            enter = slideInVertically { it / 2 } + fadeIn(), exit = slideOutVertically { it / 2 } + fadeOut()
        ) {
            ConnectFab(c, state, persian, actions)
        }

        AccountPeek(c, state.account, persian, Modifier.align(Alignment.BottomCenter)) { sheetOpen = true }
    }

    if (sheetOpen) AccountSheet(c, state.account, persian, actions) { sheetOpen = false }
}

// ---------------------------------------------------------------- small parts

@Composable
internal fun VText(
    text: String, color: Color, size: TextUnit, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier,
    maxLines: Int = 1, lineHeight: TextUnit = TextUnit.Unspecified, letterSpacing: TextUnit = 0.sp,
    family: FontFamily? = null, align: TextAlign? = null
) = Text(
    text, modifier, color = color, fontSize = size, fontWeight = weight, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
    lineHeight = lineHeight, letterSpacing = letterSpacing, fontFamily = family, textAlign = align
)

@Composable
internal fun VText(text: AnnotatedString, color: Color, size: TextUnit, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier) =
    Text(text, modifier, color = color, fontSize = size, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)

/** The 4-dp round separator used instead of "·", which reads as a Persian zero next to Persian digits. */
@Composable
internal fun Dot(color: Color, modifier: Modifier = Modifier) =
    Box(modifier.padding(horizontal = 6.dp).size(4.dp).clip(CircleShape).background(color.copy(alpha = color.alpha * 0.55f)))

/** Forces left-to-right for numbers, times and codes inside right-to-left text. */
@Composable
internal fun Ltr(content: @Composable () -> Unit) = CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr, content = content)

private val GrayscalePaint = Paint().apply { colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0.15f) }) }

@Composable
internal fun Flag(country: String?, c: VipPalette, gray: Boolean = false, width: Dp = 28.dp, height: Dp = 20.dp) {
    val flag = FreeConfigsUiState.flagOf(country)
    Box(
        Modifier.size(width, height).clip(VipShapes.flag).background(c.surface2)
            .then(if (gray) Modifier.drawWithContent {
                drawIntoCanvas { canvas ->
                    canvas.saveLayer(size.toRect(), GrayscalePaint)
                    drawContent()
                    canvas.restore()
                }
            } else Modifier),
        contentAlignment = Alignment.Center
    ) {
        if (flag != null) Text(flag, fontSize = (height.value * 1.3f).sp, maxLines = 1, modifier = Modifier.wrapContentSize(unbounded = true))
        else Icon(Icons.Rounded.WorkspacePremium, null, tint = c.goldText, modifier = Modifier.size(14.dp))
    }
}

@Composable
private fun RoundIcon(c: VipPalette, icon: ImageVector, description: String, busy: Boolean = false, translucent: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.minimumInteractiveComponentSize().size(40.dp).clip(CircleShape)
            .background(if (translucent) c.surface2.copy(alpha = 0.72f) else c.surface2)
            .clickable(enabled = !busy, onClickLabel = description, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(18.dp), color = c.gold, strokeWidth = 2.dp)
        else Icon(icon, description, tint = c.text1, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun TonalPill(c: VipPalette, icon: ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.minimumInteractiveComponentSize().height(40.dp).clip(VipShapes.chip).background(c.surface2)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = c.goldText, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        VText(label, c.text1, 13.sp, FontWeight.Bold)
    }
}

// ---------------------------------------------------------------- top

@Composable
private fun AppBar(c: VipPalette, solid: Boolean, onBack: () -> Unit, trailing: (@Composable () -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().then(if (solid) Modifier.background(c.bg) else Modifier).statusBarsPadding()
            .padding(start = 12.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RoundIcon(c, Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.vip_back), translucent = !solid, onClick = onBack)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f, fill = trailing == null)) {
            VText("MAXIMUS VIP", c.goldText, 11.sp, FontWeight.Bold, letterSpacing = 2.sp)
            VText(stringResource(R.string.vip_locations_title), c.text1, 20.sp, FontWeight.ExtraBold, lineHeight = 28.sp)
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

/** World / Europe / America: which part of the world the map frames. */
@Composable
private fun RegionChips(c: VipPalette, selected: VipMapRegion, onSelect: (VipMapRegion) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        listOf(
            VipMapRegion.WORLD to R.string.vip_map_world,
            VipMapRegion.EUROPE to R.string.vip_map_europe,
            VipMapRegion.AMERICA to R.string.vip_map_america
        ).forEach { (region, label) ->
            val on = region == selected
            Box(
                Modifier.height(32.dp).clip(VipShapes.chip)
                    .then(if (on) Modifier.background(c.goldCta) else Modifier.background(c.surface1.copy(alpha = 0.85f)))
                    .clickable(role = Role.Button) { onSelect(region) }
                    .semantics { this.selected = on }
                    .padding(horizontal = 11.dp),
                contentAlignment = Alignment.Center
            ) { VText(stringResource(label), if (on) c.onGold else c.text2, 12.sp, if (on) FontWeight.ExtraBold else FontWeight.SemiBold) }
        }
    }
}

@Composable
private fun MapHero(c: VipPalette, state: VipUiState, persian: Boolean, locale: Locale, actions: VipActions) {
    Box(Modifier.fillMaxWidth().height(MAP_HEIGHT).clipToBounds()) {
        VipMapCanvas(state, c, persian, locale)
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to c.bg.copy(alpha = 0.88f), 0.33f to c.bg.copy(alpha = 0f), 0.69f to c.bg.copy(alpha = 0f), 1f to c.bg
                )
            )
        )
        AppBar(c, solid = false, onBack = actions.onBack) { RegionChips(c, state.mapRegion, actions.onMapRegion) }
        val node = state.connectedNode
        if (state.connectedHere && node != null) ConnectedBanner(c, node, state.connectedSeconds, persian, locale, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun ConnectedBanner(c: VipPalette, node: FreeNode, seconds: Long, persian: Boolean, locale: Locale, modifier: Modifier) {
    Row(
        modifier.padding(horizontal = 20.dp, vertical = 4.dp).fillMaxWidth().height(56.dp).clip(VipShapes.card)
            .background(c.surface1.copy(alpha = 0.94f)).border(1.dp, c.success.copy(alpha = 0.35f), VipShapes.card)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Flag(node.country, c)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val country = VipFormat.countryName(node.country, locale) ?: "VIP"
                VText(stringResource(R.string.vip_connected_to, country), c.text1, 13.sp, FontWeight.ExtraBold, Modifier.weight(1f, fill = false))
                val server = VipFormat.serverLabel(node.profile.name)
                if (server.isNotEmpty()) {
                    Dot(c.text2)
                    VText(server, c.text1, 13.sp, FontWeight.SemiBold, Modifier.weight(1f, fill = false))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                VText(VipFormat.protocolTag(node), c.text2, 12.sp)
                Dot(c.text2)
                VText(stringResource(if (node.secureLabel() != null) R.string.vip_encryption_on else R.string.vip_unencrypted), c.text2, 12.sp)
            }
        }
        Spacer(Modifier.width(8.dp))
        Ltr { VText(VipFormat.duration(seconds, persian), c.success, 13.sp, FontWeight.Bold) }
    }
}

@Composable
private fun SectionRow(c: VipPalette, state: VipUiState, persian: Boolean, locale: Locale, actions: VipActions) {
    val tested = state.nodes.any { it.health != NodeHealth.QUEUED }
    val best = state.best
    Row(Modifier.padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 8.dp).fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (tested && state.online.isNotEmpty()) c.success else c.text3))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            VText(
                if (state.countryCount > 0) stringResource(R.string.vip_servers_countries, VipFormat.num(state.total, persian), VipFormat.num(state.countryCount, persian))
                else stringResource(R.string.vip_stat_servers, VipFormat.num(state.total, persian)),
                c.text1, 14.sp, FontWeight.Bold
            )
            val ms = best?.latencyMs
            when {
                best != null && ms != null -> {
                    val where = VipFormat.countryName(best.country, locale) ?: VipFormat.serverLabel(best.profile.name)
                    val fastest = stringResource(R.string.vip_fastest_line, where)
                    VText(
                        androidx.compose.ui.text.buildAnnotatedString {
                            append(fastest)
                            append(" ")
                            append(latencyText(ms, persian, if (VipFormat.tier(ms) == VipFormat.Tier.SLOW) c.warning else c.success))
                        },
                        c.text2, 12.sp
                    )
                }
                tested -> VText(stringResource(R.string.vip_online_of, VipFormat.num(state.online.size, persian), VipFormat.num(state.total, persian)), c.text2, 12.sp)
                else -> VText(stringResource(R.string.vip_servers_untested, VipFormat.num(state.total, persian)), c.text2, 12.sp)
            }
        }
        RoundIcon(c, Icons.Rounded.Sync, stringResource(R.string.vip_refresh), busy = state.syncing, onClick = actions.onRefresh)
        Spacer(Modifier.width(4.dp))
        TonalPill(c, Icons.Rounded.Speed, stringResource(R.string.vip_test_all), onClick = actions.onTestAll)
    }
}

/** "Try VIP free for 72 hours": shown while the server offers the one-time test and this account has not had it. */
@Composable
private fun TrialBanner(c: VipPalette, hours: Int, persian: Boolean, onOpen: () -> Unit) {
    Row(
        Modifier.padding(horizontal = 20.dp, vertical = 4.dp).fillMaxWidth().clip(VipShapes.card)
            .background(Brush.horizontalGradient(listOf(c.gold.copy(alpha = 0.18f), c.surface1)))
            .border(1.dp, c.gold.copy(alpha = 0.55f), VipShapes.card)
            .clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(36.dp).clip(CircleShape).background(c.goldCta), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.Bolt, null, tint = c.onGold, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            VText(stringResource(R.string.vip_trial_banner, VipFormat.num(hours, persian)), c.text1, 14.sp, FontWeight.ExtraBold)
            VText(stringResource(R.string.vip_trial_banner_sub), c.goldText, 12.sp, FontWeight.SemiBold)
        }
    }
}

@Composable
private fun StatsChips(c: VipPalette, state: VipUiState, persian: Boolean) {
    Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        StatChip(c, stringResource(R.string.vip_stat_servers, VipFormat.num(state.total, persian))) {
            Icon(Icons.Rounded.Dns, null, tint = c.text2, modifier = Modifier.size(14.dp))
        }
        StatChip(c, stringResource(R.string.vip_stat_online, VipFormat.num(state.online.size, persian))) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(c.success))
        }
        StatChip(c, stringResource(R.string.vip_stat_encrypted, VipFormat.num(state.encrypted, persian))) {
            Icon(Icons.Rounded.Lock, null, tint = c.goldText, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun StatChip(c: VipPalette, label: String, icon: @Composable () -> Unit) {
    Row(
        Modifier.height(32.dp).clip(RoundedCornerShape(16.dp)).background(c.surface2).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        icon()
        Spacer(Modifier.width(6.dp))
        VText(label, c.text1, 12.sp, FontWeight.SemiBold)
    }
}

@Composable
private fun TestPanel(c: VipPalette, state: VipUiState, persian: Boolean, onStop: () -> Unit) {
    val total = state.testTotal.coerceAtLeast(1)
    val done = state.testDone.coerceIn(0, total)
    Column(
        Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth().clip(VipShapes.card).background(c.surface1)
            .border(1.dp, c.gold.copy(alpha = 0.35f), VipShapes.card).padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), color = c.gold, strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            VText(stringResource(R.string.vip_test_all_servers), c.text1, 14.sp, FontWeight.Bold, Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(6.dp))
            VText(stringResource(R.string.vip_x_of_y, VipFormat.num(done, persian), VipFormat.num(state.testTotal, persian)), c.goldText, 14.sp, FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            Row(
                Modifier.minimumInteractiveComponentSize().height(40.dp).clip(VipShapes.chip).background(c.surface2)
                    .clickable(role = Role.Button, onClick = onStop).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Stop, null, tint = c.text1, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                VText(stringResource(R.string.vip_stop), c.text1, 13.sp, FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(c.surface3)) {
            // Fills from the start edge, so right to left in Persian.
            Box(Modifier.fillMaxWidth(done / total.toFloat()).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(c.gold))
        }
        if (state.lastUpdated > 0L) {
            Spacer(Modifier.height(8.dp))
            Row {
                VText(stringResource(R.string.vip_last_update, VipFormat.clock(state.lastUpdated, persian)), c.text3, 12.sp, modifier = Modifier.weight(1f))
                VText(stringResource(R.string.vip_next_update, VipFormat.clock(state.nextUpdate, persian)), c.text3, 12.sp)
            }
        }
    }
}

// ---------------------------------------------------------------- cards

@Composable
private fun LocationCard(node: FreeNode, cs: CardState, c: VipPalette, persian: Boolean, locale: Locale, modifier: Modifier, onClick: () -> Unit) {
    val muted = cs == CardState.WAITING || cs == CardState.OFFLINE
    val bg = when {
        cs == CardState.CONNECTED -> c.successBg
        muted -> c.sunken
        else -> c.surface1
    }
    val border = when (cs) {
        CardState.CONNECTED -> BorderStroke(1.5.dp, c.success)
        CardState.TESTING -> BorderStroke(1.5.dp, c.gold)
        CardState.WAITING, CardState.OFFLINE -> BorderStroke(1.dp, c.surface3)
        else -> BorderStroke(1.dp, c.gold.copy(alpha = 0.18f))
    }
    val country = VipFormat.countryName(node.country, locale) ?: node.country ?: "VIP"
    val server = VipFormat.serverLabel(node.profile.name)
    Box(
        modifier.heightIn(min = 96.dp).clip(VipShapes.card).background(bg)
            .then(if (border != null) Modifier.border(border, VipShapes.card) else Modifier)
            .clickable(onClickLabel = stringResource(R.string.vip_connect_title), role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {}
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Flag(node.country, c, gray = cs == CardState.OFFLINE)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    VText(country, c.text1, 14.sp, FontWeight.ExtraBold, lineHeight = 20.sp)
                    if (server.isNotEmpty()) VText(server, c.text2, 12.sp, lineHeight = 18.sp)
                }
                when (cs) {
                    CardState.CONNECTED -> Badge(stringResource(R.string.vip_connected_badge), c.success, Color(0xFF06210F), Icons.Rounded.Check)
                    CardState.TESTING -> Badge(stringResource(R.string.vip_testing_badge), c.gold.copy(alpha = 0.16f), c.goldText)
                    else -> Unit
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                ProtocolTag(node, c)
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.End) {
                    val ms = node.latencyMs
                    val tierColor = if (VipFormat.tier(ms) == VipFormat.Tier.SLOW) c.warning else c.success
                    when (cs) {
                        CardState.ONLINE, CardState.CONNECTED ->
                            if (ms != null) VText(latencyText(ms, persian, tierColor), tierColor, 13.sp, FontWeight.Bold)
                            else VText("—", c.text2, 13.sp, FontWeight.Bold)
                        CardState.TESTING -> CircularProgressIndicator(Modifier.size(14.dp), color = c.gold, strokeWidth = 2.dp)
                        CardState.WAITING -> VText(stringResource(R.string.vip_waiting), c.text2, 13.sp, FontWeight.SemiBold)
                        CardState.UNTESTED -> VText(stringResource(R.string.vip_not_tested), c.text3, 12.sp, FontWeight.SemiBold)
                        CardState.OFFLINE -> VText(stringResource(R.string.vip_offline), c.error, 13.sp, FontWeight.Bold)
                    }
                    Spacer(Modifier.height(4.dp))
                    val lit = if (cs == CardState.ONLINE || cs == CardState.CONNECTED) VipFormat.segments(ms) else 0
                    LatencyBar(lit, tierColor, c.surface3)
                }
            }
        }
        if (cs == CardState.TESTING) {
            LinearProgressIndicator(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp), color = c.gold, trackColor = Color.Transparent
            )
        }
    }
}

@Composable
private fun Badge(text: String, bg: Color, fg: Color, icon: ImageVector? = null) {
    Row(Modifier.height(22.dp).clip(VipShapes.pill).background(bg).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(12.dp))
            Spacer(Modifier.width(3.dp))
        }
        VText(text, fg, 11.sp, FontWeight.Bold)
    }
}

/** Five 10x4 segments; the lit ones in the health colour. */
@Composable
internal fun LatencyBar(lit: Int, color: Color, empty: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(5) { i -> Box(Modifier.size(10.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(if (i < lit) color else empty)) }
    }
}

@Composable
private fun ProtocolTag(node: FreeNode, c: VipPalette) {
    val tag = VipFormat.protocolTag(node)
    val secure = node.secureLabel() != null
    val icon = when {
        tag == "Hysteria2" || tag == "TUIC" -> Icons.Rounded.Bolt
        tag == "WireGuard" -> Icons.Rounded.VpnKey
        node.secureLabel() == "REALITY" -> Icons.Rounded.Shield
        !secure -> Icons.Rounded.WarningAmber
        else -> Icons.Rounded.Lock
    }
    Row(Modifier.height(24.dp).clip(VipShapes.tag).background(c.surface2).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (secure) c.goldText else c.warning, modifier = Modifier.size(12.dp))
        Spacer(Modifier.width(4.dp))
        VText(tag, c.text1, 11.sp, FontWeight.Bold)
    }
}

// ---------------------------------------------------------------- connect

@Composable
private fun ConnectFab(c: VipPalette, state: VipUiState, persian: Boolean, actions: VipActions) {
    when {
        state.connectedHere -> Row(Modifier.padding(horizontal = 20.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).height(56.dp).clip(VipShapes.fab).background(c.successBg).border(1.dp, c.success.copy(alpha = 0.6f), VipShapes.fab)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center
            ) {
                Icon(Icons.Rounded.Shield, null, tint = c.success, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                VText(stringResource(R.string.vip_protected), c.success, 16.sp, FontWeight.ExtraBold, Modifier.weight(1f, fill = false))
                val ping = state.connectedPingMs ?: state.connectedNode?.latencyMs
                if (ping != null) {
                    Dot(c.success)
                    VText(latencyText(ping, persian, c.success), c.success, 13.sp, FontWeight.Bold)
                }
            }
            Spacer(Modifier.width(8.dp))
            Row(
                Modifier.height(56.dp).clip(VipShapes.fab).background(c.errorBg).border(1.dp, c.error.copy(alpha = 0.4f), VipShapes.fab)
                    .clickable(role = Role.Button, onClick = actions.onDisconnect).padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.PowerSettingsNew, null, tint = c.error, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                VText(stringResource(R.string.vip_disconnect), c.error, 15.sp, FontWeight.ExtraBold)
            }
        }
        state.connectingHere -> Row(
            Modifier.height(56.dp).clip(VipShapes.fab).background(c.goldCta).padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(Modifier.size(18.dp), color = c.onGold, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            VText(stringResource(R.string.vip_connecting), c.onGold, 16.sp, FontWeight.ExtraBold)
        }
        else -> {
            val best = state.best ?: return
            Row(
                Modifier.height(56.dp).clip(VipShapes.fab).background(c.goldCta)
                    .clickable(role = Role.Button) { actions.onConnect(best) }.padding(horizontal = 24.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Rounded.Bolt, null, tint = c.onGold, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                VText(stringResource(R.string.vip_connect_title), c.onGold, 16.sp, FontWeight.ExtraBold)
                Dot(c.onGold)
                VText(stringResource(R.string.vip_connect_fastest), c.onGold.copy(alpha = 0.78f), 13.sp, FontWeight.SemiBold)
            }
        }
    }
}

// ---------------------------------------------------------------- notes

@Composable
private fun Message(c: VipPalette, text: String, onDismiss: () -> Unit) {
    Row(
        Modifier.padding(horizontal = 20.dp, vertical = 6.dp).fillMaxWidth().clip(VipShapes.form).background(c.warning.copy(alpha = 0.12f))
            .clickable(onClick = onDismiss).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.WarningAmber, null, tint = c.warning, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        VText(text, c.text1, 12.5.sp, maxLines = 3)
    }
}

/**
 * The VIP list could not be reached from this network: where to get an activation code or a subscription link
 * (the project's Telegram), the field to type the code in (the VIP card) and another try.
 */
@Composable
private fun HelpCard(c: VipPalette, telegramUrl: String, onCode: () -> Unit, onRetry: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    Column(
        Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth().clip(VipShapes.card).background(c.surface1).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(Icons.Rounded.WarningAmber, null, tint = c.goldText, modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(10.dp))
        VText(stringResource(R.string.vip_list_unreachable_title), c.text1, 16.sp, FontWeight.Bold, maxLines = 2, align = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        VText(stringResource(R.string.vip_help_body), c.text2, 13.sp, maxLines = 6, lineHeight = 19.sp, align = TextAlign.Center)
        Spacer(Modifier.height(14.dp))
        Box(
            Modifier.minimumInteractiveComponentSize().clip(VipShapes.form).background(c.goldCta)
                .clickable(role = Role.Button) { runCatching { uriHandler.openUri(telegramUrl) } }
                .padding(horizontal = 18.dp, vertical = 10.dp)
        ) {
            VText(stringResource(R.string.vip_help_open_telegram), c.onGold, 14.sp, FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TonalPill(c, Icons.Rounded.VpnKey, stringResource(R.string.vip_help_enter_code), onClick = onCode)
            TonalPill(c, Icons.Rounded.Sync, stringResource(R.string.ui_try_again), onClick = onRetry)
        }
    }
}

@Composable
private fun EmptyCard(c: VipPalette, title: String, body: String, busy: Boolean = false, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth().clip(VipShapes.card).background(c.surface1).padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(24.dp), color = c.gold, strokeWidth = 2.5.dp)
            Spacer(Modifier.height(12.dp))
        }
        VText(title, c.text1, 16.sp, FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        VText(body, c.text2, 13.sp, maxLines = 4, lineHeight = 19.sp, align = TextAlign.Center)
        if (action != null) {
            Spacer(Modifier.height(14.dp))
            Box(Modifier.minimumInteractiveComponentSize().clip(VipShapes.form).background(c.goldCta).clickable(onClick = onAction).padding(horizontal = 18.dp, vertical = 10.dp)) {
                VText(action, c.onGold, 14.sp, FontWeight.Bold)
            }
        }
    }
}
