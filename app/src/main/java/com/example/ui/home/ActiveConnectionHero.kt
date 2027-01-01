package com.example.ui.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.ConnectionRoute
import com.example.data.model.OperationalMode
import com.example.ui.theme.AppTheme
import com.example.vpn.safety.MaximusVpnSupervisor.Lockdown
import com.example.vpn.verify.RouteVerification
import java.util.Locale

/**
 * Home's active-connection card, design G ("hero header", December 2026): a status row with the uptime and the PQ badge,
 * the exit country as a hero with the mode and engine under it, three measured tiles (ping, download, upload), a strip of
 * status chips (traffic verified, leak protection, and every warning the card had as an amber chip that opens its full
 * text and action), then the connection analytics row. The route lines the old card listed stay one tap away under the
 * hero. Nothing here is invented: a value that is not measured shows as a dash.
 *
 * The policy below is pure and unit-tested; the composable draws from [ActiveHeroUi] only, so its screenshots run on
 * fixed values (ActiveConnectionHeroTest).
 */
object ActiveHeroPolicy {
    const val DASH = "—"

    /** Home shows the hero card for a connected tunnel; Unlock (DNS only) has its own status instead. */
    fun shown(connected: Boolean, unlockMode: Boolean): Boolean = connected && !unlockMode

    /**
     * Whether the "Connected" headline over the Earth repeats uptime and ping. The hero card's top line and PING cell
     * already show both, so the headline drops them while the card is on screen and keeps them wherever it is not.
     */
    fun headlineShowsStats(connected: Boolean, unlockMode: Boolean): Boolean = connected && !shown(connected, unlockMode)

    /** Uptime as m:ss under an hour, h:mm:ss after. Latin digits, like the rest of the timers. */
    fun uptime(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%02d:%02d", m, sec)
    }

    /** A measured speed in bytes per second as megabits per second. */
    fun mbps(bytesPerSec: Long): String {
        val v = bytesPerSec.coerceAtLeast(0) * 8.0 / 1_000_000.0
        return when {
            v == 0.0 -> "0"
            v < 1 -> String.format(Locale.US, "%.2f", v)
            v < 10 -> String.format(Locale.US, "%.1f", v)
            else -> String.format(Locale.US, "%.0f", v)
        }
    }

    /** The measured ping in ms, or null when there is none (shown as a dash, never a guess). */
    fun ping(ms: Long?): String? = ms?.takeIf { it > 0 }?.toString()

    enum class Verify { VERIFIED, CHECKING, NONE }

    /**
     * Green "Traffic verified" only for a check that carried real traffic through the route the phone uses.
     * 2027-01-01 (CHECKING-state bug, still open after #285): an engine program (Psiphon, Lantern, Tor, MASQUE...) is
     * verified through its own SOCKS port ([RouteVerification.ENGINE_PROXY_VERIFIED]) because the app cannot use its own
     * tunnel, so the chip stayed on "Checking" for the whole session while apps browsed. Device traffic seen on the
     * TUN → engine hop ([deviceTrafficSeen], the same evidence the config-free button already counts) now makes it
     * verified, as the button shows.
     */
    fun verify(v: RouteVerification, deviceTrafficSeen: Boolean = false): Verify = when (v) {
        RouteVerification.TUNNEL_TRAFFIC_VERIFIED, RouteVerification.BIDIRECTIONAL_VERIFIED,
        RouteVerification.DEVICE_TRAFFIC_VERIFIED, RouteVerification.REVIVED_AND_VERIFIED -> Verify.VERIFIED
        RouteVerification.ENGINE_PROXY_VERIFIED, RouteVerification.LOCAL_PROXY_READY ->
            if (deviceTrafficSeen) Verify.VERIFIED else Verify.CHECKING
        else -> Verify.NONE
    }

    enum class Leak { ON, OFF, UNKNOWN }

    /** Android's own leak protection (Always-on + "Block connections without VPN"), as RayVpnService measures it. */
    fun leak(l: Lockdown): Leak = when (l) {
        Lockdown.ON -> Leak.ON
        Lockdown.OFF, Lockdown.ALWAYS_ON_ONLY -> Leak.OFF
        Lockdown.UNKNOWN -> Leak.UNKNOWN
    }

    enum class Mode { SMART, PICK, GOD, TRADE, GHOST }

    fun mode(smartSession: Boolean, op: OperationalMode): Mode = when {
        smartSession -> Mode.SMART
        op == OperationalMode.GOD_MODE -> Mode.GOD
        op == OperationalMode.TRADE -> Mode.TRADE
        op == OperationalMode.GHOST_RIDER -> Mode.GHOST
        else -> Mode.PICK
    }

