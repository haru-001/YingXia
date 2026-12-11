package com.ggaag.filmbox.ui

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.data.CmsApi
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.data.Vod
import com.ggaag.filmbox.download.DlMeta
import com.ggaag.filmbox.download.DlStatus
import com.ggaag.filmbox.download.DlTask
import com.ggaag.filmbox.download.DownloadService
import com.ggaag.filmbox.download.Downloads
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import com.ggaag.filmbox.vault.Vault
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.foundation.combinedClickable
import java.io.File

@Composable
fun DownloadScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val tasks by Downloads.tasks.collectAsState()
    val unlocked by Vault.unlocked.collectAsState()
    var pendingVault by remember { mutableStateOf<DlTask?>(null) }
    var moving by remember { mutableStateOf<Pair<String, Float>?>(null) }
    var menuFor by remember { mutableStateOf<DlTask?>(null) }

    fun moveToVault(t: DlTask) {
        scope.launch {
            moving = t.title to 0f
            runCatching {
                Vault.import(Uri.fromFile(File(t.file)), File(t.file).name, deleteSourceFile = File(t.file)) { p -> moving = t.title to p }
                Downloads.markMovedToVault(t.id)
            }.onSuccess { Toast.makeText(ctx, "已加密隐藏到私密空间", Toast.LENGTH_SHORT).show() }
                .onFailure { Toast.makeText(ctx, "失败：${it.message}", Toast.LENGTH_SHORT).show() }
            moving = null
        }
    }
    LaunchedEffect(unlocked) { if (unlocked) pendingVault?.let { pendingVault = null; moveToVault(it) } }

    var collapsed by remember { mutableStateOf(Store.dlCollapsed) }
    var groupMenu by remember { mutableStateOf<List<DlTask>?>(null) }
    var opening by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<Pair<List<DlTask>, DlTask?>?>(null) }
    val groups = remember(tasks) {
        tasks.groupBy { it.group }.values.map { l -> l.sortedWith(compareBy<DlTask> { it.meta?.ep ?: Int.MAX_VALUE }.thenBy { it.created }) }
            .sortedByDescending { l -> l.maxOf { it.created } }
    }

    /** 播放已下载的集：能连上片源就接上整条线路（没下的集在线播），连不上就只放已下载的 */
    fun playTask(t: DlTask) {
        val m = t.meta
        val site = m?.let { Store.source(it.siteKey) }
        if (m == null) {
            PlayQueue.local(listOf(PlayQueue.Item(t.title, Uri.fromFile(File(t.file)).toString(), false, File(t.file).name)), 0)
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java)); return
        }
        scope.launch {
            opening = true
            val vod = site?.let { s -> withTimeoutOrNull(6000) { runCatching { CmsApi.detail(s, m.vodId) }.getOrNull() } }
            opening = false
            val lines = vod?.let { CmsApi.parseLines(it) }.orEmpty()
            val li = lines.indexOfFirst { it.from == m.lineName }.takeIf { it >= 0 } ?: m.line.takeIf { it < lines.size }
            val eps = li?.let { lines[it].episodes }.orEmpty()
            val idx = eps.indexOfFirst { it.url == m.epUrl }.takeIf { it >= 0 } ?: eps.indexOfFirst { it.name == m.epName }
            if (vod != null && li != null && idx >= 0) {
                PlayQueue.online(vod, site, li, eps.map { it.name to it.url }, idx, 0, lines[li].from)
                // 线路里地址变了（片源更新）也认出已下载的集
                PlayQueue.items = PlayQueue.items.map { item ->
                    if (item.isDownloaded) item else tasks.firstOrNull { d -> d.status == DlStatus.DONE && d.meta?.group == m.group && d.meta.epName == item.title && File(d.file).exists() }
                        ?.let { d -> item.copy(url = Uri.fromFile(File(d.file)).toString(), needsResolve = false, localName = File(d.file).name, online = item.url) } ?: item
                }
            } else {
                val done = tasks.filter { it.meta?.group == m.group && it.status == DlStatus.DONE && File(it.file).exists() }.sortedBy { it.meta?.ep ?: 0 }
                val stub = Vod(m.vodId, m.vodName, m.pic, siteKey = m.siteKey, siteName = m.siteName)
                PlayQueue.offline(stub, site, m.line, m.lineName, done.map { d ->
                    PlayQueue.Item(d.meta!!.epName, Uri.fromFile(File(d.file)).toString(), false, File(d.file).name, key = d.meta.epUrl, online = d.meta.epUrl, ep = d.meta.ep)
                }, done.indexOfFirst { it.id == t.id }.coerceAtLeast(0))
                if (site != null) Toast.makeText(ctx, "片源暂时连不上，先播放已下载的集", Toast.LENGTH_SHORT).show()
            }
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
        }
    }
    Column(Modifier.fillMaxSize()) {
        TopBar("下载", onBack = if (LocalIsTv.current) null else ({ nav.popBackStack() })) {
            val active = tasks.any { it.status == DlStatus.RUNNING || it.status == DlStatus.WAITING }
            if (groups.size > 1) IconButton(onClick = {
                collapsed = if (collapsed.containsAll(groups.map { it.first().group })) emptySet() else groups.map { it.first().group }.toSet(); Store.dlCollapsed = collapsed
            }) { Icon(if (collapsed.containsAll(groups.map { it.first().group })) Icons.Default.UnfoldMore else Icons.Default.UnfoldLess, null, tint = C.Text) }
            if (tasks.isNotEmpty()) TextButton(onClick = { tasks.forEach { if (active) { if (it.status != DlStatus.DONE) Downloads.pause(it.id) } else if (it.status == DlStatus.PAUSED || it.status == DlStatus.FAILED) Downloads.resume(it.id) } }) {
                Text(if (active) "全部暂停" else "全部开始", color = C.Accent)
            }
        }
        if (tasks.isEmpty()) { Empty("还没有下载任务\n在影片详情页点「下载」选择剧集"); return@Column }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            groups.forEach { g ->
                val gid = g.first().group
                val m = g.firstNotNullOfOrNull { it.meta }
                val single = g.size == 1 && m == null
                val open = gid !in collapsed
                if (!single) item(key = "g_$gid") {
                    GroupHeader(g, m, open, onToggle = { collapsed = if (open) collapsed + gid else collapsed - gid; Store.dlCollapsed = collapsed },
                        onPlay = { (g.firstOrNull { it.status == DlStatus.DONE })?.let { playTask(it) } ?: Toast.makeText(ctx, "还没有下载完成的集", Toast.LENGTH_SHORT).show() },
                        onMore = { picker = g to null }, onLong = { groupMenu = g })
                }
                if (single || open) items(g, key = { it.id }) { t ->
                    TaskRow(t, indent = !single, onEps = { picker = g to t }, onPlay = { playTask(t) }, onClick = {
                        when (t.status) {
                            DlStatus.DONE -> picker = g to t
                            DlStatus.RUNNING, DlStatus.WAITING -> Downloads.pause(t.id)
                            else -> Downloads.resume(t.id)
                        }
                    }, onMenu = { menuFor = t })
                }
            }
        }
    }
    if (opening) Box(Modifier.fillMaxSize().background(Color(0x66000000)).clickable(enabled = false) {}, contentAlignment = Alignment.Center) {
        Column(Modifier.clip(RoundedCornerShape(14.dp)).background(C.Surface).padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = C.Accent); Spacer(Modifier.height(10.dp)); Text("正在连接片源获取剧集…", color = C.Sub, fontSize = 13.sp)
        }
    }
    picker?.let { (g, t) ->
        EpisodePickerSheet(g, t, onDismiss = { picker = null }, onDetail = { sk, id -> nav.navigate(Routes.detail(sk, id)) })
    }
    groupMenu?.let { g ->
        val m = g.firstNotNullOfOrNull { it.meta }
        AlertDialog(onDismissRequest = { groupMenu = null }, containerColor = C.Surface,
            title = { Text(g.first().groupName, color = C.Text, fontSize = 16.sp) },
            text = {
                Column {
                    MenuRow(Icons.Default.PlaylistAdd, "选集 / 继续下载其他集") { groupMenu = null; picker = g to null }
                    if (m != null) MenuRow(Icons.Default.Info, "打开详情页") { groupMenu = null; if (Store.source(m.siteKey) != null) nav.navigate(Routes.detail(m.siteKey, m.vodId)) }
                    MenuRow(Icons.Default.PlayArrow, "全部开始") { groupMenu = null; g.forEach { if (it.status == DlStatus.PAUSED || it.status == DlStatus.FAILED) Downloads.resume(it.id) } }
                    MenuRow(Icons.Default.Pause, "全部暂停") { groupMenu = null; g.forEach { if (it.status == DlStatus.RUNNING || it.status == DlStatus.WAITING) Downloads.pause(it.id) } }
                    MenuRow(Icons.Default.Delete, "删除整部（${g.size} 集）", MaterialTheme.colorScheme.error) { groupMenu = null; g.forEach { Downloads.remove(it.id) } }
                }
            }, confirmButton = {})
    }

    menuFor?.let { t ->
        AlertDialog(onDismissRequest = { menuFor = null }, containerColor = C.Surface,
            title = { Text(t.title, color = C.Text, fontSize = 16.sp) },
            text = {
                Column {
                    if (t.status == DlStatus.DONE) MenuRow(Icons.Default.Lock, "加密隐藏到私密空间") { menuFor = null; if (Vault.canSeal()) moveToVault(t) else pendingVault = t }
                    if (t.status == DlStatus.DONE) MenuRow(Icons.Default.PlayArrow, "直接播放") { menuFor = null; playTask(t) }
                    MenuRow(Icons.Default.PlaylistAdd, "选集 / 继续下载其他集") { val g = groups.firstOrNull { gg -> gg.any { it.id == t.id } } ?: listOf(t); menuFor = null; picker = g to t }
                    MenuRow(Icons.Default.Delete, "删除任务和文件") { menuFor = null; Downloads.remove(t.id) }
                }
            }, confirmButton = {})
    }
    if (pendingVault != null && !unlocked) {
        AlertDialog(onDismissRequest = { pendingVault = null }, containerColor = C.Surface, text = { VaultGate() }, confirmButton = {})
    }
    moving?.let { (name, p) ->
        AlertDialog(onDismissRequest = {}, containerColor = C.Surface, title = { Text("正在加密", color = C.Text) },
            text = { Column { Text(name, color = C.Sub, fontSize = 13.sp, maxLines = 1); Spacer(Modifier.height(10.dp)); LinearProgressIndicator(progress = { p }, color = C.Accent, modifier = Modifier.fillMaxWidth()) } },
            confirmButton = {})
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun GroupHeader(g: List<DlTask>, m: DlMeta?, open: Boolean, onToggle: () -> Unit, onPlay: () -> Unit, onMore: () -> Unit, onLong: () -> Unit) {
    val done = g.count { it.status == DlStatus.DONE }
    val running = g.count { it.status == DlStatus.RUNNING || it.status == DlStatus.WAITING }
    val failed = g.count { it.status == DlStatus.FAILED }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Card)
        .combinedClickable(onClick = onToggle, onLongClick = onLong).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(54.dp).aspectRatio(0.72f).clip(RoundedCornerShape(8.dp)).background(C.CardHi), contentAlignment = Alignment.Center) {
            if (!m?.pic.isNullOrBlank()) Poster(m!!.pic, Modifier.fillMaxSize()) else Icon(Icons.Default.VideoLibrary, null, tint = C.Sub)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(g.first().groupName, color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (m != null) Text(listOf(m.siteName, m.lineName).filter { it.isNotBlank() }.joinToString(" · "), color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("已下载 $done/${g.size}", color = if (done == g.size) C.Green else C.Sub, fontSize = 11.sp)
                if (running > 0) Text("  · 下载中 $running", color = C.Accent, fontSize = 11.sp)
                if (failed > 0) Text("  · 失败 $failed", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                Text("  · ${fmtSize(g.sumOf { if (it.status == DlStatus.DONE) File(it.file).length() else it.bytes })}", color = C.Dim, fontSize = 11.sp)
            }
            if (running > 0) {
                Spacer(Modifier.height(5.dp))
                LinearProgressIndicator(progress = { g.sumOf { it.progress.toDouble() }.toFloat() / g.size }, modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)), color = C.Accent, trackColor = C.CardHi)
            }
        }
        if (done > 0) IconButton(onClick = onPlay) { Icon(Icons.Default.PlayCircle, "播放", tint = C.Accent, modifier = Modifier.size(28.dp)) }
        Text("选集", color = C.Accent, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(C.Accent.copy(alpha = 0.15f)).clickable(onClick = onMore).padding(horizontal = 10.dp, vertical = 5.dp))
        Icon(if (open) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null, tint = C.Sub)
    }
}

