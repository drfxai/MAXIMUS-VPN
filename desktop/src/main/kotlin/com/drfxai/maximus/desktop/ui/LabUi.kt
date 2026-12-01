package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.lab.ConfigRevival
import com.drfxai.maximus.core.lab.DiscoveryKind
import com.drfxai.maximus.core.lab.Egress
import com.drfxai.maximus.core.lab.ExperimentKind
import com.drfxai.maximus.core.lab.ExperimentState
import com.drfxai.maximus.core.lab.PromotionState
import com.drfxai.maximus.core.link.ConfigDraft
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled

/*
 * The Android Maximus LAB (ui/lab/NetworkLabScreen + NetworkLabContent and its workspaces): the hub (this network,
 * its health, the last ShadowLink read, Run network test) and one page per section, opened with the Settings page
 * transition. Sections Windows runs for real: ShadowLink, Service check, Live tests, Revive configs, Domain fronting,
 * Transport tools (clean IP scan), Protocols, Connection chain, plus the records (Networks, Experiments, Discoveries,
 * Verified profiles, Research). Everything is measured on this PC and kept under an anonymous network key.
 */

enum class LabSection(val icon: ImageVector) {
    SHADOWLINK(Filled.Shield), SERVICES(Filled.Public), LIVE(Filled.MonitorHeart), REVIVE(Filled.Healing), FRONTING(Filled.Language),
    TRANSPORT_TOOLS(Filled.Science), PROTOCOLS(Filled.Hub), CHAIN(Filled.Route),
    NETWORKS(Filled.CellTower), EXPERIMENTS(Filled.Science), DISCOVERIES(Filled.Lightbulb), VERIFIED(Filled.Verified), RESEARCH(Filled.TravelExplore);

    fun title(lang: String): String = when (this) {
        SHADOWLINK -> "ShadowLink"
        SERVICES -> S3.LAB_SERVICES.t(lang); LIVE -> S3.LAB_LIVE.t(lang); REVIVE -> S3.LAB_REVIVE.t(lang); FRONTING -> S3.LAB_FRONTING.t(lang)
        TRANSPORT_TOOLS -> S3.LAB_TRANSPORT.t(lang); PROTOCOLS -> AndroidStrings.UI_PROTOCOLS.t(lang); CHAIN -> S3.LAB_CHAIN.t(lang)
        NETWORKS -> S3.LAB_NETWORKS.t(lang); EXPERIMENTS -> S3.LAB_EXPERIMENTS.t(lang); DISCOVERIES -> S3.LAB_DISCOVERIES.t(lang)
        VERIFIED -> S3.LAB_VERIFIED.t(lang); RESEARCH -> S3.LAB_RESEARCH.t(lang)
    }
    fun blurb(lang: String): String = when (this) {
        SHADOWLINK -> S3.LAB_SHADOW_B.t(lang); SERVICES -> S3.LAB_SERVICES_B.t(lang); LIVE -> S3.LAB_LIVE_B.t(lang); REVIVE -> S3.LAB_REVIVE_B.t(lang)
        FRONTING -> S3.LAB_FRONTING_B.t(lang); TRANSPORT_TOOLS -> S3.LAB_TRANSPORT_B.t(lang); PROTOCOLS -> S3.PROTO_START_BODY.t(lang); CHAIN -> S3.LAB_CHAIN_B.t(lang)
        NETWORKS -> S3.LAB_NETWORKS_B.t(lang); EXPERIMENTS -> S3.LAB_EXPERIMENTS_B.t(lang); DISCOVERIES -> S3.LAB_DISCOVERIES_B.t(lang)
        VERIFIED -> S3.LAB_VERIFIED_B.t(lang); RESEARCH -> S3.LAB_RESEARCH_B.t(lang)
    }
}

private fun egressColor(c: LabColors, e: Egress?) = when (e) { Egress.OPEN -> c.good; Egress.FILTERED, Egress.TUNNEL_ONLY -> c.okay; Egress.BLOCKED -> c.bad; else -> c.text3 }
private fun egressText(e: Egress?, lang: String) = when (e) {
    Egress.OPEN -> S3.EG_OPEN.t(lang); Egress.FILTERED -> S3.EG_FILTERED.t(lang); Egress.TUNNEL_ONLY -> S3.EG_TUNNEL.t(lang)
    Egress.BLOCKED -> S3.EG_BLOCKED.t(lang); else -> AndroidStrings.UI_NOT_TESTED.t(lang)
}
private fun yesNo(c: LabColors, v: Boolean?, lang: String, good: String, bad: String): Pair<String, Color> = when (v) {
    true -> good to c.good; false -> bad to c.bad; null -> AndroidStrings.UI_NOT_TESTED.t(lang) to c.text3
}

