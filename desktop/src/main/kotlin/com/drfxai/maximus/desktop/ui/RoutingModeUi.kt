package com.drfxai.maximus.desktop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drfxai.maximus.core.modes.OperatingMode
import com.drfxai.maximus.desktop.AppController
import com.example.ui.theme.AppTheme

/** GOD MODE and Ghost Rider proxy everything (OperatingMode clears iranDirect for them). */
fun routingForcedGlobal(mode: OperatingMode): Boolean = mode == OperatingMode.GOD || mode == OperatingMode.GHOST

/**
 * Home's Global / Iran mode switch (the same setting as Routing › "Iranian sites and IPs go direct"). A live connection
 * reconnects so the new routing applies at once.
 */
@Composable
fun RoutingModeCard(c: AppController, iranDirect: Boolean, opMode: OperatingMode, connected: Boolean, lang: String) {
    val colors = AppTheme.colors
    val forced = routingForcedGlobal(opMode)
    val iran = iranDirect && !forced
    fun choose(v: Boolean) {
        if (forced || v == iranDirect) return
        c.updateSettings { it.copy(routing = it.routing.copy(iranDirect = v)) }
        if (connected) c.connect()
    }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(S.ROUTING_MODE.t(lang), color = colors.textPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !iran, enabled = !forced, onClick = { choose(false) }, label = { Text(S.ROUTING_GLOBAL.t(lang)) })
            FilterChip(selected = iran, enabled = !forced, onClick = { choose(true) }, label = { Text(S.ROUTING_IRAN.t(lang)) })
        }
        Text((if (forced) S.ROUTING_FORCED else if (iran) S.ROUTING_IRAN_HINT else S.ROUTING_GLOBAL_HINT).t(lang),
            color = colors.textSecondary, fontSize = 12.sp)
    }
}
