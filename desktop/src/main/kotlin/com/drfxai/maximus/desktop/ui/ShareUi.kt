package com.drfxai.maximus.desktop.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.link.Node
import com.drfxai.maximus.desktop.AppController
import com.drfxai.maximus.desktop.Stage3
import com.drfxai.maximus.desktop.ui.icons.AutoMirroredFilled
import com.drfxai.maximus.desktop.ui.icons.Filled
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * The Android "Share offline" sheet (ui/share/ShareOfflineSheet: one config as a QR code, or every working config as
 * codes shown one after another every 1.5 s, Pause / Resume, Copy link) and "Scan from another phone"
 * (ui/share/ScanShareScreen). A PC has no camera flow, so Windows scans the codes visible on its own screens (a phone's
 * share sheet mirrored, a chat window, a web page) or a saved image; the result rows are Android's (New / Already saved).
 */

private const val CYCLE_MS = 1500L
private const val WORKING_WINDOW_MS = 24 * 60 * 60 * 1000L

/** True when this config carried traffic in a test during the last day (Android workedRecently). */
fun Node.workedRecently(now: Long = System.currentTimeMillis()): Boolean = lastTestOk == true && (lastTestAt ?: 0L) > now - WORKING_WINDOW_MS

/** The QR matrix for [text] (error correction M, quiet zone 2), or null when it does not fit in one code. */
fun qrMatrix(text: String): com.google.zxing.common.BitMatrix? = runCatching {
    QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.CHARACTER_SET to "UTF-8"))
}.getOrNull()