@Composable
fun LabScreen(c: AppController, lang: String, initial: LabSection? = null, onOpenProtocols: () -> Unit, onOpenChain: () -> Unit) {
    var section by remember { mutableStateOf(initial) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    LaunchedEffect(Unit) { c.s3.refreshNetwork() }
    // The Settings page transition: 260 ms slide + fade, mirrored in RTL.
    AnimatedContent(section, transitionSpec = {
        val forward = targetState != null
        val dir = if (rtl) -1 else 1
        (slideInHorizontally(tween(260)) { w -> dir * (if (forward) w / 5 else -w / 5) } + fadeIn(tween(220))) togetherWith
            (slideOutHorizontally(tween(260)) { w -> dir * (if (forward) -w / 8 else w / 8) } + fadeOut(tween(160)))
    }, label = "lab") { s ->
        Box(Modifier.fillMaxSize().background(labColors.bg)) {
            when (s) {
                null -> LabHub(c, lang) { picked -> when (picked) { LabSection.PROTOCOLS -> onOpenProtocols(); LabSection.CHAIN -> onOpenChain(); else -> section = picked } }
                else -> LabSectionPage(c, lang, s) { section = null }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LabHub(c: AppController, lang: String, onOpen: (LabSection) -> Unit) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    val running by c.s3.labRunning.collectAsState()
    val step by c.s3.labStep.collectAsState()
    val status by c.status.collectAsState()
    // Read off the UI thread (refreshNetwork on open): NetworkInterface lookups can block the window for seconds.
    val net by c.s3.currentNetwork.collectAsState()
    val key = net?.first.orEmpty()
    val label = net?.second ?: (if (lang == "fa") "شبکه" else "Network")
    val here = book.networks.firstOrNull { it.key == key }
    val report = book.lastShadowLink?.takeIf { it.networkKey == key }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 820.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            TitleBar(col, "Maximus LAB", S3.LAB_SUBTITLE.t(lang))
            // Hero: this network.
            Column(Modifier.padding(horizontal = Gutter).fillMaxWidth().clip(RoundedCornerShape(18.dp))
                .background(Brush.linearGradient(listOf(col.glow.copy(alpha = if (col.dark) 0.55f else 0.65f), col.card)))
                .border(1.dp, col.stroke, RoundedCornerShape(18.dp)).padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.CellTower, null, tint = col.accent, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        LabText(AndroidStrings.UI_YOUR_NETWORK.t(lang), col.text2, 12.sp, maxLines = 1)
                        LabText(netLabel(label), col.text, 18.sp, FontWeight.Bold, maxLines = 1)
                    }
                    Badge(egressText(report?.egress, lang), egressColor(col, report?.egress))
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HeroStat(col, S3.LAB_HEALTH.t(lang), here?.health?.let { ltr("$it%") } ?: "—", Modifier.weight(1f))
                    HeroStat(col, S3.LAB_VISITS.t(lang), (here?.visits ?: 1).toString(), Modifier.weight(1f))
                    HeroStat(col, AndroidStrings.UI_CONFIDENCE.t(lang), report?.let { ltr("${(it.confidence * 100).toInt()}%") } ?: "—", Modifier.weight(1f))
                }
                report?.recommended?.firstOrNull()?.let {
                    Spacer(Modifier.height(10.dp))
                    LabText(S3.LAB_TRY_FIRST.t(lang) + " " + transportText(it.transport.name, lang), col.text2, 12.5.sp, maxLines = 2)
                }
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (running == null) GradientAction(col, AndroidStrings.UI_RUN_NETWORK_TEST.t(lang), Filled.PlayArrow, enabled = status.let { !c.s3.tunnelActive() }) { c.s3.runShadowLink() }
                    else {
                        CircularProgressIndicator(Modifier.size(18.dp), color = col.accent, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        LabText((step ?: kindTitle(running!!, lang)) + "…", col.text, 13.sp, FontWeight.SemiBold, Modifier.weight(1f), maxLines = 1)
                        LabSecondaryButton(col, AndroidStrings.UI_STOP_EXPERIMENT.t(lang), Filled.Stop, color = col.bad) { c.s3.stopLab() }
                    }
                }
                if (status?.state == TunnelState.CONNECTED && running == null) {
                    Spacer(Modifier.height(8.dp)); LabText(AndroidStrings.UI_DISCONNECT_THE_VPN_BEFORE_MEASURING.t(lang), col.okay, 12.sp, maxLines = 2)
                }
            }
            GroupLabel(col, S3.LAB_WORKSPACES.t(lang))
            FlowRow(Modifier.padding(horizontal = Gutter).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                maxItemsInEachRow = 2) {
                listOf(LabSection.SHADOWLINK, LabSection.SERVICES, LabSection.LIVE, LabSection.REVIVE, LabSection.FRONTING, LabSection.TRANSPORT_TOOLS,
                    LabSection.PROTOCOLS, LabSection.CHAIN).forEach { s -> SectionTile(col, s, lang, running?.let { kindSection(it) } == s, Modifier.weight(1f)) { onOpen(s) } }
            }
            GroupLabel(col, S3.LAB_RECORDS.t(lang))
            Panel(col) {
                listOf(LabSection.NETWORKS to book.networks.size, LabSection.EXPERIMENTS to book.experiments.size, LabSection.DISCOVERIES to book.discoveries.size,
                    LabSection.VERIFIED to book.verified.count { it.state != PromotionState.RETIRED }, LabSection.RESEARCH to null).forEachIndexed { i, (s, n) ->
                    if (i > 0) Hairline(col, 52.dp)
                    Row(Modifier.fillMaxWidth().clickable { onOpen(s) }.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(s.icon, null, tint = col.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(18.dp))
                        Column(Modifier.weight(1f)) {
                            LabText(s.title(lang), col.text, 14.sp, FontWeight.SemiBold, maxLines = 1)
                            LabText(s.blurb(lang), col.text2, 12.sp, maxLines = 1)
                        }
                        n?.let { LabText(it.toString(), col.text2, 13.sp, FontWeight.SemiBold, maxLines = 1); Spacer(Modifier.width(8.dp)) }
                        Icon(com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled.KeyboardArrowRight, null, tint = col.text3, modifier = Modifier.size(18.dp))
                    }
                }
            }
            AutomationPanel(c, lang)
            Footnote(col, S3.LAB_NEVER_CHANGES.t(lang))
        }
    }
}

