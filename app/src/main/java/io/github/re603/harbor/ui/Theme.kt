package io.github.re603.harbor.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.sp

@Immutable
data class HarborColors(
    val background: Color,
    val surface: Color,
    val surface2: Color,
    val border: Color,
    val text: Color,
    val text2: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val success: Color,
    val error: Color,
    val amber: Color,
    val dark: Boolean,
)

private val Light = HarborColors(
    background = Color(0xFFF3F5F9), surface = Color(0xFFFFFFFF), surface2 = Color(0xFFEAEFF6),
    border = Color(0xFFE1E7EF), text = Color(0xFF0F1B2D), text2 = Color(0xFF5A6B80),
    accent = Color(0xFF1A6DFF), onAccent = Color(0xFFFFFFFF), accentSoft = Color(0xFFE6EFFF),
    success = Color(0xFF12A150), error = Color(0xFFD92D20), amber = Color(0xFFFFC44D), dark = false,
)

private val Dark = HarborColors(
    background = Color(0xFF0B1320), surface = Color(0xFF131D2E), surface2 = Color(0xFF1B2942),
    border = Color(0xFF22314A), text = Color(0xFFE8EEF7), text2 = Color(0xFF93A3B8),
    accent = Color(0xFF5B9BFF), onAccent = Color(0xFF06122A), accentSoft = Color(0xFF17294C),
    success = Color(0xFF3DD68C), error = Color(0xFFFF6B5E), amber = Color(0xFFFFC44D), dark = true,
)

val LocalColors = staticCompositionLocalOf { Light }

/** Shorthand for the current palette. */
val colors: HarborColors
    @Composable get() = LocalColors.current

object Type {
    val title = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.SemiBold, lineHeight = 28.sp)
    val heading = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold, lineHeight = 32.sp)
    val cardTitle = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, lineHeight = 22.sp)
    val body = TextStyle(fontSize = 14.sp, lineHeight = 20.sp)
    val bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp)
    /** For centred paragraphs: lines of similar length, no lonely last word. */
    val centered = bodyLarge.copy(lineBreak = LineBreak.Heading, textAlign = TextAlign.Center)
    val secondary = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    val label = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.6.sp, lineHeight = 16.sp)
    val button = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
fun HarborTheme(content: @Composable () -> Unit) {
    val c = if (isSystemInDarkTheme()) Dark else Light
    val scheme = if (c.dark) {
        darkColorScheme(
            primary = c.accent, onPrimary = c.onAccent, background = c.background, onBackground = c.text,
            surface = c.surface, onSurface = c.text, surfaceVariant = c.surface2, onSurfaceVariant = c.text2,
            outline = c.border, error = c.error,
        )
    } else {
        lightColorScheme(
            primary = c.accent, onPrimary = c.onAccent, background = c.background, onBackground = c.text,
            surface = c.surface, onSurface = c.text, surfaceVariant = c.surface2, onSurfaceVariant = c.text2,
            outline = c.border, error = c.error,
        )
    }
    MaterialTheme(colorScheme = scheme) {
        CompositionLocalProvider(LocalColors provides c, LocalContentColor provides c.text, content = content)
    }
}
