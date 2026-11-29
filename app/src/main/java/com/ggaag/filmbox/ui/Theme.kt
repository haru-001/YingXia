package com.ggaag.filmbox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

object C {
    val Bg = Color(0xFF0B0C10)
    val Surface = Color(0xFF15171D)
    val Card = Color(0xFF1D2028)
    val CardHi = Color(0xFF272B35)
    val Accent = Color(0xFFFF6A1F)
    val Accent2 = Color(0xFFFF2E63)
    val Gold = Color(0xFFFFC36B)
    val Text = Color(0xFFF2F3F5)
    val Sub = Color(0xFF9AA0AC)
    val Dim = Color(0xFF5F6571)
    val Green = Color(0xFF2BD47D)
    val AccentBrush = Brush.horizontalGradient(listOf(Accent, Accent2))
}

private val scheme = darkColorScheme(
    primary = C.Accent, onPrimary = Color.White, secondary = C.Accent2, background = C.Bg, onBackground = C.Text,
    surface = C.Surface, onSurface = C.Text, surfaceVariant = C.Card, onSurfaceVariant = C.Sub, outline = C.CardHi,
    surfaceContainer = C.Surface, surfaceContainerHigh = C.Card, surfaceContainerHighest = C.CardHi, surfaceContainerLow = C.Surface,
    error = Color(0xFFFF5370),
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FilmTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme) {
        // 遥控器焦点：自定义高亮 + Material 组件（IconButton/Button 等）的波纹焦点态调亮
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.foundation.LocalIndication provides FocusIndication,
            androidx.compose.material3.LocalRippleConfiguration provides androidx.compose.material3.RippleConfiguration(
                color = C.Accent, rippleAlpha = androidx.compose.material.ripple.RippleAlpha(0.25f, 0.45f, 0.15f, 0.25f)),
        ) {
            Box(Modifier.fillMaxSize().background(C.Bg)) { content() }
        }
    }
}