@Composable
private fun TaskRow(t: DlTask, indent: Boolean, onEps: () -> Unit, onPlay: () -> Unit, onClick: () -> Unit, onMenu: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = if (indent) 18.dp else 0.dp).clip(RoundedCornerShape(12.dp)).background(if (indent) C.Surface else C.Card)
        .clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(9.dp)).background(C.CardHi).then(if (t.status == DlStatus.DONE) Modifier.clickable(onClick = onPlay) else Modifier), contentAlignment = Alignment.Center) {
            Icon(when (t.status) { DlStatus.DONE -> Icons.Default.PlayArrow; DlStatus.RUNNING -> Icons.Default.Pause; DlStatus.FAILED -> Icons.Default.Refresh; else -> Icons.Default.Download },
                null, tint = if (t.status == DlStatus.DONE) C.Green else C.Accent)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(if (indent) t.meta?.epName ?: t.title.substringAfterLast(' ') else t.title, color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (t.status != DlStatus.DONE) { Spacer(Modifier.height(5.dp)); LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)), color = C.Accent, trackColor = C.CardHi) }
            Spacer(Modifier.height(3.dp))
            val info = when (t.status) {
                DlStatus.RUNNING -> "${(t.progress * 100).toInt()}% · ${fmtSize(t.bytes)} · ${DownloadService.fmtSpeed(t.speed)}"
                DlStatus.DONE -> "已完成 · ${fmtSize(File(t.file).length())}" + (if (t.toVault) " · 解锁私密空间后自动移入" else "") + (if (t.error.isNotBlank()) " · ${t.error}" else "")
                DlStatus.FAILED -> "失败：${t.error}"
                else -> "${t.status.label} · ${(t.progress * 100).toInt()}%"
            }
            Text(info, color = if (t.status == DlStatus.FAILED) MaterialTheme.colorScheme.error else C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (t.status == DlStatus.DONE) Text("选集", color = C.Accent, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(50)).background(C.Accent.copy(alpha = 0.15f)).clickable(onClick = onEps).padding(horizontal = 10.dp, vertical = 5.dp))
        IconButton(onClick = onMenu) { Icon(Icons.Default.MoreVert, null, tint = C.Sub) }
    }
}

