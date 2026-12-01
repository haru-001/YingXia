package com.ggaag.filmbox.player

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.ui.C
import kotlinx.coroutines.launch

/** 字幕文字：白字黑描边（用两层阴影模拟），不加底色不挡画面 */
@Composable internal fun SubtitleText(t: String, scale: Float, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.BottomCenter) {
        val st = TextStyle(color = Color.White, fontSize = (20 * scale).sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, lineHeight = (26 * scale).sp,
            shadow = Shadow(Color.Black, Offset(0f, 0f), 6f))
        Text(t, style = st.copy(color = Color.Black, shadow = Shadow(Color.Black, Offset(2f, 2f), 3f)))
        Text(t, style = st)
    }
}

/** 字幕 / 音轨面板（5.0.0） */
@Composable internal fun PlayerActivity.SubtitlePanel() {
    val ver = tracksVer.intValue
    val audios = remember(ver, engineName.value) { engine?.audioTracks().orEmpty() }
    val texts = remember(ver, engineName.value) { engine?.textTracks().orEmpty() }
    Column(Modifier.verticalScroll(rememberScrollState())) {
        PanelTitle("字幕与音轨")
        if (audios.size > 1) {
            SectionLabel("音轨（这部剧会记住你的选择）")
            ChipRow(audios.map { it.label }, audios.indexOfFirst { it.selected }) { chooseAudio(audios[it]); tracksVer.intValue++ }
        } else { SectionLabel("音轨"); Text(if (audios.size == 1) audios[0].label + "（只有这一条）" else "播放后才能读到音轨", color = C.Dim, fontSize = 12.sp) }

        SectionLabel("内嵌字幕")
        if (engine.isVlc) Text("VLC 内核不显示内嵌字幕，可在「更多」里换 Exo 内核；外挂字幕两个内核都能用。", color = C.Dim, fontSize = 12.sp)
        else if (texts.isEmpty()) Text("这个视频没有内嵌字幕", color = C.Dim, fontSize = 12.sp)
        else ChipRow(listOf("关闭") + texts.map { it.label }, texts.indexOfFirst { it.selected } + 1) { i ->
            if (i == 0) { engine?.selectText(null); embSubText.value = null } else { subCues.value = emptyList(); subName.value = ""; engine?.selectText(texts[i - 1].id) }
            tracksVer.intValue++
        }

        SectionLabel("外挂字幕" + if (subName.value.isNotBlank()) "：${subName.value}" else "")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("选本地文件") { pickSub.launch(arrayOf("*/*")) }
            if (subCues.value.isNotEmpty()) ToggleChip("关闭外挂", false) { subCues.value = emptyList(); subName.value = ""; extSubText.value = null }
        }
        OnlineSubSearch()

        SectionLabel("字幕时间偏移（外挂字幕）：${if (subOffset.longValue >= 0) "+" else ""}${"%.1f".format(subOffset.longValue / 1000.0)} 秒")
        ChipRow(listOf("-1秒", "-0.5秒", "归零", "+0.5秒", "+1秒"), -1) { i ->
            subOffset.longValue = when (i) { 0 -> subOffset.longValue - 1000; 1 -> subOffset.longValue - 500; 2 -> 0; 3 -> subOffset.longValue + 500; else -> subOffset.longValue + 1000 }
        }
        Text("字幕比声音早出来就点 +，晚了点 -。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
        SectionLabel("字幕大小")
        val sizes = listOf(70, 85, 100, 120, 145)
        ChipRow(listOf("很小", "小", "标准", "大", "很大"), sizes.indexOf(subSize.intValue)) { subSize.intValue = sizes[it]; Store.subSize = sizes[it] }
        SectionLabel("字幕位置（离底部）")
        val bots = listOf(3, 8, 14, 22)
        ChipRow(listOf("贴底", "标准", "偏上", "更上"), bots.indexOf(subBottom.intValue)) { subBottom.intValue = bots[it]; Store.subBottom = bots[it] }
    }
}

@Composable private fun PlayerActivity.OnlineSubSearch() {
    val item = currentItem() ?: return
    var q by remember(index.intValue) { mutableStateOf(Subtitles.query(PlayQueue.vod?.name ?: item.title.substringBeforeLast('.'), item.title)) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var results by remember { mutableStateOf<List<Subtitles.Online>>(emptyList()) }
    var files by remember { mutableStateOf<List<Subtitles.OnlineFile>>(emptyList()) }
    SectionLabel("在线搜字幕（射手网）")
    if (Store.assrtToken.isBlank()) { Text("先在「设置 → 字幕」里填射手网 token（assrt.net 免费注册）。", color = C.Dim, fontSize = 12.sp); return }
    Row(verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(q, { q = it }, singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 14.sp), cursorBrush = SolidColor(C.Accent),
            modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(Color(0x22FFFFFF)).padding(horizontal = 10.dp, vertical = 8.dp))
        Spacer(Modifier.width(8.dp))
        PillButton(if (busy) "搜索中" else "搜索") {
            if (busy) return@PillButton
            busy = true; msg = null; files = emptyList()
            lifecycleScope.launch {
                runCatching { Subtitles.search(q) }.onSuccess { results = it; if (it.isEmpty()) msg = "没搜到，换个关键词试试" }.onFailure { msg = it.message }
                busy = false
            }
        }
    }
    msg?.let { Text(it, color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp)) }
    val list = files.ifEmpty { null }
    if (list != null) list.forEach { f ->
        Text(f.name, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
            lifecycleScope.launch {
                runCatching { Subtitles.download(f.url) }.onSuccess { c -> if (c.isEmpty()) msg = "这个文件没读出字幕" else setExternalSubs(c, f.name) }
                    .onFailure { Toast.makeText(this@OnlineSubSearch, "下载失败：${it.message}", Toast.LENGTH_SHORT).show() }
            }
        }.padding(vertical = 8.dp, horizontal = 6.dp))
    } else results.forEach { r ->
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
            lifecycleScope.launch { runCatching { Subtitles.files(r.id) }.onSuccess { files = it; if (it.isEmpty()) msg = "这个字幕包里没有可用的字幕文件" }.onFailure { msg = it.message } }
        }.padding(vertical = 8.dp, horizontal = 6.dp)) {
            Text(r.name, color = Color.White, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (r.lang.isNotBlank()) Text(r.lang, color = C.Sub, fontSize = 11.sp)
        }
    }
}