/** The Android automation status card (Settings > Automation) for the upkeep tasks a PC runs. */
@Composable
private fun AutomationPanel(c: AppController, lang: String) {
    val col = labColors
    val settings by c.settings.collectAsState()
    val rows by c.s3.autoStatus.collectAsState()
    val running by c.s3.autoRunning.collectAsState()
    GroupLabel(col, S3.AUTO_TITLE.t(lang))
    Panel(col) {
        Row(Modifier.fillMaxWidth().clickable { c.updateSettings { it.copy(labAutomation = !it.labAutomation) } }.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                LabText(S3.AUTO_SWITCH.t(lang), col.text, 14.sp, FontWeight.SemiBold, maxLines = 1)
                LabText(S3.AUTO_SWITCH_D.t(lang), col.text2, 12.sp, maxLines = 2)
            }
            androidx.compose.material3.Switch(settings.labAutomation, { on -> c.updateSettings { it.copy(labAutomation = on) } },
                colors = androidx.compose.material3.SwitchDefaults.colors(checkedTrackColor = col.accent, checkedThumbColor = col.onAccent))
        }
        com.drfxai.maximus.core.lab.AutoTask.entries.forEach { t ->
            Hairline(col, 14.dp)
            val st = rows[t]
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(autoTaskTitle(t, lang), col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(st?.takeIf { it.lastRunAt > 0 }?.let { agoText(it.lastRunAt, System.currentTimeMillis(), lang) + (if (it.found > 0) " · " + String.format(S3.AUTO_FOUND.t(lang), it.found) else "") }
                        ?: S3.AUTO_NEVER.t(lang), col.text2, 12.sp, maxLines = 1)
                }
                val (txt, tint) = when {
                    st?.skip != null -> autoSkipText(st.skip!!, lang) to col.text3
                    st?.outcome == com.drfxai.maximus.core.lab.AutoOutcome.OK -> S3.PASSED.t(lang) to col.good
                    st?.outcome == com.drfxai.maximus.core.lab.AutoOutcome.FAILED -> S3.FAILED.t(lang) to col.bad
                    else -> AndroidStrings.UI_NOT_TESTED.t(lang) to col.text3
                }
                Badge(txt, tint)
            }
        }
        Hairline(col)
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            LabSecondaryButton(col, S3.AUTO_RUN_NOW.t(lang), Filled.PlayArrow, color = col.accent) { c.s3.runAutomation(com.drfxai.maximus.core.lab.AutoTrigger.MANUAL) }
            if (running) { Spacer(Modifier.width(12.dp)); CircularProgressIndicator(Modifier.size(18.dp), color = col.accent, strokeWidth = 2.dp) }
        }
    }
}

private fun autoTaskTitle(t: com.drfxai.maximus.core.lab.AutoTask, lang: String) = when (t) {
    com.drfxai.maximus.core.lab.AutoTask.NETWORK_CHECK -> AndroidStrings.UI_NETWORK_CHECK.t(lang)
    com.drfxai.maximus.core.lab.AutoTask.CLEAN_IP_SCAN -> AndroidStrings.UI_LAB_SCAN_CLEAN_IPS.t(lang)
    com.drfxai.maximus.core.lab.AutoTask.CONFIG_REVIVAL -> S3.LAB_REVIVE.t(lang)
}
private fun autoSkipText(s: com.drfxai.maximus.core.lab.AutoSkip, lang: String) = when (s) {
    com.drfxai.maximus.core.lab.AutoSkip.VPN_ACTIVE -> S3.AUTO_SKIP_VPN.t(lang); com.drfxai.maximus.core.lab.AutoSkip.FRESH -> S3.AUTO_SKIP_FRESH.t(lang)
    com.drfxai.maximus.core.lab.AutoSkip.NOTHING_TO_DO -> S3.AUTO_SKIP_NOTHING.t(lang); com.drfxai.maximus.core.lab.AutoSkip.BUSY -> S3.AUTO_SKIP_BUSY.t(lang)
}

/** "Wi-Fi · 31e1": the kind in the reading direction, the anonymous code always left to right. */
internal fun netLabel(l: String): String = if (" · " in l) l.substringBeforeLast(" · ") + " · " + ltr(l.substringAfterLast(" · ")) else l

/** The fixed English evidence LAB records (core and Stage3) in the app language; anything else is shown as recorded. */
internal fun labEvidence(e: String, lang: String): String {
    if (lang != "fa") return ltr(e)
    Regex("""median (\d+) ms, (\d+)/(\d+) rounds""").matchEntire(e)?.let { m -> return "میانه ${ltr(m.groupValues[1] + " ms")}، ${m.groupValues[2]} از ${m.groupValues[3]} دور" }
    Regex("""(\d+)/(\d+) rounds""").matchEntire(e)?.let { m -> return "${m.groupValues[1]} از ${m.groupValues[2]} دور" }
    return when (e) {
        "a censored name came back with a filter or private address" -> "یک نام سانسورشده با نشانی فیلتر یا خصوصی پاسخ داده شد"
        "generate_204 did not answer 204" -> "generate_204 پاسخ 204 نداد"
        "no DNS answer over UDP from a public resolver" -> "هیچ پاسخ DNS روی UDP از یک سرور عمومی نیامد"
        "none worked" -> "هیچ‌کدام کار نکرد"
        "stopped" -> "متوقف شد"
        else -> ltr(e)
    }
}

