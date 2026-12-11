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
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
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
import com.ggaag.filmbox.cast.CastDevice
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

/** 播放页的各个面板（选集/倍速/VR/更多/弹幕/投屏）和小组件，从 PlayerActivity 拆出来 */
private val PlayerActivity.self get() = this

@Composable internal fun PlayerActivity.EpisodePanel(onPick: (Int) -> Unit) {
    val v = PlayQueue.vod
    var reverse by remember { mutableStateOf(v?.let { Store.epReverse(it.siteKey, it.id) } ?: false) }
    val watched = remember { v?.let { Store.watched(it.siteKey, it.id) } ?: emptySet() }
    val order = remember(reverse) { PlayQueue.items.indices.toList().let { if (reverse) it.reversed() else it } }
    val grid = androidx.compose.foundation.lazy.grid.rememberLazyGridState(initialFirstVisibleItemIndex = order.indexOf(index.intValue).coerceAtLeast(0))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text((if (PlayQueue.isLive) "频道 · " else "选集 · ") + "${PlayQueue.items.size}", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(if (reverse) "倒序 ↑" else "正序 ↓", color = C.Sub, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).clickable {
            reverse = !reverse; v?.let { Store.setEpReverse(it.siteKey, it.id, reverse) }
        }.padding(horizontal = 10.dp, vertical = 6.dp))
    }
    Spacer(Modifier.height(10.dp))
    if (PlayQueue.lineName.isNotBlank()) { Text("线路：${PlayQueue.lineName}" + (PlayQueue.items.count { it.isDownloaded }.takeIf { it > 0 }?.let { "  ·  已下载 $it 集" } ?: ""), color = C.Sub, fontSize = 12.sp); Spacer(Modifier.height(10.dp)) }
    LazyVerticalGrid(GridCells.Fixed(3), state = grid, verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(order.size) { k ->
            val i = order[k]; val it = PlayQueue.items[i]
            val sel = i == index.intValue
            val seen = !sel && (it.key.ifBlank { it.online.ifBlank { it.url } }) in watched
            Box(Modifier.height(44.dp).clip(RoundedCornerShape(10.dp)).background(if (sel) C.Accent.copy(0.2f) else C.Card).clickable { onPick(i) }.padding(horizontal = 6.dp),
                contentAlignment = Alignment.Center) {
                Text(it.title, color = if (sel) C.Accent else if (seen) C.Dim else Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (it.isDownloaded) Icon(Icons.Default.DownloadDone, null, tint = C.Green, modifier = Modifier.align(Alignment.TopEnd).size(12.dp))
                if (sel) Box(Modifier.align(Alignment.BottomCenter).width(18.dp).height(2.dp).clip(RoundedCornerShape(1.dp)).background(C.Accent))
            }
        }
    }
}