/** 进度条拖动气泡：时间 + （本地文件）缩略图，跟着手指横向移动 */
@Composable internal fun PlayerActivity.SeekBubble(frac: Float, ms: Long) {
    val item = currentItem()
    val local = item != null && !item.url.startsWith("vault://") && (item.url.startsWith("file:") || item.url.startsWith("content:") || item.url.startsWith("/"))
    var thumb by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    // 每 2 秒一个桶，停顿 120ms 再取帧，免得拖得快时堆一大串
    val bucket = ms / 2000
    LaunchedEffect(bucket, local) {
        if (!local) return@LaunchedEffect
        kotlinx.coroutines.delay(120)
        thumb = Thumbs.frame(this@SeekBubble, item!!.url, bucket * 2000)?.asImageBitmapSafe() ?: thumb
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (local) 110.dp else 34.dp)) {
        val w = if (local) 160.dp else 90.dp
        val x = (maxWidth * frac - w / 2).coerceIn(0.dp, maxWidth - w)
        Column(Modifier.offset(x = x).width(w).clip(RoundedCornerShape(8.dp)).background(Color(0xDD000000)), horizontalAlignment = Alignment.CenterHorizontally) {
            if (local) {
                Box(Modifier.fillMaxWidth().height(80.dp).background(Color.Black)) {
                    thumb?.let { androidx.compose.foundation.Image(it, null, contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                }
            }
            Text("${PlayerActivity.fmt(ms)} / ${PlayerActivity.fmt(dur.longValue)}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 5.dp))
        }
    }
}

private fun android.graphics.Bitmap.asImageBitmapSafe() = runCatching { asImageBitmap() }.getOrNull()

/** 本地视频取帧（缩略图），一个文件一个 retriever，按时间缓存最近 60 张 */
internal object Thumbs {
    private var mmr: android.media.MediaMetadataRetriever? = null
    private var src = ""
    private val cache = object : LinkedHashMap<Long, android.graphics.Bitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, android.graphics.Bitmap>?) = size > 60
    }
    suspend fun frame(ctx: android.content.Context, uri: String, ms: Long): android.graphics.Bitmap? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        synchronized(this@Thumbs) {
            if (src != uri) { runCatching { mmr?.release() }; mmr = null; cache.clear(); src = uri }
            cache[ms]?.let { return@withContext it }
            val r = mmr ?: android.media.MediaMetadataRetriever().also { m ->
                runCatching { if (uri.startsWith("/")) m.setDataSource(uri) else if (uri.startsWith("file:")) m.setDataSource(android.net.Uri.parse(uri).path) else m.setDataSource(ctx, android.net.Uri.parse(uri)) }
                    .onFailure { return@withContext null }
                mmr = m
            }
            val b = runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
                else r.getFrameAtTime(ms * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull() ?: return@withContext null
            cache[ms] = b; b
        }
    }
    fun release() = synchronized(this) { runCatching { mmr?.release() }; mmr = null; src = ""; cache.clear() }
}

/** 儿童模式到时间：整屏挡住，输家长密码可以再看 30 分钟 */
@Composable internal fun PlayerActivity.KidsLockOverlay() {
    var pin by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(Color(0xF20B0C10)).clickable(enabled = false) {}, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text("⏰", fontSize = 48.sp)
        Spacer(Modifier.height(10.dp))
        Text("今天的观看时间用完啦", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
        Text("休息一下眼睛，明天再看吧", color = C.Sub, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(22.dp))
        Text("家长输入密码可再看 30 分钟", color = C.Dim, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        BasicTextField(pin, { if (it.length <= 4 && it.all(Char::isDigit)) { pin = it; wrong = false } }, singleLine = true,
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword),
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            textStyle = TextStyle(color = Color.White, fontSize = 22.sp, textAlign = TextAlign.Center), cursorBrush = SolidColor(C.Accent),
            modifier = Modifier.width(160.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x22FFFFFF)).padding(vertical = 10.dp))
        if (wrong) Text("密码不对", color = Color(0xFFFF5A5F), fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PillButton("继续看 30 分钟") {
                if (com.ggaag.filmbox.data.Kids.checkPin(pin)) { com.ggaag.filmbox.data.Kids.extraUntil = System.currentTimeMillis() + 30 * 60_000; kidsLock.value = false; engine?.play() } else wrong = true
            }
            PillButton("退出播放") { finish() }
        }
    }
}
