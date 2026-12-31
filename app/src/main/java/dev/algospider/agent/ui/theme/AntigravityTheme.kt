package dev.algospider.agent.ui.theme

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import dev.algospider.agent.R
import dev.algospider.agent.config.StudioThemeMode
import dev.algospider.agent.config.StudioThemePalette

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

val AntigravityDarkColors = darkTokensFor(StudioThemePalette.GRAPHITE_IRIS)

val AntigravityLightColors = lightTokensFor(StudioThemePalette.GRAPHITE_IRIS)

fun darkTokensFor(palette: StudioThemePalette): AntigravityColors =
    when (palette) {
        StudioThemePalette.GRAPHITE_IRIS ->
            AntigravityColors(
                isDark = true,
                canvas = Color(0xFF0B0C10),
                sidebar = Color(0xFF11131A),
                sidebarElevated = Color(0xFF1D202D),
                card = Color(0xFF161822),
                secondary = Color(0xFF252939),
                border = Color(0xFF2E3448),
                foreground = Color(0xFFF2F3F8),
                secondaryForeground = Color(0xFFA5ABC0),
                mutedForeground = Color(0xFF848BA4),
                placeholder = Color(0xFF616882),
                accent = Color(0xFF818CF8),
                accentMuted = Color(0x24818CF8),
                onAccent = Color(0xFF090B1A),
                success = Color(0xFF34D399),
                warning = Color(0xFFFBBF24),
                error = Color(0xFFFB7185),
                link = Color(0xFF2DD4BF),
                codeForeground = Color(0xFFA5B4FC),
                diffAddedBg = Color(0x2034D399),
                diffRemovedBg = Color(0x20FB7185),
                promptSurface = Color(0xFF1B1F34),
            )
        StudioThemePalette.AURORA_JADE ->
            AntigravityColors(
                isDark = true,
                canvas = Color(0xFF090D0B),
                sidebar = Color(0xFF0F1512),
                sidebarElevated = Color(0xFF19221E),
                card = Color(0xFF131A17),
                secondary = Color(0xFF212C27),
                border = Color(0xFF2B3933),
                foreground = Color(0xFFEFF5F2),
                secondaryForeground = Color(0xFF9EB5AA),
                mutedForeground = Color(0xFF7E9389),
                placeholder = Color(0xFF5A7066),
                accent = Color(0xFF1FD198),
                accentMuted = Color(0x221FD198),
                onAccent = Color(0xFF041A12),
                success = Color(0xFF34D399),
                warning = Color(0xFFFBBF24),
                error = Color(0xFFFB7185),
                link = Color(0xFF38BDF8),
                codeForeground = Color(0xFF6EE7B7),
                diffAddedBg = Color(0x2034D399),
                diffRemovedBg = Color(0x20FB7185),
                promptSurface = Color(0xFF13261E),
            )
        StudioThemePalette.CARBON_EMBER ->
            AntigravityColors(
                isDark = true,
                canvas = Color(0xFF0D0B0A),
                sidebar = Color(0xFF13100E),
                sidebarElevated = Color(0xFF221C19),
                card = Color(0xFF191513),
                secondary = Color(0xFF2B2420),
                border = Color(0xFF3A302B),
                foreground = Color(0xFFF5F1ED),
                secondaryForeground = Color(0xFFB8ABA2),
                mutedForeground = Color(0xFF91837A),
                placeholder = Color(0xFF6D6058),
                accent = Color(0xFFEE8249),
                accentMuted = Color(0x24EE8249),
                onAccent = Color(0xFF1D0E04),
                success = Color(0xFF34D399),
                warning = Color(0xFFFBBF24),
                error = Color(0xFFFB7185),
                link = Color(0xFFFBBF24),
                codeForeground = Color(0xFFFDBA74),
                diffAddedBg = Color(0x2034D399),
                diffRemovedBg = Color(0x20FB7185),
                promptSurface = Color(0xFF281D17),
            )
        StudioThemePalette.COBALT_SLATE ->
            AntigravityColors(
                isDark = true,
                canvas = Color(0xFF090C12),
                sidebar = Color(0xFF0F141F),
                sidebarElevated = Color(0xFF1C2436),
                card = Color(0xFF151C2B),
                secondary = Color(0xFF232D42),
                border = Color(0xFF2A3650),
                foreground = Color(0xFFF2F6FC),
                secondaryForeground = Color(0xFFA3B1CE),
                mutedForeground = Color(0xFF808FB0),
                placeholder = Color(0xFF5D6C8A),
                accent = Color(0xFF60A5FA),
                accentMuted = Color(0x2460A5FA),
                onAccent = Color(0xFF071426),
                success = Color(0xFF34D399),
                warning = Color(0xFFFBBF24),
                error = Color(0xFFF87171),
                link = Color(0xFF38BDF8),
                codeForeground = Color(0xFF93C5FD),
                diffAddedBg = Color(0x2034D399),
                diffRemovedBg = Color(0x20F87171),
                promptSurface = Color(0xFF182745),
            )
    }

