package com.ggaag.filmbox.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import com.ggaag.filmbox.data.Danmaku
import com.ggaag.filmbox.data.Dm

/**
 * 轻量弹幕层：Canvas 绘制，时间轴完全跟随播放器进度（暂停就停、倍速就快、拖进度自动重排）。
 * 滚动弹幕分轨道防重叠，放不下的直接丢弃（密度控制）；顶部/底部弹幕居中停留 4 秒。
 */
class DanmakuView(ctx: Context) : View(ctx) {
    var position: () -> Long = { 0L }
    var playing: () -> Boolean = { false }
    var offsetMs = 0L
    private var data: List<Dm> = emptyList()
    private var cursor = 0
    private var lastT = -1L

    private class Item(val dm: Dm, val start: Long, val width: Float, val track: Int, val dur: Long)
    private val active = ArrayList<Item>()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; style = Paint.Style.STROKE; color = Color.BLACK }

    init { isClickable = false; isFocusable = false; setWillNotDraw(false) }

    fun setData(list: List<Dm>) { data = list; reset() }

    /** 直播弹幕：收到一条就排进队列，下一帧上屏（积压太多时丢掉旧的，免得满屏延迟弹幕） */
    private val liveQ = java.util.concurrent.ConcurrentLinkedQueue<Dm>()
    fun push(d: Dm) { liveQ.add(d); while (liveQ.size > 80) liveQ.poll(); postInvalidateOnAnimation() }
    fun clearLive() { liveQ.clear(); active.clear() }
    fun reset() { active.clear(); cursor = -1; lastT = -1 }

    private fun seekCursor(t: Long) {
        var lo = 0; var hi = data.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (data[m].time < t) lo = m + 1 else hi = m }
        cursor = lo
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val hasLive = liveQ.isNotEmpty() || (data.isEmpty() && active.isNotEmpty())
        if (!Danmaku.enabled || (data.isEmpty() && !hasLive) || width == 0) { if (Danmaku.enabled && data.isNotEmpty()) postInvalidateOnAnimation(); return }
        val t = position() - offsetMs          // offset 为正 = 弹幕延后出现
        // 拖动进度 / 倒退 / 跳得太远：清屏并重新定位
        if (data.isNotEmpty() && (cursor < 0 || t < lastT - 300 || t > lastT + 2500)) { active.clear(); seekCursor(t - 200) }
        if (data.isEmpty() && (t < lastT - 300 || t > lastT + 2500)) active.clear()   // 直播换台 / 重连后时间轴重来
        lastT = t

        val dens = resources.displayMetrics.density
        val textSize = 18f * dens * Danmaku.size
        fill.textSize = textSize; stroke.textSize = textSize; stroke.strokeWidth = 2.2f * dens * Danmaku.size.coerceAtLeast(0.6f)
        val alpha = (Danmaku.alpha * 255).toInt().coerceIn(30, 255)
        val lineH = textSize * 1.35f
        val tracks = ((height * Danmaku.area) / lineH).toInt().coerceAtLeast(1)
        val fixedTracks = ((height * 0.25f) / lineH).toInt().coerceAtLeast(1)
        val scrollDur = (8000 / Danmaku.speed).toLong()
        val gap = 24 * dens

        // 新弹幕入场（点播按时间轴；直播从队列里取，时间记为现在）
        var budget = 40
        while (budget-- > 0) {
            val d = if (cursor in data.indices && data[cursor].time <= t) data[cursor++]
                else liveQ.poll()?.copy(time = t) ?: break
            if (t - d.time > 1500) continue
            if (d.mode == 5 && !Danmaku.showTop) continue
            if (d.mode == 4 && !Danmaku.showBottom) continue
            val w = fill.measureText(d.text)
            when (d.mode) {
                1 -> {
                    var pick = -1
                    for (k in 0 until tracks) {
                        val last = active.lastOrNull { it.dm.mode == 1 && it.track == k }
                        if (last == null) { pick = k; break }
                        val lastX = width - (t - last.start) * (width + last.width) / last.dur
                        if (lastX + last.width + gap < width) {
                            // 新的更快(更长)时检查会不会追尾
                            val vNew = (width + w) / scrollDur; val vOld = (width + last.width) / last.dur
                            val remain = (lastX + last.width) / vOld
                            if (vNew <= vOld || width - vNew * remain > lastX + last.width - vOld * remain + gap || remain <= 0) { pick = k; break }
                        }
                    }
                    if (pick >= 0) active += Item(d, t, w, pick, scrollDur)
                }
                else -> {
                    val used = active.filter { it.dm.mode == d.mode }.map { it.track }.toSet()
                    val k = (0 until fixedTracks).firstOrNull { it !in used }
                    if (k != null) active += Item(d, t, w, k, 4000)
                }
            }
        }

        // 绘制
        val it = active.iterator()
        while (it.hasNext()) {
            val item = it.next()
            val el = t - item.start
            if (el > item.dur || el < -500) { it.remove(); continue }
            val x: Float; val y: Float
            when (item.dm.mode) {
                1 -> { x = width - el * (width + item.width) / item.dur; y = lineH * item.track + textSize }
                5 -> { x = (width - item.width) / 2; y = lineH * item.track + textSize }
                else -> { x = (width - item.width) / 2; y = height - lineH * (item.track + 1) - textSize * 0.6f + textSize }
            }
            val col = if (Danmaku.colorful) item.dm.color else 0xFFFFFF
            stroke.alpha = (alpha * 0.9f).toInt()
            fill.color = Color.rgb(col shr 16 and 0xFF, col shr 8 and 0xFF, col and 0xFF); fill.alpha = alpha
            c.drawText(item.dm.text, x, y, stroke)
            c.drawText(item.dm.text, x, y, fill)
        }
        if (playing() || active.isNotEmpty()) postInvalidateOnAnimation() else postDelayed({ invalidate() }, 200)
    }
}
