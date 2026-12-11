package com.ggaag.filmbox.cast

import android.content.Context
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaSeekOptions
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.MediaTrack
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 清单里登记的 Chromecast 配置：用谷歌自带的「默认媒体接收器」，不用自己注册接收端 App */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions =
        CastOptions.Builder().setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID).setStopReceiverApplicationWhenEndingSession(true).build()
    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * 5.8.0 Chromecast / Google TV 投屏。
 * 没有谷歌服务（国内大多数手机）时 available() = false，投屏面板里只显示 DLNA 设备。
 * 设备 control 字段写成 "gcast:<路由 id>"，其它操作由 Caster 分发到这里。
 * 视频地址同样经手机局域网中转（接收端只能用 http 地址，不能带请求头；HLS 要有 CORS，中转都加了）。
 */
object GCast {
    private const val PREFIX = "gcast:"
    private val routes = HashMap<String, MediaRouter.RouteInfo>()

    fun isGcast(d: CastDevice) = d.control.startsWith(PREFIX)

    private fun ctxOrNull(ctx: Context): CastContext? = runCatching {
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ctx) != ConnectionResult.SUCCESS) return null
        @Suppress("DEPRECATION") CastContext.getSharedInstance(ctx.applicationContext)
    }.getOrNull()

    /** 必须在主线程调 */
    fun available(ctx: Context): Boolean = !com.ggaag.filmbox.BuildConfig.TV && ctxOrNull(ctx) != null

    /** 找 Chromecast 设备（主线程），timeoutMs 后停止 */
    suspend fun discover(ctx: Context, timeoutMs: Long = 5000, onFound: (CastDevice) -> Unit) = withContext(Dispatchers.Main) {
        if (!available(ctx)) return@withContext
        val router = MediaRouter.getInstance(ctx.applicationContext)
        val selector = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()
        fun offer(r: MediaRouter.RouteInfo) {
            if (r.isDefault || !r.matchesSelector(selector)) return
            routes[r.id] = r
            onFound(CastDevice(r.name, "Chromecast" + (r.description?.let { " · $it" } ?: ""), PREFIX + r.id, ""))
        }
        val cb = object : MediaRouter.Callback() {
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = offer(route)
            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = offer(route)
        }
        router.routes.forEach(::offer)
        router.addCallback(selector, cb, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        try { delay(timeoutMs) } finally { router.removeCallback(cb) }
    }

    private fun session(ctx: Context): CastSession? = ctxOrNull(ctx)?.sessionManager?.currentCastSession

    /** 选中设备并等会话连上（最多 20 秒） */
    private suspend fun connect(ctx: Context, d: CastDevice): CastSession {
        val cc = ctxOrNull(ctx) ?: error("这台手机没有谷歌服务，用不了 Chromecast")
        val id = d.control.removePrefix(PREFIX)
        cc.sessionManager.currentCastSession?.takeIf { it.isConnected && it.castDevice?.deviceId != null && MediaRouter.getInstance(ctx).selectedRoute.id == id }?.let { return it }
        val route = routes[id] ?: MediaRouter.getInstance(ctx).routes.firstOrNull { it.id == id } ?: error("找不到这台 Chromecast，重新搜索一下")
        return withTimeout(20_000) {
            suspendCancellableCoroutine { cont ->
                val sm = cc.sessionManager
                val l = object : SessionManagerListener<CastSession> {
                    fun done(s: CastSession?, err: String?) {
                        sm.removeSessionManagerListener(this, CastSession::class.java)
                        if (!cont.isActive) return
                        if (s != null) cont.resume(s) else cont.resumeWithException(IllegalStateException(err ?: "连接失败"))
                    }
                    override fun onSessionStarted(session: CastSession, sessionId: String) = done(session, null)
                    override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = done(session, null)
                    override fun onSessionStartFailed(session: CastSession, error: Int) = done(null, "连接 Chromecast 失败（$error）")
                    override fun onSessionResumeFailed(session: CastSession, error: Int) = done(null, "连接 Chromecast 失败（$error）")
                    override fun onSessionStarting(session: CastSession) {}
                    override fun onSessionEnding(session: CastSession) {}
                    override fun onSessionEnded(session: CastSession, error: Int) {}
                    override fun onSessionResuming(session: CastSession, sessionId: String) {}
                    override fun onSessionSuspended(session: CastSession, reason: Int) {}
                }
                sm.addSessionManagerListener(l, CastSession::class.java)
                cont.invokeOnCancellation { sm.removeSessionManagerListener(l, CastSession::class.java) }
                MediaRouter.getInstance(ctx).selectRoute(route)
            }
        }
    }

    suspend fun play(ctx: Context, d: CastDevice, url: String, title: String, startMs: Long, vttUrl: String?, live: Boolean) = withContext(Dispatchers.Main) {
        val s = connect(ctx, d)
        val client = s.remoteMediaClient ?: error("Chromecast 没有响应")
        val meta = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply { putString(MediaMetadata.KEY_TITLE, title) }
        val tracks = vttUrl?.let { listOf(MediaTrack.Builder(1, MediaTrack.TYPE_TEXT).setName("字幕").setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
            .setContentId(it).setContentType("text/vtt").setLanguage("zh").build()) }
        val info = MediaInfo.Builder(url).setStreamType(if (live) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(Dlna.mimeOf(url)).setMetadata(meta).apply { tracks?.let { setMediaTracks(it) } }.build()
        val req = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(if (live) 0 else startMs)
            .apply { if (tracks != null) setActiveTrackIds(longArrayOf(1)) }.build()
        client.load(req)
    }

    private fun client(ctx: Context) = session(ctx)?.remoteMediaClient

    suspend fun resume(ctx: Context) = withContext(Dispatchers.Main) { client(ctx)?.play() }
    suspend fun pause(ctx: Context) = withContext(Dispatchers.Main) { client(ctx)?.pause() }
    suspend fun seek(ctx: Context, ms: Long) = withContext(Dispatchers.Main) { client(ctx)?.seek(MediaSeekOptions.Builder().setPosition(ms).build()) }
    suspend fun stop(ctx: Context) = withContext(Dispatchers.Main) {
        runCatching { client(ctx)?.stop() }
        runCatching { ctxOrNull(ctx)?.sessionManager?.endCurrentSession(true) }
    }
    suspend fun position(ctx: Context): kotlin.Pair<Long, Long>? = withContext(Dispatchers.Main) {
        client(ctx)?.let { it.approximateStreamPosition to it.streamDuration.coerceAtLeast(0) }
    }
    suspend fun state(ctx: Context): CastState = withContext(Dispatchers.Main) {
        val c = client(ctx) ?: return@withContext CastState.UNKNOWN
        when (c.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> CastState.PLAYING
            MediaStatus.PLAYER_STATE_PAUSED -> CastState.PAUSED
            MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> CastState.LOADING
            MediaStatus.PLAYER_STATE_IDLE -> CastState.STOPPED
            else -> CastState.UNKNOWN
        }
    }
    suspend fun volume(ctx: Context): Int? = withContext(Dispatchers.Main) { session(ctx)?.let { (it.volume * 100).toInt() } }
    suspend fun setVolume(ctx: Context, v: Int) = withContext(Dispatchers.Main) { runCatching { session(ctx)?.volume = v.coerceIn(0, 100) / 100.0 } }
}

/** 投屏操作分发：Chromecast 走 GCast，其它走 DLNA */
object Caster {
    suspend fun play(ctx: Context, d: CastDevice, url: String, title: String, startMs: Long, sub: SubUrls?, live: Boolean) {
        if (GCast.isGcast(d)) GCast.play(ctx, d, url, title, startMs, sub?.vtt, live) else Dlna.play(d, url, title, sub?.srt)
    }
    suspend fun resume(ctx: Context, d: CastDevice) { if (GCast.isGcast(d)) GCast.resume(ctx) else Dlna.resume(d) }
    suspend fun pause(ctx: Context, d: CastDevice) { if (GCast.isGcast(d)) GCast.pause(ctx) else Dlna.pause(d) }
    suspend fun stop(ctx: Context, d: CastDevice) { if (GCast.isGcast(d)) GCast.stop(ctx) else Dlna.stop(d) }
    suspend fun seek(ctx: Context, d: CastDevice, ms: Long) { if (GCast.isGcast(d)) GCast.seek(ctx, ms) else Dlna.seek(d, ms) }
    suspend fun position(ctx: Context, d: CastDevice) = if (GCast.isGcast(d)) GCast.position(ctx) else Dlna.position(d)
    suspend fun state(ctx: Context, d: CastDevice) = if (GCast.isGcast(d)) GCast.state(ctx) else Dlna.state(d)
    suspend fun volume(ctx: Context, d: CastDevice) = if (GCast.isGcast(d)) GCast.volume(ctx) else Dlna.volume(d)
    suspend fun setVolume(ctx: Context, d: CastDevice, v: Int) { if (GCast.isGcast(d)) GCast.setVolume(ctx, v) else Dlna.setVolume(d, v) }
    /** Chromecast 自己在开播时就跳到位置，不用事后 seek */
    fun seeksOnLoad(d: CastDevice) = GCast.isGcast(d)

    data class SubUrls(val srt: String, val vtt: String)
}