    /** What the hero names as the exit; the same rules as [ConnectionRoute.exitText], kept as codes so the card localizes. */
    sealed interface Exit {
        data class Countries(val codes: List<String>) : Exit
        data object Tor : Exit
        data object WarpIran : Exit
        data object Checking : Exit
        data object Unknown : Exit
    }

    fun exit(route: String, countryCode: String?, seen: List<String> = emptyList(), pending: Boolean = false): Exit {
        val code = countryCode?.trim()?.uppercase(Locale.US)
        if (ConnectionRoute.exitsThroughTor(route) && (code == null || code == ConnectionRoute.TOR_EXIT_CODE)) return Exit.Tor
        if (code == ConnectionRoute.TOR_EXIT_CODE) return Exit.Tor
        ConnectionRoute.exitName(code) ?: return if (pending) Exit.Checking else Exit.Unknown
        if (code == "IR" && ConnectionRoute.exitsThroughWarp(route)) return Exit.WarpIran
        val codes = (seen.map { it.trim().uppercase(Locale.US) } + code!!).distinct()
            .filter { it != ConnectionRoute.TOR_EXIT_CODE && ConnectionRoute.exitName(it) != null }
        // The measured exit first: it is the one the flag shows.
        return Exit.Countries(listOf(code) + codes.filter { it != code })
    }
}

enum class HeroChipKind { VERIFIED, CHECKING, LEAK_ON, WARNING }

/** One chip of the status strip; a tap opens [detail] (the card's full text) with its [actionLabel] action, if any. */
data class HeroChip(
    val kind: HeroChipKind,
    val label: String,
    val detail: String,
    val tag: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null
)

data class ActiveHeroUi(
    val uptime: String,
    /** The PQ badge: the same condition as before (PostQuantumStatus.badgeVisible). */
    val pq: Boolean,
    val flag: String,
    val exitTitle: String,
    /** "<mode> · <engine>". */
    val subtitle: String,
    val ping: String?,
    val down: String?,
    val up: String?,
    val chips: List<HeroChip>
)