/** ShadowLink's reasons (core, English) in the app language. */
internal fun hintReason(r: String, lang: String): String = if (lang != "fa") r else when {
    r.startsWith("DNS is tampered") -> "DNS دست‌کاری شده است؛ TLS به یک IP یا لبهٔ CDN همچنان باز می‌شود"
    r.startsWith("TLS over TCP opens") -> "TLS روی TCP به میزبان‌های بین‌المللی باز می‌شود"
    r.startsWith("UDP answers") -> "UDP پاسخ می‌دهد: انتقال‌های QUIC (Hysteria2، TUIC، WireGuard) ممکن است عبور کنند"
    r.startsWith("UDP is filtered") -> "UDP اینجا فیلتر است؛ انتقال‌های QUIC آخر امتحان می‌شوند"
    r.startsWith("TLS did not open") -> "TLS باز نشد؛ انتقال‌های ساده از راه CDN گزینهٔ جایگزین‌اند"
    else -> ltr(r)
}

private fun kindSection(k: ExperimentKind) = when (k) {
    ExperimentKind.SHADOWLINK -> LabSection.SHADOWLINK; ExperimentKind.SERVICES -> LabSection.SERVICES; ExperimentKind.LIVE -> LabSection.LIVE
    ExperimentKind.REVIVE -> LabSection.REVIVE; ExperimentKind.FRONTING -> LabSection.FRONTING; ExperimentKind.PROTOCOLS -> LabSection.PROTOCOLS
    ExperimentKind.CHAIN -> LabSection.CHAIN
}
private fun kindTitle(k: ExperimentKind, lang: String) = kindSection(k).title(lang)
private fun transportText(t: String, lang: String) = when (t) { "UDP" -> "UDP (Hysteria2, TUIC, WireGuard)"; "TCP_TLS" -> if (lang == "fa") "TLS روی TCP" else "TLS over TCP"
    else -> if (lang == "fa") "TCP ساده از راه CDN" else "plain TCP through a CDN" }

@Composable
private fun HeroStat(col: LabColors, label: String, value: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(col.card.copy(alpha = 0.7f)).padding(horizontal = 12.dp, vertical = 10.dp)) {
        LabText(value, col.text, 17.sp, FontWeight.Bold, maxLines = 1)
        LabText(label, col.text2, 11.5.sp, maxLines = 1)
    }
}

@Composable
private fun SectionTile(col: LabColors, s: LabSection, lang: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.heightIn(min = 104.dp).clip(RoundedCornerShape(16.dp)).background(col.card)
        .border(1.dp, if (active) col.accent else col.stroke, RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(col.accentSoft), contentAlignment = Alignment.Center) {
                Icon(s.icon, null, tint = col.accent, modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.weight(1f))
            if (active) Badge(AndroidStrings.UI_RUNNING.t(lang), col.accent)
        }
        Spacer(Modifier.height(10.dp))
        LabText(s.title(lang), col.text, 14.5.sp, FontWeight.SemiBold, maxLines = 1)
        LabText(s.blurb(lang), col.text2, 12.sp, maxLines = 2, lineHeight = 16.sp)
    }
}

@Composable
private fun LabSectionPage(c: AppController, lang: String, s: LabSection, onBack: () -> Unit) {
    val col = labColors
    val running by c.s3.labRunning.collectAsState()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 820.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            BackTitle(col, s.title(lang), s.blurb(lang), lang, onBack, trailing = {
                if (running != null && kindSection(running!!) == s) LabSecondaryButton(col, AndroidStrings.UI_STOP.t(lang), Filled.Stop, color = col.bad) { c.s3.stopLab() }
            })
            when (s) {
                LabSection.SHADOWLINK -> ShadowLinkPage(c, lang)
                LabSection.SERVICES -> ServicesPage(c, lang)
                LabSection.LIVE -> LivePage(c, lang)
                LabSection.REVIVE -> RevivePage(c, lang)
                LabSection.FRONTING -> FrontingPage(c, lang)
                LabSection.TRANSPORT_TOOLS -> TransportToolsPage(c, lang)
                LabSection.NETWORKS -> NetworksPage(c, lang)
                LabSection.EXPERIMENTS -> ExperimentsPage(c, lang)
                LabSection.DISCOVERIES -> DiscoveriesPage(c, lang)
                LabSection.VERIFIED -> VerifiedPage(c, lang)
                LabSection.RESEARCH -> ResearchPage(c, lang)
                LabSection.PROTOCOLS, LabSection.CHAIN -> {}
            }
        }
    }
}

@Composable
private fun RunRow(col: LabColors, text: String, busy: Boolean, enabled: Boolean = true, note: String? = null, onRun: () -> Unit) {
    Column(Modifier.padding(horizontal = Gutter, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            GradientAction(col, text, Filled.PlayArrow, enabled = enabled && !busy, onClick = onRun)
            if (busy) { Spacer(Modifier.width(12.dp)); CircularProgressIndicator(Modifier.size(18.dp), color = col.accent, strokeWidth = 2.dp) }
        }
        note?.let { Spacer(Modifier.height(6.dp)); LabText(it, col.okay, 12.sp, maxLines = 3) }
    }
}

