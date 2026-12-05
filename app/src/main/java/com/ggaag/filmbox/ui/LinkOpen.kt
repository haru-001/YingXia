package com.ggaag.filmbox.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.ggaag.filmbox.PendingNav
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.data.LinkHistory
import com.ggaag.filmbox.data.LinkParse
import com.ggaag.filmbox.data.Net
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request

/** 待处理的链接（剪贴板 / 分享 / 搜索框）：auto = 用户主动发来的，直接打开不用再问 */
object LinkInbox {
    data class Pending(val link: LinkParse.Link, val text: String, val auto: Boolean)
    val pending = MutableStateFlow<Pending?>(null)

    /** 剪贴板：同一段文字只提示一次 */
    fun checkClipboard(ctx: Context) {
        if (!Store.clipDetect) return
        val t = runCatching { (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() }.getOrNull() ?: return
        val h = t.hashCode().toString()
        if (h == Store.clipLast) return
        Store.clipLast = h
        LinkParse.detect(t)?.let { pending.value = Pending(it, t, auto = false) }
    }

    fun offer(text: String?, auto: Boolean): Boolean {
        val l = LinkParse.detect(text) ?: return false
        text?.hashCode()?.toString()?.let { Store.clipLast = it }
        pending.value = Pending(l, text.orEmpty(), auto); return true
    }

    /** 打开：视频进全屏播放器，图文进图集页 */
    suspend fun open(ctx: Context, l: LinkParse.Link, text: String = "") {
        val key = LinkHistory.keyOf(text)
        when (l) {
            is LinkParse.Link.Douyin, is LinkParse.Link.DouyinLive, is LinkParse.Link.TikTok -> {
                val p = LinkParse.open(l)
                if (key.isNotBlank()) LinkHistory.add(LinkHistory.Entry(key, l.label, p.title.take(80), p.cover, p.author,
                    when { p.isGallery -> "图文 ${p.images.size} 张"; l is LinkParse.Link.DouyinLive -> "直播"; else -> "视频" }))
                when {
                    p.isGallery -> { LinkParse.gallery.value = p; PendingNav.route.value = Routes.DY_GALLERY }
                    p.direct -> play(ctx, p.title.take(60), p.video, resolve = false)
                    else -> play(ctx, p.title.take(60), LinkParse.DY_SCHEME + p.id)
                }
            }
            else -> {
                val (scheme, title) = LinkParse.bili(l)
                if (key.isNotBlank()) LinkHistory.add(LinkHistory.Entry(key, l.label, title.take(80), kind = "视频"))
                play(ctx, title, scheme)
            }
        }
    }
    fun play(ctx: Context, title: String, url: String, resolve: Boolean = true) {
        PlayQueue.local(listOf(PlayQueue.Item(title, url, resolve, title)), 0)
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
    }
}

/** 放在 AppRoot 里：识别到链接时弹出 */
@Composable fun LinkPrompt() {
    val p by LinkInbox.pending.collectAsState()
    val pend = p ?: return
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(pend) { mutableStateOf(false) }
    var err by remember(pend) { mutableStateOf<String?>(null) }
    var showLog by remember { mutableStateOf(false) }
    fun go() {
        if (busy) return
        busy = true; err = null
        scope.launch {
            runCatching { LinkInbox.open(ctx, pend.link, pend.text) }
                .onSuccess { LinkInbox.pending.value = null }
                .onFailure { err = it.message ?: "解析失败" }
            busy = false
        }
    }
    LaunchedEffect(pend) { if (pend.auto) go() }
    AlertDialog(onDismissRequest = { if (!busy) LinkInbox.pending.value = null }, containerColor = C.Surface,
        title = { Text(if (pend.auto) "正在打开${pend.link.label}" else "识别到${pend.link.label}链接", color = C.Text) },
        text = {
            Column {
                Text(pend.text.take(120), color = C.Sub, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
                if (busy) Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), color = C.Accent, strokeWidth = 2.dp); Spacer(Modifier.width(8.dp))
                    Text("解析中…", color = C.Sub, fontSize = 13.sp)
                }
                err?.let {
                    Text("解析失败：$it", color = Color(0xFFFF8A80), fontSize = 13.sp, modifier = Modifier.padding(top = 12.dp))
                    Text("查看解析日志", color = C.Accent, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp).clickable { showLog = true })
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { go() }) { Text(if (err != null) "重试" else "用影匣打开", color = C.Accent) } },
        dismissButton = { TextButton(enabled = !busy, onClick = { LinkInbox.pending.value = null }) { Text(if (pend.auto) "关闭" else "忽略", color = C.Sub) } })
    if (showLog) LinkLogDialog { showLog = false }
}

