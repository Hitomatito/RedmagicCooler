package com.hitomatito.redmagicooler.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Paleta fija de alto contraste, independiente del fondo de pantalla del teléfono. */
private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFFFF4058),
    onPrimary = Color(0xFF31000A),
    primaryContainer = Color(0xFF55111F),
    onPrimaryContainer = Color(0xFFFFD9DE),
    secondary = Color(0xFF53D9F4),
    onSecondary = Color(0xFF002A32),
    secondaryContainer = Color(0xFF123842),
    onSecondaryContainer = Color(0xFFC4F4FC),
    tertiary = Color(0xFF9FDE72),
    onTertiary = Color(0xFF173800),
    tertiaryContainer = Color(0xFF294D12),
    onTertiaryContainer = Color(0xFFC0F49A),
    background = Color(0xFF090B0E),
    onBackground = Color(0xFFE6E9EF),
    surface = Color(0xFF101318),
    onSurface = Color(0xFFE6E9EF),
    surfaceVariant = Color(0xFF202630),
    onSurfaceVariant = Color(0xFFADB7C5),
    outline = Color(0xFF727E8E),
    outlineVariant = Color(0xFF343C47),
    error = Color(0xFFFF7777),
    onError = Color(0xFF3E0003),
    errorContainer = Color(0xFF4D1118),
    onErrorContainer = Color(0xFFFFDAD8),
    inverseSurface = Color(0xFFE6E9EF),
    inverseOnSurface = Color(0xFF242830),
    inversePrimary = Color(0xFF9C273A),
    surfaceTint = Color(0xFFFF4058),
    surfaceContainerLowest = Color(0xFF0C0F13),
    surfaceContainerLow = Color(0xFF12161C),
    surfaceContainer = Color(0xFF171C23),
    surfaceContainerHigh = Color(0xFF202630),
    surfaceContainerHighest = Color(0xFF29313C)
)

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFFC62842),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFD9DE),
    onPrimaryContainer = Color(0xFF3D0010),
    secondary = Color(0xFF006879),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFB5EBF4),
    onSecondaryContainer = Color(0xFF001F26),
    tertiary = Color(0xFF426D20),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFC0F49A),
    onTertiaryContainer = Color(0xFF102900),
    background = Color(0xFFF7F8FA),
    onBackground = Color(0xFF171A1F),
    surface = Color(0xFFFCFCFD),
    onSurface = Color(0xFF171A1F),
    surfaceVariant = Color(0xFFE7EAF0),
    onSurfaceVariant = Color(0xFF454D58),
    outline = Color(0xFF747D88),
    outlineVariant = Color(0xFFD0D5DD),
    error = Color(0xFFBA1A1A),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    inverseSurface = Color(0xFF2C3036),
    inverseOnSurface = Color(0xFFF0F1F4),
    inversePrimary = Color(0xFFFFB2BF),
    surfaceTint = Color(0xFFC62842),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF4F5F7),
    surfaceContainer = Color(0xFFEEF0F3),
    surfaceContainerHigh = Color(0xFFE6E9EE),
    surfaceContainerHighest = Color(0xFFDDE1E8)
)

/** Radios más tensos para una interfaz técnica y consistente. */
private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(22.dp)
)

@Composable
fun RedmagiCoolerTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography,
        shapes = AppShapes,
        content = content
    )
}
