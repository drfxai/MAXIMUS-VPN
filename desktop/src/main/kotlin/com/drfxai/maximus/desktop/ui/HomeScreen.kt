package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.engine.EngineId
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.drfxai.maximus.desktop.ui.icons.Rounded
import com.example.ui.home.EarthGlobe
import com.example.ui.home.EarthMode
import com.example.ui.home.EarthRoute
import com.example.ui.theme.AppTheme
import kotlinx.coroutines.delay
import java.util.Locale

/** Android's "tap" wording, for a mouse. */
fun clickify(text: String): String = text
    .replace("Tap ", "Click ").replace("tap ", "click ").replace("لمس کنید", "کلیک کنید")

fun earthMode(state: TunnelState): EarthMode = when (state) {
    TunnelState.CONNECTED -> EarthMode.ON
    TunnelState.CONNECTING, TunnelState.DISCONNECTING -> EarthMode.CONNECTING
    else -> EarthMode.OFF
}

fun smartButtonState(status: HelperStatus?, selection: String): SmartButtonState {
    val state = status?.state ?: TunnelState.IDLE
    val running = state == TunnelState.CONNECTED || state == TunnelState.CONNECTING || state == TunnelState.KILL_SWITCH
    return when {
        !running -> SmartButtonState.OFF
        selection != "smart" -> SmartButtonState.MANUAL
        state == TunnelState.CONNECTED -> SmartButtonState.ON
        else -> SmartButtonState.CONNECTING
    }
}

/**
 * Home: the Android Home's globe with the glass power button, its state headline, the active-connection card, the
 * Smart connect button and the method card. Two columns once the window is wide enough, one column otherwise.
 */
