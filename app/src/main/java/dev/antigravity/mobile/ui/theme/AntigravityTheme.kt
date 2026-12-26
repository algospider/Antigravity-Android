package dev.antigravity.mobile.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import dev.antigravity.mobile.config.StudioThemeMode

@Immutable
data class AntigravityColors(
    val isDark: Boolean,
    val canvas: Color,
    val sidebar: Color,
    val sidebarElevated: Color,
    val card: Color,
    val secondary: Color,
    val border: Color,
    val foreground: Color,
    val secondaryForeground: Color,
    val mutedForeground: Color,
    val placeholder: Color,
    val accent: Color,
    val accentMuted: Color,
    val onAccent: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val link: Color,
    val codeForeground: Color,
    val diffAddedBg: Color,
    val diffRemovedBg: Color,
    val promptSurface: Color,
)

val AntigravityDarkColors =
    AntigravityColors(
        isDark = true,
        canvas = Color(0xFF101010),
        sidebar = Color(0xFF151515),
        sidebarElevated = Color(0xFF1B1B1B),
        card = Color(0xFF191919),
        secondary = Color(0xFF272727),
        border = Color(0xFF222222),
        foreground = Color(0xFFCCCCCC),
        secondaryForeground = Color(0xFF9D9D9D),
        mutedForeground = Color(0xFF6E6E6E),
        placeholder = Color(0xFF484848),
        accent = Color(0xFF007ACC),
        accentMuted = Color(0x26007ACC),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF7AAE66),
        warning = Color(0xFFE8975F),
        error = Color(0xFFDE5555),
        link = Color(0xFF6A9FCB),
        codeForeground = Color(0xFFD7BA7D),
        diffAddedBg = Color(0x1F7AAE66),
        diffRemovedBg = Color(0x1FDE5555),
        promptSurface = Color(0xFF171A1E),
    )

val AntigravityLightColors =
    AntigravityColors(
        isDark = false,
        canvas = Color(0xFFF8F9FA),
        sidebar = Color(0xFFF1F3F5),
        sidebarElevated = Color(0xFFE9ECEF),
        card = Color(0xFFFFFFFF),
        secondary = Color(0xFFECEEF2),
        border = Color(0xFFE2E5E9),
        foreground = Color(0xFF18181B),
        secondaryForeground = Color(0xFF4B5563),
        mutedForeground = Color(0xFF6B7280),
        placeholder = Color(0xFF9CA3AF),
        accent = Color(0xFF007ACC),
        accentMuted = Color(0x1A007ACC),
        onAccent = Color(0xFFFFFFFF),
        success = Color(0xFF15803D),
        warning = Color(0xFFD97706),
        error = Color(0xFFDC2626),
        link = Color(0xFF0066B8),
        codeForeground = Color(0xFF9A3412),
        diffAddedBg = Color(0x1A15803D),
        diffRemovedBg = Color(0x1ADC2626),
        promptSurface = Color(0xFFF0F4F8),
    )

val LocalAntigravityColors = staticCompositionLocalOf { AntigravityDarkColors }

private val AntigravityTypography =
    Typography(
        headlineSmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 19.sp,
                lineHeight = 25.sp,
                letterSpacing = (-0.3).sp,
            ),
        titleMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                letterSpacing = (-0.15).sp,
            ),
        titleSmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            ),
        bodyMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 20.sp,
            ),
        bodySmall =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Normal,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            ),
        labelMedium =
            TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            ),
        labelSmall =
            TextStyle(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontFeatureSettings = "tnum",
            ),
    )

@Composable
fun AntigravityTheme(themeMode: StudioThemeMode, content: @Composable () -> Unit) {
    val isDark =
        when (themeMode) {
            StudioThemeMode.DARK -> true
            StudioThemeMode.LIGHT -> false
            StudioThemeMode.SYSTEM -> isSystemInDarkTheme()
        }
    val tokens = if (isDark) AntigravityDarkColors else AntigravityLightColors

    val scheme =
        if (isDark) {
            darkColorScheme(
                primary = tokens.accent,
                onPrimary = tokens.onAccent,
                primaryContainer = tokens.accentMuted,
                onPrimaryContainer = tokens.foreground,
                secondary = tokens.link,
                onSecondary = tokens.onAccent,
                secondaryContainer = tokens.secondary,
                onSecondaryContainer = tokens.foreground,
                tertiary = tokens.warning,
                background = tokens.canvas,
                onBackground = tokens.foreground,
                surface = tokens.canvas,
                onSurface = tokens.foreground,
                surfaceVariant = tokens.card,
                onSurfaceVariant = tokens.secondaryForeground,
                surfaceContainerLowest = tokens.canvas,
                surfaceContainerLow = tokens.sidebar,
                surfaceContainer = tokens.card,
                surfaceContainerHigh = tokens.sidebarElevated,
                surfaceContainerHighest = tokens.secondary,
                outline = tokens.border,
                outlineVariant = tokens.border,
                error = tokens.error,
                onError = tokens.onAccent,
            )
        } else {
            lightColorScheme(
                primary = tokens.accent,
                onPrimary = tokens.onAccent,
                primaryContainer = tokens.accentMuted,
                onPrimaryContainer = tokens.foreground,
                secondary = tokens.link,
                onSecondary = tokens.onAccent,
                secondaryContainer = tokens.secondary,
                onSecondaryContainer = tokens.foreground,
                tertiary = tokens.warning,
                background = tokens.canvas,
                onBackground = tokens.foreground,
                surface = tokens.canvas,
                onSurface = tokens.foreground,
                surfaceVariant = tokens.card,
                onSurfaceVariant = tokens.secondaryForeground,
                surfaceContainerLowest = tokens.canvas,
                surfaceContainerLow = tokens.sidebar,
                surfaceContainer = tokens.card,
                surfaceContainerHigh = tokens.sidebarElevated,
                surfaceContainerHighest = tokens.secondary,
                outline = tokens.border,
                outlineVariant = tokens.border,
                error = tokens.error,
                onError = tokens.onAccent,
            )
        }

    CompositionLocalProvider(LocalAntigravityColors provides tokens) {
        MaterialTheme(colorScheme = scheme, typography = AntigravityTypography, content = content)
    }
}
