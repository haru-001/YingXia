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
import androidx.compose.ui.graphics.toArgb
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/** 一套配色：底色 4 层 + 主色/辅色（渐变按钮、选中态）+ 文字 3 级 */
data class Palette(
    val id: String, val name: String,
    val bg: Color, val surface: Color, val card: Color, val cardHi: Color,
    val accent: Color, val accent2: Color,
    val text: Color = Color(0xFFF2F3F5), val sub: Color = Color(0xFF9AA0AC), val dim: Color = Color(0xFF5F6571),
)

/** 可选主题。都是深色底：播放页、海报上的白字和遮罩都按深色设计，浅色底会大面积看不清 */
object Themes {
    private val night = listOf(Color(0xFF0B0C10), Color(0xFF15171D), Color(0xFF1D2028), Color(0xFF272B35))
    private fun dark(id: String, name: String, a: Long, a2: Long, base: List<Color> = night) = Palette(id, name, base[0], base[1], base[2], base[3], Color(a), Color(a2))
    val all = listOf(
        dark("ember", "落日橙", 0xFFFF6A1F, 0xFFFF2E63),
        dark("sakura", "樱花粉", 0xFFFF5C8A, 0xFFB15CFF),
        dark("ocean", "深海蓝", 0xFF3D8BFF, 0xFF00C2D1, listOf(Color(0xFF080D16), Color(0xFF101827), Color(0xFF172133), Color(0xFF212D42))),
        dark("mint", "薄荷绿", 0xFF22C58B, 0xFF1BA7D6, listOf(Color(0xFF07110E), Color(0xFF0F1B17), Color(0xFF16241F), Color(0xFF1F302A))),
        dark("violet", "暮光紫", 0xFF8B5CFF, 0xFFE040FB, listOf(Color(0xFF0D0A14), Color(0xFF17121F), Color(0xFF201A2B), Color(0xFF2A2338))),
        dark("gold", "香槟金", 0xFFE8B04A, 0xFFFF7A45, listOf(Color(0xFF0E0C08), Color(0xFF191610), Color(0xFF221E16), Color(0xFF2D281E))),
        // 纯黑：OLED 屏省电，黑得更彻底
        Palette("amoled", "纯黑 OLED", Color.Black, Color(0xFF0A0A0A), Color(0xFF141414), Color(0xFF1F1F1F), Color(0xFFFF6A1F), Color(0xFFFF2E63)),
    )
    fun byId(id: String?) = all.firstOrNull { it.id == id } ?: all[0]
}

/** 全局颜色。字段都是 getter，读的是 [palette] 这个 Compose 状态：切主题时用到 C.xxx 的界面自动重组，不用重启。 */
object C {
    var palette by androidx.compose.runtime.mutableStateOf(Themes.byId(runCatching { com.ggaag.filmbox.data.Store.prefs().getString("theme", null) }.getOrNull()))
        private set
    fun setTheme(p: Palette) { palette = p; runCatching { com.ggaag.filmbox.data.Store.prefs().edit().putString("theme", p.id).apply() } }

    val Bg get() = palette.bg
    val Surface get() = palette.surface
    val Card get() = palette.card
    val CardHi get() = palette.cardHi
    val Accent get() = palette.accent
    val Accent2 get() = palette.accent2
    val Gold = Color(0xFFFFC36B)
    val Text get() = palette.text
    val Sub get() = palette.sub
    val Dim get() = palette.dim
    val Green = Color(0xFF2BD47D)
    val AccentBrush get() = Brush.horizontalGradient(listOf(Accent, Accent2))
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun FilmTheme(content: @Composable () -> Unit) {
    val p = C.palette
    val scheme = androidx.compose.runtime.remember(p) {
        darkColorScheme(
            primary = p.accent, onPrimary = Color.White, secondary = p.accent2, background = p.bg, onBackground = p.text,
            surface = p.surface, onSurface = p.text, surfaceVariant = p.card, onSurfaceVariant = p.sub, outline = p.cardHi,
            surfaceContainer = p.surface, surfaceContainerHigh = p.card, surfaceContainerHighest = p.cardHi, surfaceContainerLow = p.surface,
            error = Color(0xFFFF5370),
        )
    }
    // 系统导航栏、窗口底色跟着主题走（切换时不闪）
    val view = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.SideEffect {
        (view.context as? android.app.Activity)?.window?.let { w ->
            w.decorView.setBackgroundColor(p.bg.toArgb())
            w.navigationBarColor = p.surface.toArgb()
        }
    }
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