@Composable
fun HomeScreen(c: AppController, lang: String, onOpenSmartSheet: () -> Unit = {}, nav: HomeNav = HomeNav(), onChangeMethod: () -> Unit) {
    val status by c.status.collectAsState()
    val settings by c.settings.collectAsState()
    val book by c.book.collectAsState()
    val busy by c.busy.collectAsState()
    val publicIp by c.publicIp.collectAsState()
    val state = status?.state ?: TunnelState.IDLE
    val mode = earthMode(state)
    val colors = AppTheme.colors
    val accent by animateColorAsState(when {
        state == TunnelState.KILL_SWITCH -> colors.statusError
        mode == EarthMode.ON -> colors.statusConnected
        mode == EarthMode.CONNECTING -> colors.statusWarning
        else -> colors.primary
    }, tween(600), label = "earthAccent")
    val exitCode = status?.exit?.country?.uppercase(Locale.US)?.takeIf { state == TunnelState.CONNECTED && it.length == 2 }
    val here = Locale.getDefault().country.uppercase(Locale.US).takeIf { it.length == 2 }
    val route = EarthRoute(
        from = here, fromTitle = here?.let { Locale("", it).getDisplayCountry(Locale(lang)) } ?: "", fromSub = S.YOU.t(lang),
        to = exitCode, toTitle = exitCode?.let { Locale("", it).getDisplayCountry(Locale(lang)) } ?: "",
        toSub = status?.exit?.latencyMs?.takeIf { it > 0 }?.let { "${S.EXIT.t(lang)} · ${ltr("$it ms")}" } ?: S.EXIT.t(lang),
    )
    val toggle = {
        when (state) {
            TunnelState.CONNECTED, TunnelState.CONNECTING, TunnelState.KILL_SWITCH -> c.disconnect()
            TunnelState.DISCONNECTING -> {}
            else -> if (!busy) c.connect()
        }
        Unit
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(accentWash(accent))) {
        val wide = maxWidth >= 860.dp
        val hero: @Composable ColumnScope.() -> Unit = {
            // The size cap goes on the modifier: EarthGlobe fills the width it is given.
            val globe = if (wide) 440.dp else 380.dp
            val unlocked = state == TunnelState.CONNECTED && status?.mode == com.drfxai.maximus.core.ipc.ConnectionMode.DNS_UNLOCK
            EarthGlobe(mode = mode, land = Res.land, route = if (unlocked) EarthRoute(from = here, fromTitle = route.fromTitle, fromSub = route.fromSub, to = null, toTitle = "", toSub = "") else route,
                modifier = Modifier.widthIn(max = globe), maxSize = globe) {
                // Unlock mode: the verified services orbit the left side of the Earth.
                if (unlocked) UnlockServiceOrbit(status?.unlockServices.orEmpty(), lang)
                GlassPowerButton(accent, busy = state == TunnelState.CONNECTING || busy,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 6.dp, bottom = 0.dp), onClick = toggle)
            }
            if (unlocked) Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(S3.UNLOCKED.t(lang), color = accent, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                Spacer(Modifier.height(6.dp))
                status?.unlockServer?.let { UnlockStatusPill(it, status?.unlockMs, lang) }
            } else Headline(state, status, lang, accent)
        }
        val details: @Composable ColumnScope.() -> Unit = {
            val opMode = settings.operatingMode
            // The Android Home mode card (Daily / Unlock / GOD / Trade / Ghost).
            ModeSwitchCard(c, lang, nav.openUnlock, nav.openChat, nav.openBrowser)
            Spacer(Modifier.height(12.dp))
            when (opMode) {
                com.drfxai.maximus.core.modes.OperatingMode.UNLOCK -> { UnlockDnsCard(c, lang, nav.openUnlock); Spacer(Modifier.height(12.dp)) }
                com.drfxai.maximus.core.modes.OperatingMode.GHOST -> { GhostRiderDashboard(c, lang); Spacer(Modifier.height(12.dp)) }
                com.drfxai.maximus.core.modes.OperatingMode.TRADE -> { TradeModeCard(c, lang); Spacer(Modifier.height(12.dp)) }
                else -> Unit
            }
            ActiveCard(status, settings.selection, book.nodes.let { n -> selectionLabel(settings.selection, n, lang) }, lang)
            // Android: "Analytics" under the active card opens the connection analytics.
            Text(AndroidStrings.UI_ANALYTICS.t(lang), color = colors.primary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 5.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = nav.openAnalytics).padding(vertical = 8.dp))
            val smartMode = com.drfxai.maximus.core.smart.SmartSearch.mode(status)
            if (opMode != com.drfxai.maximus.core.modes.OperatingMode.TRADE && opMode != com.drfxai.maximus.core.modes.OperatingMode.UNLOCK) {
                Spacer(Modifier.height(4.dp))
                SmartConnectButton(smartButtonState(status, settings.selection), lang) {
                    val s = smartButtonState(status, settings.selection)
                    if (s.tapStops) c.disconnect() else c.connectSmart()
                }
                // The Android SmartConnectEntry: where the search stands, opening the stage-by-stage sheet.
                status?.let { st -> smartMode?.let { m -> SmartConnectEntry(st, m, book.nodes, lang, onOpenSmartSheet) } }
                Spacer(Modifier.height(12.dp))
                MethodCard(settings.selection, selectionLabel(settings.selection, book.nodes, lang), status?.exit?.latencyMs, lang, onChangeMethod)
            }
            if (status?.state == TunnelState.CONNECTED) {
                Spacer(Modifier.height(10.dp)); StatsCard(status, lang)
                Spacer(Modifier.height(10.dp)); PublicIpCard(publicIp, status, lang) { c.refreshPublicIp() }
            }
            if (opMode != com.drfxai.maximus.core.modes.OperatingMode.UNLOCK)
                RoutingModeCard(c, settings.routing.iranDirect, opMode, status?.state == TunnelState.CONNECTED, lang)
            RouteCard(status, lang, onVerify = { c.verify() })
            FailureCard(status, lang, offer = com.drfxai.maximus.core.engine.SmartConnectPlanner.lanternChainOffer(
                settings.selection, status?.state, c.installedEngines)) { c.connectEngine(it) }
            // A Smart Connect session shows its tries in the sheet; a manual pick keeps the attempts list.
            if (smartMode == null) AttemptsCard(status, lang)
            if (status == null) Row(Modifier.padding(top = 12.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Filled.Lock, null, tint = colors.textMuted, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(S.HELPER_NEEDED.t(lang), color = colors.textMuted, fontSize = 12.sp)
            }
        }
        if (wide) {
            // Top padding leaves the row of the theme switch (top end) clear, as the Android top bar does.
            Row(Modifier.fillMaxSize().padding(start = 28.dp, end = 28.dp, top = 64.dp, bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                Column(Modifier.weight(1.1f).fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center, content = hero)
                Column(Modifier.weight(1f).widthIn(max = 520.dp).fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.Center, content = details)
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, top = 64.dp, bottom = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                hero()
                Spacer(Modifier.height(16.dp))
                Column(Modifier.widthIn(max = 560.dp), content = details)
            }
        }
        // The Android Home top bar's sun/moon theme switch, at the top end.
        ThemeToggleSwitch(settings.darkTheme, { dark -> c.updateSettings { it.copy(darkTheme = dark) } },
            Modifier.align(Alignment.TopEnd).padding(top = 16.dp, end = 20.dp))
    }
}