fun lightTokensFor(palette: StudioThemePalette): AntigravityColors =
    when (palette) {
        StudioThemePalette.GRAPHITE_IRIS ->
            AntigravityColors(
                isDark = false,
                canvas = Color(0xFFF6F7FB),
                sidebar = Color(0xFFECEEF6),
                sidebarElevated = Color(0xFFE4E7F2),
                card = Color(0xFFFFFFFF),
                secondary = Color(0xFFDCE0EE),
                border = Color(0xFFD2D7E8),
                foreground = Color(0xFF111827),
                secondaryForeground = Color(0xFF4B5563),
                mutedForeground = Color(0xFF64748B),
                placeholder = Color(0xFF94A3B8),
                accent = Color(0xFF4F46E5),
                accentMuted = Color(0x164F46E5),
                onAccent = Color(0xFFFFFFFF),
                success = Color(0xFF047857),
                warning = Color(0xFFB45309),
                error = Color(0xFFDC2626),
                link = Color(0xFF0F766E),
                codeForeground = Color(0xFF3730A3),
                diffAddedBg = Color(0x1A047857),
                diffRemovedBg = Color(0x1ADC2626),
                promptSurface = Color(0xFFE8EAFA),
            )
        StudioThemePalette.AURORA_JADE ->
            AntigravityColors(
                isDark = false,
                canvas = Color(0xFFF4F7F5),
                sidebar = Color(0xFFE8EFEA),
                sidebarElevated = Color(0xFFDFEAE3),
                card = Color(0xFFFFFFFF),
                secondary = Color(0xFFD5E2DA),
                border = Color(0xFFC8D8CE),
                foreground = Color(0xFF0F1714),
                secondaryForeground = Color(0xFF465850),
                mutedForeground = Color(0xFF5F746A),
                placeholder = Color(0xFF8CA197),
                accent = Color(0xFF047857),
                accentMuted = Color(0x16047857),
                onAccent = Color(0xFFFFFFFF),
                success = Color(0xFF047857),
                warning = Color(0xFFB45309),
                error = Color(0xFFDC2626),
                link = Color(0xFF0369A1),
                codeForeground = Color(0xFF065F46),
                diffAddedBg = Color(0x1A047857),
                diffRemovedBg = Color(0x1ADC2626),
                promptSurface = Color(0xFFE2F4EC),
            )
        StudioThemePalette.CARBON_EMBER ->
            AntigravityColors(
                isDark = false,
                canvas = Color(0xFFFAF7F5),
                sidebar = Color(0xFFF1EBE7),
                sidebarElevated = Color(0xFFE9E1DC),
                card = Color(0xFFFFFFFF),
                secondary = Color(0xFFE0D5CE),
                border = Color(0xFFD6C9C0),
                foreground = Color(0xFF1C1410),
                secondaryForeground = Color(0xFF5C4D45),
                mutedForeground = Color(0xFF76655C),
                placeholder = Color(0xFF9E8E85),
                accent = Color(0xFFC2410C),
                accentMuted = Color(0x16C2410C),
                onAccent = Color(0xFFFFFFFF),
                success = Color(0xFF047857),
                warning = Color(0xFFB45309),
                error = Color(0xFFDC2626),
                link = Color(0xFFB45309),
                codeForeground = Color(0xFF9A3412),
                diffAddedBg = Color(0x1A047857),
                diffRemovedBg = Color(0x1ADC2626),
                promptSurface = Color(0xFFFCECE4),
            )
        StudioThemePalette.COBALT_SLATE ->
            AntigravityColors(
                isDark = false,
                canvas = Color(0xFFF4F6FB),
                sidebar = Color(0xFFEBF0F7),
                sidebarElevated = Color(0xFFE3E9F3),
                card = Color(0xFFFFFFFF),
                secondary = Color(0xFFDCE4F0),
                border = Color(0xFFD3DCEB),
                foreground = Color(0xFF0F172A),
                secondaryForeground = Color(0xFF475569),
                mutedForeground = Color(0xFF64748B),
                placeholder = Color(0xFF94A3B8),
                accent = Color(0xFF2563EB),
                accentMuted = Color(0x182563EB),
                onAccent = Color(0xFFFFFFFF),
                success = Color(0xFF059669),
                warning = Color(0xFFD97706),
                error = Color(0xFFDC2626),
                link = Color(0xFF0369A1),
                codeForeground = Color(0xFF1E40AF),
                diffAddedBg = Color(0x1A059669),
                diffRemovedBg = Color(0x1ADC2626),
                promptSurface = Color(0xFFE6EEFF),
            )
    }

