package com.lsdlite.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Ferry v0.7「青黛森林绿 · Forest Sage Green」主题。
 *
 * Material 3 的 colorScheme 只覆盖一部分语义（primary / surface / error），
 * Wi-Fi 绿、蓝牙蓝、细边框这类扩展色放在 [FerryPalette] 里，
 * 通过 [LocalFerryPalette] 下发，界面里统一用 `Ferry.colors.xxx` 取值，
 * 不再在各处 `if (isSystemInDarkTheme())` —— 那样跟不上 App 内的深浅色切换。
 */
@Immutable
data class FerryPalette(
    val isDark: Boolean,
    val bg: Color,
    val surface: Color,
    val fill: Color,
    val accent: Color,
    val accentPressed: Color,
    val accentSoft: Color,
    val onAccentSoft: Color,
    val text: Color,
    val text2: Color,
    val text3: Color,
    val wifi: Color,
    val wifiSoft: Color,
    val bt: Color,
    val btSoft: Color,
    val danger: Color,
    val dangerSoft: Color,
    val border: Color,
) {
    val onAccent: Color get() = if (isDark) bg else Color.White
}

val FerryLightPalette = FerryPalette(
    isDark = false,
    bg = Color(0xFFF2F5F3),
    surface = Color(0xFFFCFDFC),
    fill = Color(0xFFE8EFEA),
    accent = Color(0xFF1D6A52),
    accentPressed = Color(0xFF165541),
    accentSoft = Color(0xFFE0EFE8),
    onAccentSoft = Color(0xFF155641),
    text = Color(0xFF132820),
    text2 = Color(0xFF4A6359),
    text3 = Color(0xFF546E62),
    wifi = Color(0xFF1FA36E),
    wifiSoft = Color(0xFFDEF4E9),
    bt = Color(0xFF2C6E91),
    btSoft = Color(0xFFE1EFF6),
    danger = Color(0xFFC94A4A),
    dangerSoft = Color(0xFFFBEAEA),
    border = Color(0x14142E24),
)

val FerryDarkPalette = FerryPalette(
    isDark = true,
    bg = Color(0xFF111715),
    surface = Color(0xFF18211E),
    fill = Color(0xFF212D29),
    accent = Color(0xFF38A881),
    accentPressed = Color(0xFF2E8E6C),
    accentSoft = Color(0x2938A881),
    onAccentSoft = Color(0xFF6AD2AD),
    text = Color(0xFFEDF4F0),
    text2 = Color(0xFF9BB1A7),
    text3 = Color(0xFF90A79D),
    wifi = Color(0xFF34D399),
    wifiSoft = Color(0x2634D399),
    bt = Color(0xFF60A5FA),
    btSoft = Color(0x2660A5FA),
    danger = Color(0xFFF87171),
    dangerSoft = Color(0x26F87171),
    border = Color(0x14E8F5EF),
)

val LocalFerryPalette = staticCompositionLocalOf { FerryLightPalette }

/** `Ferry.colors.accent` 这种写法的入口。 */
object Ferry {
    val colors: FerryPalette
        @Composable get() = LocalFerryPalette.current
}

private fun schemeFor(p: FerryPalette) = if (p.isDark) {
    darkColorScheme(
        primary = p.accent,
        onPrimary = p.onAccent,
        primaryContainer = p.accentSoft,
        onPrimaryContainer = p.onAccentSoft,
        secondary = p.accent,
        background = p.bg,
        onBackground = p.text,
        surface = p.surface,
        onSurface = p.text,
        surfaceVariant = p.fill,
        onSurfaceVariant = p.text2,
        surfaceContainerLowest = p.surface,
        surfaceContainerLow = p.surface,
        surfaceContainer = p.surface,
        surfaceContainerHigh = p.surface,
        surfaceContainerHighest = p.fill,
        outline = p.text3,
        outlineVariant = p.fill,
        error = p.danger,
    )
} else {
    lightColorScheme(
        primary = p.accent,
        onPrimary = p.onAccent,
        primaryContainer = p.accentSoft,
        onPrimaryContainer = p.onAccentSoft,
        secondary = p.accent,
        background = p.bg,
        onBackground = p.text,
        surface = p.surface,
        onSurface = p.text,
        surfaceVariant = p.fill,
        onSurfaceVariant = p.text2,
        // 不设这几个的话 M3 的 AlertDialog / BottomSheet 会回落到默认的薰衣草紫底。
        surfaceContainerLowest = p.surface,
        surfaceContainerLow = p.surface,
        surfaceContainer = p.surface,
        surfaceContainerHigh = p.surface,
        surfaceContainerHighest = p.fill,
        outline = p.text3,
        outlineVariant = p.fill,
        error = p.danger,
    )
}

@Composable
fun FerryTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) FerryDarkPalette else FerryLightPalette
    CompositionLocalProvider(LocalFerryPalette provides palette) {
        MaterialTheme(colorScheme = schemeFor(palette), content = content)
    }
}
