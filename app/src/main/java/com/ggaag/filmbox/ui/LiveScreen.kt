package com.ggaag.filmbox.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import coil.compose.AsyncImage
import com.ggaag.filmbox.data.Epg
import com.ggaag.filmbox.data.Live
import com.ggaag.filmbox.data.LiveWorker
import com.ggaag.filmbox.data.LivePlatform
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import kotlinx.coroutines.launch

/** 直播：电视直播（GitHub 开源直播源）+ 网络平台直播（虎牙、斗鱼、B 站、网易 CC） */
@Composable
fun LiveScreen(nav: NavHostController) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // 儿童模式：只有电视直播的少儿频道，没有平台直播
    val kids = com.ggaag.filmbox.data.Kids.on.collectAsState().value
    val tabs = listOf("电视直播") + if (kids) emptyList() else LivePlatform.PLATFORMS.map { it.second }
    if (tab >= tabs.size) tab = 0
    Column(Modifier.fillMaxSize()) {
        TopBar("直播")
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(tabs.size) { i -> Chip(tabs[i], tab == i) { tab = i } }
        }
        Spacer(Modifier.height(8.dp))
        if (tab == 0) TvLive() else PlatformLive(LivePlatform.PLATFORMS[tab - 1].first)
    }
}

private fun fmtTime(t: Long) = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(t))

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvLive() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val chans by Live.channels.collectAsState()
    val updated by Live.updatedAt.collectAsState()
    val refreshing by Live.refreshing.collectAsState()
    val alive by Live.alive.collectAsState()
    val favs by Live.favs.collectAsState()
    val recent by Live.recent.collectAsState()
    var group by rememberSaveable { mutableStateOf(if (Live.favs.value.isNotEmpty()) Live.FAV else "央视") }
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var probing by remember { mutableStateOf<String?>(null) }
    var showSrc by remember { mutableStateOf(false) }
    var onlyAlive by rememberSaveable { mutableStateOf(false) }

    fun refresh() = scope.launch {
        runCatching { Live.refresh() }
            .onSuccess { (n, fail) -> LiveWorker.schedule(ctx); Toast.makeText(ctx, "已更新 $n 个频道" + if (fail.isNotEmpty()) "（${fail.size} 个源没拉到：${fail.first()}）" else "", Toast.LENGTH_LONG).show() }
            .onFailure { Toast.makeText(ctx, it.message ?: "刷新失败", Toast.LENGTH_LONG).show() }
    }
    // 第一次打开、或者超过 12 小时没更新：自动刷新一次
    LaunchedEffect(Unit) { if (chans.isEmpty() || System.currentTimeMillis() - updated > 12 * 3600_000L) refresh() }

    // 每组台数一次算好（以前每个分组按钮都把 1000 多个台数一遍）
    val counts = remember(chans) { chans.groupingBy { it.group }.eachCount() }
    val kids = com.ggaag.filmbox.data.Kids.on.collectAsState().value
    val groups = remember(chans, favs.isEmpty(), recent.isEmpty(), kids) {
        if (kids) listOf("少儿").filter { (counts[it] ?: 0) > 0 } else listOfNotNull(Live.FAV.takeIf { favs.isNotEmpty() }, Live.RECENT.takeIf { recent.isNotEmpty() }) + Live.GROUPS.filter { (counts[it] ?: 0) > 0 }
    }
    if (groups.isNotEmpty() && group !in groups) group = groups.firstOrNull { it != Live.FAV && it != Live.RECENT } ?: groups.first()
    val shown = remember(chans, group, onlyAlive, alive, favs, recent, query, kids) {
        val q = query.trim().uppercase()
        // 搜索时在全部频道里找（台名或归一后的名字包含关键字）
        (if (q.isNotEmpty()) chans.filter { it.name.uppercase().contains(q) || it.key.contains(Live.norm(q)) } else Live.inGroup(group))
            .filter { !onlyAlive || alive[it.key] == true }
            .filter { !kids || it.group == "少儿" }
    }

    fun play(c: Live.Channel, list: List<Live.Channel> = shown) {
        PlayQueue.live(list.map { PlayQueue.Item(it.name, Live.lines(it).first(), false, key = it.key, lines = Live.lines(it), live = "tv") }, list.indexOf(c).coerceAtLeast(0))
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    refreshing -> "正在从 GitHub 拉取直播源…"
                    probing != null -> "测速中 $probing"
                    chans.isEmpty() -> "还没有频道"
                    else -> "${chans.size} 个频道 · ${fmtTime(updated)} 更新"
                }, color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
            TextButton(enabled = !refreshing && probing == null && shown.isNotEmpty(), onClick = {
                scope.launch {
                    probing = "0/${shown.size}"
                    val ok = Live.probe(shown) { d, n -> probing = "$d/$n" }
                    probing = null
                    Toast.makeText(ctx, "「$group」${shown.size} 个台里 $ok 个能连上，好线路已排到前面", Toast.LENGTH_LONG).show()
                }
            }) { Text("测速", color = C.Accent, fontSize = 13.sp) }
            TextButton(onClick = { showSrc = true }) { Text("源", color = C.Accent, fontSize = 13.sp) }
            IconButton(onClick = { searching = !searching; if (!searching) query = "" }) { Icon(if (searching) Icons.Default.Close else Icons.Default.Search, "搜台", tint = C.Accent) }
            IconButton(enabled = !refreshing, onClick = { refresh() }) {
                if (refreshing) CircularProgressIndicator(color = C.Accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                else Icon(Icons.Default.Refresh, "刷新直播源", tint = C.Accent)
            }
        }
        if (searching) OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("搜台名，比如 湖南、CCTV5", color = C.Dim) },
            colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp))
        // 上次看的台：一点就接着看
        val last = remember(recent, chans) { recent.firstOrNull()?.let { k -> chans.firstOrNull { it.key == k } } }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (last != null && query.isBlank()) item { Chip("▶ 继续看 ${last.name}", false) { play(last, Live.inGroup(Live.RECENT)) } }
            items(groups) { g ->
                val n = when (g) { Live.FAV -> favs.size; Live.RECENT -> recent.size; else -> counts[g] ?: 0 }
                Chip((if (g == Live.FAV) "★ " else "") + "$g $n", g == group && query.isBlank()) { group = g; query = "" }
            }
            if (alive.isNotEmpty()) item { Chip("只看能连上的", onlyAlive) { onlyAlive = !onlyAlive } }
        }
        if (group == Live.FAV && query.isBlank() && chans.isNotEmpty()) Text("长按频道可以收藏 / 取消收藏", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp))
        if (chans.isEmpty() && !refreshing) Empty("没拉到直播源\n国内连不上 GitHub 的话，到 设置 → 检查更新 里填「下载加速前缀」再刷新") {
            GradientButton("重新拉取") { refresh() }
        }
        LazyVerticalGrid(GridCells.Adaptive(150.dp), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 90.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(shown, key = { it.key }) { c ->
                val dead = alive[c.key] == false
                val fav = c.key in favs
                // 节目单：卡片出现在屏幕上才去查（列表是懒加载的，滚到哪查到哪）
                var now by remember(c.key) { mutableStateOf(Epg.cached(c.key)?.let { Epg.nowNext(it).first?.title }) }
                LaunchedEffect(c.key) { if (now == null) now = Epg.nowNext(Epg.today(c.key)).first?.title }
                Row(Modifier.clip(RoundedCornerShape(12.dp)).background(C.Card)
                    .combinedClickable(onLongClick = {
                        val on = Live.toggleFav(c.key)
                        Toast.makeText(ctx, if (on) "已收藏 ${c.name}" else "已取消收藏 ${c.name}", Toast.LENGTH_SHORT).show()
                    }) { play(c) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(C.CardHi), contentAlignment = Alignment.Center) {
                        if (c.logo.isNotBlank()) AsyncImage(c.logo, null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(3.dp))
                        else Icon(Icons.Default.LiveTv, null, tint = C.Accent, modifier = Modifier.size(22.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text((if (fav) "★ " else "") + c.name, color = if (dead) C.Dim else if (fav) C.Gold else C.Text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (dead) "暂时连不上" else now ?: "${c.urls.size} 条线路", color = if (dead) C.Dim else C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (showSrc) LiveSourcesDialog(onClose = { changed -> showSrc = false; if (changed) refresh() })
}

/** 直播源管理：开关内置源、添加自己的 m3u / txt 地址 */
@Composable
private fun LiveSourcesDialog(onClose: (Boolean) -> Unit) {
    var list by remember { mutableStateOf(Live.sources) }
    var changed by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    fun save(l: List<Live.Src>) { list = l; Live.sources = l; changed = true }
    AlertDialog(onDismissRequest = { onClose(changed) }, containerColor = C.Surface,
        title = { Text("直播源", color = C.Text) },
        text = {
            Column {
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(list, key = { it.url }) { s ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(s.name, color = C.Text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(s.url, color = C.Dim, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            if (!s.builtin) IconButton(onClick = { save(list - s) }) { Icon(Icons.Default.Delete, "删除", tint = C.Sub) }
                            Switch(s.on, { v -> save(list.map { if (it.url == s.url) it.copy(on = v) else it }) }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent))
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("名称") }, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(url, { url = it }, singleLine = true, label = { Text("m3u / txt 地址") }, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                Text("填 GitHub raw 地址或任何 m3u / txt 直播源，刷新时会自动合并去重", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val u = url.trim()
                if (u.startsWith("http") && list.none { it.url == u }) { save(list + Live.Src(name.trim().ifBlank { u.substringAfterLast('/') }, u)); name = ""; url = "" }
                else onClose(changed)
            }) { Text(if (url.isNotBlank()) "添加" else "完成", color = C.Accent) }
        },
        dismissButton = { TextButton(onClick = { save(Live.DEFAULTS) }) { Text("恢复默认", color = C.Sub) } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlatformLive(platform: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val favRooms by LivePlatform.favRooms.collectAsState()
    val cats = listOf(LivePlatform.Cat("★ 关注", LivePlatform.FAV_CAT)) + LivePlatform.cats[platform].orEmpty()
    var cat by remember(platform) { mutableStateOf(if (favRooms.any { it.platform == platform }) cats[0] else cats[1]) }
    var qn by remember { mutableIntStateOf(LivePlatform.quality) }
    var rooms by remember(platform) { mutableStateOf<List<LivePlatform.Room>>(emptyList()) }
    var page by remember(platform) { mutableIntStateOf(1) }
    var loading by remember(platform) { mutableStateOf(false) }
    var err by remember(platform) { mutableStateOf<String?>(null) }

    fun load(reset: Boolean) {
        if (loading) return
        loading = true; err = null
        val p = if (reset) 1 else page + 1
        scope.launch {
            runCatching { LivePlatform.rooms(platform, cat.id, p) }
                .onSuccess { r -> rooms = if (reset) r else (rooms + r).distinctBy { it.id }; page = p
                    if (r.isEmpty() && reset) err = if (cat.id == LivePlatform.FAV_CAT) "还没关注主播：长按房间就能关注" else "这个分类现在没人在播" }
                .onFailure { err = "加载失败：${it.message}" }
            loading = false
        }
    }
    LaunchedEffect(platform, cat) { load(true) }

    fun play(r: LivePlatform.Room) {
        PlayQueue.live(rooms.map { PlayQueue.Item("${it.anchor}：${it.title}", it.id, false, live = it.platform) }, rooms.indexOf(r).coerceAtLeast(0))
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LazyRow(Modifier.weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(cats) { c -> Chip(c.name, c == cat) { cat = c } }
            }
            if (platform == LivePlatform.HUYA || platform == LivePlatform.DOUYU)
                TextButton(onClick = { qn = (qn + 1) % 3; LivePlatform.quality = qn }) { Text(LivePlatform.QUALITY[qn], color = C.Accent, fontSize = 13.sp) }
            IconButton(enabled = !loading, onClick = { load(true) }) { Icon(Icons.Default.Refresh, "刷新", tint = C.Accent) }
        }
        err?.let { Text(it, color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp)) }
        if (loading && rooms.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = C.Accent)
        LazyVerticalGrid(GridCells.Adaptive(165.dp), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 90.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(rooms, key = { it.platform + it.id }) { r ->
                Column(Modifier.clip(RoundedCornerShape(10.dp)).combinedClickable(onLongClick = {
                    val on = LivePlatform.toggleFav(r)
                    Toast.makeText(ctx, if (on) "已关注 ${r.anchor}" else "已取消关注 ${r.anchor}", Toast.LENGTH_SHORT).show()
                    if (!on && cat.id == LivePlatform.FAV_CAT) rooms = rooms - r
                }) { play(r) }) {
                    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(10.dp)).background(C.Card)) {
                        AsyncImage(r.cover, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        Box(Modifier.fillMaxWidth().height(28.dp).align(Alignment.BottomCenter).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xAA000000)))))
                        Text(r.area, color = Color.White, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomStart).padding(6.dp))
                        Text(if (r.online >= 10000) "%.1f万".format(r.online / 10000f) else "${r.online}", color = Color.White, fontSize = 10.sp,
                            modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(r.title, color = C.Text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text((if (favRooms.any { it.platform == r.platform && it.id == r.id }) "★ " else "") + r.anchor, color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (rooms.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                    if (loading) CircularProgressIndicator(color = C.Accent, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                    else TextButton(onClick = { load(false) }) { Text("加载更多", color = C.Accent) }
                }
            }
        }
    }
}
