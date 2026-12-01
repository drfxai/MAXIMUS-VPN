package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.ipc.TunnelState
import com.drfxai.maximus.core.modes.AnalyticsSample
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.example.ui.theme.AppTheme

/*
 * The Android Connection analytics screen (ui/analytics/ConnectionAnalytics): session summary, connection latency
 * (min / average / max over the last hour), transfer speed (download and upload rates from the tunnel's own byte
 * counters), connection stability (share of samples connected) and the connection stages (what each engine did).
 * Samples come from the helper's status every 5 s and a small HTTPS request through the tunnel every 30 s.
 * The Android "Firewall type" card is left out: it reads the phone's mobile network code, which a PC does not have.
 */

/** "12.4 MB" / "830 KB" (decimal units, as the Android screen). */
fun bytesText(b: Long): String = when {
    b >= 1_000_000_000 -> String.format("%.2f GB", b / 1e9)
    b >= 1_000_000 -> String.format("%.1f MB", b / 1e6)
    b >= 1_000 -> String.format("%.0f KB", b / 1e3)
    else -> "$b B"
}
fun rateText(bps: Long): String = bytesText(bps) + "/s"
fun durationText(s: Long): String = if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60) else String.format("%02d:%02d", s / 60, s % 60)

@Composable
fun AnalyticsScreen(c: AppController, lang: String, onBack: () -> Unit) {
    @Suppress("UNUSED_VARIABLE") val tick by c.s3.analyticsTick.collectAsState()
    val status by c.status.collectAsState()
    val samples = c.s3.analytics.samples
    val sum = c.s3.analytics.summary()
    val colors = AppTheme.colors
    Column(Modifier.fillMaxSize()) {
        SettingsTopBar(AndroidStrings.UI_ANALYTICS.t(lang), AndroidStrings.UI_CONNECTION_PERFORMANCE_UP_TO_60.t(lang), onBack = onBack)
        SettingsPageColumn {
            SettingsSectionLabel(AndroidStrings.UI_SESSION_SUMMARY.t(lang), first = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SummaryTile(Filled.Timer, AndroidStrings.ANALYTICS_DURATION.t(lang), ltr(durationText(sum.durationSeconds)), colors.primary, Modifier.weight(1f))
                SummaryTile(Filled.Download, AndroidStrings.ANALYTICS_DOWNLOADED.t(lang), ltr(bytesText(sum.downloaded)), colors.statusConnected, Modifier.weight(1f))
                SummaryTile(Filled.CloudDownload, AndroidStrings.ANALYTICS_UPLOADED.t(lang), ltr(bytesText(sum.uploaded)), colors.statusWarning, Modifier.weight(1f))
            }
            if (status?.state == TunnelState.CONNECTING) {
                Spacer(Modifier.height(8.dp))
                StatusChip(AndroidStrings.ANALYTICS_RECONNECTING.t(lang), colors.statusWarning)
            }

            // Latency.
            SettingsSectionLabel(AndroidStrings.UI_CONNECTION_LATENCY.t(lang))
            val lat = samples.mapNotNull { s -> s.latencyMs?.let { s.atMs to it } }
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text(AndroidStrings.UI_RECENT_LATENCY_MEASUREMENTS.t(lang), color = colors.textMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    if (lat.size < 2) Text(AndroidStrings.UI_LATENCY_MEASUREMENTS_ARE_NOT_AVAILABLE.t(lang), color = colors.textSecondary, fontSize = 13.sp)
                    else {
                        LineChart(listOf(lat.map { it.second.toFloat() }), listOf(colors.primary), Modifier.fillMaxWidth().height(120.dp))
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MiniStat(AndroidStrings.ANALYTICS_MINIMUM.t(lang), ltr("${lat.minOf { it.second }} ms"), Modifier.weight(1f))
                            MiniStat(AndroidStrings.ANALYTICS_AVERAGE.t(lang), ltr("${sum.avgLatency ?: 0} ms"), Modifier.weight(1f))
                            MiniStat(AndroidStrings.ANALYTICS_MAXIMUM.t(lang), ltr("${lat.maxOf { it.second }} ms"), Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(String.format(AndroidStrings.ANALYTICS_SAMPLES.t(lang), lat.size), color = colors.textMuted, fontSize = 11.5.sp)
                    }
                }
            }

            // Transfer speed.
            SettingsSectionLabel(AndroidStrings.UI_TRANSFER_SPEED.t(lang))
            val rates = samples.filter { it.downloadBps != null }
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text(AndroidStrings.UI_OBSERVED_TRAFFIC_RATE_THROUGH_THE.t(lang), color = colors.textMuted, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    if (rates.size < 2) Text(AndroidStrings.UI_TRANSFER_SAMPLES_APPEAR_AFTER_TRAFFIC.t(lang), color = colors.textSecondary, fontSize = 13.sp)
                    else {
                        LineChart(listOf(rates.map { (it.downloadBps ?: 0).toFloat() }, rates.map { (it.uploadBps ?: 0).toFloat() }),
                            listOf(colors.statusConnected, colors.statusWarning), Modifier.fillMaxWidth().height(120.dp))
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MiniStat(AndroidStrings.ANALYTICS_AVG_DOWNLOAD.t(lang), ltr(rateText(rates.mapNotNull { it.downloadBps }.average().toLong())), Modifier.weight(1f), colors.statusConnected)
                            MiniStat(AndroidStrings.ANALYTICS_AVG_UPLOAD.t(lang), ltr(rateText(rates.mapNotNull { it.uploadBps }.average().toLong())), Modifier.weight(1f), colors.statusWarning)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(S3.AN_COUNTERS_PC.t(lang), color = colors.textMuted, fontSize = 11.5.sp)
                    }
                }
            }

            // Stability.
            SettingsSectionLabel(AndroidStrings.UI_CONNECTION_STABILITY.t(lang))
            SettingsGroup {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    val pct = sum.uptimePercent
                    val animated by animateFloatAsState((pct ?: 0) / 100f, tween(700), label = "uptime")
                    Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                        val track = colors.surfaceElevated
                        val tint = when { pct == null -> colors.textMuted; pct >= 90 -> colors.statusConnected; pct >= 60 -> colors.statusWarning; else -> colors.statusError }
                        Canvas(Modifier.size(72.dp)) {
                            drawArc(track, -90f, 360f, false, style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
                            drawArc(tint, -90f, 360f * animated, false, style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
                        }
                        Text(pct?.let { ltr("$it%") } ?: "—", color = colors.textPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(AndroidStrings.UI_SHARE_OF_RECORDED_SAMPLES_WITH.t(lang), color = colors.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(String.format(AndroidStrings.ANALYTICS_SAMPLES.t(lang), samples.size), color = colors.textMuted, fontSize = 12.sp)
                    }
                }
                if (samples.isNotEmpty()) StateStrip(samples, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
            }

            // Stages.
            SettingsSectionLabel(AndroidStrings.UI_CONNECTION_STAGES.t(lang))
            SettingsGroup {
                val attempts = status?.attempts.orEmpty()
                Column(Modifier.padding(vertical = 6.dp)) {
                    Text(AndroidStrings.UI_CONNECTION_STAGES_HINT.t(lang), color = colors.textMuted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    if (attempts.isEmpty()) Text(AndroidStrings.UI_CONNECTION_STAGES_EMPTY.t(lang), color = colors.textSecondary, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
                    attempts.forEachIndexed { i, a ->
                        if (i > 0) SettingsDivider(inset = false)
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (a.ok) colors.statusConnected else colors.statusError))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(a.label, color = colors.textPrimary, fontSize = 13.5.sp, maxLines = 1)
                                a.failure?.let { Text(it.toString().take(120), color = colors.textMuted, fontSize = 11.5.sp, maxLines = 2) }
                            }
                            Text(ltr("${a.seconds} s"), color = colors.textSecondary, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryTile(icon: ImageVector, label: String, value: String, tint: Color, modifier: Modifier) {
    val colors = AppTheme.colors
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(colors.surfaceCard).padding(14.dp)) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(8.dp))
        Text(value, color = colors.textPrimary, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(label, color = colors.textMuted, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun MiniStat(label: String, value: String, modifier: Modifier, tint: Color = AppTheme.colors.textPrimary) {
    val colors = AppTheme.colors
    Column(modifier.clip(RoundedCornerShape(12.dp)).background(colors.surfaceElevated).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(label, color = colors.textMuted, fontSize = 11.5.sp, maxLines = 1)
        Text(value, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** One line per series, scaled to the largest value, with a soft fill under the first. */
@Composable
fun LineChart(series: List<List<Float>>, tints: List<Color>, modifier: Modifier) {
    val grid = AppTheme.colors.borderSubtle
    Canvas(modifier) {
        val max = series.flatten().maxOrNull()?.takeIf { it > 0f } ?: 1f
        for (g in 1..3) { val y = size.height * g / 4f; drawLine(grid, Offset(0f, y), Offset(size.width, y), 1f) }
        series.forEachIndexed { si, s ->
            if (s.size < 2) return@forEachIndexed
            val step = size.width / (s.size - 1)
            val path = Path()
            s.forEachIndexed { i, v -> val p = Offset(i * step, size.height - (v / max) * size.height * 0.92f); if (i == 0) path.moveTo(p.x, p.y) else path.lineTo(p.x, p.y) }
            if (si == 0) {
                val fill = Path().apply { addPath(path); lineTo(size.width, size.height); lineTo(0f, size.height); close() }
                drawPath(fill, Brush.verticalGradient(listOf(tints[si].copy(alpha = 0.22f), Color.Transparent)))
            }
            drawPath(path, tints[si % tints.size], style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        }
    }
}

/** The samples' states as a thin strip: connected, connecting, down. */
@Composable
private fun StateStrip(samples: List<AnalyticsSample>, modifier: Modifier) {
    val colors = AppTheme.colors
    val tints = remember(samples.size, colors.isDark) {
        samples.map { when (it.state) { TunnelState.CONNECTED -> colors.statusConnected; TunnelState.CONNECTING, TunnelState.DISCONNECTING -> colors.statusWarning; else -> colors.statusError } }
    }
    Canvas(modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp))) {
        val w = size.width / tints.size
        tints.forEachIndexed { i, t -> drawRect(t, Offset(i * w, 0f), androidx.compose.ui.geometry.Size(w + 0.5f, size.height)) }
    }
}