@Composable fun LinkLogDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val ver by LinkParse.logVer.collectAsState()
    val text = remember(ver) { LinkParse.logText() }
    AlertDialog(onDismissRequest = onDismiss, containerColor = C.Surface,
        title = { Text("链接解析日志", color = C.Text) },
        text = {
            Text(text.ifBlank { "还没有记录。复制或分享一个 B 站 / 抖音链接给影匣试试。" }, color = C.Sub, fontSize = 11.sp,
                modifier = Modifier.heightIn(max = 380.dp).verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            TextButton(onClick = {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("log", text))
                text.hashCode().toString().let { Store.clipLast = it }
                Toast.makeText(ctx, "日志已复制", Toast.LENGTH_SHORT).show()
            }) { Text("复制", color = C.Accent) }
        },
        dismissButton = { Row { TextButton(onClick = { LinkParse.clearLog() }) { Text("清空", color = C.Sub) }; TextButton(onClick = onDismiss) { Text("关闭", color = C.Sub) } } })
}

// ======================================================================= 抖音图文

@OptIn(ExperimentalFoundationApi::class)
@Composable fun DyGalleryScreen(nav: NavHostController) {
    val post by LinkParse.gallery.collectAsState()
    val p = post ?: run { LaunchedEffect(Unit) { nav.popBackStack() }; return }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState { p.images.size }
    var musicOn by remember { mutableStateOf(p.music.isNotBlank()) }
    var saving by remember { mutableStateOf(false) }
    BackHandler { nav.popBackStack() }

    // 背景音乐
    val music = remember(p.music) {
        if (p.music.isBlank()) null else androidx.media3.exoplayer.ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                androidx.media3.datasource.DefaultHttpDataSource.Factory().setUserAgent(LinkParse.DY_UA).setDefaultRequestProperties(mapOf("Referer" to LinkParse.DY_REFERER))))
            .build().apply { setMediaItem(androidx.media3.common.MediaItem.fromUri(p.music)); repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL; prepare() }
    }
    LaunchedEffect(musicOn, music) { music?.playWhenReady = musicOn }
    DisposableEffect(music) { onDispose { music?.release() } }

    fun save(list: List<Pair<Int, String>>) {
        if (saving) return
        saving = true
        scope.launch {
            var ok = 0
            list.forEach { (i, u) -> if (runCatching { saveImageToAlbum(ctx, u, "douyin_${p.id}_${i + 1}") }.isSuccess) ok++ }
            saving = false
            Toast.makeText(ctx, if (ok == list.size) "已保存 $ok 张到相册 Pictures/影匣" else "保存了 $ok / ${list.size} 张", Toast.LENGTH_SHORT).show()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize()) { i ->
            AsyncImage(ImageRequest.Builder(ctx).data(p.images[i].url).addHeader("Referer", LinkParse.DY_REFERER).addHeader("User-Agent", LinkParse.DY_UA).crossfade(true).build(),
                null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        // 顶栏
        Row(Modifier.fillMaxWidth().background(Color(0x66000000)).statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = Color.White) }
            Column(Modifier.weight(1f)) {
                Text(p.title, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("@${p.author} · ${pager.currentPage + 1}/${p.images.size}", color = Color.White.copy(0.7f), fontSize = 12.sp)
            }
            if (music != null) IconButton(onClick = { musicOn = !musicOn }) { Icon(if (musicOn) Icons.Default.MusicNote else Icons.Default.MusicOff, "背景音乐", tint = Color.White) }
        }
        // 底栏
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x66000000)).navigationBarsPadding().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)) {
            val cur = p.images.getOrNull(pager.currentPage)
            GalleryBtn(Icons.Default.Download, if (saving) "保存中…" else "保存这张") { cur?.let { save(listOf(pager.currentPage to it.url)) } }
            if (p.images.size > 1) GalleryBtn(Icons.Default.Collections, "全部保存") { save(p.images.mapIndexed { i, im -> i to im.url }) }
            if (cur?.live?.isNotBlank() == true) GalleryBtn(Icons.Default.PlayCircle, "播放实况") {
                musicOn = false
                LinkInbox.play(ctx, "${p.title.take(40)} · 实况 ${pager.currentPage + 1}", cur.live, resolve = false)
            }
        }
    }
}

