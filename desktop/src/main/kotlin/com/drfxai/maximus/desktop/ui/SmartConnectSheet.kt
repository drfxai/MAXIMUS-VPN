package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.ipc.HelperStatus
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.smart.SmartSearch
import com.drfxai.maximus.core.smart.SmartSearch.Badge as StageBadge
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme

/**
 * The Home entry to the Smart Connect sheet (the Android SmartConnectEntry): where the search stands, in one line.
 */
@Composable
fun SmartConnectEntry(status: HelperStatus, mode: SmartSearch.Mode, nodes: List<Node>, lang: String, onOpen: () -> Unit) {
    val colors = AppTheme.colors
    val t = SmartSearch.totals(status)
    val (title, detail) = when (mode) {
        SmartSearch.Mode.SEARCHING -> Pair(
            status.current?.let { String.format(S.SC_TRYING.t(lang), stageTitle(it, status.currentLabel, nodes, lang)) } ?: AndroidStrings.UI_SMART_CONNECT.t(lang),
            totalsLine(t, lang))
        SmartSearch.Mode.CONNECTED -> Pair(
            SmartSearch.found(status)?.let { String.format(S.SC_FOUND.t(lang), stageTitle(it.candidate, it.title, nodes, lang)) } ?: AndroidStrings.UI_SMART_CONNECT.t(lang),
            if (status.message == "verified") S.SC_TRAFFIC_VERIFIED.t(lang) else S.SC_REAL_PAGES.t(lang))
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(14.dp)).background(colors.surfaceCard)
            .border(1.dp, colors.borderSubtle, RoundedCornerShape(14.dp)).clickable(onClick = onOpen).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            androidx.compose.material3.Text(AndroidStrings.UI_SMART_CONNECT.t(lang), color = colors.textMuted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            androidx.compose.material3.Text(title, color = colors.textPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            androidx.compose.material3.Text(detail, color = colors.textSecondary, fontSize = 12.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        ForwardChevron()
    }
}

private fun totalsLine(t: SmartSearch.Totals, lang: String) =
    "${t.tested} ${AndroidStrings.UI_TESTED.t(lang)} · ${t.verified} ${AndroidStrings.UI_VERIFIED.t(lang)} · ${t.failed} ${AndroidStrings.UI_FAILED.t(lang)}"

/** A stage's method in the UI language (the helper names them in English). */
private fun stageTitle(candidate: String, helperLabel: String?, nodes: List<Node>, lang: String): String =
    selectionLabel(candidate, nodes, lang).takeIf { it != candidate } ?: helperLabel ?: candidate

/**
 * Smart Connect, stage by stage (the Android SmartConnectSheet): while searching, what each stage tried and how it
 * went, with Stop; once connected, the method that was found, the evidence that it carries traffic and how it was
 * found. Drawn with the Android LAB palette and components; every figure is from the helper's status.
 */
@Composable
fun SmartConnectSheetContent(status: HelperStatus, mode: SmartSearch.Mode, nodes: List<Node>, lang: String, onStop: () -> Unit, onClose: () -> Unit) {
    val c = labColors
    Column(
        Modifier.widthIn(max = 620.dp).fillMaxWidth().heightIn(max = 700.dp)
            .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(c.bg)
            .verticalScroll(rememberScrollState()).padding(bottom = 16.dp)
    ) {
        // The bottom sheet's drag handle.
        Box(Modifier.fillMaxWidth().padding(top = 10.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.width(32.dp).height(4.dp).clip(RoundedCornerShape(2.dp)).background(c.text3.copy(alpha = 0.4f)))
        }
        val phrase = if (mode == SmartSearch.Mode.SEARCHING) S.SC_SEARCHING_PHRASE.t(lang) else AndroidStrings.UI_CONNECTED_2.t(lang)
        TitleBar(c, AndroidStrings.UI_SMART_CONNECT.t(lang), S.SC_THIS_NETWORK.t(lang) + " · " + phrase) {
            Box(Modifier.size(36.dp).clip(RoundedCornerShape(18.dp)).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                Icon(Filled.Close, contentDescription = AndroidStrings.UI_CLOSE.t(lang), tint = c.text2, modifier = Modifier.size(18.dp))
            }
        }
        Spacer(Modifier.height(10.dp))
        when (mode) {
            SmartSearch.Mode.SEARCHING -> Searching(c, status, nodes, lang, onStop)
            SmartSearch.Mode.CONNECTED -> Connected(c, status, nodes, lang)
        }
    }
}

@Composable
private fun Searching(c: LabColors, s: HelperStatus, nodes: List<Node>, lang: String, onStop: () -> Unit) {
    val t = SmartSearch.totals(s)
    val position by animateFloatAsState(SmartSearch.position(s) ?: 0f, tween(450), label = "scPosition")
    Panel(c) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            val cur = s.current
            LabText(cur?.let { String.format(S.SC_TRYING.t(lang), stageTitle(it, s.currentLabel, nodes, lang)) } ?: S.SC_PREPARING.t(lang), c.text, 15.sp, FontWeight.SemiBold, maxLines = 2)
            SmartSearch.rows(s).firstOrNull { it.current }?.budgetSeconds?.let {
                LabText(String.format(S.SC_BUDGET.t(lang), it), c.text2, 12.5.sp, modifier = Modifier.padding(top = 4.dp), maxLines = 3, lineHeight = 17.sp)
            }
            Meter(c, position, c.accent, Modifier.padding(top = 12.dp).fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Total(c, t.tested, AndroidStrings.UI_TESTED.t(lang), Modifier.weight(1f))
                Total(c, t.verified, AndroidStrings.UI_VERIFIED.t(lang), Modifier.weight(1f))
                Total(c, t.failed, AndroidStrings.UI_FAILED.t(lang), Modifier.weight(1f))
            }
        }
    }
    GroupLabel(c, S.SC_STAGES.t(lang))
    Stages(c, SmartSearch.rows(s), nodes, lang)
    LabSecondaryButton(c, AndroidStrings.UI_STOP.t(lang), Filled.Stop, Modifier.padding(horizontal = Gutter).padding(top = 12.dp).fillMaxWidth(), onClick = onStop)
    Footnote(c, S.SC_SEARCH_NOTE.t(lang))
}