/** A QR code drawn module by module, dark on white whatever the theme (scanners need the contrast). */
@Composable
fun QrCode(text: String, size: Dp, modifier: Modifier = Modifier) {
    val m = remember(text) { qrMatrix(text) }
    Box(modifier.size(size).clip(RoundedCornerShape(16.dp)).background(Color.White), contentAlignment = Alignment.Center) {
        if (m == null) LabText(S3.QR_TOO_LONG.t(LocalLang.current), Color(0xFF1F2937), 12.sp, modifier = Modifier.padding(16.dp), maxLines = 4)
        else Canvas(Modifier.size(size)) {
            val cell = this.size.width / m.width
            for (y in 0 until m.height) for (x in 0 until m.width) if (m.get(x, y))
                drawRect(Color(0xFF0B0B12), Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
        }
    }
}

private enum class ShareGroup { WORKING, ALL }

/** The Share offline sheet's content: [initial] alone, or the working configs cycling. */
@Composable
fun ShareOfflineContent(nodes: List<Node>, initial: Node?, lang: String, onCopy: (String) -> Unit, onClose: () -> Unit) {
    val col = labColors
    val now = remember { System.currentTimeMillis() }
    val shareable = nodes.filter { !it.link.isNullOrBlank() }
    var group by remember { mutableStateOf(if (initial == null) ShareGroup.WORKING else null) }
    val list = when (group) {
        ShareGroup.WORKING -> shareable.filter { it.workedRecently(now) }
        ShareGroup.ALL -> shareable
        null -> listOfNotNull(initial?.takeIf { !it.link.isNullOrBlank() })
    }
    var index by remember(group) { mutableIntStateOf(0) }
    var paused by remember { mutableStateOf(false) }
    LaunchedEffect(list.size, paused, group) {
        while (!paused && list.size > 1) { delay(CYCLE_MS); index = (index + 1) % list.size }
    }
    val current = list.getOrNull(index.coerceAtMost((list.size - 1).coerceAtLeast(0)))
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(col.bg).verticalScroll(rememberScrollState()).padding(22.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(col.stroke))
        Spacer(Modifier.height(14.dp))
        LabText(if (group == null) AndroidStrings.UI_SHARE_OFFLINE.t(lang) else AndroidStrings.UI_SHARE_WORKING_SERVERS.t(lang), col.text, 20.sp, FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        LabText(S3.SCAN_THIS_PC.t(lang), col.text2, 12.5.sp, maxLines = 3)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (initial != null) Chip(initial.name.take(24), group == null) { group = null }
            Chip(S3.SHARE_WORKING.t(lang) + " · " + shareable.count { it.workedRecently(now) }, group == ShareGroup.WORKING) { group = ShareGroup.WORKING }
            Chip(S3.ALL.t(lang) + " · " + shareable.size, group == ShareGroup.ALL) { group = ShareGroup.ALL }
        }
        Spacer(Modifier.height(16.dp))
        if (current == null) {
            Box(Modifier.size(300.dp).clip(RoundedCornerShape(16.dp)).background(col.card).border(1.dp, col.stroke, RoundedCornerShape(16.dp)).padding(24.dp),
                contentAlignment = Alignment.Center) {
                LabText(if (initial != null && initial.link.isNullOrBlank() && group == null) S3.SHARE_NO_LINK.t(lang) else AndroidStrings.UI_NO_SERVERS_HERE_YET.t(lang), col.text2, 13.sp, maxLines = 4)
            }
        } else {
            AnimatedContent(current.id, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(160)) }, label = "qr") { id ->
                val n = list.firstOrNull { it.id == id } ?: current
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    QrCode(n.link.orEmpty(), 300.dp)
                    Spacer(Modifier.height(10.dp))
                    LabText(n.name, col.text, 14.sp, FontWeight.SemiBold, maxLines = 1)
                    LabText(ltr("${n.protocol.label} · ${nodeTestText(n, lang)}"), col.text2, 12.sp, maxLines = 1)
                }
            }
            if (list.size > 1) {
                Spacer(Modifier.height(8.dp))
                LabText(String.format(AndroidStrings.UI_CODE_OF.t(lang), (index % list.size) + 1, list.size, current.protocol.label), col.text3, 12.sp, maxLines = 1)
                LabText(String.format(AndroidStrings.UI_THE_CODES_CHANGE_BY_THEMSELVES.t(lang), list.size), col.text3, 11.5.sp, maxLines = 3)
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.clip(RoundedCornerShape(10.dp)).background(col.bad.copy(alpha = 0.10f)).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Filled.Warning, null, tint = col.bad, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            LabText(AndroidStrings.UI_ONLY_SHOW_IT_TO_PEOPLE.t(lang), col.text, 12.sp, maxLines = 3)
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (list.size > 1) LabSecondaryButton(col, if (paused) S3.RESUME.t(lang) else S3.PAUSE.t(lang), if (paused) Filled.PlayArrow else Filled.Pause) { paused = !paused }
            if (current != null) LabSecondaryButton(col, S3.COPY_LINK.t(lang), Filled.ContentCopy) { onCopy(current.link.orEmpty()) }
            LabSecondaryButton(col, S3.DONE.t(lang), Filled.Check, color = col.accent) { onClose() }
        }
    }
}