@Composable private fun GalleryBtn(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(20.dp)).background(Color.White.copy(0.16f)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
        Text(label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

/** 下载图片存到相册 Pictures/影匣（webp 原样存，不转码） */
suspend fun saveImageToAlbum(ctx: Context, url: String, base: String): Unit = withContext(Dispatchers.IO) {
    val (bytes, ct) = Net.strictClient.newCall(Request.Builder().url(url).header("User-Agent", LinkParse.DY_UA).header("Referer", LinkParse.DY_REFERER).build()).execute().use { r ->
        if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
        r.body!!.bytes() to (r.header("Content-Type") ?: "image/jpeg")
    }
    val mime = when { ct.contains("webp") -> "image/webp"; ct.contains("png") -> "image/png"; ct.contains("heic") -> "image/heic"; else -> "image/jpeg" }
    val name = base + "." + mime.substringAfter('/')
    if (Build.VERSION.SDK_INT >= 29) {
        val cv = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name); put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime)
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/影匣")
        }
        val uri = ctx.contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: throw RuntimeException("相册写入失败")
        ctx.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
    } else {
        @Suppress("DEPRECATION")
        val pub = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "影匣")
        val dir = if (runCatching { pub.mkdirs() || pub.isDirectory }.getOrDefault(false) && pub.canWrite()) pub else (ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES) ?: ctx.filesDir)
        val f = java.io.File(dir, name); f.writeBytes(bytes)
        runCatching { android.media.MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null) }
    }
}

/** 设置：自建抖音解析服务器（DouK Lite） */
@Composable fun DoukDialog(onDone: () -> Unit) {
    val scope = rememberCoroutineScope()
    var server by remember { mutableStateOf(Store.doukServer) }
    var key by remember { mutableStateOf(Store.doukKey) }
    var msg by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDone, containerColor = C.Surface,
        title = { Text("抖音解析服务器", color = C.Text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("填自己搭的 DouK Lite。启用后抖音作品先走它，失败再用官方分享页；抖音直播间、TikTok 链接只能靠它。密钥清空就是关闭。", color = C.Sub, fontSize = 12.sp)
                OutlinedTextField(server, { server = it }, label = { Text("地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(key, { key = it }, label = { Text("密钥（API Key）") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation())
                msg?.let { Text(it, color = if (it.startsWith("✓")) C.Accent else Color(0xFFFF8A80), fontSize = 12.sp) }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                if (key.isBlank()) { Store.doukServer = server; Store.doukKey = ""; onDone(); return@TextButton }
                busy = true; msg = "检测中…"
                scope.launch {
                    runCatching { LinkParse.doukCheck(server, key) }
                        .onSuccess { Store.doukServer = server; Store.doukKey = key; msg = "✓ 已连接（$it）"; kotlinx.coroutines.delay(700); onDone() }
                        .onFailure { msg = "连不上：${it.message}" }
                    busy = false
                }
            }) { Text("保存", color = C.Accent) }
        },
        dismissButton = { TextButton(onClick = onDone) { Text("取消", color = C.Sub) } })
}

/** 5.6.0：解析记录。点一条重新解析（地址有时效，不存直链），右边删除；底部可改保存上限 */
@Composable fun LinkHistoryDialog(onDismiss: () -> Unit) {
    val ver by LinkHistory.ver.collectAsState()
    val list = remember(ver) { LinkHistory.list() }
    var max by remember { mutableIntStateOf(Store.linkHistoryMax) }
    val fmt = remember { java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()) }
    AlertDialog(onDismissRequest = onDismiss, containerColor = C.Surface,
        title = { Text("解析记录（${list.size}/${if (max > 0) max else "不保存"}）", color = C.Text) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (list.isEmpty()) Text(if (max > 0) "还没有记录。解析成功的链接会存在这里，点一下就能再打开。" else "已设为不保存。", color = C.Sub, fontSize = 13.sp)
                list.forEach { e ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(C.Card).clickable { onDismiss(); LinkInbox.offer(e.url, auto = true) }.padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (e.cover.isNotBlank()) AsyncImage(e.cover, null, Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop)
                        else Box(Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(C.Surface), contentAlignment = Alignment.Center) { Icon(Icons.Default.Link, null, tint = C.Sub) }
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text(e.title.ifBlank { e.url }, color = C.Text, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(listOf(e.label, e.kind, e.author, fmt.format(java.util.Date(e.time))).filter { it.isNotBlank() }.joinToString(" · "), color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { LinkHistory.remove(e.url) }, modifier = Modifier.size(32.dp)) { Icon(Icons.Default.Close, "删除", tint = C.Sub, modifier = Modifier.size(18.dp)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val c = LinkHistory.MAX_CHOICES; max = c[(c.indexOf(max).coerceAtLeast(0) + 1) % c.size]; LinkHistory.setMax(max)
            }) { Text("上限：${if (max > 0) "$max 条" else "不保存"}", color = C.Accent) }
        },
        dismissButton = { Row { if (list.isNotEmpty()) TextButton(onClick = { LinkHistory.clear() }) { Text("清空", color = C.Sub) }; TextButton(onClick = onDismiss) { Text("关闭", color = C.Sub) } } })
}
