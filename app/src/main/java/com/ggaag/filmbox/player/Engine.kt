package com.ggaag.filmbox.player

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

data class MediaSpec(val uri: String, val headers: Map<String, String> = emptyMap(), val title: String = "") {
    val isVault get() = uri.startsWith("vault://")
}

interface EngineListener {
    fun onState(buffering: Boolean, playing: Boolean, ended: Boolean)
    fun onVideoSize(w: Int, h: Int)
    /** fallback=true 表示换另一个内核大概能播 */
    fun onError(msg: String, fallback: Boolean)
    /** 内核自己做了调整（如硬解→软解），只提示不打断 */
    fun onInfo(msg: String) {}
    /** 视频自带的全景/3D 元数据（Spherical Video V2 / st3d），stereo 用 C.STEREO_MODE_* */
    fun onVrMeta(spherical: Boolean, stereo: Int) {}
}

/** 把编码格式翻成人话：HEVC 3840×2160 */
fun describeFormat(f: Format?): String {
    if (f == null) return ""
    val m = (f.sampleMimeType ?: f.containerMimeType ?: "").lowercase()
    val c = (f.codecs ?: "").lowercase()
    val name = when {
        m.contains("dolby-vision") || c.startsWith("dvh") || c.startsWith("dva") -> "杜比视界"
        m.contains("hevc") || c.startsWith("hvc") || c.startsWith("hev") -> "HEVC/H.265"
        m.contains("avc") || c.startsWith("avc") -> "H.264"
        m.contains("av01") || c.startsWith("av01") -> "AV1"
        m.contains("vp9") || c.startsWith("vp09") -> "VP9"
        m.contains("vp8") -> "VP8"
        m.contains("mpeg2") -> "MPEG-2"
        m.contains("mp4v") -> "MPEG-4"
        m.contains("wmv") || m.contains("vc1") -> "WMV/VC-1"
        m.contains("rv") || m.contains("real") -> "RealVideo"
        m.isNotBlank() -> m.substringAfter('/').uppercase()
        else -> "未知编码"
    }
    val tenBit = c.contains(".2.") && name.startsWith("HEVC") || c.startsWith("vp09.02") || Regex("av01\\.\\d\\.\\d+\\w\\.10").containsMatchIn(c)
    val size = if (f.width > 0 && f.height > 0) " ${f.width}×${f.height}" else ""
    return name + (if (tenBit) " 10bit" else "") + size
}

interface Engine {
    val name: String
    var listener: EngineListener?
    fun setSurface(surface: Surface?, w: Int, h: Int)
    fun load(spec: MediaSpec, startMs: Long)
    fun play(); fun pause(); fun seekTo(ms: Long); fun setSpeed(s: Float)
    val position: Long; val duration: Long; val buffered: Long; val isPlaying: Boolean
    fun release()
}

/** ExoPlayer：硬解优先、失败自动换解码器，FFmpeg 扩展补 AC3/E-AC3/DTS/TrueHD 等音频 */
@OptIn(UnstableApi::class)
class ExoEngine(private val ctx: Context) : Engine {
    override val name = "Exo"
    override var listener: EngineListener? = null
    private var spec: MediaSpec? = null
    private var reported = false
    /** 当前视频轨的编码描述，给报错信息用 */
    var videoDesc = ""; private set

