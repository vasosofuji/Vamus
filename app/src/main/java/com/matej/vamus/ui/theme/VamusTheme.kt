package com.matej.vamus.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.matej.vamus.data.THEME_PRESETS
import com.matej.vamus.data.ThemeConfig

/**
 * Colour tokens mirror the original web app's CSS variables (static/css/app.css):
 * primary = --primary-color, background = --bg-color, surface = --surface-color,
 * surfaceElevated = --surface-hover, glassBorder = --border-color.
 */
@Immutable
data class VamusColors(
    val primary: Color,
    val secondary: Color,
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val glassSurface: Color,
    val glassBorder: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val danger: Color,
    val success: Color
)

val LocalVamusColors = staticCompositionLocalOf {
    VamusColors(
        primary = Color(0xFF1DB954),
        secondary = Color(0xFF1ED760),
        background = Color(0xFF121212),
        surface = Color(0xFF181818),
        surfaceElevated = Color(0xFF282828),
        glassSurface = Color(0xF2121212),
        glassBorder = Color(0xFF282828),
        textPrimary = Color.White,
        textSecondary = Color(0xFFB3B3B3),
        textMuted = Color(0xFF666666),
        danger = Color(0xFFEF4444),
        success = Color(0xFF1DB954)
    )
}

fun parseHexColor(hex: String, fallback: Color): Color {
    val clean = hex.trim().removePrefix("#")
    return runCatching {
        when (clean.length) {
            6 -> Color((0xFF000000L or clean.toLong(16)).toInt())
            8 -> Color(clean.toLong(16).toInt())
            else -> fallback
        }
    }.getOrDefault(fallback)
}

fun colorToHex(color: Color): String {
    val r = (color.red * 255).toInt().coerceIn(0, 255)
    val g = (color.green * 255).toInt().coerceIn(0, 255)
    val b = (color.blue * 255).toInt().coerceIn(0, 255)
    return String.format("#%02x%02x%02x", r, g, b)
}

private fun Color.lighten(amount: Float) = Color(
    red = (red + amount).coerceAtMost(1f),
    green = (green + amount).coerceAtMost(1f),
    blue = (blue + amount).coerceAtMost(1f),
    alpha = 1f
)

// Sizes follow the original CSS at a 16px root: h1 2rem, page h1 1.5rem,
// .section-title 1.3rem, .row-name 0.92rem, .row-artist-sub 0.78rem.
private val VamusTypography = Typography(
    headlineLarge = TextStyle(fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.64).sp),
    headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.48).sp),
    titleLarge = TextStyle(fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
)

private val VamusShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

@Composable
fun VamusTheme(
    themeConfig: ThemeConfig,
    content: @Composable () -> Unit
) {
    val preset = THEME_PRESETS.firstOrNull { it.id == themeConfig.preset }
    val primary = parseHexColor(themeConfig.primaryHex, Color(0xFF1DB954))
    val secondary = parseHexColor(themeConfig.secondaryHex, primary)
    val bg = parseHexColor(themeConfig.bgHex, Color(0xFF121212))
    val surface = parseHexColor(themeConfig.surfaceHex, Color(0xFF181818))
    val elevated = preset?.let { parseHexColor(it.surfaceHoverHex, surface.lighten(0.063f)) } ?: surface.lighten(0.063f)
    val border = preset?.let { parseHexColor(it.borderHex, elevated) } ?: elevated
    val textPrimary = preset?.let { parseHexColor(it.textPrimaryHex, Color.White) } ?: Color.White
    val textSecondary = preset?.let { parseHexColor(it.textSecondaryHex, Color(0xFFB3B3B3)) } ?: Color(0xFFB3B3B3)
    // The web theme puts black text on the green accent; keep that for any light accent.
    val onPrimary = if (primary.luminance() > 0.3f) Color.Black else Color.White

    val vamusColors = VamusColors(
        primary = primary,
        secondary = secondary,
        background = bg,
        surface = surface,
        surfaceElevated = elevated,
        // No backdrop blur here, so the glass setting only spans ~0.95–1.0; lower let list text show through.
        glassSurface = bg.copy(alpha = 0.92f + themeConfig.glassOpacity.coerceIn(0.35f, 0.96f) * 0.08f),
        glassBorder = border,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        textMuted = Color(0xFF666666),
        danger = Color(0xFFEF4444),
        success = Color(0xFF1DB954)
    )

    val colorScheme = darkColorScheme(
        primary = primary,
        onPrimary = onPrimary,
        primaryContainer = primary.copy(alpha = 0.2f),
        onPrimaryContainer = textPrimary,
        secondary = secondary,
        onSecondary = onPrimary,
        secondaryContainer = elevated,
        onSecondaryContainer = textPrimary,
        background = bg,
        onBackground = textPrimary,
        surface = surface,
        onSurface = textPrimary,
        surfaceVariant = elevated,
        onSurfaceVariant = textSecondary,
        surfaceContainerLowest = bg,
        surfaceContainerLow = surface,
        surfaceContainer = surface,
        surfaceContainerHigh = surface,
        surfaceContainerHighest = elevated,
        outline = border,
        outlineVariant = border,
        error = vamusColors.danger
    )

    CompositionLocalProvider(LocalVamusColors provides vamusColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = VamusTypography,
            shapes = VamusShapes,
            content = content
        )
    }
}
