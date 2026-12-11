package com.ggaag.filmbox.ui

import android.Manifest
import android.app.Activity
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import com.ggaag.filmbox.player.PlayerActivity.Companion.fmt
import com.ggaag.filmbox.vault.Vault
import com.ggaag.filmbox.vault.VaultItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LocalVideo(val uri: Uri, val name: String, val folder: String, val duration: Long, val size: Long, val added: Long, val bucket: String = folder)

private suspend fun queryVideos(ctx: Context): List<LocalVideo> = withContext(Dispatchers.IO) {
    val out = mutableListOf<LocalVideo>()
    val col = if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    val proj = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Video.Media.DURATION, MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.BUCKET_ID)
    runCatching {
        ctx.contentResolver.query(col, proj, null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out += LocalVideo(ContentUris.withAppendedId(col, id), c.getString(1) ?: "video", c.getString(2) ?: "其他", c.getLong(3), c.getLong(4), c.getLong(5), c.getString(6) ?: (c.getString(2) ?: ""))
            }
        }
    }
    out
}

private fun hasVideoPermission(ctx: Context): Boolean {
    fun g(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    return when {
        Build.VERSION.SDK_INT >= 34 -> g(Manifest.permission.READ_MEDIA_VIDEO) || g(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> g(Manifest.permission.READ_MEDIA_VIDEO)
        else -> g(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
}

@Composable
fun LocalScreen(nav: NavHostController) {
    LocalVideos(nav)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LocalVideos(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(hasVideoPermission(ctx)) }
    var videos by remember { mutableStateOf<List<LocalVideo>>(emptyList()) }
    var folder by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<LocalVideo?>(null) }
    var previewFor by remember { mutableStateOf<LocalVideo?>(null) }
    var importing by remember { mutableStateOf<Pair<String, Float>?>(null) }
    var pendingImport by remember { mutableStateOf<List<LocalVideo>?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<Uri>()) }
    var confirmDelete by remember { mutableStateOf<List<LocalVideo>?>(null) }
    var deletingCount by remember { mutableIntStateOf(0) }
    androidx.activity.compose.BackHandler(enabled = selecting) { selecting = false; selected = emptySet() }
    val unlocked by Vault.unlocked.collectAsState()

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted = hasVideoPermission(ctx) }
    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = runCatching { ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: "视频"
            PlayQueue.local(listOf(PlayQueue.Item(name, uri.toString(), false, name)), 0)
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
        }
    }
    LaunchedEffect(granted) { if (granted) { loading = true; videos = queryVideos(ctx); loading = false } }

    fun requestPerm() {
        val perms = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
            Build.VERSION.SDK_INT <= 28 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        permLauncher.launch(perms)
    }

    val deleter = com.ggaag.filmbox.vault.rememberOriginalDeleter { failed ->
        if (failed > 0) Toast.makeText(ctx, "原文件没能删除，请到相册手动删除", Toast.LENGTH_LONG).show()
        scope.launch { videos = queryVideos(ctx) }
    }
    /** 删除本机视频：Android 11+ 系统一次确认整批删除；开了「所有文件访问」或 Android 10 及以下直接删 */
    val remover = com.ggaag.filmbox.vault.rememberOriginalDeleter { failed ->
        val ok = (deletingCount - failed).coerceAtLeast(0)
        when {
            failed == 0 -> Toast.makeText(ctx, "已删除 $ok 个视频", Toast.LENGTH_SHORT).show()
            ok == 0 -> Toast.makeText(ctx, "没有删除（已取消或没有权限）", Toast.LENGTH_SHORT).show()
            else -> Toast.makeText(ctx, "已删除 $ok 个，$failed 个没能删除", Toast.LENGTH_LONG).show()
        }
        deletingCount = 0
        scope.launch { videos = queryVideos(ctx) }
    }
    fun doDelete(list: List<LocalVideo>) {
        if (list.isEmpty()) return
        selecting = false; selected = emptySet()
        deletingCount = list.size
        val gone = list.map { it.uri }.toSet()
        videos = videos.filter { it.uri !in gone }        // 先从列表里拿掉，取消或失败时下面会重新读一遍
        remover(list.map { it.uri })
    }

    /** 批量加密（同时 2 个），全部完成后一次性删除原文件 */
    fun doImport(list: List<LocalVideo>) {
        if (list.isEmpty()) return
        selecting = false; selected = emptySet()
        scope.launch {
            importing = "准备中…" to 0f
            Vault.holdLock = true
            val r = Vault.importMany(list.map { it.uri to it.name }) { n, p -> importing = n to p }
            Vault.holdLock = false
            importing = null
            if (r.fail.isNotEmpty()) Toast.makeText(ctx, "${r.fail.size} 个加密失败：${r.fail.first()}", Toast.LENGTH_LONG).show()
            if (r.okCount > 0) Toast.makeText(ctx, "已加密 ${r.okCount} 个视频，解密还原后会回到原文件夹", Toast.LENGTH_SHORT).show()
            if (r.toDelete.isNotEmpty()) deleter(r.toDelete) else videos = queryVideos(ctx)
        }
    }
    val gate = rememberAllFilesGate()
    // 加密不用先解锁私密空间；只有旧版升级上来、还没输过一次密码的才需要解锁一次
    fun requestImport(list: List<LocalVideo>) = gate { if (Vault.canSeal()) doImport(list) else pendingImport = list }
    LaunchedEffect(unlocked) { if (unlocked) pendingImport?.let { pendingImport = null; doImport(it) } }

    if (!granted) {
        Empty("需要读取视频权限才能列出本机视频") {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                GradientButton("授权访问视频") { requestPerm() }
                Spacer(Modifier.height(10.dp))
                TextButton(onClick = { openDoc.launch(arrayOf("video/*")) }) { Text("或直接选择一个文件播放", color = C.Accent) }
            }
        }
        return
    }

    val groups = remember(videos) {
        videos.groupBy { it.bucket }.values.map { l -> FolderGroup(l.first().bucket, l.first().folder, l) }
            .sortedWith(compareByDescending<FolderGroup> { it.videos.maxOf { v -> v.added } })
    }
    var byFolder by remember { mutableStateOf(Store.localByFolder) }
    var collapsed by remember { mutableStateOf(Store.localCollapsed) }
    fun toggle(id: String) { collapsed = if (id in collapsed) collapsed - id else collapsed + id; Store.localCollapsed = collapsed }
    val shown = videos
    fun play(list: List<LocalVideo>, v: LocalVideo) {
        PlayQueue.local(list.map { PlayQueue.Item(it.name, it.uri.toString(), false, it.name) }, list.indexOf(v))
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
    }
        @Composable fun Tile(v: LocalVideo, list: List<LocalVideo>) {
            val isSel = v.uri in selected
            VideoTile(v, selecting, isSel, onClick = {
                if (selecting) selected = if (isSel) selected - v.uri else selected + v.uri else play(list, v)
            }, onLongClick = { if (!selecting) { selecting = true; selected = setOf(v.uri) } else selected = selected + v.uri },
                onMenu = { menuFor = v })
        }
    Box(Modifier.fillMaxSize()) {
        Column {
            if (selecting) {
                Row(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { selecting = false; selected = emptySet() }) { Icon(Icons.Default.Close, null, tint = C.Text) }
                    Text("已选 ${selected.size} 个", color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = {
                        if (selected.isEmpty()) Toast.makeText(ctx, "先选择要删除的视频", Toast.LENGTH_SHORT).show()
                        else confirmDelete = videos.filter { it.uri in selected }
                    }) { Icon(Icons.Default.Delete, "删除所选", tint = C.Text) }
                    val all = shown.isNotEmpty() && shown.all { it.uri in selected }
                    TextButton(onClick = { selected = if (all) emptySet() else shown.map { it.uri }.toSet() }) {
                        Text(if (all) "取消全选" else "全选", color = C.Accent)
                    }
                }
                AllFilesBanner(Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
            } else TopBar("本地视频") {
                // 5.8.0：「下载」不再占底部标签，从这里进
                val dl by com.ggaag.filmbox.download.Downloads.tasks.collectAsState()
                val running = dl.count { it.status == com.ggaag.filmbox.download.DlStatus.RUNNING || it.status == com.ggaag.filmbox.download.DlStatus.WAITING }
                if (!LocalIsTv.current) BadgedBox(badge = { if (running > 0) Badge(containerColor = C.Accent) { Text("$running") } }) {
                    IconButton(onClick = { nav.navigate(com.ggaag.filmbox.Routes.DL) }) { Icon(Icons.Default.Download, "下载", tint = C.Text) }
                }
                if (byFolder && groups.size > 1) IconButton(onClick = {
                    collapsed = if (collapsed.size >= groups.size) emptySet() else groups.map { it.id }.toSet(); Store.localCollapsed = collapsed
                }) { Icon(if (collapsed.size >= groups.size) Icons.Default.UnfoldMore else Icons.Default.UnfoldLess, "全部折叠/展开", tint = C.Text) }
                IconButton(onClick = { byFolder = !byFolder; Store.localByFolder = byFolder }) {
                    Icon(if (byFolder) Icons.Default.GridView else Icons.Default.Folder, if (byFolder) "平铺显示" else "按文件夹", tint = C.Text)
                }
                if (videos.isNotEmpty()) TextButton(onClick = { selecting = true }) { Text("多选", color = C.Accent) }
            }
            if (loading) Box(Modifier.fillMaxWidth().padding(40.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = C.Accent) }
            else if (shown.isEmpty()) Empty("没有找到视频")
            LazyVerticalGrid(GridCells.Adaptive(160.dp), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 90.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!byFolder) items(shown, key = { it.uri.toString() }) { v -> Tile(v, shown) }
                else groups.forEach { g ->
                    val open = g.id !in collapsed
                    item(key = "h_" + g.id, span = { GridItemSpan(maxLineSpan) }) {
                        val selIn = g.videos.count { it.uri in selected }
                        FolderHeader(g, open, selecting, selIn, onToggle = { toggle(g.id) }, onSelectAll = {
                            selected = if (selIn == g.videos.size) selected - g.videos.map { it.uri }.toSet() else selected + g.videos.map { it.uri }
                        }, onPlayAll = { play(g.videos, g.videos.first()) })
                    }
                    if (open) items(g.videos, key = { it.uri.toString() }) { v -> Tile(v, g.videos) }
                }
            }
        }
        if (selecting) ExtendedFloatingActionButton(onClick = {
                if (selected.isEmpty()) Toast.makeText(ctx, "先选择要加密的视频", Toast.LENGTH_SHORT).show()
                else requestImport(videos.filter { it.uri in selected })
            }, containerColor = C.Accent, contentColor = Color.White,
            modifier = Modifier.align(Alignment.BottomEnd).padding(18.dp), icon = { Icon(Icons.Default.Lock, null) }, text = { Text("加密隐藏 ${selected.size} 个") })
        else ExtendedFloatingActionButton(onClick = { openDoc.launch(arrayOf("video/*")) }, containerColor = C.Accent, contentColor = Color.White,
            modifier = Modifier.align(Alignment.BottomEnd).padding(18.dp), icon = { Icon(Icons.Default.FolderOpen, null) }, text = { Text("打开文件") })
    }

    menuFor?.let { v ->
        AlertDialog(onDismissRequest = { menuFor = null }, containerColor = C.Surface, title = { Text(v.name, color = C.Text, fontSize = 15.sp, maxLines = 2) },
            text = {
                Column {
                    MenuRow(Icons.Default.Image, "预览画面") { menuFor = null; previewFor = v }
                    MenuRow(Icons.Default.Lock, "加密隐藏（只能在影匣里看）") { menuFor = null; requestImport(listOf(v)) }
                    MenuRow(Icons.Default.Checklist, "多选（批量加密 / 批量删除）") { menuFor = null; selecting = true; selected = setOf(v.uri) }
                    MenuRow(Icons.Default.Delete, "删除", color = Color(0xFFE5484D)) { menuFor = null; confirmDelete = listOf(v) }
                    Text("加密后原文件会从相册消失，在私密空间里解密还原即可放回原处", color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(start = 12.dp, top = 4.dp))
                }
            }, confirmButton = {})
    }
    confirmDelete?.let { list ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, containerColor = C.Surface,
            title = { Text(if (list.size == 1) "删除这个视频？" else "删除 ${list.size} 个视频？", color = C.Text) },
            text = {
                Text((if (list.size == 1) list[0].name + "\n" else "") + "共 ${fmtSize(list.sumOf { it.size })}，会从手机里彻底删除（不进私密空间），无法恢复。",
                    color = C.Sub, fontSize = 13.sp)
            },
            confirmButton = { TextButton(onClick = { confirmDelete = null; doDelete(list) }) { Text("删除", color = Color(0xFFE5484D)) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消", color = C.Sub) } })
    }
    previewFor?.let { v -> PreviewDialog(v, onPlay = { previewFor = null; val l = videos.filter { it.bucket == v.bucket }; play(l, v) }, onDismiss = { previewFor = null }) }
    if (pendingImport != null && !unlocked) AlertDialog(onDismissRequest = { pendingImport = null }, containerColor = C.Surface, text = { VaultGate() }, confirmButton = {})
    importing?.let { (n, p) ->
        AlertDialog(onDismissRequest = {}, containerColor = C.Surface, title = { Text("正在加密", color = C.Text) },
            text = { Column { Text(n, color = C.Sub, fontSize = 13.sp, maxLines = 1); Spacer(Modifier.height(10.dp)); LinearProgressIndicator(progress = { p }, color = C.Accent, modifier = Modifier.fillMaxWidth()) } },
            confirmButton = {})
    }
}


private data class FolderGroup(val id: String, val name: String, val videos: List<LocalVideo>)

private fun thumb(ctx: Context, uri: Uri, ms: Long) = ImageRequest.Builder(ctx).data(uri).videoFrameMillis(ms)
    .decoderFactory(VideoFrameDecoder.Factory()).memoryCacheKey("$uri@$ms").crossfade(true).build()

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoTile(v: LocalVideo, selecting: Boolean, isSel: Boolean, onClick: () -> Unit, onLongClick: () -> Unit, onMenu: () -> Unit) {
    val ctx = LocalContext.current
    Column(Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(10.dp)).background(C.Card)) {
            AsyncImage(thumb(ctx, v.uri, (v.duration / 10).coerceIn(1000, 60_000)), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Text(fmt(v.duration), color = Color.White, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                .clip(RoundedCornerShape(4.dp)).background(Color(0x99000000)).padding(horizontal = 5.dp, vertical = 1.dp))
            if (selecting) Icon(if (isSel) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null,
                tint = if (isSel) C.Accent else Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(22.dp))
            else Icon(Icons.Default.MoreVert, null, tint = Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(20.dp).clickable { onMenu() })
            if (isSel) Box(Modifier.matchParentSize().background(C.Accent.copy(0.18f)))
        }
        Spacer(Modifier.height(5.dp))
        Text(v.name, color = C.Text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(fmtSize(v.size), color = C.Dim, fontSize = 10.sp)
    }
}

@Composable
private fun FolderHeader(g: FolderGroup, open: Boolean, selecting: Boolean, selIn: Int, onToggle: () -> Unit, onSelectAll: () -> Unit, onPlayAll: () -> Unit) {
    val ctx = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp)).background(C.Card).clickable { onToggle() }.padding(horizontal = 12.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Folder, null, tint = C.Gold, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(g.name, color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${g.videos.size} 个视频 · ${fmtSize(g.videos.sumOf { it.size })}", color = C.Sub, fontSize = 11.sp)
            }
            if (selecting) TextButton(onClick = onSelectAll) { Text(if (selIn == g.videos.size) "取消" else if (selIn > 0) "全选($selIn)" else "全选", color = C.Accent, fontSize = 13.sp) }
            else IconButton(onClick = onPlayAll) { Icon(Icons.Default.PlayCircle, "连续播放", tint = C.Accent) }
            Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = C.Sub)
        }
        if (!open) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                g.videos.take(4).forEach { v ->
                    AsyncImage(thumb(ctx, v.uri, (v.duration / 10).coerceIn(1000, 60_000)), null, contentScale = ContentScale.Crop,
                        modifier = Modifier.weight(1f).aspectRatio(16f / 9).clip(RoundedCornerShape(6.dp)).background(C.Surface))
                }
                repeat(4 - g.videos.take(4).size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

/** 预览：从片中均匀取 6 帧 */
@Composable
private fun PreviewDialog(v: LocalVideo, onPlay: () -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val dur = v.duration.coerceAtLeast(6_000)
    AlertDialog(onDismissRequest = onDismiss, containerColor = C.Surface,
        title = { Text(v.name, color = C.Text, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (0 until 3).forEach { r ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        (0 until 2).forEach { c ->
                            val t = dur * (r * 2 + c + 1) / 7
                            Box(Modifier.weight(1f).aspectRatio(16f / 9).clip(RoundedCornerShape(6.dp)).background(C.Card)) {
                                AsyncImage(thumb(ctx, v.uri, t), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                                Text(fmt(t), color = Color.White, fontSize = 9.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp)
                                    .background(Color(0x99000000)).padding(horizontal = 3.dp))
                            }
                        }
                    }
                }
                Text("${fmt(v.duration)} · ${fmtSize(v.size)} · ${v.folder}", color = C.Sub, fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(onClick = onPlay) { Text("播放", color = C.Accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭", color = C.Sub) } })
}
