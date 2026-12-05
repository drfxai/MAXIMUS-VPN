package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.bench.Benchmark
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.core.link.Subscription
import com.drfxai.maximus.core.link.SubscriptionDecoder
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * The Android config tools (app/.../ui/top10, benchmark, importing, subscription), ported for the personal configs on
 * Windows: Top 10, the Benchmark lab, the universal import hub (paste, file and QR code image) and the subscriptions
 * overview. Same Material colour roles, shapes and layout; every figure is measured, never estimated.
 */

/** The hero card at the top of each tool (Android: primaryContainer at 40 %, gradient circle with the tool's icon). */
@Composable
private fun ToolHero(icon: ImageVector, title: String, subtitle: String, onBack: (() -> Unit)? = null, lang: String) {
    val scheme = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = scheme.primaryContainer.copy(alpha = 0.4f)), shape = RoundedCornerShape(16.dp)) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) {
                Box(Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                    Icon(AutoMirroredFilled.ArrowBack, contentDescription = AndroidStrings.UI_BACK.t(lang), tint = scheme.onSurface)
                }
                Spacer(Modifier.width(8.dp))
            }
            Box(Modifier.size(48.dp).clip(CircleShape).background(Brush.linearGradient(listOf(scheme.primary, scheme.tertiary))), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = scheme.onPrimary, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A tool page: the accent wash and a centred column of at most 760 dp, as the other desktop pages. */
@Composable
private fun ToolPage(scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) = Page(scroll = scroll, content = content)

/** The tools of Personal configs (the Android Nodes hub chips). */
@Composable
fun ConfigHubChips(lang: String, onImport: () -> Unit, onSubscriptions: () -> Unit, onBenchmark: () -> Unit, onTop10: () -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HubChip(Filled.FileDownload, AndroidStrings.UI_UNIVERSAL_IMPORT.t(lang), onImport)
        HubChip(Filled.RssFeed, AndroidStrings.UI_SUBSCRIPTIONS.t(lang), onSubscriptions)
        HubChip(Filled.Speed, AndroidStrings.UI_BENCHMARK_LAB.t(lang), onBenchmark)
        HubChip(Filled.EmojiEvents, AndroidStrings.NAV_TOP10.t(lang), onTop10)
    }
}

/** The second row of Nodes hub chips (stage 3): add a server, scan, share, Free configs, VIP, Protocols. */
@Composable
fun ConfigHubChips2(lang: String, freeOn: Boolean, onAdd: () -> Unit, onScan: () -> Unit, onShare: () -> Unit, onFree: () -> Unit, onVip: () -> Unit, onProtocols: () -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        HubChip(Filled.Add, AndroidStrings.UI_ADD_A_SERVER.t(lang), onAdd)
        HubChip(Filled.QrCodeScanner, AndroidStrings.UI_SCAN.t(lang), onScan)
        HubChip(Filled.QrCode, AndroidStrings.UI_SHARE_OFFLINE.t(lang), onShare)
        if (freeOn) HubChip(Filled.Public, AndroidStrings.UI_FREE_CONFIGS.t(lang), onFree)
        HubChip(Filled.WorkspacePremium, "VIP", onVip)
        HubChip(Filled.Hub, AndroidStrings.UI_PROTOCOLS.t(lang), onProtocols)
    }
}

@Composable
private fun HubChip(icon: ImageVector, title: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(10.dp), color = scheme.primaryContainer.copy(alpha = 0.5f), border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.2f)),
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick)) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(title, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = scheme.onPrimaryContainer, maxLines = 1)
        }
    }
}

// ---------------------------------------------------------------- Top 10

private fun categoryTitle(cat: Benchmark.Category, lang: String) = when (cat) {
    Benchmark.Category.OVERALL -> S.TOP_OVERALL
    Benchmark.Category.FASTEST -> S.TOP_FASTEST
    Benchmark.Category.LOWEST_PING -> S.TOP_LOWEST_PING
    Benchmark.Category.MOST_STABLE -> S.TOP_MOST_STABLE
}.t(lang)

private fun categorySubtitle(cat: Benchmark.Category, lang: String) = when (cat) {
    Benchmark.Category.OVERALL -> S.TOP_OVERALL_SUB
    Benchmark.Category.FASTEST -> S.TOP_FASTEST_SUB
    Benchmark.Category.LOWEST_PING -> S.TOP_LOWEST_PING_SUB
    Benchmark.Category.MOST_STABLE -> S.TOP_MOST_STABLE_SUB
}.t(lang)