/** 直播频道列表：台号 + 台名 + 正在播的节目，打开时停在当前台 */
@Composable internal fun PlayerActivity.LiveChannelPanel(onPick: (Int) -> Unit) {
    val list = PlayQueue.items
    val state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (index.intValue - 3).coerceAtLeast(0))
    Text("频道 · ${list.size}", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    Text("遥控器：上下键换台，数字键直接选台，左右键换线路", color = C.Sub, fontSize = 11.sp, modifier = Modifier.padding(top = 2.dp, bottom = 10.dp))
    androidx.compose.foundation.lazy.LazyColumn(state = state, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(list.size) { i ->
            val it = list[i]; val sel = i == index.intValue
            var now by remember(it.key) { mutableStateOf(com.ggaag.filmbox.data.Epg.cached(it.key)?.let { l -> com.ggaag.filmbox.data.Epg.nowNext(l).first?.title }) }
            if (it.live == "tv") LaunchedEffect(it.key) { if (now == null) now = com.ggaag.filmbox.data.Epg.nowNext(com.ggaag.filmbox.data.Epg.today(it.key)).first?.title }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (sel) C.Accent.copy(0.2f) else C.Card).clickable { onPick(i) }
                .padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${i + 1}", color = if (sel) C.Accent else C.Sub, fontSize = 13.sp, modifier = Modifier.width(34.dp))
                Column(Modifier.weight(1f)) {
                    Text(it.title, color = if (sel) C.Accent else Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    now?.let { t -> Text(t, color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

@Composable internal fun PlayerActivity.SpeedPanel(onPick: (Float) -> Unit) = Column(Modifier.verticalScroll(rememberScrollState())) {
    PanelTitle("播放速度")
    Text("选好的倍速会记住，下次播放沿用；播放时长按画面临时 3 倍速。", color = C.Sub, fontSize = 12.sp)
    listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f).forEach { s ->
        val sel = s == speed.floatValue
        Text("${s}x", color = if (sel) C.Accent else Color.White, fontSize = 16.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
            modifier = Modifier.fillMaxWidth().clickable { onPick(s) }.padding(vertical = 10.dp))
    }
}

@Composable internal fun PlayerActivity.VrPanel() {
    val c = vr.value
    fun set(n: VrConfig) {
        val immersiveChanged = n.immersive != c.immersive
        vr.value = n; renderer?.config = n; updateSensor(); saveVr(n)
        if (immersiveChanged) needRecenter = true
        glView?.requestRender()
    }
    fun tune(block: (VrRenderer) -> Unit) { renderer?.let(block); glView?.requestRender() }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        PanelTitle("VR / 3D 模式")
        SectionLabel("投影方式")
        ChipRow(Projection.entries.map { it.label }, c.projection.ordinal) {
            val p = Projection.entries[it]
            // 选 180 / 鱼眼 时片源几乎都是左右 3D，顺手帮忙切上
            val st = if ((p == Projection.SPHERE180 || p == Projection.FISHEYE) && c.stereo == StereoLayout.MONO) StereoLayout.SBS else c.stereo
            set(c.copy(projection = p, stereo = st))
        }
        if (c.projection == Projection.FISHEYE) {
            SectionLabel("鱼眼视场角（看到边缘拉伸/黑边就换一个）")
            val fovs = listOf(180, 190, 200, 220)
            ChipRow(fovs.map { "$it°" }, fovs.indexOf(c.fisheyeFov).coerceAtLeast(0)) { set(c.copy(fisheyeFov = fovs[it])) }
        }
        SectionLabel("画面排列")
        ChipRow(StereoLayout.entries.map { it.label }, c.stereo.ordinal) { set(c.copy(stereo = StereoLayout.entries[it])) }
        if (c.stereo != StereoLayout.MONO) {
            SectionLabel("左右眼")
            ChipRow(listOf("正常", "互换"), if (c.swapEyes) 1 else 0) { set(c.copy(swapEyes = it == 1)) }
        }
        SectionLabel("显示")
        ChipRow(listOf("手机单屏", "VR眼镜分屏"), if (c.glasses) 1 else 0) { Store.vrGlasses = it == 1; set(c.copy(glasses = it == 1)) }
        SectionLabel("陀螺仪（转动手机看四周）")
        ChipRow(listOf("开", "关"), if (c.gyro) 0 else 1) { set(c.copy(gyro = it == 0)) }
        if (c.glasses) {
            var fovV by remember { mutableFloatStateOf(Store.vrEyeFov) }
            SectionLabel("眼镜视场角 ${fovV.toInt()}°（画面太大调小，太小调大）")
            Slider(fovV, { fovV = it; Store.vrEyeFov = it; tune { r -> r.eyeFov = it } }, valueRange = 60f..120f,
                colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent))
            var ipdV by remember { mutableFloatStateOf(Store.vrIpd) }
            SectionLabel("瞳距微调 ${"%+.2f".format(ipdV)}（重影时左右拖）")
            Slider(ipdV, { ipdV = it; Store.vrIpd = it; tune { r -> r.ipd = it } }, valueRange = -0.3f..0.3f,
                colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent))
            var dist by remember { mutableStateOf(Store.vrDistortion) }
            SectionLabel("镜片畸变校正（带凸透镜的眼镜盒开启）")
            ChipRow(listOf("开", "关"), if (dist) 0 else 1) { dist = it == 0; Store.vrDistortion = dist; tune { r -> r.distortion = dist } }
        }
        if (c.projection == Projection.CINEMA || (c.glasses && c.projection == Projection.FLAT)) {
            var scr by remember { mutableFloatStateOf(Store.vrScreen) }
            SectionLabel("巨幕大小 ${scr.toInt()}°")
            Slider(scr, { scr = it; Store.vrScreen = it; tune { r -> r.screenSize = it } }, valueRange = 30f..140f,
                colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent))
        }
        Spacer(Modifier.height(16.dp))
        PillButton("重置视角（把画面中心转到正前方）") { recenter() }
        Spacer(Modifier.height(12.dp))
        PillButton("恢复普通播放") { set(VrConfig()) }
        Spacer(Modifier.height(12.dp))
        Text("拖动画面转视角（松手有惯性），双击回正，双指缩放；遥控器方向键转视角。分辨率像 VR 时会弹出一键选择。文件名带 360 / 180 / LR / RL / SBS / TB / FISHEYE190 / MKX200 / RF52 / EAC 等会自动识别；视频自带全景信息也会自动识别。每个视频会记住你选的模式。",
            color = C.Sub, fontSize = 12.sp)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PlayerActivity.MorePanel() {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        PanelTitle("播放设置")
        // 5.8.0：常用开关放最上面，点一下就切，不用进设置页
        SectionLabel("常用开关（点一下切换，亮起为开）")
        var auto by remember { mutableStateOf(Store.autoNext) }
        var resume by remember { mutableStateOf(Store.resumeEnabled) }
        var adf by remember { mutableStateOf(Store.hlsAdFilter) }
        var stall by remember { mutableStateOf(Store.autoSwitchOnStall) }
        var seg by remember { mutableStateOf(Store.segPrefetch) }
        var tun by remember { mutableStateOf(Store.tunneling) }
        var dm by remember { mutableStateOf(dmOn.value) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ToggleChip("自动连播", auto) { auto = it; Store.autoNext = it }
            ToggleChip("续播记忆", resume) { resume = it; Store.resumeEnabled = it }
            ToggleChip("去广告", adf) { adf = it; Store.hlsAdFilter = it; flash(if (it) "去广告已开，下一集/重开生效" else "去广告已关，下一集/重开生效") }
            ToggleChip("卡住换源", stall) { stall = it; Store.autoSwitchOnStall = it }
            ToggleChip("弹幕", dm) { dm = it; dmOn.value = it; Danmaku.enabled = it; if (it && dmRaw.isEmpty()) loadDanmaku(index.intValue, force = true) }
            if (Store.mediaCacheMb > 0) ToggleChip("分片预取", seg) { seg = it; Store.segPrefetch = it }
            if (com.ggaag.filmbox.ui.useTvUi(self)) ToggleChip("隧道播放", tun) { tun = it; Store.tunneling = it; flash("重开视频后生效") }
        }
        // 5.8.0 进度接力
        SectionLabel("到其他设备接着看")
        val peers by com.ggaag.filmbox.data.DeviceLink.peers.collectAsState()
        if (peers.isEmpty()) Text("还没有配对的设备。到「我的 → 多设备」里连接电视或另一台手机。", color = C.Dim, fontSize = 12.sp)
        else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            peers.forEach { p -> PillButton((if (p.tv) "📺 " else "📱 ") + p.name) { handoffTo(p) } }
        }
        if (Vlc.available) {
            SectionLabel("播放内核")
            ChipRow(listOf("Exo(推荐)", "VLC(兼容)"), if (engine.isVlc) 1 else 0) { if ((it == 1) != engine.isVlc) { playIndex(index.intValue, pos.longValue, forceVlcArg = it == 1) } }
            SectionLabel("VLC 硬件加速（画面黑屏/花屏/卡住时关掉）")
            var vhw by remember { mutableStateOf(Store.vlcHw) }
            ChipRow(listOf("开", "关(全软解)"), if (vhw) 0 else 1) { vhw = it == 0; Store.vlcHw = vhw; if (engine.isVlc) playIndex(index.intValue, pos.longValue, forceVlcArg = true) }
        }
        // 这条线路走解析接口时：可以单独给这条线路挑解析（按线路标识记住）
        currentItem()?.takeIf { it.needsResolve && PlayResolver.needsVipParse(it.url, PlayQueue.lineName) }?.let { item ->
            val ps = remember { PlayResolver.parsesFor(PlayQueue.lineName) }
            if (ps.isNotEmpty()) {
                SectionLabel("「${PlayQueue.lineName}」线路的解析接口（自动=并发取最快）")
                var pick by remember { mutableStateOf(Store.parseFor(PlayQueue.lineName)) }
                val names = listOf("自动") + ps.map { it.name + if (it.type == 0) "(网页)" else "" }
                ChipRow(names, ps.indexOfFirst { it.name == pick } + 1) { i ->
                    pick = if (i == 0) "" else ps[i - 1].name
                    Store.setParseFor(PlayQueue.lineName, pick); PlayResolver.forget(item.url)
                    playIndex(index.intValue, pos.longValue)
                }
            }
        }
        SectionLabel("多码率画质")
        var mq by remember { mutableStateOf(Store.maxQuality) }
        ChipRow(listOf("最高画质", "按网速自适应"), if (mq) 0 else 1) { mq = it == 0; Store.maxQuality = mq; playIndex(index.intValue, pos.longValue) }
        currentItem()?.let { item ->
            val key = skipKey(item)
            SectionLabel(if (PlayQueue.vod != null) "跳过片头片尾（本剧所有集通用）" else "跳过片头片尾（同系列文件通用）")
            var intro by remember(key) { mutableLongStateOf(Store.skipIntro(key)) }
            var outro by remember(key) { mutableLongStateOf(Store.skipOutro(key)) }
            val presets = listOf(0L, 30_000L, 60_000L, 90_000L, 120_000L)
            val labels = listOf("不跳", "30秒", "60秒", "90秒", "120秒")
            Text("片头：${if (intro > 0) "跳到 ${PlayerActivity.fmt(intro)}" else "不跳"}", color = Color.White, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            ChipRow(labels + "用当前位置", presets.indexOf(intro).let { if (it < 0) 5 else it }) {
                intro = if (it == 5) pos.longValue else presets[it]; Store.setSkipIntro(key, intro)
            }
            Spacer(Modifier.height(10.dp))
            Text("片尾：${if (outro > 0) "最后 ${PlayerActivity.fmt(outro)} 不看，直接下一集" else "不跳"}", color = Color.White, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            ChipRow(labels + "从当前位置起", presets.indexOf(outro).let { if (it < 0) 5 else it }) {
                outro = if (it == 5) (dur.longValue - pos.longValue).coerceAtLeast(0) else presets[it]; Store.setSkipOutro(key, outro)
            }
        }
        SectionLabel("画面比例（全局记住）")
        ChipRow(listOf("适应", "填充", "拉伸", "16:9", "4:3"), scaleMode.intValue) { scaleMode.intValue = it }
        SectionLabel("双击屏幕")
        var dts by remember { mutableStateOf(Store.doubleTapSeek) }
        ChipRow(listOf("左快退·中暂停·右快进", "只暂停/播放"), if (dts) 0 else 1) { dts = it == 0; Store.doubleTapSeek = dts }
        SectionLabel("快进快退步长（双击 / 遥控器左右键）")
        var step by remember { mutableIntStateOf(Store.seekStepSec) }
        val steps = listOf(5, 10, 15, 30)
        ChipRow(steps.map { "${it}秒" }, steps.indexOf(step).coerceAtLeast(0)) { step = steps[it]; Store.seekStepSec = step }
        if (!vr.value.isVr) {
            SectionLabel("画面旋转（横拍竖放、竖拍横放的视频用，只对这次播放有效）")
            ChipRow(listOf("不转", "90°", "180°", "270°"), videoRotate.intValue / 90) { videoRotate.intValue = it * 90 }
        }
        currentItem()?.takeIf { PlayQueue.isLive && it.live != "tv" }?.let { item ->
            SectionLabel("直播画质（虎牙、斗鱼；B 站和网易 CC 只有原画）")
            var qn by remember { mutableIntStateOf(com.ggaag.filmbox.data.LivePlatform.quality) }
            ChipRow(com.ggaag.filmbox.data.LivePlatform.QUALITY, qn) { qn = it; com.ggaag.filmbox.data.LivePlatform.quality = it; liveQnDown = 0; playIndex(index.intValue, 0) }
            Text("网络不稳时会自动降一档（60 秒内卡 3 次）。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        }
        SectionLabel("屏幕方向")
        ChipRow(rotateNames, rotateMode.intValue) { setRotate(it) }
        Text("自动：竖着拍的视频竖屏放，其它横屏。顶栏的旋转按钮可以临时横竖互换。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        currentSpec?.let { s ->
            SectionLabel("播放地址")
            Text(s.uri.take(200), color = C.Sub, fontSize = 11.sp)
        }
    }
}

internal fun PlayerActivity.waitSpecThenCast(d: CastDevice) {
    lifecycleScope.launch {
        repeat(40) { if (currentSpec != null && loadJob?.isActive != true) { startCast(d); return@launch }; delay(250) }
        Toast.makeText(self, "下一集地址解析失败", Toast.LENGTH_SHORT).show()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun PlayerActivity.DanmuPanel() {
    val item = PlayQueue.items.getOrNull(index.intValue)
    val key = item?.let { dmKey(it) } ?: ""
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("弹幕", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Switch(dmOn.value, { dmOn.value = it; Danmaku.enabled = it; if (it && dmRaw.isEmpty()) loadDanmaku(index.intValue, force = true) },
                colors = SwitchDefaults.colors(checkedTrackColor = C.Accent))
        }
        Text(dmStatus.value, color = C.Sub, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        ChipRow(listOf("显示", "匹配", "服务"), tab) { tab = it }
        when (tab) {
            0 -> {
                var a by remember { mutableFloatStateOf(Danmaku.alpha) }
                var sz by remember { mutableFloatStateOf(Danmaku.size) }
                var sp by remember { mutableFloatStateOf(Danmaku.speed) }
                var ar by remember { mutableFloatStateOf(Danmaku.area) }
                SectionLabel("不透明度 ${(a * 100).toInt()}%")
                Slider(a, { a = it; Danmaku.alpha = it }, valueRange = 0.2f..1f, colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.Accent))
                SectionLabel("字号 ${(sz * 100).toInt()}%")
                Slider(sz, { sz = it; Danmaku.size = it }, valueRange = 0.6f..1.8f, colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.Accent))
                SectionLabel("速度 ${"%.1f".format(sp)}x")
                Slider(sp, { sp = it; Danmaku.speed = it }, valueRange = 0.5f..2f, colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = C.Accent))
                SectionLabel("显示区域")
                val areas = listOf(0.25f, 0.5f, 0.75f, 1f)
                ChipRow(listOf("1/4 屏", "半屏", "3/4 屏", "全屏"), areas.indexOfFirst { kotlin.math.abs(it - ar) < 0.01f }.coerceAtLeast(0)) { ar = areas[it]; Danmaku.area = ar }
                SectionLabel("类型")
                var top by remember { mutableStateOf(Danmaku.showTop) }
                var bottom by remember { mutableStateOf(Danmaku.showBottom) }
                var colorful by remember { mutableStateOf(Danmaku.colorful) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleChip("顶部弹幕", top) { top = it; Danmaku.showTop = it; danmuView?.reset() }
                    ToggleChip("底部弹幕", bottom) { bottom = it; Danmaku.showBottom = it; danmuView?.reset() }
                    ToggleChip("彩色", colorful) { colorful = it; Danmaku.colorful = it }
                }
                var off by remember(key) { mutableLongStateOf(Danmaku.offset(key)) }
                SectionLabel("时间校准（弹幕${if (off >= 0) "延后" else "提前"} ${kotlin.math.abs(off) / 1000.0} 秒，按这部剧记住）")
                fun setOff(v: Long) { off = v; Danmaku.setOffset(key, v); danmuView?.offsetMs = v; danmuView?.reset() }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(-5000L to "-5s", -1000L to "-1s", 0L to "归零", 1000L to "+1s", 5000L to "+5s").forEach { (d, l) ->
                        ToggleChip(l, false) { setOff(if (d == 0L) 0 else off + d) }
                    }
                }
                SectionLabel("屏蔽词（逗号分隔，支持 /正则/）")
                var words by remember { mutableStateOf(Danmaku.blockWords) }
                OutlinedTextField(words, { words = it }, singleLine = false, maxLines = 3, modifier = Modifier.fillMaxWidth(),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp), placeholder = { Text("剧透,前方高能,/^\\d+$/", color = C.Dim, fontSize = 13.sp) })
                Spacer(Modifier.height(6.dp))
                PillButton("应用屏蔽") { Danmaku.blockWords = words; val l = Danmaku.filter(dmRaw); danmuView?.setData(l); dmCount.intValue = l.size; Toast.makeText(self, "当前显示 ${l.size} 条", Toast.LENGTH_SHORT).show() }
            }
            1 -> {
                val bind = remember(key) { mutableStateOf(Danmaku.bind(key)) }
                var q by remember { mutableStateOf(PlayQueue.vod?.name?.let { Danmaku.splitName(it).first } ?: item?.title?.substringBeforeLast('.').orEmpty()) }
                var results by remember { mutableStateOf<List<Danmaku.Anime>>(emptyList()) }
                var picked by remember { mutableStateOf<Danmaku.Anime?>(null) }
                var eps by remember { mutableStateOf<List<Danmaku.Ep>>(emptyList()) }
                var busy by remember { mutableStateOf(false) }
                var msg by remember { mutableStateOf("") }
                LaunchedEffect(Unit) { if (q.isNotBlank() && results.isEmpty()) { busy = true; runCatching { Danmaku.search(q) }.onSuccess { results = it }.onFailure { msg = it.message ?: "" }; busy = false } }
                val cur = dmMatch.value
                if (cur != null) {
                    SectionLabel("当前弹幕：${Danmaku.parseAnimeTitle(cur.animeTitle).first} · ${cur.epTitle}")
                    if (cur.epIndex >= 0) {
                        Text("集数差了一集？点这里整部剧一起校正", color = C.Dim, fontSize = 11.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(-1 to "用上一集的弹幕", 1 to "用下一集的弹幕").forEach { (d, l) ->
                                ToggleChip(l, false) {
                                    val num = dmNum(); val k = cur.epIndex + d
                                    if (k >= 0) {
                                        val b = Danmaku.Bind(cur.animeId, cur.animeTitle, if (num == null) k else k - (num - 1))
                                        Danmaku.setBind(key, b); bind.value = b; loadDanmaku(index.intValue, force = true)
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                }
                SectionLabel(bind.value?.let { "已手动绑定：${Danmaku.parseAnimeTitle(it.title).first}" } ?: "匹配错了剧？搜索后选对应的剧和这一集，之后每集都按这个来")
                if (bind.value != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToggleChip("解除绑定，改回自动", false) { Danmaku.setBind(key, null); Danmaku.clearAuto(key); bind.value = null; loadDanmaku(index.intValue, force = true) }
                }
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(q, { q = it }, singleLine = true, modifier = Modifier.weight(1f), textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp))
                    Spacer(Modifier.width(8.dp))
                    PillButton("搜索") {
                        busy = true; msg = ""; picked = null
                        scope.launch { runCatching { Danmaku.search(q) }.onSuccess { results = it; if (it.isEmpty()) msg = "没有搜到" }.onFailure { msg = it.message ?: "搜索失败" }; busy = false }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp), color = C.Accent)
                if (msg.isNotBlank()) Text(msg, color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
                val p = picked
                if (p == null) results.forEach { a ->
                    Column(Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x1AFFFFFF)).clickable {
                        picked = a; busy = true
                        scope.launch { runCatching { Danmaku.episodes(a.id) }.onSuccess { eps = it }.onFailure { msg = it.message ?: "获取剧集失败" }; busy = false }
                    }.padding(10.dp)) {
                        Text(a.title, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${a.type} · ${a.count} 集", color = C.Sub, fontSize = 11.sp)
                    }
                } else {
                    Text("← ${p.title}", color = C.Accent, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp).clickable { picked = null })
                    Text("点当前正在播放的这一集对应的弹幕：", color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(vertical = 6.dp))
                    eps.forEachIndexed { k, e ->
                        Text(e.title.replace(Regex("^【[^】]*】\\s*"), ""), color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().clickable {
                                val num = dmNum()
                                val b = Danmaku.Bind(p.id, p.title, if (num == null) k else k - (num - 1))
                                Danmaku.setBind(key, b); bind.value = b; picked = null; results = emptyList()
                                loadDanmaku(index.intValue, force = true)
                                Toast.makeText(self, "已绑定，后面的集会自动对应", Toast.LENGTH_SHORT).show()
                            }.padding(vertical = 9.dp))
                    }
                }
            }
            else -> {
                var api by remember { mutableStateOf(Danmaku.api) }
                var backup by remember { mutableStateOf(Danmaku.backup) }
                SectionLabel("弹幕 API 地址（部署地址/TOKEN，兼容 danmu_api / 弹弹play）")
                OutlinedTextField(api, { api = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp))
                Spacer(Modifier.height(8.dp))
                SectionLabel("备用源（主源失败、没匹配到或没弹幕时依次尝试，多个用换行分隔，留空=不用）")
                OutlinedTextField(backup, { backup = it }, minLines = 2, modifier = Modifier.fillMaxWidth(), textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 13.sp))
                Text("当前使用：${Danmaku.cur}", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PillButton("保存并重新加载") { Danmaku.api = api; Danmaku.backup = backup; Danmaku.cur = ""; loadDanmaku(index.intValue, force = true) }
                    ToggleChip("恢复默认", false) { api = Danmaku.DEFAULT_API; backup = Danmaku.DEFAULT_BACKUP }
                }
                Text("公共部署默认限流 1 分钟 3 次弹幕请求，频繁切集可能暂时加载失败，可在服务端设 RATE_LIMIT_MAX_REQUESTS=0。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 10.dp))
            }
        }
    }
}

@Composable internal fun PlayerActivity.CastPanel(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val devices = remember { mutableStateListOf<CastDevice>() }
    var scanning by remember { mutableStateOf(true) }
    var round by remember { mutableIntStateOf(0) }
    LaunchedEffect(round) {
        scanning = true
        kotlinx.coroutines.coroutineScope {
            launch { runCatching { Dlna.discover(ctx) { d -> runOnUiThread { if (devices.none { it.control == d.control }) devices += d } } } }
            // 5.8.0：Chromecast / Google TV（手机有谷歌服务时）
            launch { runCatching { com.ggaag.filmbox.cast.GCast.discover(ctx) { d -> if (devices.none { it.control == d.control }) devices += d } } }
        }
        scanning = false
    }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        PanelTitle("投屏到电视")
        Text("手机和电视要连同一个 Wi-Fi，电视上打开「DLNA / 多屏互动 / 无线投屏」接收；有谷歌服务的手机还能投 Chromecast / Google TV。在线视频会经手机中转：自动选最高画质、去掉插播广告；加载了外挂字幕会一起投过去。投屏期间别退出播放页。", color = C.Sub, fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        var relay by remember { mutableStateOf(Store.castRelaySegments) }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Card).clickable { relay = !relay; Store.castRelaySegments = relay }.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("视频数据也经手机转发", color = Color.White, fontSize = 14.sp)
                Text("电视放不出来、一直转圈时打开；会占用手机的 Wi-Fi 带宽", color = C.Dim, fontSize = 11.sp)
            }
            Switch(relay, { relay = it; Store.castRelaySegments = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent))
        }
        Spacer(Modifier.height(8.dp))
        var adf by remember { mutableStateOf(Store.castAdFilter) }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Card).clickable { adf = !adf; Store.castAdFilter = adf }.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("投屏时去广告", color = Color.White, fontSize = 14.sp)
                Text("个别电视去广告后音画不同步，可以关掉试试；先点投屏页的「音画校正」", color = C.Dim, fontSize = 11.sp)
            }
            Switch(adf, { adf = it; Store.castAdFilter = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent))
        }
        Spacer(Modifier.height(12.dp))
        devices.forEach { d ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(if (castDevice.value?.control == d.control) C.Accent.copy(0.18f) else C.Card)
                .clickable { onClose(); startCast(d) }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (com.ggaag.filmbox.cast.GCast.isGcast(d)) Icons.Default.Cast else Icons.Default.Tv, null, tint = Color.White)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (d.model.isNotBlank()) Text(d.model, color = C.Dim, fontSize = 11.sp, maxLines = 1)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        if (scanning) Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(color = C.Accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(10.dp))
            Text("正在搜索设备…", color = C.Sub, fontSize = 13.sp)
        } else {
            if (devices.isEmpty()) Text("没找到可投屏的设备", color = C.Sub, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            PillButton("重新搜索") { round++ }
        }
        if (castDevice.value != null) { Spacer(Modifier.height(12.dp)); PillButton("退出投屏") { stopCast(); onClose() } }
        Spacer(Modifier.height(12.dp))
        Text("私密空间的视频不会投屏。部分线路需要特殊请求头，电视可能放不出来，换线路即可。", color = C.Dim, fontSize = 11.sp)
    }
}


