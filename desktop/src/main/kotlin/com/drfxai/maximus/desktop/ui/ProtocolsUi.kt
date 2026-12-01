package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.lab.LabFamily
import com.drfxai.maximus.core.lab.LabPriority
import com.drfxai.maximus.core.lab.LabResult
import com.drfxai.maximus.core.lab.ProtocolLab
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled
import com.drfxai.maximus.desktop.ui.icons.Filled

/*
 * Protocols (the Android ui/protocols ProtocolsContent): which protocol families work on this network, from real
 * requests through the user's saved configs, ranked by success, latency and jitter. The Android "test on your 3X-UI
 * server" source belongs to Panels, which the Windows app does not include, so saved configs are the source.
 */

private fun LabFamily.icon(): ImageVector = when (this) {
    LabFamily.REALITY, LabFamily.XHTTP -> Filled.VerifiedUser; LabFamily.HYSTERIA2 -> Filled.Bolt; LabFamily.WIREGUARD -> Filled.VpnLock
    LabFamily.HTTPUPGRADE, LabFamily.WEBSOCKET, LabFamily.CDN -> Filled.Cloud; LabFamily.VLESS_TCP -> Filled.Route; LabFamily.VMESS -> Filled.Hub
    LabFamily.TROJAN -> Filled.Security; LabFamily.SHADOWSOCKS -> Filled.Lock; LabFamily.OTHER -> Filled.Layers
}

private fun LabFamily.tint(c: LabColors): Color = when (this) {
    LabFamily.REALITY, LabFamily.XHTTP -> c.accent; LabFamily.HYSTERIA2 -> Color(0xFFF59E0B); LabFamily.WIREGUARD -> Color(0xFF10B981)
    LabFamily.HTTPUPGRADE, LabFamily.WEBSOCKET, LabFamily.CDN -> c.info; LabFamily.TROJAN -> Color(0xFFEC4899); LabFamily.SHADOWSOCKS -> Color(0xFF14B8A6)
    else -> c.accent2
}

private fun scoreColor(c: LabColors, score: Int) = when { score >= 80 -> c.good; score >= 55 -> c.okay; else -> c.bad }

@Composable
private fun Gauge(c: LabColors, percent: Int?, size: Dp, value: String, label: String) {
    val sweep by animateFloatAsState(((percent ?: 0).coerceIn(0, 100)) / 100f, tween(700), label = "gauge")
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val w = 8.dp.toPx()
            drawArc(c.cardAlt, 135f, 270f, false, style = Stroke(w, cap = StrokeCap.Round))
            if (percent != null) drawArc(Brush.sweepGradient(listOf(c.accent2, c.accent, c.accent2)), 135f, 270f * sweep, false, style = Stroke(w, cap = StrokeCap.Round))
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            LabText(value, c.text, (size.value / 4.2f).sp, FontWeight.ExtraBold, maxLines = 1)
            LabText(label, c.text2, 11.sp, maxLines = 1)
        }
    }
}

