package com.ggaag.filmbox.player

import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer as VlcPlayer

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import com.ggaag.filmbox.data.Net
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.vault.VaultDataSource
import com.ggaag.filmbox.vault.VaultHttpServer

/** 完整版：带 VLC 内核 */
object Vlc {
    const val available = true
    fun create(ctx: Context): Engine = VlcEngine(ctx)
}

/**
 * VLC：兜底内核。rmvb / wmv / avi(xvid,divx) / flv / 各种 mkv 都能放。
 * 先硬解（省电、高分辨率不卡），硬解报错或几秒内出不了画面 → 自动改纯软解重开。
 */
class VlcEngine(private val ctx: Context) : Engine {
    override val name = "VLC"
    override var listener: EngineListener? = null
    private val lib = LibVLC(ctx, arrayListOf(
        "--network-caching=1500", "--http-reconnect",
        "--avcodec-threads=0",          // 软解按 CPU 核数多线程
        "--avcodec-skiploopfilter=1",   // 跳过非参考帧的环路滤波，软解提速明显、画质几乎无损
        "--avcodec-hurry-up",           // 解不过来时允许降质追帧，而不是音画越拖越远
        "--audio-time-stretch",         // 倍速时保持音调
        "--vout=android_display"        // 只输出原始画面，全景/3D 投影统一由我们的 VrRenderer 来做，避免 VLC 自己再投影一次
    ))
    private val mp = VlcPlayer(lib)
    private val main = Handler(Looper.getMainLooper())
    private var speed = 1f
    private var len = 0L
    private var ended = false
    private var spec: MediaSpec? = null
    private var hwNow = true
    private var softTried = false
    private var voutSeen = false
    private var heavy = false
    private val checkVideo = Runnable {
        // 有视频轨却一直没有画面输出 = 硬解静默失败（常见于老机器 HEVC 10bit / 部分 MTK 芯片）
        if (!voutSeen && hwNow && mp.isPlaying && mp.videoTracksCount > 0) toSoft("硬件解码无画面")
    }

    init {
        mp.setEventListener { e ->
            when (e.type) {
                VlcPlayer.Event.Buffering -> listener?.onState(e.buffering < 100f, mp.isPlaying, false)
                VlcPlayer.Event.Playing -> {
                    ended = false; if (mp.rate != speed) mp.rate = speed; listener?.onState(false, true, false)
                    main.removeCallbacks(checkVideo); main.postDelayed(checkVideo, 4000)
                }
                VlcPlayer.Event.Paused, VlcPlayer.Event.Stopped -> listener?.onState(false, false, ended)
                VlcPlayer.Event.EndReached -> { ended = true; listener?.onState(false, false, true) }
                VlcPlayer.Event.LengthChanged -> len = e.lengthChanged
                VlcPlayer.Event.EncounteredError -> {
                    if (hwNow && !softTried && mp.time > 0) toSoft("硬件解码出错")
                    else listener?.onError("VLC 也无法打开或解码这个视频", false)
                }
                VlcPlayer.Event.Vout -> {
                    if (e.voutCount > 0) voutSeen = true
                    val t = mp.currentVideoTrack
                    if (t != null && t.width > 0) { heavy = t.width.toLong() * t.height > 3840L * 2160; listener?.onVideoSize(t.width, t.height) }
                }
                VlcPlayer.Event.ESAdded, VlcPlayer.Event.ESDeleted -> listener?.onTracks()
            }
        }
    }

    private fun toSoft(why: String) {
        val s = spec ?: return
        softTried = true
        val p = mp.time
        listener?.onInfo("$why，已改用软解")
        start(s, p, hw = false)
    }

    override fun setSurface(surface: Surface?, w: Int, h: Int) {
        val vout = mp.vlcVout
        if (vout.areViewsAttached()) vout.detachViews()
        if (surface != null) { vout.setVideoSurface(surface, null); vout.setWindowSize(w.coerceAtLeast(1), h.coerceAtLeast(1)); vout.attachViews() }
    }

    override fun load(spec: MediaSpec, startMs: Long) {
        this.spec = spec; softTried = !Store.vlcHw
        start(spec, startMs, Store.vlcHw)
    }

    private fun start(spec: MediaSpec, startMs: Long, hw: Boolean) {
        hwNow = hw; voutSeen = false; main.removeCallbacks(checkVideo)
        val uri = if (spec.isVault) VaultHttpServer.urlFor(spec.uri.removePrefix("vault://")) else spec.uri
        val media = if (uri.startsWith("content://")) {
            val pfd = ctx.contentResolver.openFileDescriptor(Uri.parse(uri), "r")!!
            Media(lib, pfd.fileDescriptor)
        } else Media(lib, Uri.parse(uri))
        media.setHWDecoderEnabled(hw, false)
        if (!hw) {
            media.addOption(":codec=avcodec,all")
            // 4K 以上软解：环路滤波全跳，换流畅
            if (heavy) media.addOption(":avcodec-skiploopfilter=4")
        }
        spec.headers["User-Agent"]?.let { media.addOption(":http-user-agent=$it") }
        spec.headers["Referer"]?.let { media.addOption(":http-referrer=$it") }
        if (startMs > 0) media.addOption(":start-time=${startMs / 1000.0}")
        mp.media = media; media.release()
        mp.play(); mp.rate = speed
    }

    override fun play() { mp.play() }
    override fun pause() { mp.pause() }
    override fun seekTo(ms: Long) { mp.time = ms.coerceAtLeast(0) }
    override fun setSpeed(s: Float) { speed = s; mp.rate = s }
    override val position get() = mp.time
    override val duration get() = if (len > 0) len else mp.length
    override val buffered get() = mp.time
    override val isPlaying get() = mp.isPlaying
    // 音轨（5.0.0）。内嵌字幕 VLC 这里不画（没接字幕层），要看内嵌字幕请用 Exo 内核；外挂字幕两个内核都能用
    override fun audioTracks(): List<TrackInfo> {
        val cur = mp.audioTrack
        return (mp.audioTracks ?: emptyArray()).filter { it.id >= 0 }.map { TrackInfo(it.id.toString(), it.name ?: "音轨 ${it.id}", "", it.id == cur) }
    }
    override fun selectAudio(id: String) { id.toIntOrNull()?.let { mp.setAudioTrack(it) } }

    override fun release() { main.removeCallbacks(checkVideo); runCatching { mp.stop(); mp.vlcVout.detachViews(); mp.release(); lib.release() } }
}
