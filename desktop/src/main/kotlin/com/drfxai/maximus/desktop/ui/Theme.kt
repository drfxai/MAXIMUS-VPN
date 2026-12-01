package com.drfxai.maximus.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import com.example.ui.home.EarthData
import com.example.ui.theme.MyApplicationTheme

/** Text in both languages; the Android app's own strings arrive as these (AndroidStrings, generated). */
class AndroidString(val en: String, val fa: String) {
    fun t(lang: String): String = if (lang == "fa") fa else en
}

/** Classpath resources: the brand images (desktop/src/main/resources/brand) and the shared Android assets. */
object Res {
    fun bytes(path: String): ByteArray? =
        Res::class.java.classLoader.getResourceAsStream(path)?.use { it.readBytes() }

    fun image(path: String): ImageBitmap? =
        bytes(path)?.let { org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap() }

    /** The Android globe's land points (app/src/main/assets/earth_land.bin). */
    val land: List<FloatArray> by lazy { EarthData.landDots(bytes("android/earth_land.bin")) }
    val logo: ImageBitmap? by lazy { image("android/ic_maximus_logo.jpg") }
    /** The Android helmet emblem (img_maximus_emblem) of the language picker, the launch pop-ups and the update sheet. */
    val androidEmblem: ImageBitmap? by lazy { image("android/img_maximus_emblem.webp") }
    val appIcon: ImageBitmap? by lazy { image("brand/app-icon.png") }
    val emblem: ImageBitmap? by lazy { image("brand/emblem.png") }
    val trayIcon: ImageBitmap? by lazy { image("brand/tray-icon.png") }
}

/**
 * "Maximus UI": the Android app's Inter merged with Noto Sans Arabic (scripts/windows/build-ui-fonts.py), so English and
 * Persian both render like the Android app without Windows substituting Segoe UI or Tahoma.
 */
val MaximusFont: FontFamily by lazy {
    fun f(name: String, w: FontWeight) = Font("MaximusUI-$name", Res.bytes("fonts/MaximusUI-$name.ttf") ?: ByteArray(0), w)
    runCatching {
        FontFamily(f("Regular", FontWeight.Normal), f("Medium", FontWeight.Medium), f("SemiBold", FontWeight.SemiBold), f("Bold", FontWeight.Bold))
    }.getOrDefault(FontFamily.Default)
}

private fun Typography.withFont(family: FontFamily, persian: Boolean): Typography {
    // Persian needs a little more line height than Latin so the dots of ی and ب never clip.
    fun TextStyle.f() = copy(fontFamily = family, lineHeight = if (persian && lineHeight.isSp) (lineHeight.value * 1.12f).sp else lineHeight)
    return copy(
        displayLarge = displayLarge.f(), displayMedium = displayMedium.f(), displaySmall = displaySmall.f(),
        headlineLarge = headlineLarge.f(), headlineMedium = headlineMedium.f(), headlineSmall = headlineSmall.f(),
        titleLarge = titleLarge.f(), titleMedium = titleMedium.f(), titleSmall = titleSmall.f(),
        bodyLarge = bodyLarge.f(), bodyMedium = bodyMedium.f(), bodySmall = bodySmall.f(),
        labelLarge = labelLarge.f(), labelMedium = labelMedium.f(), labelSmall = labelSmall.f(),
    )
}

val LocalLang = staticCompositionLocalOf { "fa" }

/**
 * The Android app's theme (com.example.ui.theme: AppColors, the Material colour scheme and Typography, shared source)
 * with the bundled font, right-to-left layout for Persian, and the dark or light palette (Settings > Appearance).
 */
@Composable
fun MaximusTheme(lang: String, dark: Boolean = true, content: @Composable () -> Unit) {
    MyApplicationTheme(darkTheme = dark) {
        val base = MaterialTheme.typography
        val typography = remember(lang, base) { base.withFont(MaximusFont, lang == "fa") }
        MaterialTheme(colorScheme = MaterialTheme.colorScheme, typography = typography) {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (lang == "fa") LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalLang provides lang,
                androidx.compose.material3.LocalTextStyle provides typography.bodyLarge,
            ) { content() }
        }
    }
}
