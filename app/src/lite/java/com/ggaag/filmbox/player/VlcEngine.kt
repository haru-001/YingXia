package com.ggaag.filmbox.player

import android.content.Context

/** 精简版：不带 VLC（省掉约 20MB 原生库），只用 Exo + FFmpeg 解码 */
object Vlc {
    const val available = false
    fun create(ctx: Context): Engine = ExoEngine(ctx)
}
