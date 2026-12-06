package com.example.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val CatapultDarkColorScheme = darkColorScheme(
    primary = AmberGold,
    onPrimary = ObsidianBg,
    primaryContainer = AmberContainer,
    onPrimaryContainer = AmberGoldSoft,
    secondary = SkyAccent,
    onSecondary = ObsidianBg,
    tertiary = EmeraldActive,
    background = ObsidianBg,
    onBackground = TextPrimary,
    surface = SlateSurface,
    onSurface = TextPrimary,
    surfaceVariant = SlateSurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = SlateBorder,
    error = CoralInactive,
)

@Composable
fun CatapultAutoBotTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = CatapultDarkColorScheme,
        typography = AppTypography,
        content = content,
    )
}
