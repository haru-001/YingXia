package com.ggaag.filmbox.ui

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** 是不是电视/盒子 */
fun isTv(ctx: Context): Boolean =
    (ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
        ctx.packageManager.hasSystemFeature("android.software.leanback") ||
        !ctx.packageManager.hasSystemFeature("android.hardware.touchscreen")

/**
 * 全局点击反馈：按下时轻微高亮；遥控器/键盘把焦点移过来时画一圈橙色描边 + 提亮，
 * 电视上能清楚看到当前选中的是哪一个。触屏点击不会触发焦点，所以手机上不受影响。
 */
object FocusIndication : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode = FocusNode(interactionSource)
    override fun equals(other: Any?) = other === this
    override fun hashCode() = 7
}

private class FocusNode(private val src: InteractionSource) : Modifier.Node(), DrawModifierNode {
    private var focused = false
    private var pressed = false
    override fun onAttach() {
        coroutineScope.launch {
            var f = 0; var p = 0
            src.interactions.collect { i ->
                when (i) {
                    is FocusInteraction.Focus -> f++
                    is FocusInteraction.Unfocus -> f = (f - 1).coerceAtLeast(0)
                    is PressInteraction.Press -> p++
                    is PressInteraction.Release, is PressInteraction.Cancel -> p = (p - 1).coerceAtLeast(0)
                }
                val nf = f > 0; val np = p > 0
                if (nf != focused || np != pressed) { focused = nf; pressed = np; invalidateDraw() }
            }
        }
    }
    override fun ContentDrawScope.draw() {
        drawContent()
        if (pressed) drawRect(Color.White.copy(alpha = 0.12f))
        if (focused) {
            val r = CornerRadius(10.dp.toPx())
            drawRoundRect(Color.White.copy(alpha = 0.14f), cornerRadius = r)
            val w = 2.5.dp.toPx()
            drawRoundRect(C.Accent, topLeft = androidx.compose.ui.geometry.Offset(w / 2, w / 2),
                size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w), cornerRadius = r, style = Stroke(w))
        }
    }
}

/** 当前是否使用电视大屏界面（设置里可强制手机/电视） */
val LocalIsTv = androidx.compose.runtime.staticCompositionLocalOf { false }

fun useTvUi(ctx: Context): Boolean = when (com.ggaag.filmbox.data.Store.uiMode) { 1 -> false; 2 -> true; else -> isTv(ctx) }