/** Android ScanShareScreen for a PC: read the codes on this PC's screens or in an image, then save the new configs. */
@Composable
fun ScanShareScreen(c: AppController, lang: String, onBack: () -> Unit) {
    val col = labColors
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var rows by remember { mutableStateOf<List<Stage3.ScanRow>>(emptyList()) }
    var note by remember { mutableStateOf<String?>(null) }
    fun take(texts: List<String>) {
        if (texts.isEmpty()) { note = S3.SCAN_NOTHING.t(lang); return }
        val r = c.s3.saveScanned(texts)
        rows = (r + rows).distinctBy { it.text }
        note = if (r.none { it.state != Stage3.ScanState.REFUSED }) S3.SCAN_NOT_USABLE.t(lang) else null
    }
    Column(Modifier.fillMaxSize().background(col.bg).verticalScroll(rememberScrollState())) {
        BackTitle(col, S3.SCAN_TITLE.t(lang), S3.SCAN_SUBTITLE.t(lang), lang, onBack)
        Panel(col) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Filled.QrCodeScanner, null, tint = col.accent, modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(12.dp))
                    LabText(S3.SCAN_HOW.t(lang), col.text2, 13.sp, modifier = Modifier.weight(1f), maxLines = 4, lineHeight = 18.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    GradientAction(col, S3.SCAN_SCREEN.t(lang), Filled.QrCodeScanner, enabled = !busy) {
                        busy = true; note = null
                        scope.launch { val t = withContext(Dispatchers.IO) { c.s3.scanScreen() }; take(t); busy = false }
                    }
                    LabSecondaryButton(col, S3.SCAN_IMAGE.t(lang), Filled.Image) {
                        val d = java.awt.FileDialog(null as java.awt.Frame?, S3.SCAN_IMAGE.t(lang), java.awt.FileDialog.LOAD).apply { isVisible = true }
                        if (d.file != null) take(runCatching { com.drfxai.maximus.desktop.QrImage.decode(java.io.File(d.directory, d.file)) }.getOrDefault(emptyList()))
                    }
                    if (busy) CircularProgressIndicator(Modifier.size(20.dp), color = col.accent, strokeWidth = 2.dp)
                }
                note?.let { LabText(it, col.okay, 12.5.sp, maxLines = 3) }
            }
        }
        if (rows.isNotEmpty()) {
            GroupLabel(col, String.format(S3.SCAN_FOUND.t(lang), rows.size))
            Panel(col) {
                rows.forEachIndexed { i, r ->
                    if (i > 0) Hairline(col, 14.dp)
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (r.state == Stage3.ScanState.REFUSED) Filled.ErrorOutline else Filled.Dns, null,
                            tint = if (r.state == Stage3.ScanState.REFUSED) col.bad else col.accent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            LabText(r.name ?: S3.SCAN_UNKNOWN.t(lang), col.text, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
                            LabText(ltr(r.text.substringBefore("://") + "://…"), col.text3, 11.5.sp, maxLines = 1)
                        }
                        Badge(when (r.state) {
                            Stage3.ScanState.ADDED -> AndroidStrings.UI_NEW.t(lang)
                            Stage3.ScanState.ALREADY -> AndroidStrings.UI_ALREADY_SAVED.t(lang)
                            Stage3.ScanState.REFUSED -> S3.SCAN_REFUSED.t(lang)
                        }, when (r.state) { Stage3.ScanState.ADDED -> col.good; Stage3.ScanState.ALREADY -> col.info; Stage3.ScanState.REFUSED -> col.bad })
                    }
                }
            }
            val first = rows.firstOrNull { it.nodeId != null }
            if (first != null) Row(Modifier.padding(horizontal = Gutter, vertical = 14.dp)) {
                GradientAction(col, AndroidStrings.UI_DONE_CONNECT.t(lang), Filled.PowerSettingsNew) { c.connectNode(first.nodeId!!); onBack() }
            }
        }
        Footnote(col, S3.SCAN_PRIVACY.t(lang))
        Spacer(Modifier.height(24.dp))
    }
}

/** A title row with Android's mirrored back arrow (LAB style). */
@Composable
internal fun BackTitle(col: LabColors, title: String, subtitle: String?, lang: String, onBack: () -> Unit, trailing: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = Gutter, top = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
            Icon(AutoMirroredFilled.ArrowBack, AndroidStrings.UI_BACK.t(lang), tint = col.text, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            LabText(title, col.text, 22.sp, FontWeight.Bold, maxLines = 1)
            subtitle?.let { LabText(it, col.text2, 12.5.sp, maxLines = 2) }
        }
        trailing?.invoke()
    }
}

/** The LAB gradient call to action (accent → accent2), compact. */
@Composable
internal fun GradientAction(col: LabColors, text: String, icon: androidx.compose.ui.graphics.vector.ImageVector?, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(modifier.heightIn(min = 42.dp).clip(RoundedCornerShape(12.dp))
        .background(if (enabled) androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(col.accent, col.accent2)) else androidx.compose.ui.graphics.SolidColor(col.cardAlt))
        .clickable(enabled = enabled, onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        icon?.let { Icon(it, null, tint = if (enabled) col.onAccent else col.text3, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)) }
        LabText(text, if (enabled) col.onAccent else col.text3, 13.5.sp, FontWeight.SemiBold, maxLines = 1)
    }
}
