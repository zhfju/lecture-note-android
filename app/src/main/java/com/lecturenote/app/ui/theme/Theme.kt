package com.lecturenote.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object Palette {
    val Background = Color(0xFF0B0B0F)
    val DrawerSurface = Color(0xFF121218)
    val SurfaceElevated = Color(0xFF181822)
    val Accent = Color(0xFF8B5CF6)
    val RecordDot = Color(0xFFEF4444)
    val TextPrimary = Color(0xFFECECF2)
    val TextTranslation = Color(0xFFB6B4C8)
    val TextMuted = Color(0xFF70707E)
    val TextInterim = Color(0xFF8D8D9E)
    val Hairline = Color(0x18FFFFFF)
    val Handle = Color(0x3DFFFFFF)
    val RevisedHighlight = Color(0x288B5CF6)
    val PlayingHighlight = Color(0x1E8B5CF6)
}

private val DarkScheme = darkColorScheme(
    primary = Palette.Accent,
    onPrimary = Color.White,
    background = Palette.Background,
    onBackground = Palette.TextPrimary,
    surface = Palette.DrawerSurface,
    onSurface = Palette.TextPrimary,
    surfaceVariant = Palette.SurfaceElevated,
    onSurfaceVariant = Palette.TextMuted,
    outline = Palette.Hairline
)

private val AppTypography = Typography(
    titleLarge = TextStyle(
        fontSize = 22.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.2.sp,
        color = Palette.TextPrimary
    ),
    titleMedium = TextStyle(
        fontSize = 18.sp,
        fontWeight = FontWeight.Medium,
        color = Palette.TextPrimary
    ),
    bodyLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.Normal,
        color = Palette.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontSize = 18.sp,
        lineHeight = 29.sp,
        fontWeight = FontWeight.Normal,
        color = Palette.TextTranslation
    ),
    bodySmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = Palette.TextMuted
    )
)

@Composable
fun LectureNoteTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        typography = AppTypography,
        content = content
    )
}