// ---------------------------------------------------------------- 小组件
@Composable internal fun TopIcon(icon: ImageVector, tint: Color, onClick: () -> Unit) = IconButton(onClick = onClick) { Icon(icon, null, tint = tint) }
@Composable internal fun TextChip(t: String, color: Color = Color.White, onClick: () -> Unit) = Text(t, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium,
    modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(50)).background(Color(0x26FFFFFF)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 6.dp))
@Composable internal fun GlassButton(icon: ImageVector, box: androidx.compose.ui.unit.Dp, size: androidx.compose.ui.unit.Dp, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Box(modifier.size(box).clip(CircleShape).background(Color(0x4D000000)).border(1.dp, Color(0x33FFFFFF), CircleShape).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(size))
    }
/** 横屏全屏时系统状态栏是隐藏的，这里自己显示时间和电量 */
@Composable internal fun ClockBattery() {
    val ctx = LocalContext.current
    var now by remember { mutableStateOf("") }
    var batt by remember { mutableIntStateOf(-1) }
    var charging by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val f = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        while (true) {
            now = f.format(java.util.Date())
            runCatching {
                ctx.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.let { i ->
                    val l = i.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1); val sc = i.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                    if (l >= 0) batt = l * 100 / sc.coerceAtLeast(1)
                    charging = i.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0
                }
            }
            kotlinx.coroutines.delay(20_000)
        }
    }
    Column(horizontalAlignment = Alignment.End) {
        Text(now, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        if (batt >= 0) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (charging) Icons.Default.BatteryChargingFull else Icons.Default.BatteryStd, null, tint = if (batt <= 15 && !charging) Color(0xFFFF5370) else Color.White.copy(0.7f), modifier = Modifier.size(12.dp))
            Text("$batt%", color = Color.White.copy(0.7f), fontSize = 10.sp)
        }
    }
}
@Composable fun PillButton(t: String, onClick: () -> Unit) = Text(t, color = Color.White, fontSize = 14.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(C.AccentBrush).clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 9.dp))
@Composable internal fun ToggleChip(t: String, on: Boolean, onChange: (Boolean) -> Unit) = Text(t, color = if (on) Color.White else Color.White.copy(0.8f), fontSize = 13.sp,
    modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) C.Accent else Color(0x22FFFFFF)).clickable { onChange(!on) }.padding(horizontal = 14.dp, vertical = 7.dp))
