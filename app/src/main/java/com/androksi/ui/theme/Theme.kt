package com.androksi.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF1264CC), onPrimary = Color.White,
    primaryContainer = Color(0xFFE0EEFF), onPrimaryContainer = Color(0xFF073168),
    secondary = Color(0xFF485F79), secondaryContainer = Color(0xFFE9EFF7),
    tertiary = Color(0xFF00755A), tertiaryContainer = Color(0xFFD8F6EB),
    surface = Color.White, surfaceContainer = Color.White, surfaceContainerHighest = Color.White,
    surfaceVariant = Color(0xFFE8EFF7), onSurfaceVariant = Color(0xFF57697F),
    onSurface = Color(0xFF142842), outline = Color(0xFF75879E), outlineVariant = Color(0xFFDCE5F0),
    background = Color(0xFFF1F5FB), onBackground = Color(0xFF142842),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FBEFF), onPrimary = Color(0xFF002C5B),
    primaryContainer = Color(0xFF16385E), onPrimaryContainer = Color(0xFFCBE3FF),
    secondary = Color(0xFFB2C7E0), secondaryContainer = Color(0xFF233850),
    tertiary = Color(0xFF67E1BD), tertiaryContainer = Color(0xFF123F38),
    surface = Color(0xFF141F30), surfaceContainer = Color(0xFF141F30),
    surfaceContainerHighest = Color(0xFF141F30), surfaceVariant = Color(0xFF202F43),
    onSurfaceVariant = Color(0xFFA8B9CF), onSurface = Color(0xFFF2F7FF),
    outline = Color(0xFF8B9DB2), outlineVariant = Color(0xFF29394F),
    background = Color(0xFF0A1220), onBackground = Color(0xFFE8F1FF),
)

@Composable
fun AndroksiTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
}
