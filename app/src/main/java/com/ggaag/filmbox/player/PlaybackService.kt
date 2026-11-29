package com.ggaag.filmbox.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.ggaag.filmbox.R

/** 播放器对外暴露的控制（后台播放通知 / 锁屏 / 耳机按键用） */
interface PlaybackBridge {
    val isPlaying: Boolean
    val position: Long
    val duration: Long
    val title: String
    val hasNext: Boolean
    fun play(); fun pause(); fun next(); fun prev(); fun seekTo(ms: Long)
}

/**
 * 后台继续播放：前台服务 + 系统 MediaSession。
 * 播放器本身仍在 PlayerActivity 里，这个服务只负责保活、通知栏/锁屏控制。
 */
class PlaybackService : Service() {
    companion object {
        var bridge: PlaybackBridge? = null
        private const val CH = "playback"
        private const val NID = 3101
        fun start(ctx: Context) {
            val i = Intent(ctx, PlaybackService::class.java)
            runCatching { if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i) }
        }
        fun stop(ctx: Context) { runCatching { ctx.stopService(Intent(ctx, PlaybackService::class.java)) } }
    }

    private var session: MediaSession? = null
    private val h = Handler(Looper.getMainLooper())
    private val tick = object : Runnable { override fun run() { update(); h.postDelayed(this, 1000) } }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel(CH, "后台播放", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        session = MediaSession(this, "FilmBox").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { bridge?.play(); h.postDelayed({ update() }, 200) }
                override fun onPause() { bridge?.pause(); h.postDelayed({ update() }, 200) }
                override fun onSkipToNext() { bridge?.next() }
                override fun onSkipToPrevious() { bridge?.prev() }
                override fun onSeekTo(pos: Long) { bridge?.seekTo(pos) }
                override fun onStop() { bridge?.pause(); stopSelf() }
            })
            isActive = true
        }
        startFg(build())
        h.post(tick)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            "play" -> bridge?.play()
            "pause" -> bridge?.pause()
            "next" -> bridge?.next()
            "prev" -> bridge?.prev()
            "stop" -> { bridge?.pause(); stopSelf(); return START_NOT_STICKY }
        }
        h.postDelayed({ update() }, 200)
        return START_NOT_STICKY
    }

    private fun startFg(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK) else startForeground(NID, n)
    }

    private fun pi(action: String, code: Int) = PendingIntent.getService(this, code, Intent(this, PlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun build(): Notification {
        val b = bridge
        val playing = b?.isPlaying == true
        val open = PendingIntent.getActivity(this, 1, Intent(this, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val nb = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CH) else Notification.Builder(this)
        nb.setSmallIcon(R.drawable.ic_stat_play).setContentTitle(b?.title ?: "影匣").setContentText(if (playing) "正在后台播放" else "已暂停")
            .setContentIntent(open).setOngoing(playing).setShowWhen(false).setVisibility(Notification.VISIBILITY_PUBLIC)
            .setDeleteIntent(pi("stop", 9))
        @Suppress("DEPRECATION")
        nb.addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "上一集", pi("prev", 2)).build())
        @Suppress("DEPRECATION")
        nb.addAction(Notification.Action.Builder(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, if (playing) "暂停" else "播放", pi(if (playing) "pause" else "play", 3)).build())
        @Suppress("DEPRECATION")
        nb.addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "下一集", pi("next", 4)).build())
        nb.style = Notification.MediaStyle().setMediaSession(session?.sessionToken).setShowActionsInCompactView(0, 1, 2)
        return nb.build()
    }

    private var lastPlaying: Boolean? = null
    private var lastTitle: String? = null
    private fun update() {
        val b = bridge ?: run { stopSelf(); return }
        val s = session ?: return
        s.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_STOP)
            .setState(if (b.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, b.position, if (b.isPlaying) 1f else 0f).build())
        if (b.title != lastTitle) s.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, b.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "影匣").putLong(MediaMetadata.METADATA_KEY_DURATION, b.duration).build())
        if (b.isPlaying != lastPlaying || b.title != lastTitle) {
            lastPlaying = b.isPlaying; lastTitle = b.title
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(NID, build())
        }
    }

    override fun onDestroy() {
        h.removeCallbacksAndMessages(null)
        session?.run { isActive = false; release() }; session = null
        super.onDestroy()
    }
}
