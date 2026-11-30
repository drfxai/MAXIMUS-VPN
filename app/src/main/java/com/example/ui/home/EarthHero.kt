package com.example.ui.home

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/**
 * The home screen's centrepiece on Android: the shared [EarthGlobe] (EarthGlobe.kt, also drawn by the Windows app)
 * with its land dots read from the `earth_land.bin` asset. [overlay] sits on top (the power button).
 */
@Composable
fun EarthHero(
    mode: EarthMode,
    route: EarthRoute? = null,
    modifier: Modifier = Modifier,
    overlay: @Composable BoxScope.() -> Unit = {}
) {
    val context = LocalContext.current
    val land = remember {
        EarthData.landDots(runCatching { context.assets.open("earth_land.bin").use { it.readBytes() } }.getOrNull())
    }
    EarthGlobe(mode = mode, land = land, route = route, modifier = modifier, overlay = overlay)
}
