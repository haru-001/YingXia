package com.ggaag.filmbox.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.view.MotionEvent
import android.view.KeyEvent
import android.view.PixelCopy
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.Icon as AIcon
import android.os.Build
import android.util.Rational
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.focusable
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.ggaag.filmbox.data.HistoryItem
import com.ggaag.filmbox.data.PlayResolver
import com.ggaag.filmbox.data.CmsApi
import com.ggaag.filmbox.data.SourceHealth
import com.ggaag.filmbox.data.Vod
import com.ggaag.filmbox.data.Danmaku
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.data.Stats

import com.ggaag.filmbox.cast.CastDevice
import com.ggaag.filmbox.cast.CastState
import com.ggaag.filmbox.cast.Caster
import com.ggaag.filmbox.cast.Dlna
import com.ggaag.filmbox.cast.LanServer
import kotlinx.coroutines.DelicateCoroutinesApi
import com.ggaag.filmbox.ui.C
import com.ggaag.filmbox.ui.FilmTheme
import com.ggaag.filmbox.vault.Vault
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

class PlayerActivity : ComponentActivity(), EngineListener {
    internal var engine: Engine? = null
    internal var currentSurface: Surface? = null
    internal var surfaceW = 1; private var surfaceH = 1

    // UI 状态
    internal val playing = mutableStateOf(false)
    internal val buffering = mutableStateOf(true)
    internal val pos = mutableLongStateOf(0L)
    internal val dur = mutableLongStateOf(0L)
    internal val buf = mutableLongStateOf(0L)
    internal val index = mutableIntStateOf(PlayQueue.index)
    internal val title = mutableStateOf("")
    internal val videoW = mutableIntStateOf(16); private val videoH = mutableIntStateOf(9)
    internal val engineName = mutableStateOf("Exo")
    internal val error = mutableStateOf<String?>(null)
    internal val status = mutableStateOf("正在解析…")
    internal val speed = mutableFloatStateOf(Store.defaultSpeed)
    internal val vr = mutableStateOf(VrConfig())
    internal val scaleMode = mutableIntStateOf(Store.scaleMode) // 0 适应 1 填充 2 拉伸 3 16:9 4 4:3
    // 控制栏 / 面板（提到 Activity 层，遥控器按键要用）
    internal val showControlsS = mutableStateOf(true)
    internal val panelS = mutableStateOf("")
    internal val lockedS = mutableStateOf(false)
    /** 最近一次操作是遥控器/键盘（电视端），用来决定要不要自动抢焦点 */
    internal val keyMode = mutableStateOf(false)
    internal val inPip = mutableStateOf(false)
    internal var wasInPip = false
    // 定时关闭：到点暂停；或播完本集暂停
    internal val sleepAt = mutableLongStateOf(0L)
    internal val sleepEndOfEp = mutableStateOf(false)
    internal val hint = mutableStateOf<String?>(null)
    internal var hintJob: Job? = null
    internal var videoView: SurfaceView? = null
    /** 画面旋转 0/90/180/270（竖拍横放的视频用）。不为 0 时改用 TextureView 渲染，SurfaceView 转不了 */
    internal val videoRotate = mutableIntStateOf(0)
    internal var textureView: android.view.TextureView? = null
    internal var bgServiceOn = false
    internal var loadJob: Job? = null
    internal var triedVlc = false
    internal var lastSave = 0L
    internal var renderer: VrRenderer? = null