@Composable
private fun EmptyPanel(col: LabColors, title: String, body: String) {
    Panel(col) {
        Column(Modifier.padding(18.dp)) {
            LabText(title, col.text, 15.sp, FontWeight.SemiBold, maxLines = 2)
            Spacer(Modifier.height(4.dp))
            LabText(body, col.text2, 12.5.sp, maxLines = 5, lineHeight = 17.sp)
        }
    }
}

private fun vpnOn(c: AppController) = c.status.value?.state == TunnelState.CONNECTED

@Composable
private fun ShadowLinkPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    val running by c.s3.labRunning.collectAsState()
    val step by c.s3.labStep.collectAsState()
    val r = book.lastShadowLink
    RunRow(col, if (r == null) AndroidStrings.UI_RUN_NETWORK_TEST.t(lang) else AndroidStrings.UI_TEST_AGAIN.t(lang), running == ExperimentKind.SHADOWLINK, running == null && !vpnOn(c),
        note = if (vpnOn(c)) AndroidStrings.UI_DISCONNECT_THE_VPN_BEFORE_MEASURING.t(lang) else step?.let { String.format(AndroidStrings.UI_TESTING_NOW.t(lang), it) }) { c.s3.runShadowLink() }
    if (r == null) { EmptyPanel(col, AndroidStrings.UI_NO_DISCOVERY_YET.t(lang), AndroidStrings.UI_READS_WHAT_THIS_NETWORK_ALLOWS.t(lang)); return }
    GroupLabel(col, netLabel(r.networkLabel) + " · " + agoText(r.at, System.currentTimeMillis(), lang))
    Panel(col) {
        KeyValue(col, S3.LAB_EGRESS.t(lang), egressText(r.egress, lang), egressColor(col, r.egress)); Hairline(col)
        KeyValue(col, S3.LAB_PORTAL.t(lang), portalText(r.captivePortal, lang)); Hairline(col)
        yesNo(col, r.dnsHonest, lang, S3.LAB_HONEST.t(lang), S3.LAB_TAMPERED.t(lang)).let { (t, k) -> KeyValue(col, "DNS", t, k) }; Hairline(col)
        yesNo(col, r.udpOpen, lang, S3.LAB_OPEN.t(lang), S3.LAB_FILTERED.t(lang)).let { (t, k) -> KeyValue(col, "UDP", t, k) }; Hairline(col)
        yesNo(col, r.tlsOpen, lang, S3.LAB_OPEN.t(lang), S3.LAB_FILTERED.t(lang)).let { (t, k) -> KeyValue(col, "TLS", t, k) }; Hairline(col)
        KeyValue(col, AndroidStrings.UI_CONFIDENCE.t(lang), ltr("${(r.confidence * 100).toInt()}%"))
    }
    if (r.recommended.isNotEmpty()) {
        GroupLabel(col, S3.LAB_ORDER.t(lang))
        Panel(col) {
            r.recommended.forEachIndexed { i, h ->
                if (i > 0) Hairline(col, 14.dp)
                Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                    LabText("${i + 1}", col.accent, 14.sp, FontWeight.Bold, maxLines = 1)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        LabText(transportText(h.transport.name, lang), col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                        LabText(hintReason(h.reason, lang), col.text2, 12.sp, maxLines = 2)
                    }
                }
            }
        }
    }
    if (r.blockedServices.isNotEmpty() || r.workingServices.isNotEmpty()) {
        GroupLabel(col, S3.LAB_SERVICES.t(lang))
        Panel(col) {
            if (r.workingServices.isNotEmpty()) KeyValue(col, S3.LAB_OPENS.t(lang), r.workingServices.joinToString(", "), col.good)
            if (r.blockedServices.isNotEmpty()) { if (r.workingServices.isNotEmpty()) Hairline(col); KeyValue(col, S3.LAB_BLOCKED.t(lang), r.blockedServices.joinToString(", "), col.bad) }
        }
    }
    Footnote(col, S3.LAB_SHADOW_FOOT.t(lang))
}

private fun portalText(p: String, lang: String) = when (p.uppercase()) {
    "CAPTIVE" -> S3.LAB_PORTAL_YES.t(lang); "NONE", "OPEN", "CLEAR" -> S3.LAB_PORTAL_NO.t(lang); else -> ltr(p.lowercase().replace('_', ' '))
}

@Composable
private fun ServicesPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    val running by c.s3.labRunning.collectAsState()
    RunRow(col, S3.LAB_CHECK.t(lang), running == ExperimentKind.SERVICES, running == null,
        note = if (vpnOn(c)) AndroidStrings.UI_THE_VPN_IS_ON_SO.t(lang) else null) { c.s3.runServices() }
    val rep = book.lastServices
    if (rep == null) { EmptyPanel(col, AndroidStrings.UI_NO_CHECK_YET.t(lang), AndroidStrings.UI_DO_THE_SITES_YOU_USE.t(lang)); return }
    GroupLabel(col, (if (rep.throughVpn) S3.LAB_THROUGH_VPN.t(lang) else S3.LAB_DIRECT.t(lang)) + " · " + agoText(rep.at, System.currentTimeMillis(), lang))
    Panel(col) {
        rep.rows.forEachIndexed { i, row ->
            if (i > 0) Hairline(col, 14.dp)
            val tint = when (row.verdict) { "WORKS" -> col.good; "NOT_RUN" -> col.text3; "REGION_BLOCKED" -> col.okay; else -> col.bad }
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(row.title, col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(ltr(row.detail), col.text2, 12.sp, maxLines = 2)
                }
                row.ms?.let { LabText(ltr("$it ms"), col.text2, 12.sp, maxLines = 1); Spacer(Modifier.width(10.dp)) }
                Badge(verdictText(row.verdict, lang), tint)
            }
        }
    }
}