@Composable
private fun Connected(c: LabColors, s: HelperStatus, nodes: List<Node>, lang: String) {
    val found = SmartSearch.found(s)
    Panel(c) {
        Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LabText(found?.let { stageTitle(it.candidate, it.title, nodes, lang) } ?: (s.currentLabel ?: ""), c.text, 15.sp, FontWeight.SemiBold, Modifier.weight(1f), maxLines = 2)
                Spacer(Modifier.width(10.dp))
                Badge(if (s.message == "verified") S.SC_TRAFFIC_VERIFIED.t(lang) else AndroidStrings.UI_VERIFIED.t(lang), c.good)
            }
            found?.seconds?.let { LabText(String.format(S.SC_FOUND_IN.t(lang), it, SmartSearch.rows(s).indexOfFirst { r -> r.badge == StageBadge.VERIFIED } + 1),
                c.text2, 12.5.sp, modifier = Modifier.padding(top = 4.dp), maxLines = 3, lineHeight = 17.sp) }
        }
        KeyValue(c, S.SC_TEST_PATH.t(lang), S.SC_TEST_PATH_VALUE.t(lang))
        s.exit?.let { e ->
            KeyValue(c, S.EXIT_IP.t(lang), ltr(e.ip))
            e.country?.let { KeyValue(c, S.COUNTRY.t(lang), java.util.Locale("", it).getDisplayCountry(java.util.Locale(lang)).ifBlank { it }) }
            if (e.latencyMs > 0) KeyValue(c, AndroidStrings.UI_LATENCY.t(lang), ltr("${e.latencyMs} ms"))
        }
        Spacer(Modifier.height(4.dp))
    }
    GroupLabel(c, S.SC_HOW_FOUND.t(lang))
    Stages(c, SmartSearch.rows(s), nodes, lang)
    Footnote(c, S.SC_CONNECTED_NOTE.t(lang))
}

@Composable
private fun Total(c: LabColors, value: Int, label: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(10.dp)).background(c.cardAlt).padding(horizontal = 12.dp, vertical = 10.dp)) {
        LabText(ltr("$value"), c.text, 19.sp, FontWeight.SemiBold, maxLines = 1)
        LabText(label, c.text2, 12.sp, maxLines = 1)
    }
}

@Composable
private fun Stages(c: LabColors, rows: List<SmartSearch.Row>, nodes: List<Node>, lang: String) {
    Panel(c) {
        rows.forEachIndexed { i, r ->
            if (i > 0) Hairline(c)
            Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                val tint = when { r.current -> c.accent; r.badge == StageBadge.VERIFIED -> c.good; else -> null }
                Box(Modifier.widthIn(min = 28.dp).height(28.dp).clip(RoundedCornerShape(7.dp)).background(tint?.copy(alpha = 0.16f) ?: c.cardAlt).padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center) { LabText(ltr(r.label), tint ?: c.text2, 12.sp, FontWeight.SemiBold, maxLines = 1) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    LabText(stageTitle(r.candidate, r.title, nodes, lang), c.text, 14.sp, FontWeight.Medium, maxLines = 2)
                    LabText(stageDetail(r, lang), c.text3, 12.sp, maxLines = 3, lineHeight = 16.sp)
                }
                Spacer(Modifier.width(10.dp))
                Badge(badgeText(r.badge, lang), badgeColor(c, r.badge))
            }
        }
    }
}

private fun stageDetail(r: SmartSearch.Row, lang: String): String = when (r.badge) {
    StageBadge.VERIFIED -> String.format(S.SC_DETAIL_VERIFIED.t(lang), r.seconds ?: 0)
    StageBadge.FAILED -> String.format(S.SC_DETAIL_FAILED.t(lang), r.seconds ?: 0) +
        (r.failureCode?.let { code -> runCatching { com.drfxai.maximus.core.failure.FailureCode.valueOf(code) }.getOrNull()?.let { " · " + failureText(it, lang) } } ?: "")
    StageBadge.TESTING -> r.budgetSeconds?.let { String.format(S.SC_BUDGET.t(lang), it) } ?: S.SC_RUNNING.t(lang)
    StageBadge.WAITING -> S.SC_DETAIL_WAITING.t(lang)
    StageBadge.NOT_REACHED -> S.SC_DETAIL_NOT_REACHED.t(lang)
}

private fun badgeText(b: StageBadge, lang: String): String = when (b) {
    StageBadge.TESTING -> S.SC_BADGE_TESTING.t(lang)
    StageBadge.VERIFIED -> AndroidStrings.UI_VERIFIED.t(lang)
    StageBadge.FAILED -> AndroidStrings.UI_FAILED.t(lang)
    StageBadge.WAITING -> S.SC_BADGE_WAITING.t(lang)
    StageBadge.NOT_REACHED -> S.SC_BADGE_NOT_REACHED.t(lang)
}

private fun badgeColor(c: LabColors, b: StageBadge): Color = when (b) {
    StageBadge.TESTING -> c.accent
    StageBadge.VERIFIED -> c.good
    StageBadge.FAILED -> c.bad
    StageBadge.WAITING, StageBadge.NOT_REACHED -> c.text3
}