val LocalAntigravityColors = staticCompositionLocalOf { AntigravityDarkColors }

@OptIn(ExperimentalTextApi::class)
val PlusJakartaFontFamily =
    FontFamily(
        Font(
            resId = R.font.plus_jakarta_sans_regular,
            weight = FontWeight.Normal,
            variationSettings = FontVariation.Settings(FontVariation.weight(400)),
        ),
        Font(
            resId = R.font.plus_jakarta_sans_regular,
            weight = FontWeight.Medium,
            variationSettings = FontVariation.Settings(FontVariation.weight(500)),
        ),
        Font(
            resId = R.font.plus_jakarta_sans_regular,
            weight = FontWeight.SemiBold,
            variationSettings = FontVariation.Settings(FontVariation.weight(600)),
        ),
        Font(
            resId = R.font.plus_jakarta_sans_regular,
            weight = FontWeight.Bold,
            variationSettings = FontVariation.Settings(FontVariation.weight(700)),
        ),
    )

@OptIn(ExperimentalTextApi::class)
val JetBrainsMonoFontFamily =
    FontFamily(
        Font(
            resId = R.font.jetbrains_mono_regular,
            weight = FontWeight.Normal,
            variationSettings = FontVariation.Settings(FontVariation.weight(400)),
        ),
        Font(
            resId = R.font.jetbrains_mono_regular,
            weight = FontWeight.Medium,
            variationSettings = FontVariation.Settings(FontVariation.weight(500)),
        ),
        Font(
            resId = R.font.jetbrains_mono_regular,
            weight = FontWeight.Bold,
            variationSettings = FontVariation.Settings(FontVariation.weight(700)),
        ),
    )

private val AntigravityTypography =
    Typography(
        headlineSmall =
            TextStyle(
                fontFamily = PlusJakartaFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                lineHeight = 26.sp,
                letterSpacing = (-0.4).sp,
            ),
        titleMedium =
            TextStyle(
                fontFamily = PlusJakartaFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 15.sp,
                lineHeight = 20.sp,
                letterSpacing = (-0.2).sp,
            ),
        titleSmall =
            TextStyle(
                fontFamily = PlusJakartaFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = 13.5.sp,
                lineHeight = 18.sp,
                letterSpacing = (-0.1).sp,
            ),
        bodyMedium =
            TextStyle(
                fontFamily = PlusJakartaFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 14.sp,
                lineHeight = 21.sp,
            ),
        bodySmall =
            TextStyle(
                fontFamily = PlusJakartaFontFamily,
                fontWeight = FontWeight.Normal,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            ),
        labelMedium =
            TextStyle(
                fontFamily = PlusJakartaFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 12.sp,
                lineHeight = 16.sp,
            ),
        labelSmall =
            TextStyle(
                fontFamily = JetBrainsMonoFontFamily,
                fontWeight = FontWeight.Medium,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                fontFeatureSettings = "tnum",
            ),
    )

@Composable
fun AntigravityTheme(
    themeMode: StudioThemeMode,
    themePalette: StudioThemePalette = StudioThemePalette.GRAPHITE_IRIS,
    content: @Composable () -> Unit,
) {
    val isDark =
        when (themeMode) {
            StudioThemeMode.DARK -> true
            StudioThemeMode.LIGHT -> false
            StudioThemeMode.SYSTEM -> isSystemInDarkTheme()
        }
    val tokens = if (isDark) darkTokensFor(themePalette) else lightTokensFor(themePalette)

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

@Composable
fun rememberWindowWidthDp(): Dp {
    val density = LocalDensity.current
    val widthPx = LocalWindowInfo.current.containerSize.width
    return with(density) { widthPx.toDp() }
}

@Composable
fun rememberCopyToClipboard(): (String) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        { text: String ->
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            manager?.setPrimaryClip(ClipData.newPlainText("Botix", text))
        }
    }
}