/** Top 10 (the Android Top10Screen): the user's personal configs ranked from their benchmark results. */
@Composable
fun Top10Screen(c: AppController, lang: String, initial: Benchmark.Category = Benchmark.Category.OVERALL, onOpenBenchmark: () -> Unit) {
    val book by c.book.collectAsState()
    val results by c.benchResults.collectAsState()
    var category by remember { mutableStateOf(initial) }
    val nodes = book.nodes.associateBy { it.id }
    val ranked = Benchmark.top(results.values.filter { it.nodeId in nodes }, category)
    val scheme = MaterialTheme.colorScheme
    ToolPage {
        ToolHero(Filled.EmojiEvents, S.TOP_TITLE.t(lang), categorySubtitle(category, lang), lang = lang)
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Benchmark.Category.entries.forEach { cat ->
                FilterChip(selected = cat == category, onClick = { category = cat }, label = { Text(categoryTitle(cat, lang), style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = scheme.primary, selectedLabelColor = scheme.onPrimary))
            }
        }
        Spacer(Modifier.height(12.dp))
        if (ranked.isEmpty()) {
            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Filled.Speed, contentDescription = null, modifier = Modifier.size(64.dp), tint = scheme.outline)
                    Spacer(Modifier.height(16.dp))
                    Text(S.TOP_EMPTY_TITLE.t(lang), style = MaterialTheme.typography.titleMedium, color = scheme.onSurface)
                    Spacer(Modifier.height(8.dp))
                    Text(S.TOP_EMPTY_HINT.t(lang), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = onOpenBenchmark, shape = RoundedCornerShape(10.dp)) {
                        Icon(Filled.Speed, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(AndroidStrings.UI_BENCHMARK_LAB.t(lang), fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ranked.forEachIndexed { i, r -> nodes[r.nodeId]?.let { n -> RankedNodeCard(i + 1, n, r, category, lang) { c.connectNode(n.id) } } }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** The figures a ranked card shows first and second, for its category. */
fun rankedMetrics(r: Benchmark.Result, category: Benchmark.Category, lang: String): Pair<String, String> {
    // Each figure is its own left-to-right run, so the labels around it read in the UI's direction.
    val ping = r.latencyMs?.let { ltr("$it ms") } ?: "—"
    val speed = r.bytesPerSecond?.let { ltr(Benchmark.speed(it)) } ?: S.BENCH_NO_SPEED.t(lang)
    val score = "${S.BENCH_SCORE.t(lang)} ${ltr("${r.score}")}"
    return when (category) {
        Benchmark.Category.OVERALL -> score to "$ping · $speed"
        Benchmark.Category.FASTEST -> speed to "$ping · $score"
        Benchmark.Category.LOWEST_PING -> ping to (r.jitterMs?.let { "${S.BENCH_JITTER.t(lang)} ${ltr("$it ms")}" } ?: score)
        Benchmark.Category.MOST_STABLE -> "${S.BENCH_STABILITY.t(lang)} ${ltr("${r.stability ?: 0}%")}" to
            "${S.BENCH_JITTER.t(lang)} ${ltr("${r.jitterMs ?: 0} ms")} · ${ltr("${r.passed}/${r.runs}")}"
    }
}

@Composable
private fun RankedNodeCard(rank: Int, n: Node, r: Benchmark.Result, category: Benchmark.Category, lang: String, onConnect: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant.copy(alpha = 0.6f))) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            // Android's gold, silver and bronze medal circles; the place number in every circle.
            val medal = when (rank) { 1 -> Color(0xFFFFD700); 2 -> Color(0xFFC0C0C0); 3 -> Color(0xFFCD7F32); else -> null }
            Surface(Modifier.size(38.dp), shape = CircleShape, color = medal?.copy(alpha = 0.25f) ?: scheme.surface,
                border = medal?.let { BorderStroke(1.5.dp, it.copy(alpha = 0.8f)) }) {
                Box(contentAlignment = Alignment.Center) {
                    Text(ltr("$rank"), fontSize = if (rank <= 3) 18.sp else 14.sp, fontWeight = FontWeight.Bold, color = scheme.onSurface)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(n.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = scheme.onSurface, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(6.dp))
                    Surface(shape = RoundedCornerShape(4.dp), color = scheme.primary.copy(alpha = 0.15f)) {
                        Text(n.protocol.label, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = scheme.primary, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
                Spacer(Modifier.height(4.dp))
                val (primary, secondary) = rankedMetrics(r, category, lang)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(primary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = scheme.primary)
                    Text(" • " + secondary, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.width(8.dp))
            Button(onClick = onConnect, modifier = Modifier.height(36.dp), contentPadding = PaddingValues(horizontal = 12.dp), shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = scheme.primary)) {
                Icon(Filled.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(AndroidStrings.UI_CONNECT_2.t(lang), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

// ---------------------------------------------------------------- Benchmark

private fun modeTitle(m: Benchmark.Mode, lang: String) = when (m) {
    Benchmark.Mode.QUICK -> S.BENCH_QUICK; Benchmark.Mode.BALANCED -> S.BENCH_BALANCED; Benchmark.Mode.DEEP -> S.BENCH_DEEP
}.t(lang)

private fun modeDesc(m: Benchmark.Mode, lang: String) = when (m) {
    Benchmark.Mode.QUICK -> S.BENCH_QUICK_DESC; Benchmark.Mode.BALANCED -> S.BENCH_BALANCED_DESC; Benchmark.Mode.DEEP -> S.BENCH_DEEP_DESC
}.t(lang)

/** Benchmark (the Android BenchmarkScreen): real-path runs through each personal config's own tunnel. */
@Composable
fun BenchmarkScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val book by c.book.collectAsState()
    val running by c.benchRunning.collectAsState()
    val paused by c.benchPaused.collectAsState()
    val progress by c.benchProgress.collectAsState()
    val current by c.benchCurrent.collectAsState()
    val feed by c.benchFeed.collectAsState()
    val results by c.benchResults.collectAsState()
    var mode by remember { mutableStateOf(Benchmark.Mode.BALANCED) }
    var onlyUntested by remember { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    val names = book.nodes.associate { it.id to it.name }
    val available = if (onlyUntested) book.nodes.count { it.id !in results } else book.nodes.size
    ToolPage {
        ToolHero(Filled.Speed, AndroidStrings.UI_BENCHMARK_ENGINE.t(lang), S.BENCH_SUBTITLE.t(lang), onBack, lang)
        Spacer(Modifier.height(12.dp))
        Text(AndroidStrings.UI_BENCHMARK_PRECISION_MODE.t(lang), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = scheme.onSurface)
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Benchmark.Mode.entries.forEach { m ->
                FilterChip(selected = m == mode, onClick = { mode = m }, label = { Text(modeTitle(m, lang), fontSize = 12.sp) }, enabled = !running,
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = scheme.primary, selectedLabelColor = scheme.onPrimary))
            }
        }
        Text(modeDesc(mode, lang), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = onlyUntested, onCheckedChange = { onlyUntested = it }, enabled = !running,
                    colors = CheckboxDefaults.colors(checkedColor = scheme.primary, uncheckedColor = scheme.outline))
                Text(AndroidStrings.UI_TEST_UNTESTED_ONLY.t(lang), style = MaterialTheme.typography.bodySmall, color = scheme.onSurface)
            }
            Text(String.format(AndroidStrings.UI_EST_DATA.t(lang), ltr(Benchmark.data(available * mode.bytesPerConfig))), style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(10.dp))
        if (!running) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { c.startBenchmark(mode, onlyUntested) }, enabled = available > 0, modifier = Modifier.weight(1f).height(46.dp),
                    shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Icon(Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (available > 0) String.format(S.BENCH_RUN_N.t(lang), available) else S.BENCH_RUN.t(lang), fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(onClick = { c.startBenchmark(mode, onlyUntested = false, failedOnly = true) }, enabled = results.values.any { !it.ok && it.nodeId in names },
                    modifier = Modifier.height(46.dp), shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Icon(Filled.Replay, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(AndroidStrings.UI_RETRY_FAILED.t(lang), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                }
            }
        } else {
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant)) {
                Column(Modifier.padding(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(if (paused) S.BENCH_PAUSED.t(lang) else String.format(AndroidStrings.UI_TESTING_2.t(lang), current.joinToString(", ").ifEmpty { "…" }),
                            style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f))
                        Text(ltr("${progress.first} / ${progress.second}"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = scheme.primary)
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(progress = { if (progress.second == 0) 0f else progress.first.toFloat() / progress.second },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)))
                    Spacer(Modifier.height(10.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (paused) Button(onClick = { c.resumeBenchmark() }, modifier = Modifier.weight(1f).height(36.dp), shape = RoundedCornerShape(8.dp)) {
                            Icon(Filled.PlayArrow, null); Spacer(Modifier.width(4.dp)); Text(AndroidStrings.UI_RESUME.t(lang), fontSize = 12.sp)
                        } else OutlinedButton(onClick = { c.pauseBenchmark() }, modifier = Modifier.weight(1f).height(36.dp), shape = RoundedCornerShape(8.dp)) {
                            Icon(Filled.Pause, null); Spacer(Modifier.width(4.dp)); Text(AndroidStrings.UI_PAUSE.t(lang), fontSize = 12.sp)
                        }
                        Button(onClick = { c.cancelBenchmark() }, modifier = Modifier.weight(1f).height(36.dp), shape = RoundedCornerShape(8.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError)) {
                            Icon(Filled.Close, null); Spacer(Modifier.width(4.dp)); Text(AndroidStrings.UI_CANCEL.t(lang), fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(AndroidStrings.UI_LIVE_VERIFICATION_RESULTS.t(lang), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = scheme.onSurface)
        Spacer(Modifier.height(6.dp))
        // This run's results, or the newest saved ones before a run.
        val shown = feed.ifEmpty { results.values.filter { it.nodeId in names }.sortedByDescending { it.testedAtMs }.take(20) }
        if (shown.isEmpty()) {
            Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Text(if (book.nodes.isEmpty()) S.BENCH_NO_CONFIGS.t(lang) else S.BENCH_PRESS_RUN.t(lang), style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            }
        } else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { shown.forEach { BenchmarkResultItem(it, names[it.nodeId] ?: "—", lang) } }
        Spacer(Modifier.height(24.dp))
    }
}

/** One result line: the config, its figures and its score (the Android BenchmarkResultItem). */
fun benchLine(r: Benchmark.Result, lang: String): String = if (!r.ok) S.BENCH_FAILED_LINE.t(lang) + (r.error?.let { " · " + ltr(it) } ?: "") else buildList {
    r.latencyMs?.let { add(ltr("$it ms")) }
    r.pageLoadMs?.let { add("${S.BENCH_PAGE.t(lang)} ${ltr("$it ms")}") }
    add(r.bytesPerSecond?.let { ltr(Benchmark.speed(it)) } ?: S.BENCH_NO_SPEED.t(lang))
}.joinToString(" · ")

@Composable
private fun BenchmarkResultItem(r: Benchmark.Result, name: String, lang: String) {
    val scheme = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant.copy(alpha = 0.5f))) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(8.dp))
                    Text(benchLine(r, lang), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold,
                        color = if (r.ok) scheme.onSurface else scheme.error, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(2.dp))
                val extra = buildList {
                    add("${modeTitle(r.mode, lang)} · ${ltr("${r.passed}/${r.runs}")}")
                    r.jitterMs?.let { add("${S.BENCH_JITTER.t(lang)} ${ltr("$it ms")}") }
                    r.stability?.let { add("${S.BENCH_STABILITY.t(lang)} ${ltr("$it%")}") }
                }.joinToString(" • ")
                Text(extra, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            Surface(shape = RoundedCornerShape(8.dp), color = if (r.ok) scheme.primaryContainer else scheme.errorContainer) {
                Text("${S.BENCH_SCORE.t(lang)} ${ltr("${r.score}")}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                    color = if (r.ok) scheme.onPrimaryContainer else scheme.onErrorContainer, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- Import

/** What an import would add: configs found per protocol and lines that could not be read (the Android preview). */
data class ImportPreview(val text: String, val total: Int, val byProtocol: List<Pair<String, Int>>, val errors: List<String>, val subscriptionUrl: Boolean)

fun previewImport(text: String): ImportPreview {
    val t = text.trim()
    if (com.drfxai.maximus.core.link.SubscriptionUrl.looksLikeSubscription(t)) return ImportPreview(t, 0, emptyList(), emptyList(), true)
    val r = SubscriptionDecoder.decode(t)
    return ImportPreview(t, r.nodes.size, r.nodes.groupingBy { it.protocol.label }.eachCount().toList().sortedByDescending { it.second }, r.errors, false)
}

/** The universal import hub (the Android ImportScreen) with the Windows sources: clipboard, a file and a QR code image. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImportScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val colors = AppTheme.colors
    var text by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<ImportPreview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    ToolPage {
        ToolHero(Filled.FileDownload, AndroidStrings.UI_UNIVERSAL_IMPORT_HUB.t(lang), "VLESS • VMess • Trojan • SS • HY2 • TUIC • WireGuard • JSON • YAML", onBack, lang)
        Spacer(Modifier.height(16.dp))
        error?.let { err ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = scheme.errorContainer.copy(alpha = 0.4f)), shape = RoundedCornerShape(12.dp)) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.ErrorOutline, contentDescription = null, tint = scheme.error)
                    Spacer(Modifier.width(10.dp))
                    Text(err, style = MaterialTheme.typography.bodyMedium, color = scheme.onErrorContainer)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant.copy(alpha = 0.5f))) {
            Column(Modifier.padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(AndroidStrings.UI_PASTE_RAW_CONFIGURATION_TEXT.t(lang), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = scheme.onSurface,
                        modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        val clip = runCatching { Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String }.getOrNull()
                        if (!clip.isNullOrBlank()) { text = clip; error = null }
                    }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                        Icon(Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(AndroidStrings.UI_PASTE.t(lang), fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                // Links and JSON read left to right, also in the Persian layout.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(text, { text = it; error = null }, Modifier.fillMaxWidth().height(160.dp), shape = RoundedCornerShape(10.dp),
                        placeholder = { CompositionLocalProvider(LocalLayoutDirection provides if (lang == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                            Text(String.format(S.IMPORT_PLACEHOLDER.t(lang), ltr("vless://, vmess://, trojan://, ss://, hy2://, tuic://, wireguard://")), style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth()) } },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, color = colors.textPrimary),
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = colors.primary, unfocusedBorderColor = colors.borderMedium,
                            focusedContainerColor = colors.surfaceInput, unfocusedContainerColor = colors.surfaceInput, cursorColor = colors.primary))
                }
                Spacer(Modifier.height(12.dp))
                Button(onClick = { preview = previewImport(text) }, enabled = text.isNotBlank(), modifier = Modifier.fillMaxWidth().height(48.dp), shape = RoundedCornerShape(10.dp)) {
                    Icon(Filled.Download, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(AndroidStrings.UI_ANALYZE_IMPORT.t(lang), fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        pickFile(S.IMPORT_FILE.t(lang))?.let { f ->
                            if (f.length() > SubscriptionDecoder.MAX_BYTES) error = S.IMPORT_TOO_LARGE.t(lang)
                            else runCatching { f.readText() }.onSuccess { text = it; preview = previewImport(it); error = null }.onFailure { error = it.message }
                        }
                    }, modifier = Modifier.weight(1f).height(44.dp), shape = RoundedCornerShape(10.dp)) {
                        Icon(Filled.FileOpen, null, Modifier.size(17.dp)); Spacer(Modifier.width(6.dp)); Text(S.IMPORT_FILE.t(lang), fontSize = 13.sp, maxLines = 1)
                    }
                    OutlinedButton(onClick = {
                        pickFile(S.IMPORT_QR.t(lang), "*.png;*.jpg;*.jpeg;*.bmp;*.gif")?.let { f ->
                            runCatching { com.drfxai.maximus.desktop.QrImage.decode(f) }
                                .onSuccess { codes -> if (codes.isEmpty()) error = S.QR_NONE.t(lang) else { text = codes.joinToString("\n"); preview = previewImport(text); error = null } }
                                .onFailure { error = it.message }
                        }
                    }, modifier = Modifier.weight(1f).height(44.dp), shape = RoundedCornerShape(10.dp)) {
                        Icon(Filled.QrCodeScanner, null, Modifier.size(17.dp)); Spacer(Modifier.width(6.dp)); Text(S.IMPORT_QR.t(lang), fontSize = 13.sp, maxLines = 1)
                    }
                }
                Text(S.IMPORT_QR_HINT.t(lang), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(AndroidStrings.UI_SUPPORTED_PROTOCOL_FORMATS.t(lang), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = scheme.onSurface)
        Spacer(Modifier.height(8.dp))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("VLESS (TCP/WS/gRPC/REALITY)", "VMess", "Trojan", "Shadowsocks", "Hysteria2", "TUIC", "WireGuard", "sing-box JSON", "Clash / Mihomo YAML",
                "Base64 subscriptions", "Subscription URL", "QR code image").forEach { tag ->
                Surface(shape = RoundedCornerShape(8.dp), color = scheme.surfaceVariant.copy(alpha = 0.7f), border = BorderStroke(1.dp, scheme.outlineVariant)) {
                    Text(tag, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = scheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    preview?.let { p -> ImportPreviewDialog(p, lang, onDismiss = { preview = null }) { c.import(p.text); preview = null; text = "" } }
}

@Composable
private fun ImportPreviewDialog(p: ImportPreview, lang: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    AlertDialog(onDismissRequest = onDismiss, containerColor = AppTheme.colors.surfaceCard, shape = RoundedCornerShape(24.dp),
        title = { Text(AndroidStrings.UI_IMPORT_ANALYSIS_SUMMARY.t(lang), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = scheme.onSurface) },
        text = {
            Column(Modifier.widthIn(min = 360.dp, max = 520.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (p.subscriptionUrl) Text(S.IMPORT_SUB_URL.t(lang), color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium)
                else {
                    Text(String.format(S.IMPORT_FOUND.t(lang), p.total), color = scheme.onSurface, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
                    p.byProtocol.forEach { (proto, n) ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(scheme.primary)); Spacer(Modifier.width(8.dp))
                            Text(ltr("$proto × $n"), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    if (p.errors.isNotEmpty()) {
                        Text(String.format(S.IMPORT_SKIPPED.t(lang), p.errors.size), color = scheme.error, style = MaterialTheme.typography.bodySmall)
                        Text(ltr(p.errors.first()), color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = { PrimaryButton(S.IMPORT.t(lang), Filled.Add, enabled = p.subscriptionUrl || p.total > 0, onClick = onConfirm) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AndroidStrings.UI_CANCEL.t(lang), color = AppTheme.colors.textSecondary) } })
}

private fun pickFile(title: String, filter: String? = null): File? {
    val d = FileDialog(null as Frame?, title, FileDialog.LOAD)
    if (filter != null) { d.file = filter }
    d.isVisible = true
    return if (d.file != null && d.directory != null) File(d.directory, d.file) else null
}

// ---------------------------------------------------------------- Subscriptions

private val Healthy = Color(0xFF34D399)
private val Failing = Color(0xFFF87171)
private val SeriesColors = listOf(Color(0xFF8B7CF6), Color(0xFF38BDF8), Color(0xFF34D399), Color(0xFFFBBF24), Color(0xFFF472B6), Color(0xFF60A5FA), Color(0xFFA3E635), Color(0xFFFB923C))
private fun colorFor(index: Int): Color = SeriesColors[index.coerceAtLeast(0) % SeriesColors.size]

/** Share of all subscription configs per subscription, whole percent (the overview bar and legend). */
fun subscriptionShares(counts: List<Int>): List<Int> { val total = counts.sum(); return counts.map { if (total > 0) it * 100 / total else 0 } }

/** "5 min" / "3 h" / "2 d" since [millis]. */
fun agoText(millis: Long, now: Long, lang: String): String {
    val m = ((now - millis) / 60_000).coerceAtLeast(0)
    return when {
        m < 1 -> S.AGO_NOW.t(lang)
        m < 60 -> String.format(S.AGO_MIN.t(lang), m)
        m < 60 * 24 -> String.format(S.AGO_HOURS.t(lang), m / 60)
        else -> String.format(S.AGO_DAYS.t(lang), m / (60 * 24))
    }
}

/** Subscriptions (the Android SubscriptionsScreen): overview with the share bar, one card per subscription, add and delete. */
@Composable
fun SubscriptionsScreen(c: AppController, lang: String, onBack: () -> Unit, now: Long = System.currentTimeMillis()) {
    val book by c.book.collectAsState()
    val syncing by c.syncing.collectAsState()
    var adding by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Subscription?>(null) }
    var editingAgent by remember { mutableStateOf<Subscription?>(null) }
    val scheme = MaterialTheme.colorScheme
    val subs = book.subscriptions
    val counts = subs.map { s -> book.nodes.count { it.subscriptionId == s.id } }
    Box(Modifier.fillMaxSize()) {
        ToolPage {
            Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                    Icon(AutoMirroredFilled.ArrowBack, contentDescription = AndroidStrings.UI_BACK.t(lang), tint = scheme.onSurface)
                }
                Text(AndroidStrings.UI_SUBSCRIPTIONS.t(lang), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = scheme.onSurface, modifier = Modifier.weight(1f))
                if (subs.isNotEmpty()) TextButton(onClick = { c.refreshAll() }, enabled = syncing == null) {
                    Icon(Filled.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(AndroidStrings.UI_UPDATE_ALL.t(lang), fontWeight = FontWeight.SemiBold)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (subs.isNotEmpty()) OverviewCard(subs, counts, lang, now)
                if (subs.isEmpty()) EmptySubscriptions(lang) { adding = true }
                else {
                    SectionLabel(S.SUBS_YOURS.t(lang))
                    subs.forEachIndexed { i, sub ->
                        SubscriptionCard(sub, counts[i], colorFor(i), syncing == sub.id, syncing == null, lang, onSync = { c.refresh(sub.id) }, onDelete = { pendingDelete = sub },
                            onUserAgent = { editingAgent = sub }, now = now)
                    }
                }
            }
            Spacer(Modifier.height(104.dp))
        }
        // The Android extended floating action button, at the bottom end.
        Row(
            Modifier.align(Alignment.BottomEnd).padding(24.dp).height(56.dp).clip(RoundedCornerShape(16.dp)).background(scheme.primary).clickable { adding = true }
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Filled.Add, contentDescription = null, tint = scheme.onPrimary)
            Spacer(Modifier.width(10.dp))
            Text(AndroidStrings.UI_ADD_SUBSCRIPTION.t(lang), fontWeight = FontWeight.SemiBold, color = scheme.onPrimary)
        }
    }
    if (adding) AddSubscriptionDialog(lang, onDismiss = { adding = false }) { name, url, ua -> c.addSubscription(name, url, ua); adding = false }
    editingAgent?.let { sub ->
        UserAgentDialog(lang, sub.userAgent.orEmpty(), onDismiss = { editingAgent = null }) { ua -> c.setSubscriptionUserAgent(sub.id, ua); editingAgent = null }
    }
    pendingDelete?.let { sub ->
        val n = book.nodes.count { it.subscriptionId == sub.id }
        AlertDialog(onDismissRequest = { pendingDelete = null }, containerColor = AppTheme.colors.surfaceCard,
            title = { Text(String.format(AndroidStrings.UI_DELETE_2.t(lang), sub.name), fontWeight = FontWeight.SemiBold, color = scheme.onSurface) },
            text = { Text(String.format(S.SUBS_DELETE_TEXT.t(lang), n), color = scheme.onSurfaceVariant) },
            confirmButton = { TextButton(onClick = { c.deleteSubscription(sub.id); pendingDelete = null }) { Text(AndroidStrings.UI_DELETE.t(lang), color = scheme.error) } },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text(AndroidStrings.UI_CANCEL.t(lang), color = AppTheme.colors.textSecondary) } })
    }
}

@Composable
private fun SurfaceCard(borderColor: Color? = null, content: @Composable ColumnScope.() -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(scheme.surface).border(1.dp, borderColor ?: scheme.outline, RoundedCornerShape(16.dp)), content = content)
}

@Composable
private fun OverviewCard(subs: List<Subscription>, counts: List<Int>, lang: String, now: Long) {
    val scheme = MaterialTheme.colorScheme
    val total = counts.sum()
    val failing = subs.count { it.lastError != null }
    val last = subs.mapNotNull { it.lastUpdatedAt }.maxOrNull() ?: 0L
    val shares = subscriptionShares(counts)
    SurfaceCard {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(S.SUBS_TOTAL.t(lang), fontSize = 12.sp, color = scheme.onSurfaceVariant)
                    Text(ltr(String.format(Locale.US, "%,d", total)), fontSize = 32.sp, fontWeight = FontWeight.SemiBold, color = scheme.onSurface)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(String.format(S.SUBS_COUNT.t(lang), subs.size), fontSize = 12.5.sp, color = scheme.onSurfaceVariant)
                    Text(when {
                        failing > 0 -> String.format(AndroidStrings.UI_NEED_ATTENTION.t(lang), failing)
                        last > 1 -> String.format(AndroidStrings.UI_UPDATED_AGO.t(lang), agoText(last, now, lang))
                        else -> AndroidStrings.UI_NOT_UPDATED_YET.t(lang)
                    }, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = if (failing > 0) Failing else scheme.onSurfaceVariant)
                }
            }
            Row(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(scheme.outline), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                if (total > 0) counts.forEachIndexed { i, n -> if (n > 0) Box(Modifier.weight(n.toFloat()).fillMaxHeight().background(colorFor(i))) }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                subs.forEachIndexed { i, sub ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(colorFor(i)))
                        Spacer(Modifier.width(8.dp))
                        Text(sub.name, fontSize = 12.5.sp, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(if (total > 0) ltr("${shares[i]}%") else "—", fontSize = 12.5.sp, color = scheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionLabel(title: String) {
    val fa = LocalLang.current == "fa"
    Text(if (fa) title else title.uppercase(), fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = if (fa) 0.sp else 0.8.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 8.dp))
}

@Composable
private fun SubscriptionCard(sub: Subscription, count: Int, color: Color, isSyncing: Boolean, syncEnabled: Boolean, lang: String, onSync: () -> Unit, onDelete: () -> Unit,
                             onUserAgent: () -> Unit = {}, now: Long = System.currentTimeMillis()) {
    val scheme = MaterialTheme.colorScheme
    val failing = sub.lastError != null
    SurfaceCard(borderColor = if (failing) Failing.copy(alpha = 0.4f) else null) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Text(sub.name.trim().take(1).uppercase().ifBlank { "#" }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = color)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(sub.name, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold, color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(2.dp))
                Text(ltr(runCatching { java.net.URI(sub.url).host }.getOrNull() ?: sub.url), fontSize = 12.sp, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(ltr(String.format(Locale.US, "%,d", count)), fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = if (count > 0) scheme.onSurface else scheme.onSurfaceVariant)
                Text(S.SUBS_CONFIGS.t(lang), fontSize = 11.5.sp, color = scheme.onSurfaceVariant)
            }
        }
        SubscriptionUsage(sub, lang, now)
        Box(Modifier.fillMaxWidth().height(1.dp).background(scheme.outline))
        Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 2.dp, bottom = 2.dp).height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            val statusColor = when { failing -> Failing; (sub.lastUpdatedAt ?: 0) > 0 -> Healthy; else -> scheme.onSurfaceVariant }
            Box(Modifier.size(7.dp).clip(CircleShape).background(statusColor))
            Spacer(Modifier.width(8.dp))
            Text(subscriptionStatus(sub, isSyncing, lang), fontSize = 12.5.sp, color = if (failing && !isSyncing) Failing else scheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Box(Modifier.size(40.dp).clip(CircleShape).clickable(enabled = syncEnabled, onClick = onSync), contentAlignment = Alignment.Center) {
                if (isSyncing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = scheme.primary)
                else Icon(Filled.Refresh, contentDescription = S.REFRESH.t(lang), tint = if (syncEnabled) scheme.primary else scheme.outline, modifier = Modifier.size(20.dp))
            }
            sub.supportUrl?.let { link ->
                TextButton(onClick = { runCatching { java.awt.Desktop.getDesktop().browse(java.net.URI(link)) } }) { Text(S.SUBS_SUPPORT.t(lang), fontSize = 12.5.sp) }
            }
            TextButton(onClick = onUserAgent) { Text("UA", fontSize = 12.5.sp) }
            Box(Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onDelete), contentAlignment = Alignment.Center) {
                Icon(Filled.DeleteOutline, contentDescription = AndroidStrings.UI_DELETE.t(lang), tint = scheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Used / total and expiry the panel reported (subscription-userinfo), with a bar for a plan that has a total. */
@Composable
private fun SubscriptionUsage(sub: Subscription, lang: String, now: Long) {
    val line = subscriptionUsageLine(sub, lang, now) ?: return
    val scheme = MaterialTheme.colorScheme
    val total = sub.totalBytes?.takeIf { it > 0 }
    val fraction = total?.let { ((sub.usedBytes ?: 0L).toFloat() / it).coerceIn(0f, 1f) }
    val expired = sub.expiresAtMs?.let { it <= now } == true
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
        if (fraction != null) {
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(scheme.outline)) {
                Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(if (fraction >= 0.9f) Failing else Healthy))
            }
            Spacer(Modifier.height(6.dp))
        }
        Text(line, fontSize = 12.sp, color = if (expired || (fraction ?: 0f) >= 1f) Failing else scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** "1.5 GB of 50 GB used · expires in 12 days", or null when the panel reported neither. */
fun subscriptionUsageLine(sub: Subscription, lang: String, now: Long): String? {
    val used = sub.usedBytes
    val total = sub.totalBytes?.takeIf { it > 0 }
    val usage = when {
        total != null -> String.format(S.SUBS_USAGE.t(lang), ltr(bytesText(used ?: 0L)), ltr(bytesText(total)))
        used != null -> String.format(S.SUBS_USAGE_UNLIMITED.t(lang), ltr(bytesText(used)))
        else -> null
    }
    val expiry = sub.expiresAtMs?.let { at ->
        val days = ((at - now) / 86_400_000L).toInt()
        when {
            at <= now -> S.SUBS_EXPIRED.t(lang)
            days <= 0 -> S.SUBS_EXPIRES_TODAY.t(lang)
            else -> String.format(S.SUBS_EXPIRES_IN.t(lang), days)
        }
    }
    return listOfNotNull(usage, expiry).joinToString(" · ").ifEmpty { null }
}

@Composable
private fun UserAgentDialog(lang: String, current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var ua by remember { mutableStateOf(current) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = AppTheme.colors.surfaceCard, shape = RoundedCornerShape(24.dp),
        title = { Text(S.SUBS_USER_AGENT.t(lang), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(Modifier.widthIn(min = 380.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(ua, { ua = it }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(com.example.vpn.subscription.SubscriptionLink.DEFAULT_USER_AGENT) })
                }
                Text(String.format(S.SUBS_USER_AGENT_HINT.t(lang), com.example.vpn.subscription.SubscriptionLink.DEFAULT_USER_AGENT), fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { PrimaryButton(S.SUBS_SAVE.t(lang), Filled.Check) { onSave(ua) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AndroidStrings.UI_CANCEL.t(lang), color = AppTheme.colors.textSecondary) } })
}

fun subscriptionStatus(sub: Subscription, syncing: Boolean, lang: String): String {
    if (syncing) return S.SUBS_UPDATING.t(lang)
    sub.lastError?.let { return S.SUBS_FAILED.t(lang) + " · " + ltr(it) }
    val at = sub.lastUpdatedAt ?: 0L
    if (at <= 1) return AndroidStrings.UI_NOT_UPDATED_YET.t(lang)
    return S.SUBS_ACTIVE.t(lang) + " · " + ltr(SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(at)))
}

@Composable
private fun EmptySubscriptions(lang: String, onAdd: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    SurfaceCard {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 36.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(56.dp).clip(RoundedCornerShape(16.dp)).background(scheme.primary.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                Icon(Filled.RssFeed, contentDescription = null, tint = scheme.primary, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.height(14.dp))
            Text(AndroidStrings.UI_NO_SUBSCRIPTIONS_YET.t(lang), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = scheme.onSurface)
            Spacer(Modifier.height(4.dp))
            Text(S.SUBS_EMPTY_HINT.t(lang), fontSize = 13.sp, color = scheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onAdd, shape = RoundedCornerShape(12.dp)) {
                Icon(Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(AndroidStrings.UI_ADD_SUBSCRIPTION.t(lang), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun AddSubscriptionDialog(lang: String, onDismiss: () -> Unit, onAdd: (String, String, String?) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var ua by remember { mutableStateOf("") }
    // What was pasted decides the action: an address is added as a subscription, config links are imported as configs.
    val detected = com.example.vpn.subscription.SubscriptionLink.detect(url)
    val isSub = detected is com.example.vpn.subscription.SubscriptionLink.Detected.Subscription &&
        com.drfxai.maximus.core.link.SubscriptionUrl.validate(detected.url) == null
    val isConfigs = detected is com.example.vpn.subscription.SubscriptionLink.Detected.Configs
    val hint = when {
        isSub -> S.SUBS_DETECTED_SUB.t(lang)
        isConfigs -> S.SUBS_DETECTED_CONFIGS.t(lang)
        detected is com.example.vpn.subscription.SubscriptionLink.Detected.Refused -> S.SUBS_DETECTED_REFUSED.t(lang)
        else -> null
    }
    AlertDialog(onDismissRequest = onDismiss, containerColor = AppTheme.colors.surfaceCard, shape = RoundedCornerShape(24.dp),
        title = { Text(AndroidStrings.UI_ADD_SUBSCRIPTION_2.t(lang), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface) },
        text = {
            Column(Modifier.widthIn(min = 380.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
                    label = { Text(AndroidStrings.UI_PROVIDER_NAME_OPTIONAL.t(lang)) }, placeholder = { Text(AndroidStrings.UI_E_G_MY_PREMIUM_PROXY.t(lang)) })
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(url, { url = it }, maxLines = 4, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
                        isError = url.isNotBlank() && !isSub && !isConfigs,
                        label = { Text(AndroidStrings.UI_SUBSCRIPTION_HTTPS_URL.t(lang)) }, placeholder = { Text("https://sub.example.com/link") })
                }
                hint?.let { Text(it, fontSize = 12.sp, color = if (isSub || isConfigs) MaterialTheme.colorScheme.onSurfaceVariant else Failing) }
                if (isSub) CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    OutlinedTextField(ua, { ua = it }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
                        label = { Text(S.SUBS_USER_AGENT.t(lang)) }, placeholder = { Text(com.example.vpn.subscription.SubscriptionLink.DEFAULT_USER_AGENT) })
                }
            }
        },
        confirmButton = {
            PrimaryButton(if (isConfigs) S.SUBS_IMPORT_CONFIGS.t(lang) else AndroidStrings.UI_ADD_SYNC.t(lang), Filled.Sync, enabled = isSub || isConfigs) {
                onAdd(name, url, ua.ifBlank { null })
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(AndroidStrings.UI_CANCEL.t(lang), color = AppTheme.colors.textSecondary) } })
}