private fun verdictText(v: String, lang: String) = when (v) {
    "WORKS" -> S3.V_WORKS.t(lang); "REGION_BLOCKED" -> S3.V_REGION.t(lang); "FILTERED" -> S3.V_FILTERED.t(lang); "REFUSED" -> S3.V_REFUSED.t(lang)
    "NO_CONNECTION" -> S3.V_NOCONN.t(lang); else -> AndroidStrings.UI_NOT_TESTED.t(lang)
}

@Composable
private fun StepChips(col: LabColors, steps: List<Pair<String, Boolean?>>) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        steps.forEach { (name, ok) -> Badge(name, when (ok) { true -> col.good; false -> col.bad; null -> col.text3 }) }
    }
}

@Composable
private fun LivePage(c: AppController, lang: String) {
    val col = labColors
    val rows by c.s3.liveRows.collectAsState()
    val running by c.s3.labRunning.collectAsState()
    val book by c.book.collectAsState()
    RunRow(col, AndroidStrings.UI_TEST_ALL.t(lang), running == ExperimentKind.LIVE, running == null && book.nodes.isNotEmpty() && !vpnOn(c),
        note = when { book.nodes.isEmpty() -> AndroidStrings.UI_ADD_A_CONFIG_IN_NODES.t(lang); vpnOn(c) -> AndroidStrings.UI_DISCONNECT_THE_VPN_BEFORE_TESTING.t(lang); else -> null }) { c.s3.runLive() }
    if (rows.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NOTHING_RUNNING.t(lang), S3.LAB_LIVE_EMPTY.t(lang)); return }
    GroupLabel(col, String.format(AndroidStrings.UI_TESTS.t(lang), rows.count { it.steps.size >= 3 }, rows.size))
    Panel(col) {
        rows.forEachIndexed { i, r ->
            if (i > 0) Hairline(col, 14.dp)
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(r.node.name, col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    Spacer(Modifier.height(4.dp))
                    if (r.steps.isEmpty()) LabText(AndroidStrings.UI_QUEUED.t(lang), col.text3, 12.sp, maxLines = 1) else StepChips(col, r.steps)
                }
                r.ms?.let { LabText(ltr("$it ms"), col.good, 13.sp, FontWeight.SemiBold, maxLines = 1) }
            }
        }
    }
}

@Composable
private fun RevivePage(c: AppController, lang: String) {
    val col = labColors
    val rows by c.s3.reviveRows.collectAsState()
    val running by c.s3.labRunning.collectAsState()
    val book by c.book.collectAsState()
    val failing = book.nodes.count { it.lastTestOk == false && it.link != null }
    RunRow(col, S3.LAB_REVIVE_RUN.t(lang), running == ExperimentKind.REVIVE, running == null && failing > 0 && !vpnOn(c),
        note = if (vpnOn(c)) AndroidStrings.UI_TURN_THE_VPN_OFF_AND.t(lang) else if (failing == 0) S3.LAB_REVIVE_NONE.t(lang) else String.format(S3.LAB_REVIVE_N.t(lang), failing)) { c.s3.runRevive() }
    if (rows.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NO_REVIVAL_RUN_YET.t(lang), AndroidStrings.UI_TURN_THE_VPN_OFF_AND.t(lang)); return }
    Spacer(Modifier.height(8.dp))
    Panel(col) {
        rows.forEachIndexed { i, r ->
            if (i > 0) Hairline(col, 14.dp)
            Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LabText(r.node.name, col.text, 13.5.sp, FontWeight.SemiBold, Modifier.weight(1f), maxLines = 1)
                    if (r.savedAs != null) Badge(AndroidStrings.UI_SAVED.t(lang), col.good)
                    else if (running != ExperimentKind.REVIVE && r.tried.isNotEmpty()) Badge(AndroidStrings.UI_NO_PATH.t(lang), col.bad)
                }
                if (r.tried.isNotEmpty()) { Spacer(Modifier.height(6.dp)); StepChips(col, r.tried.takeLast(5)) }
            }
        }
    }
    Footnote(col, S3.LAB_REVIVE_FOOT.t(lang))
}