    private val player: ExoPlayer = run {
        val rf = DefaultRenderersFactory(ctx)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
            // 异步 MediaCodec 队列：解码和渲染不再互相等，掉帧明显减少（Android 6+）
            .forceEnableMediaCodecAsynchronousQueueing()
        // 多码率：默认直接锁最高画质；起播带宽估计调高，避免先放模糊的低码率再慢慢升
        val ts = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(ctx).apply {
            setParameters(buildUponParameters().setForceHighestSupportedBitrate(Store.maxQuality).setExceedRendererCapabilitiesIfNecessary(true))
        }
        val bw = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(ctx).setInitialBitrateEstimate(8_000_000).build()
        // 起播缓冲 0.5 秒（4.6.0，原 1 秒）：网好时更快出画面；卡顿后的重新缓冲仍要 2.5 秒，避免反复卡
        val lc = DefaultLoadControl.Builder().setBufferDurationsMs(20_000, 120_000, 500, 2_500)
            .setPrioritizeTimeOverSizeThresholds(true).setBackBuffer(30_000, true).build()
        ExoPlayer.Builder(ctx, rf).setLoadControl(lc).setTrackSelector(ts).setBandwidthMeter(bw).setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) = emit()
                override fun onIsPlayingChanged(isPlaying: Boolean) = emit()
                override fun onVideoSizeChanged(v: VideoSize) { if (v.width > 0) listener?.onVideoSize((v.width * v.pixelWidthHeightRatio).toInt(), v.height) }
                override fun onTracksChanged(tracks: Tracks) {
                    if (reported) return
                    // 允许“超出设备标称能力”的轨道先硬解试试（很多机器标称 4K 实际能放 5K/6K VR）。
                    // 只有编码类型本身不支持时才切 VLC；真解不动会在 onPlayerError 里再切。
                    fun ok(g: Tracks.Group) = (0 until g.length).any { g.isTrackSupported(it, true) }
                    val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                    val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
                    video.firstOrNull()?.let { g ->
                        val f = g.getTrackFormat(0)
                        videoDesc = describeFormat(f)
                        if (f.projectionData != null || f.stereoMode != Format.NO_VALUE) listener?.onVrMeta(f.projectionData != null, f.stereoMode)
                    }
                    if (video.isNotEmpty() && video.none(::ok)) {
                        reported = true; listener?.onError("Exo 不支持 $videoDesc", true)
                    } else if (audio.isNotEmpty() && audio.none(::ok)) {
                        reported = true; listener?.onError("Exo 不支持该音频编码", true)
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (reported) return
                    reported = true
                    val code = error.errorCode
                    val net = code in 2000..2999
                    val why = when (code) {
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED -> "硬件解码器无法初始化"
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES -> "视频规格超出设备解码能力"
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "设备不支持该编码"
                        PlaybackException.ERROR_CODE_DECODING_FAILED -> "解码出错"
                        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED -> "Exo 不支持该封装格式"
                        else -> if (net) "网络错误" else "播放出错"
                    }
                    val d = if (videoDesc.isNotBlank() && code in 4000..4999) "（$videoDesc）" else ""
                    // 网络错误换内核一般也没用，但 HTTP 头/证书之类的问题 VLC 偶尔能过，非 IO 超时的都试一次
                    val fallback = !net || code == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS || code == PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE
                    listener?.onError("$why$d", fallback)
                }
            })
        }
    }

    private fun emit() {
        val st = player.playbackState
        listener?.onState(st == Player.STATE_BUFFERING, player.isPlaying, st == Player.STATE_ENDED)
    }

    override fun setSurface(surface: Surface?, w: Int, h: Int) { if (surface == null) player.clearVideoSurface() else player.setVideoSurface(surface) }

    override fun load(spec: MediaSpec, startMs: Long) {
        this.spec = spec; reported = false; videoDesc = ""
        // 本地 / 加密视频：拖进度直接跳到最近的关键帧，不再从关键帧一路解码到目标位置（4K、长 GOP 的片子拖动快很多）
        val local = spec.isVault || spec.uri.startsWith("file:") || spec.uri.startsWith("content:") || spec.uri.startsWith("/")
        player.setSeekParameters(if (local) androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC else androidx.media3.exoplayer.SeekParameters.DEFAULT)
        player.setMediaSource(buildSource(spec), startMs.coerceAtLeast(0))
        player.prepare(); player.playWhenReady = true
    }

    private fun buildSource(spec: MediaSpec): MediaSource {
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setConstantBitrateSeekingAlwaysEnabled(true)
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
        if (spec.isVault) return ProgressiveMediaSource.Factory(VaultDataSource.Factory(), extractors).createMediaSource(MediaItem.fromUri(spec.uri))
        val http = OkHttpDataSource.Factory(Net.client).setUserAgent(spec.headers["User-Agent"] ?: Net.UA)
            .setDefaultRequestProperties(spec.headers.filterKeys { it != "User-Agent" })
        val u = spec.uri
        // 点播走播放缓存；直播不缓存（无限长、内容不会重看）
        val live = PlayQueue.isLive
        val ds = if (live || !u.startsWith("http", true)) DefaultDataSource.Factory(ctx, http) else DefaultDataSource.Factory(ctx, MediaCache.wrap(ctx, http))
        val isHls = Regex("\\.m3u8(\\?|$|#)", RegexOption.IGNORE_CASE).containsMatchIn(u) || u.contains("/m3u8", true)
        return if (isHls) HlsMediaSource.Factory(ds).setAllowChunklessPreparation(true)
            .apply { if (com.ggaag.filmbox.data.Store.hlsAdFilter) setPlaylistParserFactory(AdFilterParserFactory()) }
            .createMediaSource(MediaItem.Builder().setUri(u).setMimeType(MimeTypes.APPLICATION_M3U8).build())
        else ProgressiveMediaSource.Factory(ds, extractors).createMediaSource(MediaItem.fromUri(Uri.parse(u)))
    }

    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun seekTo(ms: Long) = player.seekTo(ms.coerceAtLeast(0))
    override fun setSpeed(s: Float) { player.playbackParameters = PlaybackParameters(s) }
    override val position get() = player.currentPosition
    override val duration get() = player.duration.let { if (it == C.TIME_UNSET) 0 else it }
    override val buffered get() = player.bufferedPosition
    override val isPlaying get() = player.isPlaying
    override fun release() = player.release()
}

/** 当前内核是不是 VLC（精简版里没有 VLC） */
val Engine?.isVlc: Boolean get() = this?.name == "VLC"