    // ---------------- 5.0.0：字幕 / 音轨 / 预加载 / 卡顿换源
    /** 外挂字幕 */
    internal val subCues = mutableStateOf<List<Subtitles.Cue>>(emptyList())
    internal val subName = mutableStateOf("")
    internal val subOffset = mutableLongStateOf(0L)
    internal val extSubText = mutableStateOf<String?>(null)
    /** 内嵌字幕（Exo 回调） */
    internal val embSubText = mutableStateOf<String?>(null)
    internal val tracksVer = mutableIntStateOf(0)
    internal val subSize = mutableIntStateOf(Store.subSize)
    internal val subBottom = mutableIntStateOf(Store.subBottom)
    internal var audioAppliedFor = -1
    internal var preloadedFor = -1
    internal var stallSince = 0L
    internal var everPlayed = false
    internal val pickSub = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) lifecycleScope.launch {
            val cues = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { contentResolver.openInputStream(uri)!!.use { Subtitles.parse(Subtitles.decode(it.readBytes())) } } }.getOrDefault(emptyList())
            if (cues.isEmpty()) Toast.makeText(this@PlayerActivity, "没读出字幕（支持 srt / ass / ssa / vtt）", Toast.LENGTH_SHORT).show()
            else setExternalSubs(cues, uri.lastPathSegment?.substringAfterLast('/') ?: "本地字幕")
        }
    }
    internal fun setExternalSubs(cues: List<Subtitles.Cue>, name: String) {
        subCues.value = cues; subName.value = name; subOffset.longValue = 0
        if (cues.isNotEmpty()) { engine?.selectText(null); embSubText.value = null; flash("已加载字幕：${cues.size} 条") }
    }
    /** 选音轨：记住这部剧的语言，下一集自动用 */
    internal fun chooseAudio(t: TrackInfo) {
        engine?.selectAudio(t.id)
        currentItem()?.let { if (t.lang.isNotBlank()) Store.setAudioLangFor(skipKey(it), t.lang) }
    }
    internal fun applyRememberedAudio() {
        val item = currentItem() ?: return
        if (audioAppliedFor == index.intValue) return
        val list = engine?.audioTracks().orEmpty()
        if (list.size < 2) return
        audioAppliedFor = index.intValue
        val want = Store.audioLangFor(skipKey(item)) ?: return
        if (list.firstOrNull { it.selected }?.lang == want) return
        list.firstOrNull { it.lang == want }?.let { engine?.selectAudio(it.id) }
    }
    /** 本集快放完：把下一集开头先缓存好 */
    internal fun maybePreloadNext() {
        val i = index.intValue
        if (preloadedFor == i || PlayQueue.isLive || PlayQueue.isLocal || !Store.autoNext) return
        val d = dur.longValue; val p = pos.longValue
        if (d < 120_000 || p < d * 0.9 && d - p > 120_000) return
        val nx = PlayQueue.items.getOrNull(i + 1) ?: return
        preloadedFor = i
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val t = if (nx.needsResolve) { runCatching { PlayResolver.prefetch(nx.url, PlayQueue.site, PlayQueue.lineName) }; PlayResolver.peek(nx.url) }
                else if (nx.url.startsWith("http")) PlayResolver.Target(nx.url, emptyMap()) else null
            t?.let { NextPreloader.preload(this@PlayerActivity, it.url, it.headers) }
        }
    }
    /** 点播卡住超过 8 秒（不是刚开始、不是拖进度）：换别的片源同一集接着播 */
    internal fun checkStall() {
        if (PlayQueue.isLive || PlayQueue.isLocal || castDevice.value != null || !Store.autoSwitchOnStall) { stallSince = 0; return }
        if (!buffering.value || !everPlayed || error.value != null || isPausedUi) { stallSince = 0; return }
        val now = System.currentTimeMillis()
        if (stallSince == 0L) { stallSince = now; return }
        if (now - stallSince > 8000) {
            stallSince = 0
            val p = engine?.position?.takeIf { it > 0 } ?: pos.longValue
            if (autoSwitchSource(p)) flash("卡住太久，正在换片源接着播", 2500)
        }
    }

    internal val sensorMgr by lazy { getSystemService(Context.SENSOR_SERVICE) as SensorManager }
    internal var glView: GLSurfaceView? = null
    internal var sensorOn = false
    internal var needRecenter = true
    internal val rotListener = object : SensorEventListener {
        private val r = FloatArray(16); private val o = FloatArray(16)
        override fun onSensorChanged(e: SensorEvent) {
            val rd = renderer ?: return
            // 旋转矢量 → 设备坐标到世界坐标(东-北-天)的旋转矩阵 R（按列主序读出来正好是 R 的转置 = 世界→设备）
            SensorManager.getRotationMatrixFromVector(r, e.values)
            // 横屏时把设备坐标换成屏幕坐标：x 向屏幕右、y 向屏幕上、z 指向自己
            @Suppress("DEPRECATION")
            when (windowManager.defaultDisplay.rotation) {
                Surface.ROTATION_90 -> SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, o)
                Surface.ROTATION_270 -> SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, o)
                Surface.ROTATION_180 -> SensorManager.remapCoordinateSystem(r, SensorManager.AXIS_MINUS_X, SensorManager.AXIS_MINUS_Y, o)
                else -> System.arraycopy(r, 0, o, 0, 16)
            }
            // 球面是 y 轴朝上，世界是 z 轴朝上：绕 x 轴转 90° 把球的“上”对到天空
            Matrix.rotateM(o, 0, 90f, 1f, 0f, 0f)
            System.arraycopy(o, 0, rd.sensorMatrix, 0, 16)
            rd.useSensor = true
            if (needRecenter) { needRecenter = false; recenter() }
            glView?.requestRender()
        }
        override fun onAccuracyChanged(s: Sensor?, a: Int) {}
    }

    /** 把视频正中间转到当前手机朝向的正前方 */
    internal fun recenter() {
        val rd = renderer ?: return
        rd.pitch = 0f; rd.fov = if (vr.value.projection == Projection.SPHERE360 || vr.value.projection == Projection.EAC) 80f else 90f
        if (!rd.useSensor) { rd.yaw = 0f; glView?.requestRender(); return }
        val m = rd.sensorMatrix
        // 相机正前方(-z)在球面坐标下的方向 = -(视图矩阵第 3 行)
        val fx = -m[2]; val fz = -m[10]
        val heading = Math.toDegrees(kotlin.math.atan2(fx.toDouble(), (-fz).toDouble())).toFloat()
        rd.yaw = -heading
        glView?.requestRender()
    }

    internal fun updateSensor() {
        val want = vr.value.immersive && vr.value.gyro && !isPausedUi
        if (want == sensorOn) return
        if (want) {
            val s = sensorMgr.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sensorMgr.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            if (s == null) { Toast.makeText(this, "这台设备没有陀螺仪，可以用手指拖动画面", Toast.LENGTH_SHORT).show(); sensorOn = true; return }
            needRecenter = true
            sensorMgr.registerListener(rotListener, s, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sensorMgr.unregisterListener(rotListener); renderer?.useSensor = false; glView?.requestRender()
        }
        sensorOn = want
    }
    internal var isPausedUi = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = java.lang.ref.WeakReference(this)
        applyOrientation()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 去广告提示：同一集只提示一次
        var adToastFor = -1
        HlsAdFilter.onFiltered = { n -> runOnUiThread { if (n > 0 && adToastFor != index.intValue) { adToastFor = index.intValue; Toast.makeText(this, "已去除 $n 段广告切片", Toast.LENGTH_SHORT).show() } } }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars()); systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        if (PlayQueue.items.isEmpty()) { finish(); return }
        Store.playerBrightness.takeIf { it > 0 }?.let { b -> window.attributes = window.attributes.apply { screenBrightness = b } }
        keyMode.value = com.ggaag.filmbox.ui.isTv(this)
        createEngine(false)
        setContent { FilmTheme { PlayerUi() } }
        androidx.core.content.ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        PlaybackService.bridge = bridge
        playIndex(PlayQueue.index, PlayQueue.startPos)
        // 外挂字幕：150ms 刷一次
        lifecycleScope.launch {
            while (true) {
                val c = subCues.value
                extSubText.value = if (c.isEmpty()) null else engine?.let { Subtitles.at(c, it.position - subOffset.longValue) }
                delay(150)
            }
        }
        lifecycleScope.launch {
            while (true) {
                if (castDevice.value == null) engine?.let { e -> pos.longValue = e.position; dur.longValue = e.duration; buf.longValue = e.buffered }
                checkOutro()
                maybePreloadNext(); checkStall()
                // 观看统计
                if (playing.value && castDevice.value == null) {
                    Stats.tick(500, if (PlayQueue.isLive) "直播" else PlayQueue.vod?.typeName.orEmpty().ifBlank { if (PlayQueue.isLocal) "本地视频" else "" },
                        if (PlayQueue.isLive) currentItem()?.title.orEmpty() else PlayQueue.vod?.name ?: currentItem()?.title.orEmpty())
                }
                if (sleepAt.longValue > 0 && System.currentTimeMillis() >= sleepAt.longValue) {
                    sleepAt.longValue = 0; sleepNow("⏰ 定时关闭：已暂停播放")
                }
                if (System.currentTimeMillis() - lastSave > 5000) { saveProgress(); lastSave = System.currentTimeMillis() }
                delay(500)
            }
        }
    }

    internal fun createEngine(vlc: Boolean) {
        engine?.release()
        val e: Engine = if (vlc && Vlc.available) Vlc.create(this) else ExoEngine(this)
        e.listener = this; engine = e; engineName.value = e.name
        currentSurface?.let { e.setSurface(it, surfaceW, surfaceH) }
    }

    internal fun currentItem() = PlayQueue.items.getOrNull(index.intValue)

    /** 片头片尾按“剧”记：在线 = 站点+影片；本地 = 文件名去掉数字（同系列 第01集/第02集 共用） */
    internal fun skipKey(item: PlayQueue.Item): String = PlayQueue.vod?.let { "${it.siteKey}|${it.id}" }
        ?: ("n|" + item.localName.ifBlank { item.title }.substringBeforeLast('.').replace(Regex("\\d+"), "#"))
    internal var outroDone = -1
    internal fun checkOutro() {
        if (PlayQueue.isLive) return
        val e = engine ?: return
        if (castDevice.value != null || !e.isPlaying) return
        val item = currentItem() ?: return
        val o = Store.skipOutro(skipKey(item)); if (o <= 0) return
        val d = e.duration; val p = e.position
        if (d > o + 60_000 && p >= d - o && outroDone != index.intValue) {
            outroDone = index.intValue
            Store.clearPosition(memKey(item))
            if (index.intValue < PlayQueue.items.size - 1) { Toast.makeText(this, "已跳过片尾", Toast.LENGTH_SHORT).show(); playIndex(index.intValue + 1, 0) }
            else { e.pause(); Toast.makeText(this, "已跳过片尾，本剧已看完", Toast.LENGTH_SHORT).show() }
        }
    }

    // ---------------- 投屏
    internal val castDevice = mutableStateOf<CastDevice?>(null)
    internal val castPlaying = mutableStateOf(false)
    internal var castJob: Job? = null
    internal fun startCast(d: CastDevice) {
        val item = currentItem() ?: return
        if (item.url.startsWith("vault://")) { Toast.makeText(this, "私密空间的视频不支持投屏", Toast.LENGTH_SHORT).show(); return }
        val spec = currentSpec
        val url = try {
            when {
                item.url.startsWith("content://") || item.url.startsWith("file://") || item.url.startsWith("/") ->
                    LanServer.urlFor(this, if (item.url.startsWith("/")) Uri.fromFile(java.io.File(item.url)) else Uri.parse(item.url), item.localName.ifBlank { item.title })
                // 在线视频：m3u8 经手机中转（选最高画质 + 去广告）；需要请求头的直链整条转发
                spec != null && (Regex("\\.m3u8(\\?|$|#)", RegexOption.IGNORE_CASE).containsMatchIn(spec.uri) || spec.uri.contains("/m3u8", true)) ->
                    LanServer.hlsUrl(this, spec.uri, spec.headers, Store.castRelaySegments || com.ggaag.filmbox.cast.GCast.isGcast(d), Store.castAdFilter)
                spec != null && (spec.headers.keys.any { !it.equals("User-Agent", true) }) -> LanServer.proxyUrl(this, spec.uri, spec.headers)
                spec != null -> spec.uri
                else -> { Toast.makeText(this, "地址还在解析，稍后再投", Toast.LENGTH_SHORT).show(); return }
            }
        } catch (e: Exception) { Toast.makeText(this, e.message ?: "投屏失败", Toast.LENGTH_SHORT).show(); return }
        val startAt = engine?.position ?: 0L
        engine?.pause()
        // 5.8.0：外挂字幕跟着投过去（带上调过的偏移）
        val subs = subCues.value.takeIf { it.isNotEmpty() }?.let { c ->
            runCatching { com.ggaag.filmbox.cast.Caster.SubUrls(LanServer.textUrl(this, Subtitles.toSrt(c, subOffset.longValue), "srt"), LanServer.textUrl(this, Subtitles.toVtt(c, subOffset.longValue), "vtt")) }.getOrNull()
        }
        LanServer.caption = subs?.srt
        castDevice.value = d; castPlaying.value = true
        castJob?.cancel()
        castJob = lifecycleScope.launch {
            try {
                Caster.play(this@PlayerActivity, d, url, title.value, startAt, subs, PlayQueue.isLive)
                Toast.makeText(this@PlayerActivity, "已投屏到 ${d.name}" + if (subs != null) "（字幕一起投过去了）" else "", Toast.LENGTH_SHORT).show()
                // 5.7.0：等电视真正开播（状态 PLAYING 且拿到时长）再跳到续播位置。原来固定等 2.5 秒就 seek，
                // 电视还在缓冲开头时收到 seek，不少机型音频跳过去了、视频没跳，就是音画不同步
                if (startAt > 5000 && !Caster.seeksOnLoad(d)) {
                    val until = System.currentTimeMillis() + 20_000
                    while (System.currentTimeMillis() < until) {
                        val st = Caster.state(this@PlayerActivity, d); val du = Caster.position(this@PlayerActivity, d)?.second ?: 0
                        if ((st == CastState.PLAYING || st == CastState.UNKNOWN) && du > 0) break
                        delay(700)
                    }
                    delay(800); runCatching { Caster.seek(this@PlayerActivity, d, startAt) }
                }
                castVolume.value = Caster.volume(this@PlayerActivity, d)
                var everPlaying = false; var lastPos = 0L; var tick = 0
                while (true) {
                    Caster.position(this@PlayerActivity, d)?.let { (p, du) -> if (du > 0) { pos.longValue = p; dur.longValue = du; lastPos = p } }
                    // 每 2 秒同步一次电视端状态：电视遥控器暂停/播放也能反映到手机上；播完自动投下一集
                    if (tick++ % 2 == 0) when (Caster.state(this@PlayerActivity, d)) {
                        CastState.PLAYING -> { everPlaying = true; castPlaying.value = true }
                        CastState.PAUSED -> castPlaying.value = false
                        CastState.STOPPED -> if (everPlaying) {
                            val total = dur.longValue
                            val ended = total > 0 && lastPos > total - 20_000
                            if (ended && Store.autoNext && index.intValue < PlayQueue.items.size - 1) {
                                Toast.makeText(this@PlayerActivity, "播完了，投下一集", Toast.LENGTH_SHORT).show()
                                playIndex(index.intValue + 1, 0); delay(600); waitSpecThenCast(d); return@launch
                            }
                            castPlaying.value = false; everPlaying = false
                        }
                        else -> {}
                    }
                    delay(1000)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) {
                Toast.makeText(this@PlayerActivity, "投屏失败：${e.message}", Toast.LENGTH_LONG).show()
                castDevice.value = null; engine?.play()
            }
        }
    }
    internal fun stopCast() {
        val d = castDevice.value ?: return
        val p = pos.longValue
        castJob?.cancel(); castDevice.value = null
        lifecycleScope.launch { Caster.stop(this@PlayerActivity, d) }; LanServer.caption = null
        engine?.seekTo(p); engine?.play()
    }
    internal fun castToggle() {
        val d = castDevice.value ?: return
        val playNow = !castPlaying.value
        castPlaying.value = playNow
        lifecycleScope.launch { runCatching { if (playNow) Caster.resume(this@PlayerActivity, d) else Caster.pause(this@PlayerActivity, d) } }
    }
    /** 5.8.0 进度接力：把当前播放（集数、位置、线路）发给配对的设备，对方接着放，本机暂停 */
    internal fun handoffTo(p: com.ggaag.filmbox.data.DeviceLink.Peer) {
        val item = currentItem() ?: return
        if (item.url.startsWith("vault://")) { Toast.makeText(this, "私密空间的视频不能接力", Toast.LENGTH_SHORT).show(); return }
        val at = if (castDevice.value != null) pos.longValue else engine?.position ?: pos.longValue
        val H = com.ggaag.filmbox.data.DeviceLink.Handoff
        val payload = try {
            val v = PlayQueue.vod
            if (v != null && !PlayQueue.isLive) H.vod(v, PlayQueue.site, PlayQueue.line, PlayQueue.lineName, PlayQueue.items.map { it.title to it.online.ifBlank { it.url } }, index.intValue, at)
            else {
                val spec = currentSpec ?: run { Toast.makeText(this, "地址还在解析，稍后再试", Toast.LENGTH_SHORT).show(); return }
                val u = when {
                    spec.uri.startsWith("content://") || spec.uri.startsWith("file://") || spec.uri.startsWith("/") ->
                        LanServer.urlFor(this, if (spec.uri.startsWith("/")) Uri.fromFile(java.io.File(spec.uri)) else Uri.parse(spec.uri), item.localName.ifBlank { item.title })
                    else -> spec.uri
                }
                H.url(title.value, u, spec.headers, if (PlayQueue.isLive) 0 else at, PlayQueue.isLive)
            }
        } catch (e: Exception) { Toast.makeText(this, e.message ?: "接力失败", Toast.LENGTH_SHORT).show(); return }
        lifecycleScope.launch {
            runCatching { com.ggaag.filmbox.data.DeviceLink.sendHandoff(p, payload) }
                .onSuccess { msg -> if (castDevice.value == null) engine?.pause(); saveProgress(); Toast.makeText(this@PlayerActivity, msg, Toast.LENGTH_LONG).show() }
                .onFailure { Toast.makeText(this@PlayerActivity, "接力失败：${it.message}", Toast.LENGTH_LONG).show() }
        }
    }

    internal val castVolume = mutableStateOf<Int?>(null)
    internal fun castVolumeBy(delta: Int) {
        val d = castDevice.value ?: return
        val v = ((castVolume.value ?: 20) + delta).coerceIn(0, 100); castVolume.value = v
        flash("电视音量 $v", 800)
        lifecycleScope.launch { Caster.setVolume(this@PlayerActivity, d, v) }
    }
    /** 5.7.0：音画校正。电视端原地重新 seek 一次，解码器会按新位置重新对齐音视频 */
    internal fun castResync() {
        val d = castDevice.value ?: return
        lifecycleScope.launch {
            val p = Caster.position(this@PlayerActivity, d)?.first ?: pos.longValue
            runCatching { Caster.seek(this@PlayerActivity, d, (p - 1000).coerceAtLeast(0)) }
            flash("已校正音画", 900)
        }
    }
    internal fun castSeek(ms: Long) { val d = castDevice.value ?: return; pos.longValue = ms; lifecycleScope.launch { runCatching { Caster.seek(this@PlayerActivity, d, ms) } } }

    internal fun setBrightness(b: Float) { window.attributes = window.attributes.apply { screenBrightness = b }; Store.playerBrightness = b }

    internal var vrSaved = false
    /** 分辨率像 VR 时给的一键候选（5.2.0） */
    internal val vrSuggest = mutableStateOf<List<VrConfig>>(emptyList())
    internal var vrName = ""
    internal fun applyVr(n: VrConfig, save: Boolean) {
        val c = n.copy(glasses = n.glasses || (n.isVr && Store.vrGlasses))
        vr.value = c; renderer?.config = c; needRecenter = true; updateSensor(); glView?.requestRender()
        if (save) saveVr(c)
    }
    internal fun vrKey(item: PlayQueue.Item): String = PlayQueue.vod?.let { "v|${it.siteKey}|${it.id}|${PlayQueue.line}" } ?: "v|${item.url}"
    internal fun saveVr(n: VrConfig) {
        val item = currentItem() ?: return
        if (item.url.startsWith("vault://")) Vault.setVrMode(item.url.removePrefix("vault://"), n.encode())
        else Store.setVrMode(vrKey(item), n.encode())
        vrSaved = true
    }

    /** 内核记忆按“线路”记：同一部剧同一条线路编码一般一致 */
    internal fun engineKey(item: PlayQueue.Item): String = PlayQueue.vod?.let { "e|${it.siteKey}|${it.id}|${PlayQueue.line}" } ?: "e|${item.url}"

    /** forceVlc = null 时自动：设置里选了 VLC，或这个视频之前 Exo 解不了 */
    internal fun playIndex(i: Int, start: Long, forceVlcArg: Boolean? = null) {
        val item = PlayQueue.items.getOrNull(i) ?: return
        saveProgress()
        val forceVlc = Vlc.available && (forceVlcArg ?: (Store.defaultEngine == 1 || Store.preferVlc(engineKey(item))))
        if (forceVlcArg == false) Store.setPreferVlc(engineKey(item), false)
        outroDone = -1; currentSpec = null
        if (i != index.intValue) { subCues.value = emptyList(); subName.value = ""; extSubText.value = null }
        embSubText.value = null; everPlayed = false; stallSince = 0
        index.intValue = i; title.value = buildTitle(item); error.value = null; buffering.value = true; status.value = "正在解析…"
        PlayQueue.vod?.let { v -> Store.markWatched(v.siteKey, v.id, item.key.ifBlank { item.online.ifBlank { item.url } }) }
        loadDanmaku(i)
        triedVlc = forceVlc
        // 加密视频：禁止截屏录屏，最近任务里也看不到画面
        if (item.url.startsWith("vault://")) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (engine == null || forceVlc != engine.isVlc) createEngine(forceVlc)
        // VR 模式：先用该视频记住的 → 再按文件名/片名猜 → 播起来后再按视频自带元数据补
        run {
            val saved = if (item.url.startsWith("vault://")) Vault.items.value.firstOrNull { "vault://${it.id}" == item.url }?.vrMode
                else Store.vrMode(vrKey(item))
            vrSaved = saved != null
            val guessName = if (PlayQueue.isLocal) item.localName.ifBlank { item.title } else "${PlayQueue.vod?.name ?: ""} ${item.title}"
            vrName = guessName; vrSuggest.value = emptyList()
            val g = VrConfig.decode(saved) ?: VrConfig.guess(guessName).let { if (it.isVr) it.copy(glasses = Store.vrGlasses) else it }
            vr.value = g
            renderer?.config = vr.value; needRecenter = true; updateSensor()
        }
        loadJob?.cancel()
        if (PlayQueue.isLive) { liveLine = 0; liveRetries.clear(); liveRaced = false; loadJob = lifecycleScope.launch { playLive(item) }; return }
        loadJob = lifecycleScope.launch {
            var startAt = start
            val mem = memKey(item)
            if (startAt <= 0 && Store.resumeEnabled) {
                val saved = Store.position(mem)
                if (saved > 0) { startAt = saved; Toast.makeText(this@PlayerActivity, "已为你续播到 ${fmt(saved)}", Toast.LENGTH_SHORT).show() }
            }
            val intro = Store.skipIntro(skipKey(item))
            if (intro > 0 && startAt < intro) { startAt = intro; Toast.makeText(this@PlayerActivity, "已跳过片头", Toast.LENGTH_SHORT).show() }
            // 已下载的集：本地文件被删了就回退在线地址
            var it2 = item
            if (item.isDownloaded && runCatching { !java.io.File(Uri.parse(item.url).path!!).exists() }.getOrDefault(true)) {
                it2 = item.copy(url = item.online, needsResolve = true, online = "")
                PlayQueue.items = PlayQueue.items.toMutableList().also { l -> l[i] = it2 }
            }
            if (it2.isDownloaded) status.value = "播放已下载文件…"
            val spec = if (it2.needsResolve) {
                if (PlayResolver.needsVipParse(it2.url, PlayQueue.lineName)) status.value = "正在用解析接口解析「${PlayQueue.lineName}」线路…"
                val t = runCatching { PlayResolver.resolve(this@PlayerActivity, it2.url, PlayQueue.site, PlayQueue.lineName) }.getOrNull()
                if (t == null) { if (!refreshFromSource(i, startAt) && !autoSwitchSource(startAt)) error.value = "地址解析失败"; return@launch }
                MediaSpec(t.url, t.headers, it2.title)
            } else {
                // 直接地址：抖音 / B 站的 CDN 要带 Referer（5.4.0）
                val host = runCatching { android.net.Uri.parse(it2.url).host }.getOrNull()
                val hd = pendingHeaders?.also { pendingHeaders = null } ?: when { com.ggaag.filmbox.data.LinkParse.needsDyReferer(host) -> com.ggaag.filmbox.data.LinkParse.dyHeaders
                    com.ggaag.filmbox.data.Shorts.needsReferer(host) -> com.ggaag.filmbox.data.Shorts.headers; else -> emptyMap() }
                MediaSpec(it2.url, hd, it2.title)
            }
            status.value = "正在缓冲…"
            currentSpec = spec; currentStart = startAt
            engine?.load(spec, startAt); engine?.setSpeed(speed.floatValue)
            // 预解析下一集，连播时直接开播
            PlayQueue.items.getOrNull(i + 1)?.takeIf { it.needsResolve }?.let { nx ->
                kotlinx.coroutines.delay(8000)
                runCatching { PlayResolver.prefetch(nx.url, PlayQueue.site, PlayQueue.lineName) }
            }
        }
    }
    internal var currentSpec: MediaSpec? = null
    internal val switchedFor = HashSet<String>()

    // ---------------- 直播
    internal var liveLine by mutableIntStateOf(0)
    internal var liveOkMarked = false
    /** 这个台已经抢先连过了（只在刚换台时抢一次） */
    internal var liveRaced = false
    /** 断流重连：同一条线路/同一个房间，30 秒内最多重连 3 次（平台房间会重新取签名地址），超过再换线路或报错 */
    internal val liveRetries = ArrayDeque<Long>()
    internal fun liveReconnect(why: String): Boolean {
        val item = currentItem() ?: return false
        val now = System.currentTimeMillis()
        while (liveRetries.isNotEmpty() && now - liveRetries.first() > 30_000) liveRetries.removeFirst()
        if (liveRetries.size >= 3) { liveRetries.clear(); return false }
        liveRetries.addLast(now)
        status.value = "$why，正在重连…"; error.value = null; buffering.value = true
        loadJob?.cancel(); loadJob = lifecycleScope.launch { kotlinx.coroutines.delay(600); playLive(item) }
        return true
    }
    /** 直播：电视台按线路顺序播（放不了 onError 里换下一条）；平台房间每次现取地址 */
    internal suspend fun playLive(item: PlayQueue.Item) {
        liveOkMarked = false; wasPlayingLive = false
        if (item.live == "tv") { com.ggaag.filmbox.data.Live.addRecent(item.key); loadLiveEpg(item) }
        val spec = if (item.live == "tv") {
            // 刚换到这个台：前两条线路同时连，先返回数据的那条先播（重连、手动换线路时不抢）
            if (!liveRaced && liveLine == 0 && item.lines.size >= 2) {
                liveRaced = true
                status.value = "正在同时连接 2 条线路…"
                com.ggaag.filmbox.data.Live.race(item.lines.take(2))?.let { liveLine = it }
                if (currentItem() !== item) return
            }
            val u = item.lines.getOrNull(liveLine) ?: item.url
            status.value = if (item.lines.size > 1) "线路 ${liveLine + 1}/${item.lines.size}，正在连接…" else "正在连接…"
            val (url, h) = com.ggaag.filmbox.data.Live.split(u)
            MediaSpec(url, h, item.title)
        } else {
            status.value = "正在获取直播地址…"
            val p = runCatching { com.ggaag.filmbox.data.LivePlatform.resolve(item.live, item.url, liveQn()) }
                .getOrElse { error.value = it.message ?: "获取直播地址失败"; buffering.value = false; return }
            MediaSpec(p.url, p.headers, item.title)
        }
        currentSpec = spec; currentStart = 0
        engine?.load(spec, 0)
    }
    // 节目单：顶栏副标题和换台浮层里显示「正在播 / 下一档」
    internal val liveEpg = mutableStateOf<Pair<com.ggaag.filmbox.data.Epg.Prog?, com.ggaag.filmbox.data.Epg.Prog?>?>(null)
    internal var epgJob: Job? = null
    internal fun loadLiveEpg(item: PlayQueue.Item) {
        liveEpg.value = com.ggaag.filmbox.data.Epg.cached(item.key)?.let { com.ggaag.filmbox.data.Epg.nowNext(it) }
        epgJob?.cancel(); epgJob = lifecycleScope.launch {
            val l = com.ggaag.filmbox.data.Epg.today(item.key)
            if (currentItem() === item) liveEpg.value = com.ggaag.filmbox.data.Epg.nowNext(l).takeIf { it.first != null || it.second != null }
        }
    }
    internal fun epgLine(): String? = liveEpg.value?.let { (now, next) ->
        listOfNotNull(now?.let { "正在播：${it.title}" }, next?.let { "${com.ggaag.filmbox.data.Epg.hm(it.start)} ${it.title}" }).joinToString("  ·  ").ifBlank { null }
    }

    // 换台浮层（遥控器上下键 / 数字键换台时显示台号、台名、节目）
    internal val osd = mutableStateOf<String?>(null)
    internal var osdJob: Job? = null
    internal fun showOsd(i: Int) {
        val it = PlayQueue.items.getOrNull(i) ?: return
        osd.value = "${i + 1}  ${it.title}"; osdJob?.cancel(); osdJob = lifecycleScope.launch { delay(4000); osd.value = null }
    }
    internal fun liveSwitch(i: Int) {
        val n = PlayQueue.items.size; if (n == 0) return
        val k = ((i % n) + n) % n
        playIndex(k, 0); showOsd(k)
    }
    // 数字键选台：按完 1.5 秒内没有新数字就跳
    internal var digitBuf = ""
    internal var digitJob: Job? = null
    internal fun digit(d: Int) {
        digitBuf = (digitBuf + d).takeLast(4)
        osd.value = "选台  $digitBuf"; osdJob?.cancel()
        digitJob?.cancel(); digitJob = lifecycleScope.launch {
            delay(1500)
            val n = digitBuf.toIntOrNull() ?: 0; digitBuf = ""
            if (n in 1..PlayQueue.items.size) liveSwitch(n - 1) else { osd.value = "没有第 $n 个台"; delay(1500); osd.value = null }
        }
    }

    // 卡顿自动降级：平台直播 60 秒内卡 3 次就降一档画质；电视台换下一条线路
    internal var liveQnDown = 0
    internal val stalls = ArrayDeque<Long>()
    internal var wasPlayingLive = false
    internal fun liveQn() = (com.ggaag.filmbox.data.LivePlatform.quality + liveQnDown).coerceAtMost(2)
    internal fun onLiveStall() {
        val now = System.currentTimeMillis()
        stalls.addLast(now); while (stalls.isNotEmpty() && now - stalls.first() > 60_000) stalls.removeFirst()
        if (stalls.size < 3) return
        stalls.clear()
        val item = currentItem() ?: return
        if (item.live == "tv") { if (item.lines.size > 1) liveNextLine("卡顿太多", manual = true) }
        else if (item.live == "huya" || item.live == "douyu") {
            if (liveQn() >= 2) return
            liveQnDown++
            flash("网络不稳，已自动降到「${com.ggaag.filmbox.data.LivePlatform.QUALITY[liveQn()]}」", 2500)
            loadJob?.cancel(); loadJob = lifecycleScope.launch { playLive(item) }
        }
    }

    /** 直播放不了：电视台换下一条线路；都不行才报错 */
    internal fun liveNextLine(msg: String, manual: Boolean = false): Boolean {
        val item = currentItem() ?: return false
        if (item.live != "tv" || item.lines.size < 2) return false
        if (!manual) item.lines.getOrNull(liveLine)?.let { com.ggaag.filmbox.data.Live.markBad(it) }
        if (liveLine + 1 >= item.lines.size) { if (!manual) return false; liveLine = -1 }
        liveLine++; liveRetries.clear()
        flash(if (manual) "换到线路 ${liveLine + 1}/${item.lines.size}" else "线路 $liveLine 放不了，换线路 ${liveLine + 1}")
        error.value = null; buffering.value = true
        loadJob?.cancel(); loadJob = lifecycleScope.launch { playLive(item) }
        return true
    }

    /** 当前片源这一集放不了：去其它片源找同名同集，找到就从当前进度接着播 */
    internal fun autoSwitchSource(fromPos: Long): Boolean {
        val v = PlayQueue.vod ?: return false
        val item = currentItem() ?: return false
        if (PlayQueue.isLocal || Store.enabledSources().size < 2 || !switchedFor.add("${v.name}|${item.title}")) return false
        error.value = null; buffering.value = true; status.value = "这个片源放不了，正在其它片源找「${item.title}」…"
        lifecycleScope.launch {
            val others = Store.enabledSources().filter { it.key != v.siteKey }
            val cands = ArrayList<Vod>()
            kotlinx.coroutines.withTimeoutOrNull(15_000) {
                CmsApi.searchAll(v.name, others).collect { r -> r.list.filter { CmsApi.normName(it.name) == CmsApi.normName(v.name) }.forEach { cands += it } }
            }
            for (c0 in cands.sortedByDescending { SourceHealth.score(it.siteKey) }) {
                val site = Store.source(c0.siteKey) ?: continue
                val c = if (c0.playUrl.isBlank()) runCatching { CmsApi.detail(site, c0.id) }.getOrNull() ?: continue else c0
                val lines = CmsApi.parseLines(c)
                var li = -1; var ei = -1
                for ((k, l) in lines.withIndex()) {
                    val e = l.episodes.indexOfFirst { it.name == item.title }
                    if (e >= 0) { li = k; ei = e; break }
                }
                if (li < 0 && item.ep >= 0) lines.withIndex().firstOrNull { it.value.episodes.size == PlayQueue.items.size }?.let { li = it.index; ei = item.ep }
                if (li < 0 || ei !in lines[li].episodes.indices) continue
                val eps = lines[li].episodes
                PlayQueue.online(c.copy(siteKey = site.key, siteName = site.name), site, li, eps.map { it.name to it.url }, ei, fromPos, lines[li].from)
                refreshed.clear()
                Toast.makeText(this@PlayerActivity, "已切换到「${site.name}」接着播", Toast.LENGTH_SHORT).show()
                playIndex(ei, fromPos)
                return@launch
            }
            buffering.value = false
            error.value = "其它片源里也没找到能播的「${item.title}」"
        }
        return true
    }
    internal var currentStart = 0L
    internal val refreshed = HashSet<Int>()

    // ---------------- 弹幕
    internal var danmuView: DanmakuView? = null
    internal val dmStatus = mutableStateOf("")
    internal val dmCount = mutableIntStateOf(0)
    internal val dmOn = mutableStateOf(Danmaku.enabled)
    internal var dmJob: kotlinx.coroutines.Job? = null
    internal var dmLoadedFor = ""
    internal var dmRaw: List<com.ggaag.filmbox.data.Dm> = emptyList()

    /** 弹幕绑定/偏移按「这部剧」记：在线 = 片源+影片，本地 = 文件名去掉集数 */
    internal fun dmKey(item: PlayQueue.Item): String = PlayQueue.vod?.let { "o|${it.siteKey}|${it.id}" }
        ?: ("l|" + item.localName.ifBlank { item.title }.substringBeforeLast('.').replace(Regex("""[Ss]\d{1,2}[Ee]\d{1,4}|[Ee][Pp]?\d{1,4}|\d+"""), "#"))

    internal val dmMatch = mutableStateOf<Danmaku.Match?>(null)
    internal class DmArgs(val name: String, val idx: Int, val series: Boolean, val raw: String?)
    internal fun dmArgs(i: Int, item: PlayQueue.Item): DmArgs {
        val v = PlayQueue.vod
        return if (v != null) DmArgs(v.name, item.ep.takeIf { it >= 0 } ?: i, PlayQueue.items.size > 1 || Danmaku.epNumber(item.title) != null, null)
        else DmArgs(item.title, i, true, item.localName.ifBlank { item.title }.substringBeforeLast('.'))
    }
    internal fun dmNum(): Int? = PlayQueue.items.getOrNull(index.intValue)?.let { val a = dmArgs(index.intValue, it); Danmaku.numberOf(it.title, a.idx, a.series, a.raw) }

    internal fun loadDanmaku(i: Int, force: Boolean = false) {
        val item = PlayQueue.items.getOrNull(i) ?: return
        val tag = "$i|${item.url}"
        if (!force && tag == dmLoadedFor) return
        dmLoadedFor = tag
        dmJob?.cancel(); dmRaw = emptyList(); dmMatch.value = null; danmuView?.setData(emptyList()); dmCount.intValue = 0
        if (!Danmaku.enabled) { dmStatus.value = "弹幕已关闭"; return }
        if (item.url.startsWith("vault://")) { dmStatus.value = "私密空间不加载弹幕"; return }
        if (PlayQueue.isLive) {
            danmuView?.clearLive()
            if (!com.ggaag.filmbox.data.LiveDanmaku.supported(item.live)) { dmStatus.value = if (item.live == "tv") "电视直播没有弹幕" else "这个平台暂不支持弹幕"; return }
            dmStatus.value = "正在连接直播弹幕…"
            dmJob = com.ggaag.filmbox.data.LiveDanmaku.connect(lifecycleScope, item.live, item.url, { st -> runOnUiThread { dmStatus.value = st + if (item.live == "bili") "（B 站不登录只推送少量弹幕）" else "" } }) { text ->
                val d = com.ggaag.filmbox.data.Dm(0, 1, 0xFFFFFF, text)
                if (Danmaku.filter(listOf(d)).isNotEmpty()) runOnUiThread { danmuView?.push(d); dmCount.intValue++ }
            }
            return
        }
        val key = dmKey(item)
        danmuView?.offsetMs = Danmaku.offset(key)
        dmStatus.value = "正在匹配弹幕…"
        dmJob = lifecycleScope.launch {
            try {
                val v = PlayQueue.vod
                val a = dmArgs(i, item)
                val bases = Danmaku.basesFor(key)
                var lastErr: String? = null
                for ((bi, base) in bases.withIndex()) {
                    Danmaku.cur = base
                    val tagSrc = if (bi == 0) "" else "（备用源${if (bases.size > 2) bi.toString() else ""}）"
                    if (bi > 0) dmStatus.value = "主源失败，正在尝试备用源…"
                    try {
                        val found = Danmaku.findEpisode(key, a.name, item.title, a.idx, a.series, a.raw, v?.year?.take(4)?.toIntOrNull(), total = if (v != null && PlayQueue.items.size > 1) PlayQueue.items.size else null)
                        if (found == null) { lastErr = "没匹配到弹幕"; continue }
                        val label = "${Danmaku.parseAnimeTitle(found.animeTitle).first} · ${found.epTitle}"
                        dmStatus.value = "正在加载：$label$tagSrc"
                        val list = Danmaku.comments(found.epId)
                        if (list.isEmpty() && bi < bases.size - 1) { lastErr = "这集没有弹幕"; continue }
                        dmMatch.value = found
                        dmRaw = list
                        val shown = Danmaku.filter(list)
                        danmuView?.setData(shown); dmCount.intValue = shown.size
                        dmStatus.value = (if (found.sure) "" else "⚠ 集数可能对不上 · ") + "$label · ${shown.size} 条$tagSrc"
                        return@launch
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e
                    } catch (e: Exception) { lastErr = e.message }
                }
                Danmaku.cur = ""
                dmStatus.value = if (lastErr == "没匹配到弹幕") "没匹配到弹幕，可以在弹幕设置 →「匹配」里手动搜索" else "弹幕加载失败：$lastErr"
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { dmStatus.value = "弹幕加载失败：${e.message}" }
        }
    }

    /**
     * 片源地址失效时，结合采集接口重新拉一次这部剧的最新数据（片源经常更新播放地址/域名），
     * 按线路名 + 集名找回当前这集，用新地址重播。每集只重试一次。
     */
    internal fun refreshFromSource(i: Int, pos: Long): Boolean {
        val v = PlayQueue.vod ?: return false
        val site = PlayQueue.site ?: return false
        val item = PlayQueue.items.getOrNull(i) ?: return false
        if (item.isDownloaded || !refreshed.add(i)) return false
        status.value = "地址失效，正在从片源获取最新地址…"; error.value = null; buffering.value = true
        lifecycleScope.launch {
            val nv = runCatching { CmsApi.detail(site, v.id) }.getOrNull()
            val lines = nv?.let { CmsApi.parseLines(it) }.orEmpty()
            val li = lines.indexOfFirst { it.from == PlayQueue.lineName }.takeIf { it >= 0 } ?: PlayQueue.line.takeIf { it < lines.size }
            val eps = li?.let { lines[it].episodes }.orEmpty()
            val ne = eps.getOrNull(item.ep.takeIf { it >= 0 } ?: i)?.takeIf { it.name == item.title } ?: eps.firstOrNull { it.name == item.title }
            if (nv == null || li == null || ne == null) { buffering.value = false; error.value = "地址失效，片源里也没找到这一集，可以换线路或换源"; return@launch }
            // 整条线路一起更新（新集数也一起补上），已下载的集保持本地播放
            val old = PlayQueue.items
            PlayQueue.vod = nv.copy(siteKey = v.siteKey, siteName = v.siteName); PlayQueue.line = li; PlayQueue.lineName = lines[li].from
            PlayQueue.items = eps.mapIndexed { k, e -> old.firstOrNull { o -> o.isDownloaded && o.title == e.name } ?: PlayQueue.withLocal(PlayQueue.Item(e.name, e.url, true, key = e.url, ep = k)) }
            val ni = PlayQueue.items.indexOfFirst { it.title == item.title }.coerceAtLeast(0)
            if (ne.url == item.url) { buffering.value = false; error.value = "片源地址没有变化，这条线路可能暂时失效，可以换线路或换源"; return@launch }
            Toast.makeText(this@PlayerActivity, "已从片源更新到最新地址", Toast.LENGTH_SHORT).show()
            refreshed.add(ni); playIndex(ni, pos)
        }
        return true
    }

    internal fun buildTitle(item: PlayQueue.Item) = PlayQueue.vod?.let { "${it.name}  ${item.title}" } ?: item.title

    internal fun memKey(item: PlayQueue.Item): String = PlayQueue.vod?.let { "o|${it.siteKey}|${it.id}|${item.key.ifBlank { item.url }}" } ?: "l|${item.url}"

    /** 5.8.0：被接力替换掉的旧播放页，不再写进度（PlayQueue 已经换成新内容了） */
    @Volatile internal var detached = false
    internal fun saveProgress() {
        if (PlayQueue.isLive || detached) return
        val e = engine ?: return
        val item = currentItem() ?: return
        if (e.position <= 0 || currentSpec == null) return
        Store.savePosition(memKey(item), e.position, e.duration)
        val v = PlayQueue.vod ?: return
        Store.saveHistory(HistoryItem(v.siteKey, v.id, v.name, v.pic, PlayQueue.line, item.ep.takeIf { it >= 0 } ?: index.intValue, item.title, e.position, e.duration, System.currentTimeMillis()))
    }

    // ---------------- EngineListener
    override fun onState(buffering: Boolean, playing: Boolean, ended: Boolean) = runOnUiThread {
        // 投屏中手机端不出声不播放
        if (playing && castDevice.value != null) { engine?.pause(); return@runOnUiThread }
        this.buffering.value = buffering; this.playing.value = playing
        if (playing) { error.value = null; everPlayed = true }
        if (PlayQueue.isLive) {
            if (buffering && wasPlayingLive) onLiveStall()
            wasPlayingLive = playing
        }
        if (playing && PlayQueue.isLive && !liveOkMarked) { liveOkMarked = true; currentItem()?.lines?.getOrNull(liveLine)?.let { com.ggaag.filmbox.data.Live.markOk(it) } }
        if (ended && PlayQueue.isLive) { liveReconnect("直播流断了"); return@runOnUiThread }
        if (ended) {
            currentItem()?.let { Store.clearPosition(memKey(it)) }
            if (sleepEndOfEp.value) { sleepEndOfEp.value = false; sleepNow("⏰ 本集已播完，定时关闭"); return@runOnUiThread }
            if (Store.autoNext && index.intValue < PlayQueue.items.size - 1) playIndex(index.intValue + 1, 0)
        }
        if (inPip.value) updatePipParams()
    }
    override fun onVideoSize(w: Int, h: Int) = runOnUiThread {
        val first = videoW.intValue != w || videoH.intValue != h
        videoW.intValue = w; videoH.intValue = h; renderer?.videoW = w; renderer?.videoH = h; glView?.requestRender()
        if (Store.rotateMode == 0) applyOrientation()
        // 分辨率像 VR（2:1 / 1:1 且很宽）：名字里有 VR 线索就直接用最可能的，否则弹一排一键选择
        if (first && !vrSaved && !vr.value.isVr) {
            val cands = VrConfig.bySize(w, h, vrName)
            if (cands.isNotEmpty()) {
                if (VrConfig.hasVrHint(vrName)) {
                    applyVr(cands[0], save = false)
                    Toast.makeText(this, "已按分辨率识别为 ${VrConfig.shortLabel(cands[0])}，不对可在右上角「VR」里改", Toast.LENGTH_LONG).show()
                } else vrSuggest.value = cands
            }
        }
    }
    override fun onError(msg: String, fallback: Boolean) = runOnUiThread {
        val spec = currentSpec
        // 直播：解码 / 封装不支持先换 VLC（软解兜底），网络问题再重连、换线路
        if (PlayQueue.isLive && fallback && Vlc.available && !triedVlc && engine is ExoEngine && spec != null) {
            triedVlc = true
            Toast.makeText(this, "$msg，已自动切换 VLC 内核", Toast.LENGTH_SHORT).show()
            createEngine(true); engine?.load(spec, 0); return@runOnUiThread
        }
        if (PlayQueue.isLive && (liveReconnect(msg) || liveNextLine(msg))) return@runOnUiThread
        if (fallback && Vlc.available && !triedVlc && engine is ExoEngine && spec != null) {
            triedVlc = true
            val p = engine?.position ?: 0L
            currentItem()?.let { Store.setPreferVlc(engineKey(it), true) }
            Toast.makeText(this, "$msg，已自动切换 VLC 内核", Toast.LENGTH_SHORT).show()
            createEngine(true); engine?.load(spec, if (p > 0) p else currentStart); engine?.setSpeed(speed.floatValue)
        } else if (!refreshFromSource(index.intValue, engine?.position?.takeIf { it > 0 } ?: currentStart) &&
            !autoSwitchSource(engine?.position?.takeIf { it > 0 } ?: currentStart)) {
            error.value = if (engine.isVlc) "$msg\n可在「更多」里关闭 VLC 硬件加速，或换 Exo 内核再试" else msg
            buffering.value = false
        }
    }
    override fun onInfo(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    override fun onCues(text: String?) = runOnUiThread { embSubText.value = if (subCues.value.isEmpty()) text else null }
    override fun onTracks() = runOnUiThread { tracksVer.intValue++; applyRememberedAudio() }
    override fun onVrMeta(spherical: Boolean, stereo: Int) = runOnUiThread {
        // 用户手动设过的不覆盖；文件名已经识别出全景的也不覆盖（文件名信息通常更细，比如 180 / 鱼眼）
        if (vrSaved) return@runOnUiThread
        val c = vr.value
        val st = when (stereo) { androidx.media3.common.C.STEREO_MODE_LEFT_RIGHT -> StereoLayout.SBS; androidx.media3.common.C.STEREO_MODE_TOP_BOTTOM -> StereoLayout.TB; else -> null }
        val n = c.copy(
            projection = if (spherical && c.projection == Projection.FLAT) Projection.SPHERE360 else c.projection,
            stereo = if (c.stereo == StereoLayout.MONO && st != null) st else c.stereo)
        if (n != c) {
            vrSuggest.value = emptyList()
            vr.value = n.copy(glasses = n.glasses || Store.vrGlasses); renderer?.config = vr.value; updateSensor()
            Toast.makeText(this, "已按视频信息识别为 ${n.projection.label} · ${n.stereo.label}", Toast.LENGTH_SHORT).show()
        }
    }


    internal fun attachSurface(s: Surface?, w: Int, h: Int) {
        currentSurface = s; surfaceW = w; surfaceH = h
        engine?.setSurface(s, w, h)
    }

    override fun onResume() { super.onResume(); isPausedUi = false; updateSensor(); stopBg() }
    override fun onPause() {
        super.onPause(); saveProgress()
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode) return
        isPausedUi = true; updateSensor()
        // 后台播放：离开前台前先起前台服务（此时还算前台，系统允许）
        if (Store.bgAudio && canBackground() && engine?.isPlaying == true && !isFinishing) startBg()
    }
    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT >= 24 && isInPictureInPictureMode) return
        if (wasInPip) { wasInPip = false; closedPip(); return }
        if (!bgServiceOn) engine?.pause()
    }
    /** 定时关闭到点：暂停；如果是在后台/小窗里放着，顺便关掉后台播放和播放页，省电 */
    internal fun sleepNow(msg: String) {
        engine?.pause(); saveProgress()
        val foreground = lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) && !inPip.value
        if (foreground) flash(msg) else { stopBg(); finish() }
    }

    // ---------------- 屏幕方向 / 旋转
    internal val rotateNames = listOf("自动", "横屏", "竖屏", "重力")
    internal val rotateMode = mutableIntStateOf(Store.rotateMode)
    internal fun applyOrientation() {
        if (com.ggaag.filmbox.ui.isTv(this)) return            // 电视不转
        requestedOrientation = when (rotateMode.intValue) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            3 -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            else -> if (videoH.intValue > videoW.intValue && videoW.intValue > 0) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
    }
    internal fun setRotate(m: Int) { rotateMode.intValue = m; Store.rotateMode = m; applyOrientation() }
    /** 顶栏旋转按钮：横竖屏直接互换（锁定在换过去的方向） */
    internal fun toggleRotate() {
        val portrait = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
        setRotate(if (portrait) 1 else 2); flash(if (portrait) "已切换到横屏" else "已切换到竖屏")
    }

    internal fun canBackground() = castDevice.value == null && currentItem()?.url?.startsWith("vault://") != true
    internal fun startBg() { bgServiceOn = true; PlaybackService.start(this) }
    internal fun stopBg() { if (bgServiceOn) { bgServiceOn = false; PlaybackService.stop(this) } }

    // ---------------- 后台播放 / 锁屏控制
    internal val bridge = object : PlaybackBridge {
        override val isPlaying get() = engine?.isPlaying == true
        override val position get() = engine?.position ?: 0L
        override val duration get() = engine?.duration ?: 0L
        override val title get() = this@PlayerActivity.title.value
        override val hasNext get() = index.intValue < PlayQueue.items.size - 1
        override fun play() { runOnUiThread { engine?.play() } }
        override fun pause() { runOnUiThread { engine?.pause() } }
        override fun next() { runOnUiThread { if (hasNext) playIndex(index.intValue + 1, 0) } }
        override fun prev() { runOnUiThread { if (index.intValue > 0) playIndex(index.intValue - 1, 0) } }
        override fun seekTo(ms: Long) { runOnUiThread { engine?.seekTo(ms) } }
    }

    // ---------------- 画中画
    internal val ACTION_PIP = "com.ggaag.filmbox.PIP"
    internal val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.getIntExtra("c", 0)) {
                1 -> if (engine?.isPlaying == true) engine?.pause() else engine?.play()
                2 -> engine?.let { it.seekTo((it.position - Store.seekStepSec * 1000L).coerceAtLeast(0)) }
                3 -> engine?.let { it.seekTo(it.position + Store.seekStepSec * 1000L) }
                4 -> if (index.intValue < PlayQueue.items.size - 1) playIndex(index.intValue + 1, 0)
            }
            updatePipParams()
        }
    }
    internal fun canPip(): Boolean = Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
        castDevice.value == null && currentItem()?.url?.startsWith("vault://") != true && !vr.value.isVr
    internal fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < 26) return null
        fun act(icon: Int, t: String, c: Int) = RemoteAction(AIcon.createWithResource(this, icon), t, t,
            PendingIntent.getBroadcast(this, c, Intent(ACTION_PIP).setPackage(packageName).putExtra("c", c), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        val w = videoW.intValue.coerceAtLeast(1); val h = videoH.intValue.coerceAtLeast(1)
        val r = (w.toFloat() / h).coerceIn(0.42f, 2.38f)
        val playing = engine?.isPlaying == true
        val acts = mutableListOf(
            act(android.R.drawable.ic_media_rew, "快退", 2),
            act(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, if (playing) "暂停" else "播放", 1),
            act(android.R.drawable.ic_media_ff, "快进", 3),
        )
        return PictureInPictureParams.Builder().setAspectRatio(Rational((r * 1000).toInt(), 1000)).setActions(acts).build()
    }
    internal fun updatePipParams() { if (Build.VERSION.SDK_INT >= 26 && inPip.value) runCatching { pipParams()?.let { setPictureInPictureParams(it) } } }
    fun enterPip(): Boolean {
        if (!canPip()) { Toast.makeText(this, if (Build.VERSION.SDK_INT < 26) "系统版本太低，不支持小窗播放（需要 Android 8.0+）" else "当前视频不支持小窗（投屏/VR/私密视频）", Toast.LENGTH_SHORT).show(); return false }
        return runCatching { enterPictureInPictureMode(pipParams()!!) }.getOrDefault(false)
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Store.autoPip && engine?.isPlaying == true && canPip() && !(Store.bgAudio && canBackground() && false)) enterPip()
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip.value = isInPictureInPictureMode
        if (isInPictureInPictureMode) { wasInPip = true; panelS.value = ""; showControlsS.value = false; danmuView?.visibility = android.view.View.GONE }
        else {
            danmuView?.visibility = android.view.View.VISIBLE
            // 小窗被关掉（而不是点回全屏）：此时 Activity 已不在前台
            if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) { wasInPip = false; closedPip() } else wasInPip = false
        }
    }
    internal var pipClosed = false
    internal fun closedPip() {
        if (pipClosed) return; pipClosed = true
        saveProgress()
        if (Store.bgAudio && canBackground() && engine?.isPlaying == true) { startBg(); pipClosed = false } else { engine?.pause(); finish() }
    }

    // ---------------- 截图（PixelCopy 读 SurfaceView，Android 7.0+）
    internal fun screenshot() {
        if (currentItem()?.url?.startsWith("vault://") == true) { flash("私密视频不能截图"); return }
        textureView?.takeIf { !vr.value.isVr && videoRotate.intValue != 0 }?.bitmap?.let { raw ->
            val bmp = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, android.graphics.Matrix().apply { postRotate(videoRotate.intValue.toFloat()) }, true)
            lifecycleScope.launch {
                val name = "影匣_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"
                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { saveImage(bmp, name) }.getOrNull() }
                flash(if (ok != null) "📷 已保存到 $ok" else "截图保存失败")
            }
            return
        }
        val v: SurfaceView? = if (vr.value.isVr) glView else videoView
        if (v == null || v.width <= 0 || Build.VERSION.SDK_INT < 24) { flash("当前不支持截图"); return }
        val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        runCatching {
            PixelCopy.request(v, bmp, { r ->
                if (r != PixelCopy.SUCCESS) { flash("截图失败（部分硬解视频不支持，可换 VLC 内核）"); return@request }
                lifecycleScope.launch {
                    val name = "影匣_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".jpg"
                    val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { saveImage(bmp, name) }.getOrNull() }
                    flash(if (ok != null) "📷 已保存到 $ok" else "截图保存失败")
                }
            }, android.os.Handler(mainLooper))
        }.onFailure { flash("截图失败：${it.message}") }
    }
    internal fun saveImage(bmp: Bitmap, name: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name); put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/影匣")
            }
            val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)!!
            contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            return "相册 Pictures/影匣"
        }
        val pub = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "影匣")
        val dir = if (runCatching { pub.mkdirs() || pub.isDirectory }.getOrDefault(false) && pub.canWrite()) pub else java.io.File(getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES), "")
        val f = java.io.File(dir, name)
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        runCatching { android.media.MediaScannerConnection.scanFile(this, arrayOf(f.absolutePath), arrayOf("image/jpeg"), null) }
        return f.parent ?: ""
    }

    /** 屏幕中间短暂提示 */
    internal fun flash(t: String, ms: Long = 1800) {
        hint.value = t; hintJob?.cancel(); hintJob = lifecycleScope.launch { delay(ms); hint.value = null }
    }
    internal fun seekBy(sec: Int) {
        val e = engine ?: return
        if (castDevice.value != null) { castSeek((pos.longValue + sec * 1000L).coerceAtLeast(0)); return }
        val t = (e.position + sec * 1000L).coerceIn(0, dur.longValue.coerceAtLeast(1))
        e.seekTo(t); pos.longValue = t
        flash((if (sec < 0) "⏪ " else "⏩ ") + "${fmt(t)} / ${fmt(dur.longValue)}", 900)
    }
    internal fun togglePlay() {
        if (castDevice.value != null) { castToggle(); return }
        if (engine?.isPlaying == true) { engine?.pause(); flash("⏸ 已暂停", 800) } else engine?.play()
    }

    // ---------------- 遥控器 / 键盘
    internal var seekRepeat = 0
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU -> keyMode.value = true
            }
            // 5.7.0：投屏时音量键调电视音量
            if (castDevice.value != null && castVolume.value != null) when (code) {
                KeyEvent.KEYCODE_VOLUME_UP -> { castVolumeBy(5); return true }
                KeyEvent.KEYCODE_VOLUME_DOWN -> { castVolumeBy(-5); return true }
            }
            // 媒体键任何时候都生效
            when (code) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> { togglePlay(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { if (castDevice.value != null) { if (!castPlaying.value) castToggle() } else engine?.play(); return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (castDevice.value != null) { if (castPlaying.value) castToggle() } else engine?.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(30); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-30); return true }
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_DOWN -> { if (PlayQueue.isLive) liveSwitch(index.intValue + 1) else if (index.intValue < PlayQueue.items.size - 1) { playIndex(index.intValue + 1, 0); castDevice.value?.let { d -> lifecycleScope.launch { delay(600); waitSpecThenCast(d) } } }; return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_UP -> { if (PlayQueue.isLive) liveSwitch(index.intValue - 1) else if (index.intValue > 0) playIndex(index.intValue - 1, 0); return true }
            }
            val idle = !showControlsS.value && panelS.value.isEmpty() && castDevice.value == null
            // 直播：上下键换台、数字键选台、确定键调出频道列表、左右键换线路（像看电视一样）
            if (PlayQueue.isLive && !lockedS.value && panelS.value.isEmpty()) {
                val dg = when (code) { in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0; in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0; else -> -1 }
                if (dg >= 0 && PlayQueue.items.size > 1) { digit(dg); return true }
                if (idle) when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> { liveSwitch(index.intValue - 1); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { liveSwitch(index.intValue + 1); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (PlayQueue.items.size > 1) panelS.value = "eps" else showControlsS.value = true; return true }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if ((currentItem()?.lines?.size ?: 0) > 1) liveNextLine("", manual = true) else showControlsS.value = true
                        return true
                    }
                }
            }
            // VR 全景：遥控器方向键转视角（按住连续转），确定键照常暂停
            if (idle && vr.value.immersive && !PlayQueue.isLive) renderer?.let { rd ->
                val step = if (event.repeatCount > 0) 6f else 15f
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { rd.yaw += step; glView?.requestRender(); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { rd.yaw -= step; glView?.requestRender(); return true }
                    KeyEvent.KEYCODE_DPAD_UP -> { if (rd.useSensor) showControlsS.value = true else { rd.pitch = (rd.pitch + step).coerceIn(-85f, 85f); glView?.requestRender() }; return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (rd.useSensor) showControlsS.value = true else { rd.pitch = (rd.pitch - step).coerceIn(-85f, 85f); glView?.requestRender() }; return true }
                }
            }
            if (lockedS.value && panelS.value.isEmpty()) {
                // 锁屏时：任意方向键只显示解锁按钮
                if (code != KeyEvent.KEYCODE_BACK) { showControlsS.value = true; return super.dispatchKeyEvent(event) }
            } else if (idle) {
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        // 长按加速：每次 10 秒，按住越久步子越大
                        seekRepeat = if (event.repeatCount == 0) 0 else seekRepeat + 1
                        val step = Store.seekStepSec * when { seekRepeat > 20 -> 6; seekRepeat > 8 -> 3; else -> 1 }
                        seekBy(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -step else step); return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> {
                        togglePlay(); if (engine?.isPlaying != true) showControlsS.value = true; return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> { showControlsS.value = true; return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (PlayQueue.items.size > 1) panelS.value = "eps" else showControlsS.value = true; return true }
                    KeyEvent.KEYCODE_MENU -> { panelS.value = "more"; return true }
                }
            } else if (code == KeyEvent.KEYCODE_MENU) { panelS.value = if (panelS.value == "more") "" else "more"; return true }
        }
        return super.dispatchKeyEvent(event)
    }
    @OptIn(DelicateCoroutinesApi::class) override fun onDestroy() {
        HlsAdFilter.onFiltered = null; Thumbs.release()
        runCatching { unregisterReceiver(pipReceiver) }; stopBg(); if (PlaybackService.bridge === bridge) PlaybackService.bridge = null
        castDevice.value?.let { d -> val app = applicationContext; kotlinx.coroutines.GlobalScope.launch { Caster.stop(app, d) } }; saveProgress(); engine?.release(); engine = null; renderer?.release(); super.onDestroy() }

    // ======================================================================== UI
    @SuppressLint("ClickableViewAccessibility")
    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Composable
    internal fun PlayerUi() {
        var showControls by showControlsS
        var locked by lockedS
        var panel by panelS // eps / speed / vr / more / cast / danmu
        LaunchedEffect(Unit) { if (intent.getBooleanExtra("cast", false)) panel = "cast" }
        LaunchedEffect(scaleMode.intValue) { Store.scaleMode = scaleMode.intValue }
        val playFocus = remember { FocusRequester() }
        val panelFocus = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current
        // 电视端：控制栏出现时焦点落在播放键；面板打开时焦点进面板，并收起下面的控制栏
        LaunchedEffect(showControls, keyMode.value) { if (showControls && keyMode.value && panel.isEmpty() && !locked) { delay(120); runCatching { playFocus.requestFocus() } } }
        LaunchedEffect(panel) {
            if (panel.isNotEmpty() && keyMode.value) { showControls = false; delay(320); runCatching { panelFocus.requestFocus(); focusManager.moveFocus(FocusDirection.Enter) } }
            else if (panel.isEmpty() && keyMode.value) showControls = true
        }

        var gestureHint by remember { mutableStateOf<String?>(null) }
        var gestureLevel by remember { mutableStateOf<Pair<ImageVector, Float>?>(null) }
        var seekPreview by remember { mutableStateOf<Long?>(null) }
        var boosting by remember { mutableStateOf(false) }
        val ctx = LocalContext.current
        val audio = remember { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
        val vrc = vr.value
        LaunchedEffect(vrc) { updateSensor() }

        LaunchedEffect(showControls, playing.value, panel) {
            if (showControls && playing.value && panel.isEmpty()) { delay(4000); showControls = false }
        }
        // 返回键（遥控器）：先关面板 → 再收起控制栏 → 最后要连按两次才退出，免得看电视时误按退出
        var lastBack by remember { mutableLongStateOf(0L) }
        BackHandler(enabled = panel.isNotEmpty() || locked || keyMode.value || (showControls && playing.value && PlayQueue.isLive)) {
            when {
                panel.isNotEmpty() -> panel = ""
                locked -> showControls = true
                showControls -> showControls = false
                System.currentTimeMillis() - lastBack < 2000 -> finish()
                else -> { lastBack = System.currentTimeMillis(); flash("再按一次返回键退出播放", 2000) }
            }
        }

        Box(Modifier.fillMaxSize().background(Color.Black)) {
            // ---------------- 画面
            if (vrc.isVr) {
                AndroidView(factory = { c ->
                    GLSurfaceView(c).apply {
                        setEGLContextClientVersion(2)
                        val rd = VrRenderer(this) { s -> attachSurface(s, width, height) }
                        rd.config = vr.value; rd.videoW = videoW.intValue; rd.videoH = videoH.intValue
                        rd.eyeFov = Store.vrEyeFov; rd.distortion = Store.vrDistortion; rd.ipd = Store.vrIpd; rd.screenSize = Store.vrScreen
                        renderer = rd; glView = this
                        setRenderer(rd); renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                        val scale = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                            override fun onScale(d: ScaleGestureDetector): Boolean { rd.fov = (rd.fov / d.scaleFactor).coerceIn(30f, 110f); requestRender(); return true }
                        })
                        var lx = 0f; var ly = 0f; var moved = false
                        // 双击回正；单击显示/隐藏控制栏（等确认不是双击）
                        val taps = android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
                            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { showControls = !showControls; return true }
                            override fun onDoubleTap(e: MotionEvent): Boolean { recenter(); flash("已回正视角", 700); return true }
                        })
                        // 松手后的惯性
                        var vel: android.view.VelocityTracker? = null
                        var flingVx = 0f; var flingVy = 0f
                        val fling = object : Runnable {
                            override fun run() {
                                if (abs(flingVx) < 0.02f && abs(flingVy) < 0.02f) return
                                val k = 0.12f * rd.fov / 80f
                                rd.yaw -= flingVx * k * 16f
                                if (!rd.useSensor) rd.pitch = (rd.pitch - flingVy * k * 16f).coerceIn(-85f, 85f)
                                flingVx *= 0.92f; flingVy *= 0.92f
                                requestRender(); postOnAnimation(this)
                            }
                        }
                        // 屏幕最左/最右 12% 的竖向滑动：调亮度/音量（中间区域拖动转视角）
                        var edge = 0; var downY = 0f; var startB = 0.5f; var startV = 0
                        setOnTouchListener { _, ev ->
                            scale.onTouchEvent(ev)
                            if (edge == 0 || ev.actionMasked == MotionEvent.ACTION_DOWN) taps.onTouchEvent(ev)
                            if (ev.actionMasked == MotionEvent.ACTION_DOWN) { flingVx = 0f; flingVy = 0f; removeCallbacks(fling); vel?.recycle(); vel = android.view.VelocityTracker.obtain() }
                            vel?.addMovement(ev)
                            when (ev.actionMasked) {
                                MotionEvent.ACTION_DOWN -> {
                                    lx = ev.x; ly = ev.y; moved = false; downY = ev.y
                                    edge = if (ev.x < width * 0.12f) 2 else if (ev.x > width * 0.88f) 3 else 0
                                    startB = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                                    startV = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                                }
                                MotionEvent.ACTION_MOVE -> if (edge != 0 && ev.pointerCount == 1) {
                                    val f = (downY - ev.y) / height.coerceAtLeast(1)
                                    if (abs(downY - ev.y) > 8) moved = true
                                    if (edge == 2) {
                                        val b = (startB + f).coerceIn(0.02f, 1f); setBrightness(b)
                                        gestureHint = "亮度 ${(b * 100).toInt()}%"; gestureLevel = Icons.Default.BrightnessMedium to b
                                    } else {
                                        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                        val v = (startV + f * max * 1.5f).toInt().coerceIn(0, max)
                                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                                        gestureHint = "音量 ${v * 100 / max.coerceAtLeast(1)}%"; gestureLevel = Icons.AutoMirrored.Filled.VolumeUp to v / max.coerceAtLeast(1).toFloat()
                                    }
                                } else if (ev.pointerCount == 1 && !scale.isInProgress) {
                                    val dx = ev.x - lx; val dy = ev.y - ly
                                    if (abs(dx) + abs(dy) > 4) moved = true
                                    val k = 0.12f * rd.fov / 80f
                                    rd.yaw -= dx * k
                                    if (!rd.useSensor) rd.pitch = (rd.pitch - dy * k).coerceIn(-85f, 85f)
                                    lx = ev.x; ly = ev.y; requestRender()
                                }
                                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                    if (edge != 0) { gestureHint = null; gestureLevel = null }
                                    else if (moved && ev.actionMasked == MotionEvent.ACTION_UP && !scale.isInProgress) vel?.let { v ->
                                        v.computeCurrentVelocity(1) // 像素/毫秒
                                        flingVx = v.xVelocity.coerceIn(-6f, 6f); flingVy = v.yVelocity.coerceIn(-6f, 6f)
                                        if (abs(flingVx) + abs(flingVy) > 0.3f) postOnAnimation(fling)
                                    }
                                    vel?.recycle(); vel = null
                                }
                            }
                            true
                        }
                    }
                }, modifier = Modifier.fillMaxSize(), onRelease = { renderer?.release(); renderer = null; glView = null; sensorMgr.unregisterListener(rotListener); sensorOn = false })
            } else {
                val rot = videoRotate.intValue
                val ratio0 = when (scaleMode.intValue) { 3 -> 16f / 9; 4 -> 4f / 3; else -> videoW.intValue.toFloat() / videoH.intValue.coerceAtLeast(1) }
                val ratio = if (rot % 180 != 0) 1f / ratio0 else ratio0
                BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val boxRatio = maxWidth.value / maxHeight.value.coerceAtLeast(1f)
                    val mod = when (scaleMode.intValue) {
                        2 -> Modifier.fillMaxSize()
                        1 -> if (ratio > boxRatio) Modifier.fillMaxHeight().aspectRatio(ratio, true).wrapContentWidth(unbounded = true) else Modifier.fillMaxWidth().aspectRatio(ratio)
                        else -> if (ratio > boxRatio) Modifier.fillMaxWidth().aspectRatio(ratio) else Modifier.fillMaxHeight().aspectRatio(ratio, true)
                    }
                    if (rot == 0) AndroidView(factory = { c ->
                        SurfaceView(c).also { videoView = it }.apply {
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) { attachSurface(h.surface, width, height) }
                                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { attachSurface(h.surface, w, hh) }
                                override fun surfaceDestroyed(h: SurfaceHolder) { if (currentSurface == h.surface) attachSurface(null, 1, 1) }
                            })
                        }
                    }, modifier = mod, onRelease = { if (videoView === it) videoView = null })
                    else BoxWithConstraints(mod, contentAlignment = Alignment.Center) {
                        // 先按「转回去」的宽高摆好，再整体转过来
                        val side = rot % 180 != 0
                        AndroidView(factory = { c ->
                            android.view.TextureView(c).also { textureView = it }.apply {
                                var sf: Surface? = null
                                surfaceTextureListener = object : android.view.TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) { sf = Surface(st).also { attachSurface(it, w, h) } }
                                    override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) { sf?.let { attachSurface(it, w, h) } }
                                    override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean { if (currentSurface == sf) attachSurface(null, 1, 1); sf?.release(); sf = null; return true }
                                    override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
                                }
                            }
                        }, modifier = Modifier.requiredSize(if (side) maxHeight else maxWidth, if (side) maxWidth else maxHeight)
                            .graphicsLayer { rotationZ = rot.toFloat() }, onRelease = { if (textureView === it) textureView = null })
                    }
                }
            }

            // ---------------- 弹幕层
            if (!vrc.isVr && dmOn.value && castDevice.value == null) {
                AndroidView(factory = { c ->
                    DanmakuView(c).also { dv ->
                        dv.position = { engine?.position ?: 0L }; dv.playing = { engine?.isPlaying == true }
                        PlayQueue.items.getOrNull(index.intValue)?.let { dv.offsetMs = Danmaku.offset(dmKey(it)) }
                        dv.setData(Danmaku.filter(dmRaw)); danmuView = dv
                    }
                }, modifier = Modifier.fillMaxSize(), onRelease = { if (danmuView === it) danmuView = null })
            }

            // ---------------- 手势层（VR 模式下由 GLSurfaceView 处理拖动）
            if (!vrc.isVr) {
                Box(Modifier.fillMaxSize()
                    .pointerInput(locked) {
                        detectTapGestures(
                            onTap = { showControls = !showControls },
                            // 双击：左侧快退 / 右侧快进 / 中间暂停（可在播放设置里改成只暂停）
                            onDoubleTap = { o ->
                                if (!locked) {
                                    val w = size.width
                                    when {
                                        Store.doubleTapSeek && o.x < w * 0.35f -> seekBy(-Store.seekStepSec)
                                        Store.doubleTapSeek && o.x > w * 0.65f -> seekBy(Store.seekStepSec)
                                        else -> togglePlay()
                                    }
                                }
                            },
                            // 长按 3 倍速快进，松手恢复
                            onLongPress = { if (!locked && engine?.isPlaying == true) { boosting = true; engine?.setSpeed(3f); gestureHint = "▶▶ 3倍速快进中" } },
                            onPress = { tryAwaitRelease(); if (boosting) { boosting = false; engine?.setSpeed(speed.floatValue); gestureHint = null } },
                        )
                    }
                    .pointerInput(locked) {
                        if (locked) return@pointerInput
                        var mode = 0 // 1 seek 2 bright 3 vol
                        var side = 2; var startPos = 0L; var acc = 0f; var startBright = 0.5f; var startVol = 0
                        detectDragGestures(
                            onDragStart = { o ->
                                mode = 0; acc = 0f; startPos = engine?.position ?: 0
                                startBright = window.attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
                                startVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                                side = if (o.x < size.width / 2) 2 else 3
                            },
                            onDragEnd = { seekPreview?.let { if (castDevice.value != null) castSeek(it) else engine?.seekTo(it) }; seekPreview = null; gestureHint = null; gestureLevel = null; mode = 0 },
                            onDragCancel = { seekPreview = null; gestureHint = null; gestureLevel = null },
                        ) { change, d ->
                            change.consume()
                            if (mode == 0) mode = if (abs(d.x) > abs(d.y)) 1 else side
                            when (mode) {
                                1 -> {
                                    acc += d.x
                                    val total = dur.longValue.coerceAtLeast(1)
                                    val target = (startPos + (acc / size.width) * minOf(total, 180_000L)).toLong().coerceIn(0, total)
                                    seekPreview = target; gestureHint = "${fmt(target)} / ${fmt(total)}"
                                }
                                2 -> {
                                    acc -= d.y
                                    val b = (startBright + acc / size.height).coerceIn(0.02f, 1f)
                                    setBrightness(b)
                                    gestureHint = "亮度 ${(b * 100).toInt()}%"; gestureLevel = Icons.Default.BrightnessMedium to b
                                }
                                3 -> {
                                    acc -= d.y
                                    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                                    val v = (startVol + acc / size.height * max * 1.5f).toInt().coerceIn(0, max)
                                    audio.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
                                    gestureHint = "音量 ${v * 100 / max.coerceAtLeast(1)}%"
                                    gestureLevel = (if (v == 0) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp) to v / max.coerceAtLeast(1).toFloat()
                                }
                            }
                        }
                    })
            }

            // ---------------- 字幕（外挂优先，没有就显示内嵌）
            (extSubText.value ?: embSubText.value)?.takeIf { !vrc.isVr || !vrc.glasses }?.let { t ->
                SubtitleText(t, subSize.intValue / 100f, Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(bottom = (androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp * subBottom.intValue / 100).dp + if (showControls && !locked) 64.dp else 0.dp, start = 24.dp, end = 24.dp))
            }

            // ---------------- 缓冲 / 错误
            if (error.value != null) {
                Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(16.dp)).background(Color(0xCC000000)).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(error.value!!, color = Color.White, fontSize = 15.sp)
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PillButton("重试") { playIndex(index.intValue, pos.longValue) }
                        if (Vlc.available) PillButton("换 ${if (engine.isVlc) "Exo" else "VLC"} 内核") { playIndex(index.intValue, pos.longValue, forceVlcArg = !engine.isVlc) }
                        if (PlayQueue.isLive && (currentItem()?.lines?.size ?: 0) > liveLine + 1) PillButton("换线路") { liveNextLine("", manual = true) }
                        if (PlayQueue.items.size > 1) PillButton(if (PlayQueue.isLive) "换台" else "选集") { panel = "eps"; showControls = true }
                        if (!PlayQueue.isLocal && PlayQueue.vod != null) PillButton("换源") { switchedFor.clear(); autoSwitchSource(pos.longValue) }
                    }
                }
            } else if (buffering.value) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = C.Accent, strokeWidth = 3.dp, modifier = Modifier.size(42.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(status.value, color = Color.White.copy(0.8f), fontSize = 13.sp)
                }
            }
            if (gestureHint == null) hint.value?.let {
                Text(it, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(Color(0xAA000000)).padding(horizontal = 18.dp, vertical = 10.dp))
            }
            osd.value?.let { t ->
                Column(Modifier.align(Alignment.TopEnd).padding(top = 28.dp, end = 32.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xCC000000)).padding(horizontal = 22.dp, vertical = 14.dp)) {
                    Text(t, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    if (!t.startsWith("选台") && !t.startsWith("没有")) epgLine()?.let { Text(it, color = Color.White.copy(0.75f), fontSize = 13.sp, maxLines = 2) }
                }
            }
            // 分辨率像 VR：一排一键选择，10 秒没选自动收起
            val sug = vrSuggest.value
            if (sug.isNotEmpty() && !vrc.isVr) {
                LaunchedEffect(sug) { delay(10_000); vrSuggest.value = emptyList() }
                Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xCC000000)).padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("像 VR 全景视频：", color = Color.White, fontSize = 13.sp)
                    sug.forEach { c -> Text(VrConfig.shortLabel(c), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(C.Accent).clickable { vrSuggest.value = emptyList(); applyVr(c, save = true) }.padding(horizontal = 12.dp, vertical = 6.dp)) }
                    Text("不是", color = Color.White.copy(0.7f), fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { vrSuggest.value = emptyList(); saveVr(VrConfig()) }.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            gestureHint?.let {
                val lv = gestureLevel
                if (lv != null) {
                    Column(Modifier.align(Alignment.Center).clip(RoundedCornerShape(14.dp)).background(Color(0xAA000000)).padding(horizontal = 22.dp, vertical = 14.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(lv.first, null, tint = Color.White, modifier = Modifier.size(30.dp))
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { lv.second.coerceIn(0f, 1f) }, color = C.Accent, trackColor = Color.White.copy(0.25f), modifier = Modifier.width(150.dp).height(4.dp))
                        Spacer(Modifier.height(6.dp))
                        Text(it, color = Color.White, fontSize = 13.sp)
                    }
                } else Text(it, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(Color(0xAA000000)).padding(horizontal = 20.dp, vertical = 12.dp))
            }

            // ---------------- 锁
            AnimatedVisibility(showControls, Modifier.align(Alignment.CenterStart).padding(start = 24.dp), enter = fadeIn(), exit = fadeOut()) {
                IconButton(onClick = { locked = !locked }, modifier = Modifier.clip(CircleShape).background(Color(0x66000000))) {
                    Icon(if (locked) Icons.Default.Lock else Icons.Default.LockOpen, null, tint = Color.White)
                }
            }

            // ---------------- 控制栏（顶部标题+时间电量 / 中间快退-播放-快进 / 底部进度条+功能区）
            AnimatedVisibility(showControls && !locked, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize()) {
                    // 顶部
                    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xE6000000), Color(0x66000000), Color.Transparent)))
                        .padding(start = 8.dp, end = 12.dp, top = 10.dp, bottom = 28.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { finish() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = Color.White) }
                        Column(Modifier.weight(1f)) {
                            Text(title.value, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val cur = currentItem()
                            val sub = listOfNotNull(
                                PlayQueue.vod?.siteName?.takeIf { it.isNotBlank() && !PlayQueue.isLocal },
                                PlayQueue.lineName.takeIf { it.isNotBlank() },
                                if (cur?.isDownloaded == true) "已下载 · 本地播放" else null,
                                if (PlayQueue.isLive) epgLine() else null,
                                engineName.value,
                            ).joinToString("  ·  ")
                            Text(sub, color = Color.White.copy(0.6f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (sleepAt.longValue > 0 || sleepEndOfEp.value) {
                            val left = ((sleepAt.longValue - System.currentTimeMillis()) / 60000 + 1).coerceAtLeast(1)
                            Text(if (sleepEndOfEp.value) "⏰ 本集后" else "⏰ ${left}分", color = C.Gold, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).clickable { panel = "sleep" }.padding(horizontal = 8.dp, vertical = 4.dp))
                        }
                        if (!vrc.isVr) TopIcon(Icons.Default.PhotoCamera, Color.White) { screenshot() }
                        if (Build.VERSION.SDK_INT >= 26) TopIcon(Icons.Default.PictureInPictureAlt, Color.White) { enterPip() }
                        TopIcon(Icons.Default.Cast, if (castDevice.value != null) C.Accent else Color.White) { panel = "cast" }
                        TopIcon(Icons.Default.ViewInAr, if (vrc.isVr) C.Accent else Color.White) { panel = "vr" }
                        if (!keyMode.value) TopIcon(Icons.Default.ScreenRotation, Color.White) { toggleRotate() }
                        TopIcon(Icons.Default.Bedtime, if (sleepAt.longValue > 0 || sleepEndOfEp.value || Store.bgAudio) C.Accent else Color.White) { panel = "sleep" }
                        TopIcon(Icons.Default.Tune, Color.White) { panel = "more" }
                        Spacer(Modifier.width(6.dp))
                        ClockBattery()
                    }
                    // 中间：快退 10 秒 / 播放暂停 / 快进 10 秒
                    if (error.value == null && !buffering.value) Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(40.dp)) {
                        GlassButton(Icons.Default.Replay10, 52.dp, 28.dp) { seekBy(-10) }
                        GlassButton(if (playing.value) Icons.Default.Pause else Icons.Default.PlayArrow, 72.dp, 42.dp, Modifier.focusRequester(playFocus)) { if (engine?.isPlaying == true) engine?.pause() else engine?.play() }
                        GlassButton(Icons.Default.Forward10, 52.dp, 28.dp) { seekBy(10) }
                    }
                    // 底部
                    Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000), Color(0xEE000000)))).padding(start = 16.dp, end = 16.dp, top = 30.dp, bottom = 8.dp)) {
                        var dragging by remember { mutableStateOf<Float?>(null) }
                        val d = dur.longValue.coerceAtLeast(1)
                        val sliderState = remember { MutableInteractionSource() }
                        // 拖动时在手指上方显示时间气泡；本地 / 已下载的视频再带一张画面缩略图（5.0.0）
                        dragging?.let { f -> SeekBubble(f, (f * d).toLong()) }
                        Slider(
                            value = dragging ?: (pos.longValue.toFloat() / d).coerceIn(0f, 1f),
                            onValueChange = { dragging = it },
                            onValueChangeFinished = { dragging?.let { engine?.seekTo((it * d).toLong()) }; dragging = null; gestureHint = null },
                            interactionSource = sliderState,
                            thumb = { SliderDefaults.Thumb(sliderState, colors = SliderDefaults.colors(thumbColor = Color.White), thumbSize = DpSize(if (dragging != null) 18.dp else 13.dp, if (dragging != null) 18.dp else 13.dp)) },
                            track = { st ->
                                // 粗一点的进度条，后面一层浅色是已缓冲的部分
                                Box(Modifier.fillMaxWidth().height(if (dragging != null) 6.dp else 4.dp).clip(RoundedCornerShape(3.dp)).background(Color.White.copy(0.2f))) {
                                    Box(Modifier.fillMaxHeight().fillMaxWidth((buf.longValue.toFloat() / d).coerceIn(0f, 1f)).background(Color.White.copy(0.28f)))
                                    Box(Modifier.fillMaxHeight().fillMaxWidth(st.value.coerceIn(0f, 1f)).background(C.AccentBrush))
                                }
                            },
                            modifier = Modifier.fillMaxWidth().height(28.dp),
                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.Accent, inactiveTrackColor = Color.White.copy(0.22f)),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (index.intValue < PlayQueue.items.size - 1) IconButton(onClick = { playIndex(index.intValue + 1, 0) }) { Icon(Icons.Default.SkipNext, null, tint = Color.White, modifier = Modifier.size(28.dp)) }
                            Spacer(Modifier.width(6.dp))
                            Text("${fmt(dragging?.let { (it * d).toLong() } ?: pos.longValue)} / ${fmt(dur.longValue)}", color = Color.White.copy(0.9f), fontSize = 13.sp)
                            Spacer(Modifier.width(14.dp))
                            if (!vrc.isVr) {
                                // 弹幕：一个按钮，亮着 = 开着；点开面板里开关和设置都在
                                Text("弹", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(if (dmOn.value) C.Accent else Color(0x33FFFFFF))
                                        .clickable { panel = "danmu" }.padding(horizontal = 8.dp, vertical = 3.dp))
                            }
                            Spacer(Modifier.weight(1f))
                            if (!PlayQueue.isLive) TextChip(if (subCues.value.isNotEmpty()) "字幕✓" else "字幕/音轨", if (subCues.value.isNotEmpty()) C.Accent else Color.White) { panel = "subs" }
                            TextChip(if (speed.floatValue == 1f) "倍速" else "${speed.floatValue}x", if (speed.floatValue != 1f) C.Accent else Color.White) { panel = "speed" }
                            TextChip(listOf("适应", "填充", "拉伸", "16:9", "4:3")[scaleMode.intValue]) { scaleMode.intValue = (scaleMode.intValue + 1) % 5 }
                            if (PlayQueue.isLive && (currentItem()?.lines?.size ?: 0) > 1) TextChip("线路${liveLine + 1}/${currentItem()?.lines?.size}") { liveNextLine("", manual = true) }
                            if (PlayQueue.items.size > 1) TextChip(if (PlayQueue.isLive) "换台" else "选集", C.Gold) { panel = "eps" }
                        }
                    }
                }
            }

            // ---------------- 即将播放下一集
            run {
                val next = PlayQueue.items.getOrNull(index.intValue + 1)
                val left = dur.longValue - pos.longValue
                val show = next != null && Store.autoNext && playing.value && castDevice.value == null && panel.isEmpty() &&
                    dur.longValue > 120_000 && left in 1..15_000 && !(showControls && !locked) && !inPip.value && !sleepEndOfEp.value
                AnimatedVisibility(show, Modifier.align(Alignment.BottomEnd).padding(end = 20.dp, bottom = 26.dp), enter = fadeIn() + slideInHorizontally { it / 2 }, exit = fadeOut()) {
                    Row(Modifier.clip(RoundedCornerShape(50)).background(Color(0xCC1A1B22)).clickable { playIndex(index.intValue + 1, 0) }
                        .padding(start = 16.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${(left / 1000).coerceAtLeast(1)} 秒后播放 ${next?.title.orEmpty()}", color = Color.White, fontSize = 13.sp, maxLines = 1)
                        Spacer(Modifier.width(10.dp))
                        Text("立即播放", color = Color.White, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(C.AccentBrush).padding(horizontal = 12.dp, vertical = 5.dp))
                    }
                }
            }

            // ---------------- 投屏中
            castDevice.value?.let { d ->
                Column(Modifier.fillMaxSize().background(Color(0xF00B0C10)).clickable(enabled = false) {}.padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Default.CastConnected, null, tint = C.Accent, modifier = Modifier.size(54.dp))
                    Spacer(Modifier.height(10.dp))
                    Text("正在投屏到「${d.name}」", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text(title.value, color = C.Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(18.dp))
                    var drag by remember { mutableStateOf<Float?>(null) }
                    val total = dur.longValue.coerceAtLeast(1)
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.widthIn(max = 560.dp)) {
                        Text(fmt(drag?.let { (it * total).toLong() } ?: pos.longValue), color = Color.White, fontSize = 12.sp)
                        Slider(drag ?: (pos.longValue.toFloat() / total).coerceIn(0f, 1f), { drag = it },
                            onValueChangeFinished = { drag?.let { castSeek((it * total).toLong()) }; drag = null },
                            modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.Accent, inactiveTrackColor = Color.White.copy(0.25f)))
                        Text(fmt(dur.longValue), color = Color.White, fontSize = 12.sp)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { castSeek((pos.longValue - 15_000).coerceAtLeast(0)) }) { Icon(Icons.Default.Replay10, null, tint = Color.White) }
                        Box(Modifier.size(56.dp).clip(CircleShape).background(C.AccentBrush).clickable { castToggle() }, contentAlignment = Alignment.Center) {
                            Icon(if (castPlaying.value) Icons.Default.Pause else Icons.Default.PlayArrow, null, tint = Color.White, modifier = Modifier.size(32.dp))
                        }
                        IconButton(onClick = { castSeek(pos.longValue + 30_000) }) { Icon(Icons.Default.Forward30, null, tint = Color.White) }
                    }
                    castVolume.value?.let { v ->
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.widthIn(max = 360.dp)) {
                            IconButton(onClick = { castVolumeBy(-5) }) { Icon(Icons.AutoMirrored.Filled.VolumeDown, "音量-", tint = Color.White) }
                            Text("电视音量 $v", color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            IconButton(onClick = { castVolumeBy(5) }) { Icon(Icons.AutoMirrored.Filled.VolumeUp, "音量+", tint = Color.White) }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PillButton("换设备") { panel = "cast" }
                        PillButton("音画校正") { castResync() }
                        if (index.intValue < PlayQueue.items.size - 1) PillButton("下一集") { playIndex(index.intValue + 1, 0); lifecycleScope.launch { delay(600); waitSpecThenCast(d) } }
                        PillButton("退出投屏") { stopCast() }
                    }
                }
            }


            // ---------------- 右侧面板
            AnimatedVisibility(panel.isNotEmpty(), Modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut()) {
                Box(Modifier.fillMaxSize().background(Color(0x55000000)).pointerInput(Unit) { detectTapGestures { panel = "" } })
            }
            AnimatedVisibility(panel.isNotEmpty(), Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally { it }, exit = slideOutHorizontally { it }) {
                Column(Modifier.fillMaxHeight().width(360.dp).clip(RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp)).background(Color(0xF2121318))
                    .focusRequester(panelFocus).focusable().padding(20.dp)) {
                    when (panel) {
                        "eps" -> if (PlayQueue.isLive) LiveChannelPanel { panel = ""; liveSwitch(it) } else EpisodePanel { panel = ""; playIndex(it, 0) }
                        "speed" -> SpeedPanel { speed.floatValue = it; engine?.setSpeed(it); Store.defaultSpeed = it; panel = "" }
                        "vr" -> VrPanel()
                        "more" -> MorePanel()
                        "sleep" -> SleepPanel()
                        "cast" -> CastPanel { panel = "" }
                        "danmu" -> DanmuPanel()
                        "subs" -> SubtitlePanel()
                    }
                }
            }
        }
    }

    companion object {
        /** 5.8.0：别的设备接力过来的直接地址要带的请求头（用一次就清掉） */
        @Volatile var pendingHeaders: Map<String, String>? = null
        @Volatile var current: java.lang.ref.WeakReference<PlayerActivity>? = null
        /** 有播放页开着就先存进度再关掉（接力、遥控推送新内容前调用，主线程） */
        fun closeCurrent() {
            current?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { a -> a.saveProgress(); a.detached = true; a.finish() }
            current = null
        }
        fun fmt(ms: Long): String {
            val s = (ms / 1000).coerceAtLeast(0); val h = s / 3600; val m = s % 3600 / 60; val ss = s % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, ss) else "%02d:%02d".format(m, ss)
        }
    }
}