/** Where Home's mode tools open (wired by the window). */
class HomeNav(val openUnlock: () -> Unit = {}, val openAnalytics: () -> Unit = {}, val openChat: () -> Unit = {}, val openBrowser: () -> Unit = {})

/** "Not connected" / "Finding a path…" / "Connected" with the line under it, cross-faded like Android's state change. */
@Composable
private fun Headline(state: TunnelState, status: HelperStatus?, lang: String, accent: Color) {
    val colors = AppTheme.colors
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state) { while (state == TunnelState.CONNECTED) { now = System.currentTimeMillis(); delay(1000) } }
    val failed = state == TunnelState.FAILED || state == TunnelState.KILL_SWITCH
    AnimatedContent(state, transitionSpec = { fadeIn(tween(300)) togetherWith fadeOut(tween(300)) }, label = "headline") { s ->
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Text(headline(s, null, lang), color = if (failed) colors.statusError else if (s == TunnelState.IDLE) colors.textPrimary else accent,
                fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            when (s) {
                TunnelState.CONNECTED -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val since = status?.connectedSinceMs
                        val sec = if (since != null) ((now - since) / 1000).coerceAtLeast(0) else 0
                        Text("%02d:%02d:%02d".format(sec / 3600, sec / 60 % 60, sec % 60), color = colors.textSecondary, fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace, letterSpacing = 1.sp)
                        Spacer(Modifier.width(10.dp))
                        LatencyPill(status?.exit?.latencyMs?.takeIf { it > 0 })
                    }
                    // Only when the running MASQUE handshake negotiated a hybrid post-quantum group (never from settings alone).
                    if (com.drfxai.maximus.core.ipc.PostQuantum.badgeVisible(status)) PostQuantumBadge(lang)
                }
                TunnelState.CONNECTING -> Text(clickify(AndroidStrings.UI_TAP_THE_BUTTON_TO_STOP.t(lang).replace("%1\$s", status?.currentLabel ?: AndroidStrings.UI_CONNECTING_2.t(lang))),
                    color = colors.textSecondary, fontSize = 13.sp, textAlign = TextAlign.Center)
                TunnelState.FAILED, TunnelState.KILL_SWITCH -> status?.failure?.let { f ->
                    Text(failureText(f.code, lang), color = colors.textSecondary, fontSize = 13.sp, textAlign = TextAlign.Center,
                        maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 24.dp))
                } ?: Text(clickify(AndroidStrings.UI_TAP_THE_BUTTON_TO_CONNECT.t(lang)), color = colors.textSecondary, fontSize = 13.sp)
                else -> Text(clickify(AndroidStrings.UI_TAP_THE_BUTTON_TO_CONNECT.t(lang)), color = colors.textSecondary, fontSize = 13.sp)
            }
        }
    }
}

/** The active-connection card (Android ActiveConnectionCard): ring with the exit country, method, exit IP, latency. */
@Composable
private fun ActiveCard(status: HelperStatus?, selection: String, selectionName: String, lang: String) {
    val colors = AppTheme.colors
    val state = status?.state ?: TunnelState.IDLE
    val live = state == TunnelState.CONNECTED
    val tone = when (state) {
        TunnelState.CONNECTED -> colors.statusConnected
        TunnelState.CONNECTING, TunnelState.DISCONNECTING -> colors.statusWarning
        TunnelState.FAILED, TunnelState.KILL_SWITCH -> colors.statusError
        TunnelState.IDLE -> colors.textMuted
    }
    MaximusCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlagRing(status?.exit?.country?.takeIf { live } ?: "··", if (state == TunnelState.IDLE) colors.textMuted else tone, pulse = live)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f)) {
                Text(status?.currentLabel?.takeIf { state != TunnelState.IDLE } ?: selectionName, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val line = when {
                    live -> status?.exit?.let { e -> ltr(e.ip + (e.colo?.let { " · $it" } ?: "")) } ?: AndroidStrings.HOME_NO_TRAFFIC_YET.t(lang)
                    state == TunnelState.CONNECTING -> AndroidStrings.UI_FINDING_A_PATH.t(lang)
                    selection == "smart" -> S.SMART_HINT_SHORT.t(lang)
                    else -> S.MANUAL_HINT_SHORT.t(lang)
                }
                Text(line, fontSize = 12.5.sp, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontFamily = if (live) FontFamily.Monospace else null)
            }
            if (live) {
                Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 8.dp)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(status?.exit?.latencyMs?.takeIf { it > 0 }?.let { ltr("$it ms") } ?: "—", fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace, color = colors.textPrimary)
                        Spacer(Modifier.width(6.dp))
                        SignalBars(bars(status?.exit?.latencyMs), tone, colors.textMuted)
                    }
                    Text(S.VERIFIED.t(lang), fontSize = 11.5.sp, color = tone)
                }
            } else {
                StatusChip(when (state) {
                    TunnelState.CONNECTING -> "…"
                    TunnelState.FAILED, TunnelState.KILL_SWITCH -> S.STATUS_FAILED.t(lang)
                    else -> S.STATUS_OFF.t(lang)
                }, color = if (state == TunnelState.IDLE) colors.textMuted else tone)
            }
        }
    }
}