@Composable
private fun GradientButton(c: LabColors, text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(14.dp))
        .background(if (enabled) Brush.linearGradient(listOf(c.accent, c.accent2)) else Brush.linearGradient(listOf(c.cardAlt, c.cardAlt)))
        .clickable(enabled = enabled, onClick = onClick), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = if (enabled) c.onAccent else c.text2, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
        LabText(text, if (enabled) c.onAccent else c.text2, 15.sp, FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun Segmented(c: LabColors, selected: LabPriority, lang: String, onSelect: (LabPriority) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.cardAlt).padding(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        LabPriority.entries.forEach { p ->
            val on = p == selected
            Box(Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(if (on) c.card else Color.Transparent).clickable { onSelect(p) }.padding(vertical = 8.dp),
                contentAlignment = Alignment.Center) {
                LabText(when (p) { LabPriority.BALANCED -> S3.PRIORITY_BALANCED; LabPriority.FASTEST -> S3.SORT_FASTEST; LabPriority.MOST_STABLE -> S3.SORT_STABLE }.t(lang),
                    if (on) c.text else c.text2, 12.5.sp, FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Bars(c: LabColors, level: Int, color: Color) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        (1..4).forEach { i -> Box(Modifier.width(3.dp).height((4 + i * 3).dp).clip(RoundedCornerShape(1.dp)).background(if (i <= level) color else c.cardAlt)) }
    }
}

@Composable
private fun TileIcon(icon: ImageVector, tint: Color, size: Dp = 33.dp) {
    Box(Modifier.size(size).clip(RoundedCornerShape(9.dp)).background(Brush.linearGradient(listOf(tint, tint.copy(alpha = .68f)))), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(size * 0.55f))
    }
}

@Composable
fun ProtocolsScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val palette = labColors
    val col = if (palette.dark) palette.copy(bg = Color(0xFF0D0E12), card = Color(0xFF15151D), cardAlt = Color(0xFF1B1B25), stroke = Color(0xFF2A2A36), text3 = Color(0xFF9293A6)) else palette
    val s by c.s3.protocols.collectAsState()
    val book by c.book.collectAsState()
    val counts = book.nodes.groupingBy { LabFamily.of(it) }.eachCount()
    val working = s.results.filter { it.works }
    val chosen = working.firstOrNull { it.family == s.selected } ?: working.firstOrNull()
    val done = !s.running && s.testedAt > 0
    Box(Modifier.fillMaxSize().background(col.bg), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.fillMaxWidth().height(340.dp).background(Brush.verticalGradient(listOf(col.glow.copy(alpha = if (col.dark) 0.35f else 0.6f), Color.Transparent))))
        Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                        Icon(AutoMirroredFilled.ArrowBack, AndroidStrings.UI_BACK.t(lang), tint = col.text, modifier = Modifier.size(22.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(AndroidStrings.UI_PROTOCOLS.t(lang), color = col.text, style = TextStyle(fontFamily = MaximusFont, fontSize = 28.sp, fontWeight = FontWeight.Bold))
                        LabText(when { s.running -> S3.PROTO_TESTING; done -> S3.PROTO_TESTED; else -> S3.PROTO_TEST_YOUR }.t(lang).let {
                            if (done) String.format(it, agoText(s.testedAt, System.currentTimeMillis(), lang)) else it }, col.text2, 13.sp)
                    }
                    Row(Modifier.clip(RoundedCornerShape(12.dp)).background(col.cardAlt).border(1.dp, col.stroke, RoundedCornerShape(12.dp)).heightIn(min = 40.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Filled.FolderOpen, null, tint = col.text2, modifier = Modifier.size(14.dp)); Spacer(Modifier.width(6.dp))
                        LabText(AndroidStrings.UI_SAVED_CONFIGS.t(lang), col.text, 12.sp, FontWeight.SemiBold, maxLines = 1)
                    }
                }
                if (s.error.isNotBlank()) Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(col.bad.copy(alpha = 0.12f)).border(1.dp, col.bad.copy(alpha = 0.3f), RoundedCornerShape(16.dp)).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.ErrorOutline, null, tint = col.bad, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(10.dp))
                    LabText(s.error, col.text, 13.sp, FontWeight.Medium, Modifier.weight(1f), maxLines = 4, lineHeight = 18.sp)
                }
                when {
                    s.running -> {
                        val percent = if (s.total <= 0) 2 else (s.done * 100 / s.total).coerceIn(2, 100)
                        Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(24.dp)).padding(20.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Gauge(col, percent, 112.dp, "$percent%", AndroidStrings.UI_TESTING.t(lang))
                                Spacer(Modifier.width(18.dp))
                                Column(Modifier.weight(1f)) {
                                    LabText(AndroidStrings.UI_IN_PROGRESS.t(lang), col.accent, 11.sp, FontWeight.Bold, letterSpacing = 1.sp, maxLines = 1)
                                    Spacer(Modifier.height(4.dp))
                                    LabText(String.format(S3.PROTO_ROUND.t(lang), (s.done + 1).coerceAtMost(s.total), s.total), col.text, 17.sp, FontWeight.SemiBold, maxLines = 3)
                                    Spacer(Modifier.height(4.dp))
                                    LabText(AndroidStrings.UI_KEEP_THIS_SCREEN_OPEN_EACH.t(lang), col.text2, 13.sp, lineHeight = 18.sp, maxLines = 3)
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            GradientButton(col, AndroidStrings.UI_CANCEL.t(lang), Filled.Stop) { c.s3.cancelProtocols() }
                        }
                    }
                    done && chosen != null -> {
                        val tested = s.results.count { it.wasMeasured }
                        Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(24.dp)).padding(20.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Gauge(col, chosen.score, 112.dp, "${chosen.score}", AndroidStrings.UI_SCORE.t(lang))
                                Spacer(Modifier.width(18.dp))
                                Column(Modifier.weight(1f)) {
                                    LabText((if (chosen === working.first()) S3.BEST_MATCH.t(lang) else AndroidStrings.UI_YOUR_CHOICE.t(lang)), col.accent, 11.sp, FontWeight.Bold, letterSpacing = 1.sp, maxLines = 1)
                                    Spacer(Modifier.height(4.dp))
                                    LabText(chosen.family.displayName, col.text, 24.sp, FontWeight.Bold, maxLines = 1)
                                    Spacer(Modifier.height(4.dp))
                                    LabText(String.format(S3.PROTO_SUMMARY.t(lang), working.size, tested), col.text2, 13.sp, lineHeight = 18.sp, maxLines = 3)
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                StatBox(col, AndroidStrings.UI_LATENCY.t(lang), chosen.medianMs?.let { ltr("$it ms") } ?: "–", Modifier.weight(1f))
                                StatBox(col, S.BENCH_JITTER.t(lang), chosen.jitterMs?.let { ltr("±$it ms") } ?: "–", Modifier.weight(1f))
                                StatBox(col, S3.SUCCESS.t(lang), ltr("${chosen.successes} / ${chosen.measuredRounds}"), Modifier.weight(1f))
                            }
                        }
                    }
                    done -> Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(24.dp)).padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TileIcon(Filled.ErrorOutline, col.bad, 52.dp); Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                LabText(if (s.results.any { it.wasMeasured }) S3.NO_CONFIG_ANSWERED.t(lang) else AndroidStrings.UI_NO_TESTS_COMPLETED.t(lang), col.text, 19.sp, FontWeight.Bold, maxLines = 1)
                                LabText(S3.NO_CONFIG_HINT.t(lang), col.text2, 13.sp, lineHeight = 18.sp, maxLines = 4)
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        GradientButton(col, AndroidStrings.UI_TEST_AGAIN.t(lang), Filled.Refresh) { c.s3.runProtocols() }
                    }
                    else -> Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(18.dp)).padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Gauge(col, null, 92.dp, "${counts.size}", S3.PROTOCOLS_WORD.t(lang))
                            Spacer(Modifier.width(12.dp)); Box(Modifier.width(1.dp).height(77.dp).background(col.stroke)); Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                LabText(AndroidStrings.UI_NETWORK_CHECK.t(lang), col.text, 20.sp, FontWeight.Bold)
                                Spacer(Modifier.height(4.dp))
                                LabText(S3.PROTO_START_BODY.t(lang), col.text2, 13.sp, lineHeight = 18.sp, maxLines = 4)
                            }
                        }
                        Spacer(Modifier.height(18.dp))
                        Segmented(col, s.priority, lang) { c.s3.setPriority(it) }
                        Spacer(Modifier.height(14.dp))
                        GradientButton(col, AndroidStrings.UI_RUN_NETWORK_TEST.t(lang), Filled.PlayArrow) { c.s3.runProtocols() }
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            LabText(String.format(S3.ROUNDS.t(lang), ProtocolLab.DEFAULT_ROUNDS), col.text2, 12.sp)
                            LabText(AndroidStrings.UI_NO_SERVER_NEEDED.t(lang), col.text2, 12.sp)
                        }
                    }
                }
                if (done && s.results.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        LabText(S3.RANKING.t(lang), col.text2, 12.sp, FontWeight.SemiBold, Modifier.weight(1f), maxLines = 1)
                        LabText(S3.RETEST.t(lang), col.accent, 12.5.sp, FontWeight.SemiBold, Modifier.clip(RoundedCornerShape(8.dp)).clickable { c.s3.runProtocols() }.padding(4.dp), maxLines = 1)
                    }
                    Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(20.dp))) {
                        s.results.forEachIndexed { i, r ->
                            RankRow(col, i + 1, r, r.works && r === chosen, lang) { if (r.works) c.s3.selectFamily(r.family) }
                            if (i < s.results.lastIndex) Box(Modifier.padding(start = 70.dp).fillMaxWidth().height(1.dp).background(col.divider))
                        }
                    }
                } else if (!s.running) {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 22.dp, bottom = 8.dp)) { LabText(S3.SAVED_PROTOCOLS.t(lang), col.text2, 12.sp, FontWeight.SemiBold, maxLines = 1) }
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        counts.keys.sortedBy { it.ordinal }.chunked(2).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { f ->
                                    Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(12.dp)).heightIn(min = 62.dp).padding(9.dp),
                                        horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                                        TileIcon(f.icon(), f.tint(col))
                                        Column(Modifier.weight(1f)) {
                                            LabText(f.displayName, col.text, 13.sp, FontWeight.Bold, maxLines = 2)
                                            LabText(String.format(S3.SAVED_N.t(lang), counts[f] ?: 0), col.text2, 10.sp, maxLines = 2)
                                        }
                                        Box(Modifier.clip(RoundedCornerShape(6.dp)).background(col.cardAlt).padding(horizontal = 6.dp, vertical = 2.dp)) { LabText(f.network, col.text2, 10.sp, FontWeight.SemiBold, maxLines = 1) }
                                    }
                                }
                                if (row.size < 2) Spacer(Modifier.weight(1f))
                            }
                        }
                        if (counts.isEmpty()) LabText(AndroidStrings.UI_ADD_A_CONFIG_IN_NODES.t(lang), col.text2, 13.sp)
                    }
                }
            }
            if (done && chosen != null) Column(Modifier.fillMaxWidth().background(col.bg).padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)) {
                val backups = working.filter { it !== chosen }.map { it.family.displayName }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.Route, null, tint = col.accent, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        LabText(AndroidStrings.UI_SMART_FAILOVER.t(lang), col.text, 14.sp, FontWeight.SemiBold, maxLines = 1)
                        LabText(if (backups.isEmpty()) S3.FAILOVER_NONE.t(lang) else String.format(S3.FAILOVER_NEXT.t(lang), backups.take(2).joinToString(", ")), col.text2, 12.sp, maxLines = 1)
                    }
                }
                Spacer(Modifier.height(10.dp))
                GradientButton(col, String.format(AndroidStrings.UI_CONNECT_WITH.t(lang), chosen.family.displayName), Filled.PowerSettingsNew) { c.s3.useProtocolChoice(); c.connect() }
            }
        }
    }
}

