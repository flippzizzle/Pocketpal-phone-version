package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val PocketPalDarkColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = OnElectricCyan,
    primaryContainer = ElectricCyanContainer,
    onPrimaryContainer = OnElectricCyanContainer,
    secondary = MintSignal,
    onSecondary = OnMintSignal,
    secondaryContainer = MintSignalContainer,
    onSecondaryContainer = OnMintSignalContainer,
    tertiary = AmberSpark,
    onTertiary = InkDark,
    tertiaryContainer = AmberSparkContainer,
    onTertiaryContainer = OnAmberSparkContainer,
    error = CoralAlert,
    onError = InkDark,
    errorContainer = CoralAlertContainer,
    onErrorContainer = OnCoralAlertContainer,
    background = MidnightBg,
    onBackground = InkLight,
    surface = MidnightSurface,
    onSurface = InkLight,
    surfaceVariant = MidnightSurfaceVariant,
    onSurfaceVariant = InkMuted,
    outline = MidnightOutline
)

private val PocketPalLightColorScheme = lightColorScheme(
    primary = CobaltPrimary,
    onPrimary = OnCobaltPrimary,
    primaryContainer = CobaltContainer,
    onPrimaryContainer = OnCobaltContainer,
    secondary = EmeraldSecondary,
    onSecondary = OnEmeraldSecondary,
    secondaryContainer = EmeraldContainer,
    onSecondaryContainer = OnEmeraldContainer,
    tertiary = AmberSpark,
    onTertiary = InkDark,
    tertiaryContainer = AmberSparkContainer,
    onTertiaryContainer = OnAmberSparkContainer,
    error = CoralAlert,
    onError = OnCobaltPrimary,
    errorContainer = CoralAlertContainer,
    onErrorContainer = OnCoralAlertContainer,
    background = DaylightBg,
    onBackground = InkDark,
    surface = DaylightSurface,
    onSurface = InkDark,
    surfaceVariant = DaylightSurfaceVariant,
    onSurfaceVariant = InkDarkMuted,
    outline = DaylightOutline
)

val PocketPalShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun PocketPalTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) PocketPalDarkColorScheme else PocketPalLightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        shapes = PocketPalShapes,
        content = content
    )
}