private fun bars(latency: Long?): Int = when {
    latency == null || latency <= 0 -> 2
    latency < 150 -> 4
    latency < 300 -> 3
    latency < 600 -> 2
    else -> 1
}

/** The selected method (Android ServerSelectorCard): opens the Connection page. */
@Composable
private fun MethodCard(selection: String, name: String, latency: Long?, lang: String, onClick: () -> Unit) {
    val colors = AppTheme.colors
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).clickable(onClick = onClick), shape = RoundedCornerShape(18.dp),
        color = colors.surfaceCard, border = BorderStroke(1.dp, colors.borderSubtle)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Icon(methodIcon(selection), null, tint = colors.primary, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(name, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${S.ENGINE.t(lang)} • ${S.CHANGE_METHOD.t(lang)}", color = colors.textMuted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            latency?.takeIf { it > 0 }?.let { LatencyPill(it); Spacer(Modifier.width(4.dp)) }
            ForwardChevron()
        }
    }
}

fun methodIcon(selection: String) = when {
    selection == "smart" -> Filled.Bolt
    selection.startsWith("node:") -> Filled.Dns
    else -> when (EngineId.fromKey(selection)) {
        EngineId.LANTERN -> Filled.Lightbulb
        EngineId.PSIPHON_OVER_LANTERN -> Rounded.Layers
        EngineId.PSIPHON -> Filled.Shield
        EngineId.SHIROKHORSHID, EngineId.SHIROKHORSHID_OVER_LANTERN -> Filled.Cloud
        EngineId.TOR -> Filled.Security
        else -> if (EngineId.entries.any { it.isChain && selection.startsWith(it.key + ":") }) Filled.Link else Filled.Public
    }
}

/** While connected: the active path (Android "ACTIVE CONNECTION PATH" card) with Verify traffic. */
@Composable
private fun RouteCard(status: HelperStatus?, lang: String, onVerify: () -> Unit) {
    val colors = AppTheme.colors
    val show = status?.state == TunnelState.CONNECTED
    AnimatedVisibility(show, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Surface(Modifier.fillMaxWidth().padding(top = 12.dp), shape = RoundedCornerShape(14.dp), color = colors.surfaceCard) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(AndroidStrings.UI_ACTIVE_CONNECTION_PATH.t(lang), color = colors.textSecondary, fontSize = 11.sp)
                Text(listOfNotNull(status?.currentLabel, status?.exit?.country).joinToString(" → "), color = colors.primary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(S.ROUTE_LINE.t(lang), color = colors.textPrimary, fontSize = 12.sp)
                // Exit truth: what the connection claims (config name marker, Psiphon region) vs the exit the helper measured
                // through the tunnel. The public-IP card is not used: it may be stale or measured before connecting.
                status?.let { ExitTruthLine(it.claimedCountry, it.exit?.country, lang) }
                status?.via?.let { Text(AndroidStrings.CONNECTED_VIA.t(lang).format(ltr(it)), color = colors.textSecondary, fontSize = 12.sp) }
                status?.cloudflare?.let { Text("${S.CF_STATE.t(lang)}: ${ltr(it.label)}", color = colors.textSecondary, fontSize = 12.sp) }
                Row(Modifier.padding(top = 4.dp)) { SecondaryButton(S.VERIFY.t(lang), Filled.CheckCircle, onClick = onVerify) }
            }
        }
    }
}