@Composable
private fun StatBox(c: LabColors, label: String, value: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(c.cardAlt).padding(10.dp)) {
        LabText(label, c.text2, 11.sp, maxLines = 1); LabText(value, c.text, 15.sp, FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun RankRow(c: LabColors, rank: Int, r: LabResult, selected: Boolean, lang: String, onClick: () -> Unit) {
    val sc = when { r.works -> scoreColor(c, r.score); r.wasMeasured -> c.okay; else -> c.text2 }
    Row(Modifier.fillMaxWidth().background(if (selected) c.accentSoft else Color.Transparent).clickable(enabled = r.works, onClick = onClick).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(18.dp)) { LabText(if (r.works) "$rank" else "–", if (selected) c.accent else c.text3, 14.sp, FontWeight.Bold, maxLines = 1) }
        Spacer(Modifier.width(4.dp))
        TileIcon(r.family.icon(), if (r.works) r.family.tint(c) else c.text3, 38.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LabText(r.family.displayName, if (r.works) c.text else c.text2, 15.sp, FontWeight.SemiBold, maxLines = 1)
                if (selected) { Spacer(Modifier.width(8.dp)); Icon(Filled.CheckCircle, null, tint = c.accent, modifier = Modifier.size(16.dp)) }
            }
            Spacer(Modifier.height(2.dp))
            val rounds = r.measuredRounds
            LabText(when {
                !r.works -> if (r.wasMeasured) S3.NO_ANSWER.t(lang) else S3.NOT_TESTED.t(lang)
                r.successes == rounds -> ltr("${r.medianMs} ms · ±${r.jitterMs ?: 0} ms · ${r.family.network}")
                else -> ltr("${r.medianMs} ms") + " · " + String.format(S3.N_OF_ANSWERED.t(lang), r.successes, rounds) + " · " + r.family.network
            } + (r.node?.let { " · " + it.name } ?: ""), c.text2, 12.sp, maxLines = 2)
        }
        if (r.works) { Bars(c, when { r.score >= 85 -> 4; r.score >= 70 -> 3; r.score >= 50 -> 2; else -> 1 }, sc); Spacer(Modifier.width(14.dp)) }
        Box(Modifier.widthIn(min = 44.dp).clip(RoundedCornerShape(10.dp)).background(sc.copy(alpha = 0.14f)).padding(horizontal = 7.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
            LabText(when { r.works -> r.score.toString(); r.wasMeasured -> S3.NO_ANSWER.t(lang); else -> S3.NOT_TESTED.t(lang) }, sc, if (r.works) 14.sp else 11.sp, FontWeight.Bold, maxLines = 1)
        }
    }
}
