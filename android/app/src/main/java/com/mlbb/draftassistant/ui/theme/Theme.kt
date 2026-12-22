package com.mlbb.draftassistant.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDeep = Color(0xFF0B1120)
val BgCard = Color(0xFF131C31)
val BgCardAlt = Color(0xFF1A2540)
val BorderSlate = Color(0xFF283552)
val AccentBlue = Color(0xFF38BDF8)
val AccentGold = Color(0xFFFBBF24)
val AccentRed = Color(0xFFF87171)
val AccentGreen = Color(0xFF4ADE80)
val AccentPurple = Color(0xFFA78BFA)
val TextPrimary = Color(0xFFF1F5F9)
val TextMuted = Color(0xFF94A3B8)

private val DarkScheme = darkColorScheme(
    primary = AccentBlue,
    onPrimary = Color(0xFF062033),
    secondary = AccentGold,
    onSecondary = Color(0xFF2D1F00),
    tertiary = AccentPurple,
    background = BgDeep,
    onBackground = TextPrimary,
    surface = BgCard,
    onSurface = TextPrimary,
    surfaceVariant = BgCardAlt,
    onSurfaceVariant = TextMuted,
    outline = BorderSlate,
    error = AccentRed,
)

fun roleColor(primaryRole: String?): Color = when (primaryRole?.lowercase()) {
    "tank" -> AccentBlue
    "fighter" -> Color(0xFFFB923C)
    "assassin" -> AccentRed
    "mage" -> AccentPurple
    "marksman" -> AccentGold
    "support" -> AccentGreen
    else -> AccentBlue
}

@Composable
fun MlbbDraftTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content,
    )
}
