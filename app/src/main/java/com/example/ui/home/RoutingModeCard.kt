package com.example.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.AppSettings
import com.example.data.model.RoutingMode
import com.example.ui.theme.AppTheme

/** The two routing choices on Home: Global (everything through the VPN) or Iran mode (Iranian sites direct). */
enum class HomeRouting { GLOBAL, IRAN }

object HomeRoutingPolicy {
    fun of(mode: RoutingMode): HomeRouting = if (mode.usesGeoFiles) HomeRouting.IRAN else HomeRouting.GLOBAL

    /**
     * The routing mode a tap on [choice] stores, or null when nothing changes. Global is the default
     * "Bypass LAN" mode (LAN can never go through a remote server); Iran mode keeps "+ block ads" if it was set.
     */
    fun modeFor(choice: HomeRouting, current: RoutingMode): RoutingMode? = when (choice) {
        HomeRouting.GLOBAL -> if (current.usesGeoFiles) RoutingMode.RULE_BYPASS_LAN else null
        HomeRouting.IRAN -> if (current.usesGeoFiles) null else RoutingMode.IRAN_DIRECT
    }

    /** GOD MODE and GHOST RIDER send everything through the tunnel whatever is chosen here. */
    fun forcedGlobal(settings: AppSettings): Boolean =
        !com.example.vpn.safety.OperatingModePolicy.of(settings.operationalMode).userRouting
}

@Composable
fun RoutingModeCard(settings: AppSettings, onChoose: (HomeRouting) -> Unit) {
    val forced = HomeRoutingPolicy.forcedGlobal(settings)
    val current = if (forced) HomeRouting.GLOBAL else HomeRoutingPolicy.of(settings.routingMode)
    Card(
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp).testTag("home_routing_mode"),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = AppTheme.colors.surfaceElevated)
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(stringResource(R.string.home_routing_title), color = AppTheme.colors.textPrimary,
                fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                FilterChip(selected = current == HomeRouting.GLOBAL, enabled = !forced,
                    onClick = { onChoose(HomeRouting.GLOBAL) },
                    label = { Text(stringResource(R.string.home_routing_global)) },
                    modifier = Modifier.testTag("home_routing_global"))
                FilterChip(selected = current == HomeRouting.IRAN, enabled = !forced,
                    onClick = { onChoose(HomeRouting.IRAN) },
                    label = { Text(stringResource(R.string.home_routing_iran)) },
                    modifier = Modifier.testTag("home_routing_iran"))
            }
            Text(
                stringResource(when {
                    forced -> R.string.home_routing_forced
                    current == HomeRouting.IRAN -> R.string.home_routing_iran_hint
                    else -> R.string.home_routing_global_hint
                }),
                color = AppTheme.colors.textSecondary, fontSize = 12.sp
            )
        }
    }
}