/** A failure, in the Android red notice card. */
@Composable
private fun FailureCard(status: HelperStatus?, lang: String, offer: EngineId? = null, onOffer: (EngineId) -> Unit = {}) {
    val colors = AppTheme.colors
    val f = status?.failure?.takeIf { status.state == TunnelState.FAILED || status.state == TunnelState.KILL_SWITCH }
    AnimatedVisibility(f != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val failure = f ?: return@AnimatedVisibility
        Surface(Modifier.fillMaxWidth().padding(top = 12.dp), shape = RoundedCornerShape(14.dp), color = if (colors.isDark) Color(0xFF241416) else Color(0xFFFFF1F2),
            border = BorderStroke(1.dp, colors.statusError.copy(alpha = 0.4f))) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
                Icon(Filled.Warning, null, tint = colors.statusError, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(failureText(failure.code, lang, offer), color = colors.textPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    if (failure.detail.isNotEmpty()) Text(failure.detail, color = colors.textSecondary, fontSize = 12.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    // A failed direct Psiphon / Shir o Khorshid pick: the same engine over Lantern, only when the user taps it.
                    offer?.let { chain ->
                        val label = chainOfferLabel(chain, lang) ?: chain.key
                        Text(S.CONNECT_WITH.t(lang).format(label), color = colors.statusError, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { onOffer(chain) }.padding(vertical = 4.dp))
                    }
                }
            }
        }
    }
}

/** What Smart Connect tried, as picker rows with a check or a cross. */
@Composable
private fun AttemptsCard(status: HelperStatus?, lang: String) {
    val colors = AppTheme.colors
    val attempts = status?.attempts.orEmpty()
    if (attempts.isEmpty()) return
    PickerGroupLabel(S.ATTEMPTS.t(lang), "${attempts.count { it.ok }}/${attempts.size}")
    PickerGroupCard {
        attempts.forEachIndexed { i, a ->
            if (i > 0) PickerDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (a.ok) Filled.CheckCircle else Filled.Error, null, tint = if (a.ok) colors.statusConnected else colors.statusError, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(a.label, color = colors.textPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    a.failure?.let { Text(failureText(it.code, lang), color = colors.textSecondary, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                Text("${a.seconds}s", color = colors.textMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
        }
    }
}


/** The exit-truth line on the route card (the Android ExitTruthRow): a check on a match, a warning on a mismatch. */
@Composable
private fun ExitTruthLine(claimed: String?, measured: String?, lang: String) {
    val colors = AppTheme.colors
    val r = com.example.vpn.verify.ExitTruth.compare(claimed, measured)
    fun country(code: String?) = code?.let { Locale("", it).getDisplayCountry(Locale(lang)).ifBlank { it } } ?: ""
    val text = when (r.verdict) {
        com.example.vpn.verify.ExitTruth.Verdict.NOT_MEASURED -> AndroidStrings.EXIT_TRUTH_UNKNOWN.t(lang)
        com.example.vpn.verify.ExitTruth.Verdict.TOR -> AndroidStrings.EXIT_TRUTH_TOR.t(lang)
        com.example.vpn.verify.ExitTruth.Verdict.NO_CLAIM -> AndroidStrings.EXIT_TRUTH_MEASURED.t(lang).format(country(r.measured))
        com.example.vpn.verify.ExitTruth.Verdict.MATCH -> AndroidStrings.EXIT_TRUTH_MATCH.t(lang).format(country(r.measured))
        com.example.vpn.verify.ExitTruth.Verdict.MISMATCH -> AndroidStrings.EXIT_TRUTH_MISMATCH.t(lang).format(country(r.measured), country(r.claimed))
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        val unknown = r.verdict == com.example.vpn.verify.ExitTruth.Verdict.NOT_MEASURED
        Icon(if (r.warn) Filled.Warning else Filled.CheckCircle, null,
            tint = if (r.warn) colors.statusWarning else if (unknown) colors.textMuted else colors.statusConnected,
            modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, color = colors.textPrimary, fontSize = 12.sp)
    }
}

/** Gold badge under the status (the Android PostQuantumBadge): the MASQUE tunnel negotiated a hybrid post-quantum key exchange. */
@Composable
private fun PostQuantumBadge(lang: String) {
    val gold = Color(0xFFD4A843)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(top = 6.dp)
            .background(gold.copy(alpha = 0.14f), RoundedCornerShape(50))
            .border(1.dp, gold.copy(alpha = 0.7f), RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 5.dp)
    ) {
        Icon(Filled.Lock, null, tint = gold, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(6.dp))
        Text(AndroidStrings.HOME_POST_QUANTUM_BADGE.t(lang), color = gold, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
    }
}