private val Amber = Color(0xFFFFB74D)
private val Blue = Color(0xFF60A5FA)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ActiveConnectionHero(
    ui: ActiveHeroUi,
    onOpenAnalytics: () -> Unit,
    modifier: Modifier = Modifier,
    details: @Composable ColumnScope.() -> Unit = {}
) {
    val c = AppTheme.colors
    var open by remember { mutableStateOf<HeroChip?>(null) }
    var pqOpen by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val pqText = stringResource(R.string.home_post_quantum_badge)
    Card(
        modifier = modifier.fillMaxWidth().padding(top = 12.dp).testTag("home_active_connection"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = c.surfaceCard),
        border = BorderStroke(1.dp, c.borderSubtle)
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)) {
            // 1. Status row.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(17.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(17.dp)) {
                        drawCircle(c.statusConnected.copy(alpha = 0.22f))
                        drawCircle(c.statusConnected, radius = size.minDimension * 0.28f)
                    }
                }
                Spacer(Modifier.width(8.dp))
                val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
                Text(
                    stringResource(R.string.home_conn_status, ui.uptime).uppercase(locale),
                    color = c.statusConnected, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp,
                    modifier = Modifier.weight(1f).testTag("home_conn_status")
                )
                if (ui.pq) {
                    Text(
                        stringResource(R.string.home_conn_pq),
                        color = c.primary, fontSize = 11.sp, fontWeight = FontWeight.ExtraBold,
                        modifier = Modifier.padding(start = 8.dp).clip(RoundedCornerShape(7.dp))
                            .border(1.dp, c.primary.copy(alpha = 0.5f), RoundedCornerShape(7.dp))
                            .clickable { pqOpen = true }
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .semantics { contentDescription = pqText }
                            .testTag("home_post_quantum_badge")
                    )
                }
            }
            // 2. Hero: exit flag and country, mode and engine. A tap shows the full path (the old card's lines).
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp).clip(RoundedCornerShape(10.dp))
                    .clickable { expanded = !expanded }.testTag("home_conn_hero"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.border(1.dp, c.textMuted.copy(alpha = 0.55f), RoundedCornerShape(5.dp))
                        .padding(horizontal = 3.dp, vertical = 1.dp),
                    contentAlignment = Alignment.Center
                ) { Text(ui.flag, fontSize = 20.sp) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(ui.exitTitle, color = c.textPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                        lineHeight = 27.sp, modifier = Modifier.testTag("home_conn_exit"))
                    Text(ui.subtitle, color = c.textSecondary, fontSize = 13.sp, lineHeight = 17.sp,
                        modifier = Modifier.testTag("home_conn_mode"))
                }
                Icon(
                    if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = stringResource(if (expanded) R.string.home_conn_details_hide else R.string.home_conn_details_show),
                    tint = c.textMuted, modifier = Modifier.size(20.dp)
                )
            }
            if (expanded) {
                Column(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("home_conn_details"),
                    verticalArrangement = Arrangement.spacedBy(6.dp), content = details)
            }
            // 3. Measured tiles.
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatTile(stringResource(R.string.home_conn_stat_ping), ui.ping, stringResource(R.string.home_conn_unit_ms), "home_conn_ping", Modifier.weight(1f))
                StatTile(stringResource(R.string.home_conn_stat_down), ui.down, stringResource(R.string.home_conn_unit_mbps), "home_conn_down", Modifier.weight(1f))
                StatTile(stringResource(R.string.home_conn_stat_up), ui.up, stringResource(R.string.home_conn_unit_mbps), "home_conn_up", Modifier.weight(1f))
            }
            // 4. Status strip.
            if (ui.chips.isNotEmpty()) {
                FlowRow(
                    Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) { ui.chips.forEach { chip -> StatusChip(chip) { open = chip } } }
            }
        }
        // 5. Analytics.
        HorizontalDivider(color = c.borderSubtle)
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onOpenAnalytics).padding(horizontal = 16.dp, vertical = 13.dp)
                .testTag("home_conn_analytics"),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.ui_connection_analytics), color = c.textPrimary, fontSize = 13.5.sp, modifier = Modifier.weight(1f))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = c.textMuted, modifier = Modifier.size(18.dp))
        }
    }
    open?.let { chip ->
        val action = chip.onAction
        val actionLabel = chip.actionLabel
        AlertDialog(
            onDismissRequest = { open = null },
            title = { Text(chip.label) },
            text = { Text(chip.detail, modifier = Modifier.testTag("home_conn_chip_detail")) },
            confirmButton = {
                if (action != null && actionLabel != null) {
                    TextButton(onClick = { open = null; action() }) { Text(actionLabel) }
                } else TextButton(onClick = { open = null }) { Text(stringResource(R.string.ui_close)) }
            },
            dismissButton = {
                if (action != null && actionLabel != null) TextButton(onClick = { open = null }) { Text(stringResource(R.string.ui_close)) }
            }
        )
    }
    if (pqOpen) {
        AlertDialog(
            onDismissRequest = { pqOpen = false },
            text = { Text(pqText) },
            confirmButton = { TextButton(onClick = { pqOpen = false }) { Text(stringResource(R.string.ui_close)) } }
        )
    }
}

@Composable
private fun StatTile(label: String, value: String?, unit: String, tag: String, modifier: Modifier) {
    val c = AppTheme.colors
    Column(
        modifier.clip(RoundedCornerShape(14.dp)).background(c.background.copy(alpha = 0.55f))
            .border(1.dp, c.borderSubtle, RoundedCornerShape(14.dp))
            .padding(horizontal = 11.dp, vertical = 9.dp)
            .testTag(tag)
    ) {
        Text(label, color = c.textMuted, fontSize = 11.sp, letterSpacing = 0.5.sp, lineHeight = 14.sp)
        Spacer(Modifier.height(2.dp))
        // Value and unit in one text, so a long unit (Мбит/с) wraps under the value instead of being cut.
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(fontSize = 17.sp, fontWeight = FontWeight.Bold, color = c.textPrimary)) {
                    append(value ?: ActiveHeroPolicy.DASH)
                }
                if (value != null) withStyle(SpanStyle(fontSize = 11.sp, color = c.textSecondary)) { append("\u00A0$unit") }
            },
            lineHeight = 20.sp
        )
    }
}

@Composable
private fun StatusChip(chip: HeroChip, onClick: () -> Unit) {
    val c = AppTheme.colors
    val (icon: ImageVector, tint: Color) = when (chip.kind) {
        HeroChipKind.VERIFIED -> Icons.Filled.Check to c.statusConnected
        HeroChipKind.CHECKING -> Icons.Filled.Info to c.textMuted
        HeroChipKind.LEAK_ON -> Icons.Filled.Shield to Blue
        HeroChipKind.WARNING -> Icons.Filled.Warning to Amber
    }
    val border = if (chip.kind == HeroChipKind.WARNING) Amber.copy(alpha = 0.45f) else c.borderSubtle
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(c.surfaceCardHighlight)
            .border(1.dp, border, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag(chip.tag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(chip.label, color = c.textPrimary, fontSize = 12.sp, lineHeight = 15.sp)
    }
}