@Composable fun ToggleChipPublic(t: String, on: Boolean, onChange: (Boolean) -> Unit) = ToggleChip(t, on, onChange)
@Composable internal fun PanelTitle(t: String) { Text(t, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.height(14.dp)) }
@Composable internal fun SectionLabel(t: String) { Spacer(Modifier.height(14.dp)); Text(t, color = C.Sub, fontSize = 13.sp); Spacer(Modifier.height(8.dp)) }
@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ChipRow(items: List<String>, sel: Int, onPick: (Int) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items.forEachIndexed { i, s ->
            Text(s, color = if (i == sel) C.Accent else Color.White, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (i == sel) C.Accent.copy(0.18f) else C.Card).clickable { onPick(i) }.padding(horizontal = 12.dp, vertical = 8.dp))
        }
    }
}



/** 定时关闭 + 小窗 + 后台播放：顶栏月亮按钮打开 */
@Composable internal fun PlayerActivity.SleepPanel() {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("定时与后台", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        SectionLabel("定时关闭" + when { sleepEndOfEp.value -> "：播完本集停止"; sleepAt.longValue > 0 -> "：${((sleepAt.longValue - System.currentTimeMillis()) / 60000 + 1).coerceAtLeast(1)} 分钟后停止"; else -> "" })
        val sleepOpts = listOf(0, -1, 15, 30, 45, 60, 90, 120)
        val sleepSel = when { sleepEndOfEp.value -> 1; sleepAt.longValue > 0 -> -1; else -> 0 }
        ChipRow(listOf("关闭", "播完本集", "15分", "30分", "45分", "60分", "90分", "120分"), sleepSel) { i ->
            val m = sleepOpts[i]
            sleepEndOfEp.value = m == -1
            sleepAt.longValue = if (m > 0) System.currentTimeMillis() + m * 60_000L else 0L
            flash(when { m == 0 -> "已取消定时关闭"; m == -1 -> "本集播完后停止"; else -> "$m 分钟后停止播放" })
        }
        Text("到点暂停；如果是在后台或小窗里播放，会顺便关掉播放页。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        SectionLabel("画中画（小窗）")
        var pip by remember { mutableStateOf(Store.autoPip) }
        ChipRow(listOf("按 Home 自动小窗", "不自动"), if (pip) 0 else 1) { pip = it == 0; Store.autoPip = pip }
        Spacer(Modifier.height(8.dp))
        PillButton("现在进入小窗") { if (enterPip()) panelS.value = "" }
        SectionLabel("后台播放")
        var bga by remember { mutableStateOf(Store.bgAudio) }
        ChipRow(listOf("后台/锁屏继续放声音", "离开就暂停"), if (bga) 0 else 1) { bga = it == 0; Store.bgAudio = bga }
        Text("小窗需要 Android 8.0+。关掉小窗或锁屏时，开了后台播放会继续放声音，通知栏、锁屏、耳机键都能控制。私密视频、投屏、VR 不支持。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
    }
}
