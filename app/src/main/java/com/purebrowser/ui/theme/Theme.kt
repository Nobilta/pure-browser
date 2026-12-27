package com.purebrowser.ui.theme

import androidx.compose.foundation.LocalIndication
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.ripple
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purebrowser.data.ThemeMode

// primaryContainer is reserved for persistent selection, never a default card surface.
private val LightColors = lightColorScheme(
    primary = Color(0xFF1F6FEB), onPrimary = Color.White,
    primaryContainer = Color(0xFFD9E5FB), onPrimaryContainer = Color(0xFF1B1F24),
    secondary = Color(0xFF5A6270), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDEDEDE), onSecondaryContainer = Color(0xFF1B1F24),
    tertiary = Color(0xFF5A6270), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFDEDEDE), onTertiaryContainer = Color(0xFF1B1F24),
    error = Color(0xFFB3261E), onError = Color.White,
    errorContainer = Color(0xFFF9DEDC), onErrorContainer = Color(0xFF410E0B),
    background = Color.White, onBackground = Color(0xFF1B1F24),
    surface = Color.White, onSurface = Color(0xFF1B1F24),
    surfaceVariant = Color(0xFFF2F4F7), onSurfaceVariant = Color(0xFF5A6270),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFF2F4F7),
    surfaceContainerHighest = Color(0xFFDEDEDE),
    outline = Color(0xFF767676), outlineVariant = Color(0xFFE4E8EE), scrim = Color.Black.copy(alpha = 0.32f),
    inverseSurface = Color(0xFF282828), inverseOnSurface = Color(0xFFFAFAFA),
    inversePrimary = Color(0xFFE8E8E8),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF1F6FEB), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF2A3F5D), onPrimaryContainer = Color(0xFFECEEF2),
    secondary = Color(0xFFA4ABB5), onSecondary = Color(0xFF1B1F24),
    secondaryContainer = Color(0xFF484848), onSecondaryContainer = Color(0xFFECEEF2),
    tertiary = Color(0xFFA4ABB5), onTertiary = Color(0xFF1B1F24),
    tertiaryContainer = Color(0xFF484848), onTertiaryContainer = Color(0xFFECEEF2),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF121417), onBackground = Color(0xFFECEEF2),
    surface = Color(0xFF121417), onSurface = Color(0xFFECEEF2),
    surfaceVariant = Color(0xFF24282D), onSurfaceVariant = Color(0xFFA4ABB5),
    surfaceTint = Color.Transparent,
    surfaceContainerLowest = Color(0xFF121417), surfaceContainerLow = Color(0xFF1F2227),
    surfaceContainer = Color(0xFF1A1D21), surfaceContainerHigh = Color(0xFF24282D),
    surfaceContainerHighest = Color(0xFF484848),
    outline = Color(0xFFA6A6A6), outlineVariant = Color(0xFF3A3F46), scrim = Color.Black.copy(alpha = 0.48f),
    inverseSurface = Color(0xFFECEEF2), inverseOnSurface = Color(0xFF1B1F24),
    inversePrimary = Color(0xFF252525),
)

/** The only five corner slots the app draws, plus `CircleShape` for capsules. */
val PureBrowserShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/**
 * One type scale, declared once.
 *
 * Sizes and line heights are fixed here so a card cannot invent its own pair; interactive text
 * never drops below 12.sp. Missing roles (display/title/body/label leftovers) keep Material's
 * defaults and are not used by browser-owned surfaces.
 */
val PureBrowserTypography = Typography(
    headlineSmall = TextStyle(fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium),
)

/** Shared light/dark surfaces; private browsing is marked by explicit icons and labels. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PureBrowserTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val colorScheme = if (dark) DarkColors else LightColors
    CompositionLocalProvider(
        LocalExtendedColors provides if (dark) DarkExtendedColors else LightExtendedColors,
        LocalFocusRingColor provides colorScheme.primary,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = PureBrowserShapes,
            typography = PureBrowserTypography,
        ) {
            CompositionLocalProvider(
                LocalContentColor provides MaterialTheme.colorScheme.onSurface,
                LocalIndication provides ripple(),
                LocalRippleConfiguration provides RippleConfiguration(
                    color = MaterialTheme.colorScheme.onSurface,
                ), content = content,
            )
        }
    }
}

/**
 * Status colours that sit outside the Material colour roles.
 *
 * Green/amber carry meaning here, so the brand palette cannot replace them. They are still theme
 * values: tuned for each background and exposed through a CompositionLocal so a contrast test has
 * one source to check. [recessedWell] is the one true inset: darker than a card in both modes.
 */
@Immutable
data class BrowserExtendedColors(
    val secure: Color,
    val warning: Color,
    val recessedWell: Color,
    val cardBorder: Color,
    val linkText: Color,
    val syntax: Color,
    val switchOffTrack: Color,
    val switchOffBorder: Color,
    val switchOffThumb: Color,
)

private val LightExtendedColors = BrowserExtendedColors(
    secure = Color(0xFF146C2E),
    warning = Color(0xFF7A5900),
    recessedWell = Color(0xFFEDF0F4),
    cardBorder = Color(0xFFE4E8EE),
    linkText = Color(0xFF1D5BD6),
    syntax = Color(0xFF1D5BD6),
    switchOffTrack = Color(0xFFE3E5E8),
    switchOffBorder = Color(0xFFD4D7DB),
    switchOffThumb = Color.White,
)
private val DarkExtendedColors = BrowserExtendedColors(
    secure = Color(0xFF7DD88F),
    warning = Color(0xFFF2C94C),
    recessedWell = Color(0xFF151515),
    cardBorder = Color(0xFF3A3F46),
    linkText = Color(0xFF82A9F2),
    syntax = Color(0xFF82A9F2),
    switchOffTrack = Color(0xFF383B3F),
    switchOffBorder = Color.Transparent,
    switchOffThumb = Color(0xFFECEDEF),
)

object BrowserColors {
    /** Code tokens share the accessible blue ramp but are not actionable links. */
    val syntax: Color
        @Composable get() = LocalExtendedColors.current.syntax
    val linkText: Color
        @Composable get() = LocalExtendedColors.current.linkText
    val switchOffTrack: Color
        @Composable get() = LocalExtendedColors.current.switchOffTrack
    val switchOffBorder: Color
        @Composable get() = LocalExtendedColors.current.switchOffBorder
    val switchOffThumb: Color
        @Composable get() = LocalExtendedColors.current.switchOffThumb
    val address: Color
        @Composable get() = MaterialTheme.colorScheme.surfaceContainerHigh

    /** Diagnostics and syntax; never a trust endorsement for a site. */
    val secure: Color
        @Composable get() = LocalExtendedColors.current.secure

    /** Plain HTTP, or a setting that is currently degraded. */
    val warning: Color
        @Composable get() = LocalExtendedColors.current.warning

    /** A genuinely sunken surface: code blocks, diagnostics, inset wells inside a card. */
    val recessedWell: Color
        @Composable get() = LocalExtendedColors.current.recessedWell

    /** Optional structural boundary for previews and floating surfaces. */
    val cardBorder: Color
        @Composable get() = LocalExtendedColors.current.cardBorder
}

private val LocalExtendedColors = staticCompositionLocalOf { LightExtendedColors }
internal val LocalFocusRingColor = staticCompositionLocalOf { LightColors.primary }