@Composable
private fun FrontingPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.book.collectAsState()
    val clean by c.cleanIps.collectAsState()
    val running by c.s3.labRunning.collectAsState()
    val candidates = remember(book.nodes) { book.nodes.filter { n -> n.link?.let { ConfigDraft.fromLink(it) }?.let { d -> ConfigRevival.fronted(d, "192.0.2.1", null, null) != null } == true } }
    var pick by remember { mutableStateOf(candidates.firstOrNull()?.id) }
    var edge by remember { mutableStateOf(clean.firstOrNull { it.ok }?.ip.orEmpty()) }
    var sni by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("443") }
    GroupLabel(col, AndroidStrings.UI_T_1_CHOOSE_A_SAVED_PROFILE.t(lang))
    if (candidates.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NOTHING_TO_SHOW.t(lang), AndroidStrings.UI_IMPORT_A_VLESS_VMESS_OR.t(lang)); return }
    Panel(col) {
        candidates.forEachIndexed { i, n ->
            if (i > 0) Hairline(col, 14.dp)
            Row(Modifier.fillMaxWidth().clickable { pick = n.id }.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(18.dp).clip(CircleShape).border(2.dp, if (pick == n.id) col.accent else col.text3, CircleShape), contentAlignment = Alignment.Center) {
                    if (pick == n.id) Box(Modifier.size(9.dp).clip(CircleShape).background(col.accent))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    LabText(n.name, col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(ltr(n.protocol.label), col.text2, 12.sp, maxLines = 1)
                }
            }
        }
    }
    GroupLabel(col, AndroidStrings.UI_T_2_ENTER_THE_FRONT_AND.t(lang))
    Panel(col) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LabText(AndroidStrings.UI_FRONT_IP.t(lang), col.text2, 12.sp, maxLines = 1)
            LtrField { Field(edge, { edge = it.trim().take(45) }, "203.0.113.10", mono = true) }
            if (clean.any { it.ok }) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                clean.filter { it.ok }.take(4).forEach { p -> Chip(ltr(p.ip), edge == p.ip) { edge = p.ip } }
            }
            LabText(AndroidStrings.UI_TLS_SNI_CERTIFICATE_NAME.t(lang), col.text2, 12.sp, maxLines = 1)
            LtrField { Field(sni, { sni = it.trim().take(253) }, S3.LAB_SNI_KEEP.t(lang), mono = true) }
            LabText(AndroidStrings.UI_PORT.t(lang), col.text2, 12.sp, maxLines = 1)
            LtrField { Field(port, { port = it.filter(Char::isDigit).take(5) }, "443", mono = true) }
        }
    }
    GroupLabel(col, AndroidStrings.UI_T_3_TEST_AND_SAVE.t(lang))
    val node = candidates.firstOrNull { it.id == pick }
    RunRow(col, AndroidStrings.UI_TEST_AND_SAVE_FRONTED_PROFILE.t(lang), running == ExperimentKind.FRONTING, running == null && node != null && edge.isNotBlank()) {
        node?.let { c.s3.saveFronted(it, edge, sni, port) }
    }
    Footnote(col, AndroidStrings.UI_USE_THE_PUBLIC_IP_TLS.t(lang))
}

@Composable
private fun TransportToolsPage(c: AppController, lang: String) {
    val col = labColors
    val clean by c.cleanIps.collectAsState()
    val cleanRunning by c.cleanRunning.collectAsState()
    GroupLabel(col, S3.LAB_CLEAN.t(lang))
    RunRow(col, AndroidStrings.UI_LAB_SCAN_CLEAN_IPS.t(lang), cleanRunning, !vpnOn(c), note = if (vpnOn(c)) AndroidStrings.UI_DISCONNECT_THE_VPN_FIRST.t(lang) else null) { c.startCleanIps() }
    val ok = clean.filter { it.ok }
    if (clean.isNotEmpty()) {
        Panel(col) {
            KeyValue(col, S3.LAB_CLEAN_FOUND.t(lang), "${ok.size} / ${clean.size}", if (ok.isNotEmpty()) col.good else col.bad)
            ok.take(8).forEach { p -> Hairline(col); KeyValue(col, ltr(p.ip), p.handshakeMs?.let { ltr("$it ms") } ?: "—") }
        }
        if (ok.isNotEmpty()) Row(Modifier.padding(horizontal = Gutter, vertical = 10.dp)) {
            LabSecondaryButton(col, S3.LAB_CLEAN_USE.t(lang), Filled.Check, color = col.accent) { c.useCleanIpsForCdnEdge(); c.message.value = S3.LAB_CLEAN_USED.t(lang) }
        }
    }
    Footnote(col, S3.LAB_CLEAN_FOOT.t(lang))
}

@Composable
private fun NetworksPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    val net by c.s3.currentNetwork.collectAsState()
    val key = net?.first
    if (book.networks.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NO_NETWORK_MEASURED_YET.t(lang), S3.LAB_NETWORKS_B.t(lang)); return }
    Spacer(Modifier.height(8.dp))
    Panel(col) {
        book.networks.sortedByDescending { it.lastSeen }.forEachIndexed { i, n ->
            if (i > 0) Hairline(col, 14.dp)
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(netLabel(n.label), col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(String.format(S3.LAB_NET_LINE.t(lang), n.visits, agoText(n.lastSeen, System.currentTimeMillis(), lang)), col.text2, 12.sp, maxLines = 1)
                    Spacer(Modifier.height(6.dp))
                    Meter(col, n.health?.div(100f), when { (n.health ?: 0) >= 70 -> col.good; (n.health ?: 0) >= 40 -> col.okay; else -> col.bad }, Modifier.fillMaxWidth(0.6f))
                }
                if (n.key == key) Badge(AndroidStrings.UI_CURRENT_MEASURED_NOW.t(lang), col.accent)
                else LabText(n.health?.let { ltr("$it%") } ?: "—", col.text2, 13.sp, FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
    Footnote(col, AndroidStrings.UI_OTHER_NETWORKS_SHOW_THEIR_LAST.t(lang))
}

@Composable
private fun ExperimentsPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    if (book.experiments.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NO_EXPERIMENTS_YET.t(lang), S3.LAB_EXPERIMENTS_EMPTY.t(lang)); return }
    Spacer(Modifier.height(8.dp))
    Panel(col) {
        book.experiments.take(40).forEachIndexed { i, e ->
            if (i > 0) Hairline(col, 14.dp)
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(e.title, col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(labEvidence(e.detail, lang) + " · " + agoText(e.at, System.currentTimeMillis(), lang), col.text2, 12.sp, maxLines = 2)
                }
                Badge(when (e.state) { ExperimentState.PASSED -> S3.PASSED.t(lang); ExperimentState.FAILED -> S3.FAILED.t(lang); ExperimentState.RUNNING -> AndroidStrings.UI_RUNNING.t(lang)
                    ExperimentState.CANCELLED -> S3.CANCELLED.t(lang) },
                    when (e.state) { ExperimentState.PASSED -> col.good; ExperimentState.FAILED -> col.bad; else -> col.text3 })
            }
        }
    }
}

