package com.tangxy.agenthub.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Semantic color tokens mirrored from design/tokens.json (AgentHub Tech). */
@Immutable
data class AhColors(
    val bg: Color,
    val paper: Color,
    val soft: Color,
    val line: Color,
    val control: Color,
    val ink: Color,
    val muted: Color,
    val primary: Color,
    val onPrimary: Color,
    val on: Color,
    val signal: Color,
    val tint: Color,
    val signalSoft: Color,
    val warn: Color,
    val warm: Color,
    val danger: Color,
    val cut: Color,
    val scrim: Color,
    val shadow: Color,
    val isDark: Boolean,
)

val LightAhColors: AhColors = AhColors(
    bg = Color(0xFFF2F6FA),
    paper = Color(0xFFFFFFFF),
    soft = Color(0xFFE7EEF5),
    line = Color(0xFFD0DCE7),
    control = Color(0xFF60798B),
    ink = Color(0xFF0B1520),
    muted = Color(0xFF4A5F70),
    primary = Color(0xFF0B1520),
    onPrimary = Color(0xFFFFFFFF),
    on = Color(0xFFFFFFFF),
    signal = Color(0xFF00647D),
    tint = Color(0xFFD6EEF7),
    signalSoft = Color(0x2900647DL),
    warn = Color(0xFF854507),
    warm = Color(0xFFFFF1D9),
    danger = Color(0xFFAE3035),
    cut = Color(0xFFFFEBE9),
    scrim = Color(0x61071A2A),
    shadow = Color(0x14071A2A),
    isDark = false,
)

val DarkAhColors: AhColors = AhColors(
    bg = Color(0xFF070C11),
    paper = Color(0xFF0E151D),
    soft = Color(0xFF16212B),
    line = Color(0xFF263645),
    control = Color(0xFF7E98AB),
    ink = Color(0xFFEDF4FA),
    muted = Color(0xFFA7B8C6),
    primary = Color(0xFFEDF4FA),
    onPrimary = Color(0xFF04161C),
    on = Color(0xFF04161C),
    signal = Color(0xFF5CD8F2),
    tint = Color(0xFF0C3440),
    signalSoft = Color(0x295CD8F2L),
    warn = Color(0xFFFFC477),
    warm = Color(0xFF3D2C17),
    danger = Color(0xFFFFAAA4),
    cut = Color(0xFF472325),
    scrim = Color(0x99000000L),
    shadow = Color(0x66000000L),
    isDark = true,
)

/** Radius tokens (dp). */
object AhRadius {
    val xs = 7.dp
    val control = 14.dp
    val card = 20.dp
    val sheet = 26.dp
    val pill = 999.dp
}

/** Spacing tokens (dp). */
object AhSpace {
    val s1 = 4.dp
    val s2 = 8.dp
    val s3 = 12.dp
    val s4 = 16.dp
    val s5 = 20.dp
    val s6 = 24.dp
    val s8 = 32.dp
}

/** Size tokens (dp). */
object AhSize {
    val rowList = 76.dp
    val rowSetting = 62.dp
    val topbar = 56.dp
    val tabbar = 68.dp
    val touch = 44.dp
    val border = 1.dp
}

val AhFontSans: FontFamily = FontFamily.SansSerif
val AhFontMono: FontFamily = FontFamily.Monospace

/** Typography tokens from design/tokens.json. */
object AhType {
    val page = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 34.sp)
    val section = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 26.sp)
    val row = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 24.sp)
    val body = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.Normal, fontSize = 16.sp, lineHeight = 26.sp)
    val ui = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 22.sp)
    val caption = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.Medium, fontSize = 13.sp, lineHeight = 20.sp)
    val time = TextStyle(fontFamily = AhFontSans, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 18.sp)
    val code = TextStyle(fontFamily = AhFontMono, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 21.sp)
}

private val AhTypography = Typography(
    headlineMedium = AhType.page,
    headlineSmall = AhType.section,
    titleMedium = AhType.row,
    titleSmall = AhType.ui,
    bodyLarge = AhType.body,
    bodyMedium = AhType.body,
    bodySmall = AhType.caption,
    labelLarge = AhType.ui,
    labelMedium = AhType.caption,
    labelSmall = AhType.time,
)

private val AhShapes = Shapes(
    extraSmall = RoundedCornerShape(AhRadius.xs),
    small = RoundedCornerShape(AhRadius.control),
    medium = RoundedCornerShape(AhRadius.card),
    large = RoundedCornerShape(AhRadius.sheet),
    extraLarge = RoundedCornerShape(AhRadius.sheet),
)

private val LightScheme = lightColorScheme(
    primary = LightAhColors.primary,
    onPrimary = LightAhColors.onPrimary,
    primaryContainer = LightAhColors.soft,
    onPrimaryContainer = LightAhColors.ink,
    secondary = LightAhColors.signal,
    onSecondary = LightAhColors.on,
    secondaryContainer = LightAhColors.tint,
    onSecondaryContainer = LightAhColors.signal,
    tertiary = LightAhColors.warn,
    onTertiary = LightAhColors.on,
    tertiaryContainer = LightAhColors.warm,
    onTertiaryContainer = LightAhColors.warn,
    background = LightAhColors.bg,
    onBackground = LightAhColors.ink,
    surface = LightAhColors.paper,
    onSurface = LightAhColors.ink,
    surfaceVariant = LightAhColors.soft,
    onSurfaceVariant = LightAhColors.muted,
    outline = LightAhColors.line,
    outlineVariant = LightAhColors.line,
    error = LightAhColors.danger,
    onError = LightAhColors.on,
    scrim = LightAhColors.scrim,
)

private val DarkScheme = darkColorScheme(
    primary = DarkAhColors.primary,
    onPrimary = DarkAhColors.onPrimary,
    primaryContainer = DarkAhColors.soft,
    onPrimaryContainer = DarkAhColors.ink,
    secondary = DarkAhColors.signal,
    onSecondary = DarkAhColors.on,
    secondaryContainer = DarkAhColors.tint,
    onSecondaryContainer = DarkAhColors.signal,
    tertiary = DarkAhColors.warn,
    onTertiary = DarkAhColors.on,
    tertiaryContainer = DarkAhColors.warm,
    onTertiaryContainer = DarkAhColors.warn,
    background = DarkAhColors.bg,
    onBackground = DarkAhColors.ink,
    surface = DarkAhColors.paper,
    onSurface = DarkAhColors.ink,
    surfaceVariant = DarkAhColors.soft,
    onSurfaceVariant = DarkAhColors.muted,
    outline = DarkAhColors.line,
    outlineVariant = DarkAhColors.line,
    error = DarkAhColors.danger,
    onError = DarkAhColors.on,
    scrim = DarkAhColors.scrim,
)

val LocalAhColors = staticCompositionLocalOf { LightAhColors }

object AhTheme {
    val colors: AhColors
        @Composable
        @ReadOnlyComposable
        get() = LocalAhColors.current
}

@Composable
fun AgentHubTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val ah = if (darkTheme) DarkAhColors else LightAhColors
    val scheme = if (darkTheme) DarkScheme else LightScheme
    CompositionLocalProvider(LocalAhColors provides ah) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AhTypography,
            shapes = AhShapes,
            content = content,
        )
    }
}
