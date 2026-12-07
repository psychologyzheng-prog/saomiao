package com.officescan.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val PrimaryBlue = Color(0xFF165DFF)
val PrimaryBlueDark = Color(0xFF0E42D2)
val SurfaceBg = Color(0xFFF5F7FA)
val CardWhite = Color(0xFFFFFFFF)
val TextPrimary = Color(0xFF1D2129)
val TextSecondary = Color(0xFF4E5969)
val DividerLight = Color(0xFFE5E6EB)
val DangerRed = Color(0xFFF53F3F)

private val LightColors = lightColorScheme(
    primary = PrimaryBlue,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE8F3FF),
    onPrimaryContainer = PrimaryBlueDark,
    secondary = Color(0xFF3491FA),
    onSecondary = Color.White,
    background = SurfaceBg,
    onBackground = TextPrimary,
    surface = CardWhite,
    onSurface = TextPrimary,
    surfaceVariant = Color(0xFFF2F3F5),
    onSurfaceVariant = TextSecondary,
    outline = DividerLight,
    error = DangerRed,
    onError = Color.White
)

@Composable
fun OfficeScannerTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LightColors,
        content = content
    )
}