@Composable
private fun DiscoveriesPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    if (book.discoveries.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NO_DISCOVERIES_YET.t(lang), AndroidStrings.UI_FINDINGS_FROM_EXPERIMENTS_AND_RESEARCH.t(lang)); return }
    Spacer(Modifier.height(8.dp))
    Panel(col) {
        book.discoveries.take(60).forEachIndexed { i, d ->
            if (i > 0) Hairline(col, 14.dp)
            val (t, tint) = when (d.kind) {
                DiscoveryKind.TRANSPORT_WORKS -> S3.D_WORKS.t(lang) to col.good; DiscoveryKind.TRANSPORT_BLOCKED -> S3.D_BLOCKED.t(lang) to col.bad
                DiscoveryKind.DNS_TAMPERED -> S3.D_DNS.t(lang) to col.bad; DiscoveryKind.CAPTIVE_PORTAL -> S3.D_PORTAL.t(lang) to col.okay
                DiscoveryKind.SERVICE_BLOCKED -> S3.D_SERVICE.t(lang) to col.okay; DiscoveryKind.CONFIG_REVIVED -> S3.D_REVIVED.t(lang) to col.good
                DiscoveryKind.FRONTING_WORKS -> S3.D_FRONTING.t(lang) to col.good
            }
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(d.subject, col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(labEvidence(d.evidence, lang) + " · " + agoText(d.at, System.currentTimeMillis(), lang), col.text2, 12.sp, maxLines = 2)
                }
                Badge(t, tint)
            }
        }
    }
}

@Composable
private fun VerifiedPage(c: AppController, lang: String) {
    val col = labColors
    val book by c.s3.labBook.collectAsState()
    val list = book.verified.filter { it.state != PromotionState.RETIRED }
    if (list.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NO_VERIFIED_PROFILES.t(lang), AndroidStrings.UI_A_COPY_BECOMES_VERIFIED_AFTER.t(lang)); return }
    Spacer(Modifier.height(8.dp))
    Panel(col) {
        list.forEachIndexed { i, v ->
            if (i > 0) Hairline(col, 14.dp)
            Row(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(v.name, col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(String.format(S3.LAB_PASSES.t(lang), v.passes, v.passes + v.fails) + (v.lastMs?.let { " · " + ltr("$it ms") } ?: ""), col.text2, 12.sp, maxLines = 1)
                }
                Badge(if (v.state == PromotionState.VERIFIED) AndroidStrings.UI_VERIFIED.t(lang) else S3.CANDIDATE.t(lang), if (v.state == PromotionState.VERIFIED) col.good else col.okay)
                Spacer(Modifier.width(8.dp))
                LabSecondaryButton(col, if (v.disabled) S3.ENABLE.t(lang) else S3.DISABLE.t(lang), null) { c.s3.disableVerified(v.nodeId, v.network, !v.disabled) }
                Spacer(Modifier.width(6.dp))
                LabSecondaryButton(col, S3.RETIRE.t(lang), null, color = col.bad) { c.s3.retireVerified(v.nodeId, v.network) }
            }
        }
    }
    Footnote(col, AndroidStrings.UI_A_COPY_BECOMES_VERIFIED_AFTER.t(lang))
}

@Composable
private fun ResearchPage(c: AppController, lang: String) {
    val col = labColors
    val items by c.s3.research.collectAsState()
    val busy by c.s3.researchBusy.collectAsState()
    RunRow(col, AndroidStrings.UI_CHECK_SOURCES.t(lang), busy) { c.s3.refreshResearch() }
    if (items.isEmpty()) { EmptyPanel(col, AndroidStrings.UI_NO_RESEARCH_YET.t(lang), AndroidStrings.UI_CHECK_SOURCES_TO_LOOK_FOR.t(lang)); return }
    Spacer(Modifier.height(8.dp))
    Panel(col) {
        items.forEachIndexed { i, it ->
            if (i > 0) Hairline(col, 14.dp)
            Row(Modifier.fillMaxWidth().clickable { runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(it.url)) } }.padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    LabText(ltr(it.title), col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(ltr("sing-box · ${it.at.take(10)}"), col.text2, 12.sp, maxLines = 1)
                }
                Badge(if (it.prerelease) S3.EXPERIMENTAL.t(lang) else S3.STABLE.t(lang), if (it.prerelease) col.okay else col.info)
                Spacer(Modifier.width(8.dp))
                Icon(com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled.OpenInNew, null, tint = col.text3, modifier = Modifier.size(16.dp))
            }
        }
    }
    Footnote(col, AndroidStrings.UI_RESEARCH_READS_PUBLIC_RELEASE_NOTES.t(lang))
}
