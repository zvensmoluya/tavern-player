package io.github.zvensmoluya.tavernplayer.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb

private val LightColors = lightColorScheme(
    primary = Color(0xFF803F50),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF3DCE0), onPrimaryContainer = Color(0xFF502433),
    secondary = Color(0xFF705B57), secondaryContainer = Color(0xFFF0E2DA), onSecondaryContainer = Color(0xFF473531),
    tertiary = Color(0xFF805922), tertiaryContainer = Color(0xFFF4E6CC), onTertiaryContainer = Color(0xFF48300F),
    background = Color(0xFFFAF6EF), onBackground = Color(0xFF302A29),
    surface = Color(0xFFFCF8F2), onSurface = Color(0xFF302A29),
    surfaceVariant = Color(0xFFF0E7DF), onSurfaceVariant = Color(0xFF685B58),
    surfaceContainerLowest = Color(0xFFFFFCF8), surfaceContainerLow = Color(0xFFF7F1EA),
    surfaceContainer = Color(0xFFF2EBE4), surfaceContainerHigh = Color(0xFFEDE3DB),
    surfaceContainerHighest = Color(0xFFE7DCD4),
    outline = Color(0xFF8A7975), outlineVariant = Color(0xFFDDD0C6),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFD8ADAC), onPrimary = Color(0xFF492D30),
    primaryContainer = Color(0xFF634346), onPrimaryContainer = Color(0xFFEAD2CD),
    secondary = Color(0xFFCDB9AB), secondaryContainer = Color(0xFF54463E), onSecondaryContainer = Color(0xFFE2D2C2),
    tertiary = Color(0xFFD7B88C), tertiaryContainer = Color(0xFF564532), onTertiaryContainer = Color(0xFFEAD8B9),
    error = Color(0xFFE5ADA3),
    background = Color(0xFF403A37), onBackground = Color(0xFFDDD2C4),
    surface = Color(0xFF3C3633), onSurface = Color(0xFFDDD2C4),
    surfaceVariant = Color(0xFF4F4743), onSurfaceVariant = Color(0xFFC6B9AD),
    surfaceContainerLowest = Color(0xFF35302D), surfaceContainerLow = Color(0xFF443D39),
    surfaceContainer = Color(0xFF47403C), surfaceContainerHigh = Color(0xFF4B433F),
    surfaceContainerHighest = Color(0xFF504742),
    outline = Color(0xFFAA998C), outlineVariant = Color(0xFF62564F),
)

enum class ReadingTheme(val title: String) {
    SYSTEM("跟随系统"), LIGHT("浅色"), SEPIA("纸色"), NIGHT("暖灰夜读"), CUSTOM("自定义")
}

data class ReadingColors(val paper: Color, val ink: Color, val accent: Color) {
    internal fun scheme(): ColorScheme {
        val base = if (paper.isDarkSurface) DarkColors else LightColors
        fun tint(color: Color, amount: Float) = color.copy(alpha = amount).compositeOver(paper)
        val surface = tint(ink, .025f)
        val bubble = tint(ink, .065f)
        val container = tint(accent, .17f)
        val secondary = readableOn(paper, tint(ink, .82f))
        return base.copy(
            background = paper, onBackground = ink, surface = surface, onSurface = readableOn(surface, ink),
            primary = accent, onPrimary = readableOn(accent, paper), surfaceTint = accent,
            primaryContainer = container, onPrimaryContainer = readableOn(container, ink),
            secondary = secondary, onSecondary = readableOn(secondary, paper),
            secondaryContainer = bubble, onSecondaryContainer = readableOn(bubble, ink),
            surfaceVariant = bubble, onSurfaceVariant = readableOn(bubble, tint(ink, .82f)),
            surfaceContainerLowest = paper, surfaceContainerLow = surface,
            surfaceContainer = tint(ink, .045f), surfaceContainerHigh = bubble, surfaceContainerHighest = tint(ink, .085f),
            outline = tint(ink, .60f), outlineVariant = tint(ink, .24f),
        )
    }
}

private val SepiaColors = ReadingColors(Color(0xFFF4ECD8), Color(0xFF5B4636), Color(0xFF844D38)).scheme()

data class ReadingAppearance(val theme: ReadingTheme = ReadingTheme.SYSTEM, val custom: ReadingColors? = null) {
    internal fun scheme(systemDark: Boolean): ColorScheme = when (theme) {
        ReadingTheme.SYSTEM -> if (systemDark) DarkColors else LightColors
        ReadingTheme.LIGHT -> LightColors
        ReadingTheme.SEPIA -> SepiaColors
        ReadingTheme.NIGHT -> DarkColors
        ReadingTheme.CUSTOM -> custom?.scheme() ?: if (systemDark) DarkColors else LightColors
    }
}

internal fun contrastRatio(a: Color, b: Color): Float {
    val x = a.luminance()
    val y = b.luminance()
    return (maxOf(x, y) + .05f) / (minOf(x, y) + .05f)
}

private fun readableOn(surface: Color, preferred: Color): Color = when {
    contrastRatio(surface, preferred) >= 4.5f -> preferred
    contrastRatio(surface, Color.Black) >= contrastRatio(surface, Color.White) -> Color.Black
    else -> Color.White
}

private val Color.isDarkSurface: Boolean get() = contrastRatio(this, Color.White) > contrastRatio(this, Color.Black)
internal val ColorScheme.darkReadingSurface: Boolean get() = background.isDarkSurface

internal fun Color.hexRgb() = "#" + (toArgb() and 0xffffff).toString(16).padStart(6, '0').uppercase()

internal fun ColorScheme.readingCss(): String {
    val mode = if (darkReadingSurface) "dark" else "light"
    return """html{color-scheme:$mode}
        :root[data-player-reading]{--paper:${background.hexRgb()};--ink:${onBackground.hexRgb()};
        --accent:${primary.hexRgb()};--muted:${onSurfaceVariant.hexRgb()};--line:${outlineVariant.hexRgb()};
        --panel:${surface.hexRgb()};--player-bubble:${surfaceContainerHigh.hexRgb()};--error:${error.hexRgb()}}"""
}

@Composable
fun TavernPlayerTheme(appearance: ReadingAppearance = ReadingAppearance(), content: @Composable () -> Unit) {
    val systemDark = isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = remember(appearance, systemDark) { appearance.scheme(systemDark) },
        content = content,
    )
}
