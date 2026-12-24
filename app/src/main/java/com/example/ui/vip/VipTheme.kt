package com.example.ui.vip

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

/**
 * The VIP section's own palette (deep navy and gold; dark is the primary look). Gold means brand, selection and the
 * primary action; green means live, connected or healthy only. The two never swap.
 */
data class VipPalette(
    val dark: Boolean,
    val bg: Color,
    val surface1: Color,
    val surface2: Color,
    val surface3: Color,
    val text1: Color,
    val text2: Color,
    val text3: Color,
    /** Disabled icons and borders only, never body text. */
    val disabled: Color,
    val gold: Color,
    /** Gold used as text or an icon on a surface (darker in the light theme so it stays readable). */
    val goldText: Color,
    val goldShine: Color,
    val goldDeep: Color,
    val onGold: Color,
    val goldLabel: Color,
    val success: Color,
    val successBg: Color,
    val warning: Color,
    val error: Color,
    val errorBg: Color,
    val info: Color,
    val mapLand: Color,
    val mapStroke: Color,
    /** Cards in the waiting and offline states sit a step below [surface1]. */
    val sunken: Color,
    /** The dotted landmass on the map. */
    val mapDot: Color = Color(0xFF2C3D69)
) {
    /** The primary call to action: 135 degrees, shine to gold at 45% to deep gold. */
    val goldCta: Brush get() = Brush.linearGradient(0f to goldShine, 0.45f to gold, 1f to goldDeep, start = Offset.Zero, end = Offset.Infinite)

    companion object {
        val Dark = VipPalette(
            dark = true,
            bg = Color(0xFF0A1020), surface1 = Color(0xFF111A2E), surface2 = Color(0xFF1A2540), surface3 = Color(0xFF23304F),
            text1 = Color(0xFFF2EEE4), text2 = Color(0xFF9AA3B8), text3 = Color(0xFF8591AD), disabled = Color(0xFF5D6884),
            gold = Color(0xFFD9AE5C), goldText = Color(0xFFD9AE5C), goldShine = Color(0xFFF5DCA0), goldDeep = Color(0xFFA27A33),
            onGold = Color(0xFF1B1407), goldLabel = Color(0xFF3D2B0C),
            success = Color(0xFF4ADE80), successBg = Color(0xFF132A22), warning = Color(0xFFFBBF24),
            error = Color(0xFFF87171), errorBg = Color(0xFF2A1620), info = Color(0xFF60A5FA),
            mapLand = Color(0xFF16213A), mapStroke = Color(0xFF26345A), sunken = Color(0xFF0D1526)
        )

        /** The same roles on warm paper; the gold card itself is the same in both themes. */
        val Light = VipPalette(
            dark = false,
            bg = Color(0xFFF7F4EC), surface1 = Color(0xFFFFFFFF), surface2 = Color(0xFFF1ECE0), surface3 = Color(0xFFE2DACA),
            text1 = Color(0xFF1D1A14), text2 = Color(0xFF5E584C), text3 = Color(0xFF6E6757), disabled = Color(0xFFA39A88),
            gold = Color(0xFFC99A45), goldText = Color(0xFF8A6220), goldShine = Color(0xFFF0D79B), goldDeep = Color(0xFF9C7230),
            onGold = Color(0xFF1B1407), goldLabel = Color(0xFF3D2B0C),
            success = Color(0xFF15803D), successBg = Color(0xFFDCF5E4), warning = Color(0xFFB45309),
            error = Color(0xFFDC2626), errorBg = Color(0xFFFDE4E4), info = Color(0xFF2563EB),
            mapLand = Color(0xFFE6DFCF), mapStroke = Color(0xFFD3C8B1), sunken = Color(0xFFF2EEE4),
            mapDot = Color(0xFFC9BC9F)
        )
    }
}

/** Radii from the spec: flag 4, tag 8, pill 12, form 14, card 16, chip 20, sheet 24, FAB 28. */
internal object VipShapes {
    val flag: Shape = RoundedCornerShape(4.dp)
    val tag: Shape = RoundedCornerShape(8.dp)
    val pill: Shape = RoundedCornerShape(12.dp)
    val form: Shape = RoundedCornerShape(14.dp)
    val card: Shape = RoundedCornerShape(16.dp)
    val chip: Shape = RoundedCornerShape(20.dp)
    val sheet: Shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val fab: Shape = RoundedCornerShape(28.dp)
}

/** The metallic gold card: five-stop 120 degree gradient plus a highlight from the top corner. */
internal val GoldCardBrush: Brush = Brush.linearGradient(
    0f to Color(0xFFF3D896), 0.30f to Color(0xFFD4A651), 0.58f to Color(0xFFA8792F), 0.80f to Color(0xFFD2A24C), 1f to Color(0xFFEED08A),
    start = Offset(0f, 0f), end = Offset(1000f, 577f)
)