@Composable
fun MenuRow(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String, color: Color = C.Text, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 13.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(14.dp)); Text(text, color = color, fontSize = 15.sp)
    }
}

/** 找回下载对应的影片：优先原片源；原片源删了/连不上/旧任务没记录来源时，按片名在已启用的片源里找同名的 */
private suspend fun findVodFor(g: List<DlTask>): Triple<Vod, com.ggaag.filmbox.data.Source, String>? {
    val m = g.firstNotNullOfOrNull { it.meta }
    if (m != null) Store.source(m.siteKey)?.let { s ->
        withTimeoutOrNull(10000) { runCatching { CmsApi.detail(s, m.vodId) }.getOrNull() }?.let { return Triple(it, s, "") }
    }
    val name = g.first().groupName.trim()
    if (name.isBlank()) return null
    val sources = Store.enabledSources().sortedByDescending { it.key == m?.siteKey }.take(10)
    val found = kotlinx.coroutines.coroutineScope {
        sources.map { s ->
            async {
                withTimeoutOrNull(9000) { runCatching { CmsApi.search(s, name, timeout = 8).list }.getOrNull() }
                    ?.firstOrNull { it.name.trim() == name } ?.let { s to it }
            }
        }.awaitAll().filterNotNull()
    }
    for ((s, v) in found) {
        val d = withTimeoutOrNull(9000) { runCatching { CmsApi.detail(s, v.id) }.getOrNull() } ?: continue
        return Triple(d, s, if (m == null) "这个下载没有记录来源，已在「${s.name}」找到同名影片" else "原片源不可用，已在「${s.name}」找到同名影片")
    }
    return null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EpisodePickerSheet(g: List<DlTask>, focus: DlTask?, onDismiss: () -> Unit, onDetail: (siteKey: String, vodId: String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val tasks by Downloads.tasks.collectAsState()
    var loading by remember { mutableStateOf(true) }
    var result by remember { mutableStateOf<Triple<Vod, com.ggaag.filmbox.data.Source, String>?>(null) }
    LaunchedEffect(Unit) { result = findVodFor(g); loading = false }
    val m = (focus ?: g.firstOrNull { it.meta != null } ?: g.first()).meta
    var line by remember { mutableIntStateOf(-1) }
    var selecting by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf(setOf<Int>()) }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = C.Surface) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp).navigationBarsPadding()) {
            Text(g.first().groupName, color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (focus != null) Text("当前：${focus.meta?.epName ?: focus.title}", color = C.Sub, fontSize = 12.sp)
            val r = result
            if (loading) {
                Row(Modifier.padding(vertical = 30.dp).fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(color = C.Accent, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(10.dp)); Text("正在连接片源获取全部剧集…", color = C.Sub, fontSize = 13.sp)
                }
                return@Column
            }
            if (r == null) {
                Text("没能从片源获取到剧集（片源连不上，或已启用的片源里搜不到同名影片）。", color = C.Sub, fontSize = 13.sp, modifier = Modifier.padding(vertical = 20.dp))
                return@Column
            }
            val (vod, site, note) = r
            val lines = remember(vod) { CmsApi.parseLines(vod) }
            if (line < 0) line = lines.indexOfFirst { it.from == m?.lineName }.takeIf { it >= 0 } ?: (m?.line?.takeIf { it < lines.size } ?: 0)
            val eps = lines.getOrNull(line)?.episodes.orEmpty()
            if (note.isNotBlank()) Text(note, color = C.Gold, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            Spacer(Modifier.height(10.dp))
            if (lines.size > 1) Row(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                lines.forEachIndexed { i, l ->
                    Text(l.from.ifBlank { "线路${i + 1}" }, color = if (i == line) Color.White else C.Sub, fontSize = 13.sp,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(if (i == line) C.Accent else C.Card).clickable { line = i; picked = emptySet() }.padding(horizontal = 14.dp, vertical = 6.dp))
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (selecting) "选择要下载的集" else "点集数直接播放（已下载的放本地）", color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Text(if (selecting) "取消" else "多选下载", color = C.Accent, fontSize = 13.sp, modifier = Modifier.clip(RoundedCornerShape(50)).clickable { selecting = !selecting; picked = emptySet() }.padding(horizontal = 10.dp, vertical = 6.dp))
            }
            fun status(e: com.ggaag.filmbox.data.Episode): DlStatus? =
                tasks.firstOrNull { it.meta?.siteKey == site.key && it.meta.vodId == vod.id && (it.meta.epUrl == e.url || it.meta.epName == e.name) && it.status != DlStatus.FAILED }?.status
                    ?: g.firstOrNull { (it.meta?.epName ?: it.title.substringAfterLast(' ')) == e.name && it.status != DlStatus.FAILED }?.status
            Column(Modifier.heightIn(max = 380.dp).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                eps.chunked(4).forEachIndexed { row, chunk ->
                    Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        chunk.forEachIndexed { c, e ->
                            val i = row * 4 + c
                            val st = status(e)
                            val isFocus = focus != null && (focus.meta?.epUrl == e.url || focus.meta?.epName == e.name)
                            val sel = i in picked
                            Box(Modifier.weight(1f).height(42.dp).clip(RoundedCornerShape(10.dp))
                                .background(when { sel -> C.Accent; isFocus -> C.Accent.copy(alpha = 0.25f); else -> C.Card })
                                .clickable {
                                    if (selecting) { if (st == null || st == DlStatus.FAILED) picked = if (sel) picked - i else picked + i else Toast.makeText(ctx, "这集已下载/在下载", Toast.LENGTH_SHORT).show() }
                                    else {
                                        PlayQueue.online(vod, site, line, eps.map { it.name to it.url }, i, 0, lines[line].from)
                                        onDismiss(); ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
                                    }
                                }, contentAlignment = Alignment.Center) {
                                Text(e.name, color = if (sel) Color.White else C.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 6.dp))
                                when {
                                    st == DlStatus.DONE -> Icon(Icons.Default.DownloadDone, null, tint = C.Green, modifier = Modifier.size(14.dp).align(Alignment.TopEnd).padding(top = 2.dp, end = 2.dp))
                                    st != null -> Icon(Icons.Default.Downloading, null, tint = C.Gold, modifier = Modifier.size(14.dp).align(Alignment.TopEnd).padding(top = 2.dp, end = 2.dp))
                                }
                            }
                        }
                        repeat(4 - chunk.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (selecting) {
                    Button(onClick = {
                        picked.sorted().forEach { i -> enqueueDownload(ctx, scope, vod, site, line, lines[line].from, i, eps[i]) }
                        Toast.makeText(ctx, "已加入下载 ${picked.size} 集", Toast.LENGTH_SHORT).show(); picked = emptySet(); selecting = false
                    }, enabled = picked.isNotEmpty(), colors = ButtonDefaults.buttonColors(containerColor = C.Accent), modifier = Modifier.weight(1f)) { Text("下载所选 ${picked.size} 集") }
                } else {
                    val todo = eps.withIndex().filter { status(it.value) == null }
                    OutlinedButton(onClick = {
                        todo.forEach { (i, e) -> enqueueDownload(ctx, scope, vod, site, line, lines[line].from, i, e) }
                        Toast.makeText(ctx, "已加入下载 ${todo.size} 集", Toast.LENGTH_SHORT).show()
                    }, enabled = todo.isNotEmpty(), modifier = Modifier.weight(1f)) { Text(if (todo.isEmpty()) "已全部下载" else "下载剩余 ${todo.size} 集", color = C.Text) }
                    OutlinedButton(onClick = { onDismiss(); onDetail(site.key, vod.id) }, modifier = Modifier.weight(1f)) { Text("打开详情页", color = C.Text) }
                }
            }
        }
    }
}
