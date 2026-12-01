package com.ggaag.filmbox.ui

import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.data.*
import com.ggaag.filmbox.download.DlMeta
import com.ggaag.filmbox.download.DlStatus
import com.ggaag.filmbox.download.Downloads
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import kotlinx.coroutines.launch

/** 从下载页「继续下载」跳过来：直接进入选集下载模式，并切到当时下载的线路 */
object DetailLaunch { var dl = false; var lineName: String? = null }

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(nav: NavHostController, siteKey: String, vodId: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val site = remember(siteKey) { Store.source(siteKey) }
    var vod by remember { mutableStateOf<Vod?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var line by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf(false) }
    var dlMode by remember { mutableStateOf(DetailLaunch.dl) }
    val launchLine = remember { DetailLaunch.lineName.also { DetailLaunch.dl = false; DetailLaunch.lineName = null } }
    val dlTasks by Downloads.tasks.collectAsState()
    var showSwitch by remember { mutableStateOf(false) }
    val favs by Store.favs.collectAsState()
    val history by Store.history.collectAsState()
    val hist = history.firstOrNull { it.siteKey == siteKey && it.vodId == vodId }

    LaunchedEffect(siteKey, vodId) {
        Store.clearFavUpdate(siteKey, vodId)
        if (site == null) { err = "片源已被删除"; return@LaunchedEffect }
        val r = runCatching { CmsApi.detail(site, vodId) }
        vod = r.getOrNull(); if (vod == null) err = r.exceptionOrNull()?.message ?: "没有找到这部影片"
        hist?.let { line = it.line }
        vod?.let { vv -> launchLine?.let { ln -> CmsApi.parseLines(vv).indexOfFirst { it.from == ln }.takeIf { it >= 0 }?.let { line = it } } }
    }

    val v = vod
    if (v == null) {
        Column(Modifier.fillMaxSize()) {
            TopBar("", onBack = { nav.popBackStack() })
            if (err != null) Empty(err!!) else DetailSkeleton()
        }
        return
    }
    val lines = remember(v) { CmsApi.parseLines(v) }
    if (line >= lines.size) line = 0
    val probes = remember(v) { mutableStateMapOf<Int, LineProbe.Result?>() }
    var userPicked by remember(v) { mutableStateOf(false) }
    // 自动选最快线路（4.6.0）：没看过的片测完就选最快；看过的片只有原线路测速失败才换。
    // 不再等最慢的线路超时：3 秒后按已测完的选一次，全部测完再选一次（用户手点过就不动）
    fun autoPickLine() {
        if (userPicked || launchLine != null) return
        if (hist != null && probes[hist.line]?.ok != false) return
        probes.filterValues { it != null && it.ok }.maxByOrNull { it.value!!.score() }?.let { line = it.key }
    }
    fun runProbe(autoPick: Boolean) {
        lines.forEachIndexed { i, l ->
            val u = l.episodes.firstOrNull()?.url ?: return@forEachIndexed
            if (!LineProbe.isDirect(u)) return@forEachIndexed
            probes[i] = null
            scope.launch {
                probes[i] = LineProbe.probe(u, site?.headers.orEmpty())
                if (autoPick && probes.values.none { it == null }) autoPickLine()
            }
        }
        if (autoPick) scope.launch { kotlinx.coroutines.delay(3000); if (probes.values.any { it == null }) autoPickLine() }
    }
    val best = probes.filterValues { it != null && it.ok }.maxByOrNull { it.value!!.score() }?.key
    val eps = lines.getOrNull(line)?.episodes.orEmpty()
    // 提前准备「点播放会放的那一集」：解析地址 + 预连接（停在这条线路 1.2 秒后才做，避免测速换线时白跑）
    LaunchedEffect(v, line) {
        kotlinx.coroutines.delay(1200)
        val ep = if (hist != null && hist.line == line && hist.ep < eps.size) hist.ep else 0
        eps.getOrNull(ep)?.let { e -> com.ggaag.filmbox.data.PlayResolver.prepare(e.url, site, lines.getOrNull(line)?.from.orEmpty()) }
    }

    fun play(i: Int, start: Long = 0, cast: Boolean = false) {
        PlayQueue.online(v, site, line, eps.map { it.name to it.url }, i, start, lines.getOrNull(line)?.from.orEmpty())
        ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("cast", cast))
    }

    // 5.0.0：按海报取色，背景渐变和播放按钮跟着这部片变
    val tint = rememberPosterColor(v.pic)
    val tintBrush = tint?.let { Brush.horizontalGradient(listOf(it, it.darken(0.35f))) }
    val secHeader: @Composable () -> Unit = {
            Box(Modifier.fillMaxWidth()) {
                // 背景：模糊海报（Android 12+ 真模糊，低版本用暗色渐变）
                Box(Modifier.matchParentSize()) {
                    Poster(v.pic, Modifier.fillMaxSize().then(if (Build.VERSION.SDK_INT >= 31) Modifier.blur(30.dp) else Modifier))
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint?.darken(0.6f)?.copy(alpha = 0.85f) ?: Color(0x99000000), C.Bg))))
                }
                Column(Modifier.statusBarsPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = Color.White) }
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = { nav.navigate(Routes.search(v.name)) }) { Icon(Icons.Default.Search, null, tint = Color.White) }
                    }
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        Box(Modifier.width(118.dp).aspectRatio(0.7f).sharedPoster(siteKey + "|" + vodId).clip(RoundedCornerShape(12.dp))) { Poster(v.pic, Modifier.fillMaxSize()) }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(v.name, color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(8.dp))
                            Text(listOf(v.year, v.area, v.typeName).filter { it.isNotBlank() }.joinToString(" · "), color = C.Sub, fontSize = 13.sp)
                            if (v.remarks.isNotBlank()) { Spacer(Modifier.height(6.dp)); Tag(v.remarks, C.Gold) }
                            if (v.director.isNotBlank()) Text("导演：${v.director}", color = C.Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                            if (v.actor.isNotBlank()) Text("主演：${v.actor}", color = C.Sub, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(6.dp))
                            Tag("来源：${v.siteName}", C.Accent)
                        }
                    }
                }
            }
    }
    val secHeaderOn = true
    val secActions: @Composable () -> Unit = {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                val playFr = remember { androidx.compose.ui.focus.FocusRequester() }
                val tv = LocalIsTv.current
                LaunchedEffect(v.id) { if (tv) { kotlinx.coroutines.delay(200); runCatching { playFr.requestFocus() } } }
                GradientButton(if (hist != null) "▶ 续播 ${hist.epName}" else "▶ 立即播放", Modifier.weight(1f).then(if (tv) Modifier.widthIn(max = 360.dp) else Modifier).focusRequester(playFr), brush = tintBrush) {
                    if (eps.isEmpty()) Toast.makeText(ctx, "没有可播放的剧集", Toast.LENGTH_SHORT).show()
                    else if (hist != null && hist.line == line && hist.ep < eps.size) play(hist.ep, hist.position) else play(0)
                }
                Spacer(Modifier.width(10.dp))
                val fav = favs.any { it.siteKey == siteKey && it.vodId == vodId }
                ActionIcon(if (fav) Icons.Default.Favorite else Icons.Default.FavoriteBorder, if (fav) "已收藏" else "收藏", if (fav) C.Accent2 else C.Text) { Store.toggleFav(v) }
                ActionIcon(Icons.Default.Download, if (dlMode) "完成" else "下载", if (dlMode) C.Accent else C.Text) { dlMode = !dlMode }
                ActionIcon(Icons.Default.Cast, "投屏", C.Text) {
                    if (eps.isEmpty()) Toast.makeText(ctx, "没有可播放的剧集", Toast.LENGTH_SHORT).show()
                    else if (hist != null && hist.line == line && hist.ep < eps.size) play(hist.ep, hist.position, cast = true) else play(0, cast = true)
                }
                ActionIcon(Icons.Default.SwapHoriz, "换源", C.Text) { showSwitch = true }
            }
    }
    val secActionsOn = true
    val secContent: @Composable () -> Unit = {
            Text(v.content, color = C.Sub, fontSize = 13.sp, lineHeight = 20.sp, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp).clickable { expanded = !expanded })
    }
    val secContentOn = v.content.isNotBlank()
    val secLines: @Composable () -> Unit = {
            SectionHeader("线路", "测速") { runProbe(false) }
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(lines) { i, l ->
                    val p = if (probes.containsKey(i)) probes[i] else Unit
                    val tag = when (p) { null -> " · 测速中"; is LineProbe.Result -> " · " + p.label() + (if (i == best && probes.size > 1) " 最快" else ""); else -> "" }
                    Chip("${l.from} (${l.episodes.size})$tag", i == line) { line = i; userPicked = true }
                }
            }
    }
    val secLinesOn = lines.size > 1
    val secEps: @Composable () -> Unit = {
            SectionHeader(if (dlMode) "点选要下载的集" else "选集 · ${eps.size}", if (dlMode && eps.isNotEmpty()) "全部下载" else null) {
                val todo = eps.withIndex().filter { (_, e) -> Downloads.statusFor(v.siteKey, v.id, e.url, dlTasks).let { it == null || it == DlStatus.FAILED } }
                todo.forEach { (i, e) -> enqueueDownload(ctx, scope, v, site, line, lines.getOrNull(line)?.from.orEmpty(), i, e) }
                Toast.makeText(ctx, if (todo.isEmpty()) "这条线路已经全部下载过了" else "已加入 ${todo.size} 个下载任务", Toast.LENGTH_SHORT).show()
            }
            // 长剧分组（每组 50 集）+ 倒序 + 看过的集变灰
            var reverse by remember(v.siteKey, v.id) { mutableStateOf(Store.epReverse(v.siteKey, v.id)) }
            val watchedSet = remember(v.siteKey, v.id, history) { Store.watched(v.siteKey, v.id) }
            val groupSize = 50
            val groupCount = (eps.size + groupSize - 1) / groupSize
            var group by remember(line, eps.size) { mutableIntStateOf(((hist?.takeIf { it.line == line }?.ep ?: 0) / groupSize).coerceIn(0, (groupCount - 1).coerceAtLeast(0))) }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (groupCount > 1) {
                        val order = (0 until groupCount).let { if (reverse) it.reversed() else it }
                        items(order.toList()) { gi ->
                            val a = gi * groupSize + 1; val b = minOf(eps.size, (gi + 1) * groupSize)
                            Chip(if (reverse) "$b-$a" else "$a-$b", gi == group) { group = gi }
                        }
                    }
                }
                if (eps.size > 1) Text(if (reverse) "倒序 ↑" else "正序 ↓", color = C.Sub, fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(50)).clickable { reverse = !reverse; Store.setEpReverse(v.siteKey, v.id, reverse) }.padding(horizontal = 10.dp, vertical = 6.dp))
            }
            val shownIdx = (group * groupSize until minOf(eps.size, (group + 1) * groupSize)).let { r -> if (groupCount <= 1) eps.indices else r }.toList().let { if (reverse) it.reversed() else it }
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp), maxItemsInEachRow = 4) {
                shownIdx.forEach { i -> val e = eps[i]
                    val watching = hist != null && hist.line == line && hist.ep == i
                    val seen = !watching && e.url in watchedSet
                    val dst = Downloads.statusFor(v.siteKey, v.id, e.url, dlTasks)
                    Box(Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (watching) C.Accent.copy(0.18f) else C.Card)
                        .clickable {
                            if (dlMode) {
                                if (dst != null && dst != DlStatus.FAILED) Toast.makeText(ctx, "${e.name} ${if (dst == DlStatus.DONE) "已下载" else "已在下载列表"}", Toast.LENGTH_SHORT).show()
                                else { enqueueDownload(ctx, scope, v, site, line, lines.getOrNull(line)?.from.orEmpty(), i, e); Toast.makeText(ctx, "已加入下载：${e.name}", Toast.LENGTH_SHORT).show() }
                            } else play(i)
                        }.padding(horizontal = 4.dp), contentAlignment = Alignment.Center) {
                        Text(e.name, color = if (watching) C.Accent else if (seen) C.Dim else C.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        when {
                            dst == DlStatus.DONE -> Icon(Icons.Default.DownloadDone, null, tint = C.Green, modifier = Modifier.size(13.dp).align(Alignment.TopEnd).padding(top = 2.dp))
                            dst != null && dst != DlStatus.FAILED -> Icon(Icons.Default.Downloading, null, tint = C.Gold, modifier = Modifier.size(13.dp).align(Alignment.TopEnd).padding(top = 2.dp))
                            dlMode -> Icon(Icons.Default.Download, null, tint = C.Accent, modifier = Modifier.size(12.dp).align(Alignment.TopEnd).padding(top = 2.dp))
                        }
                    }
                }
                // 补齐最后一行
                repeat((4 - shownIdx.size % 4) % 4) { Spacer(Modifier.weight(1f)) }
            }
            Spacer(Modifier.height(30.dp).navigationBarsPadding())
    }
    val secEpsOn = true
    // 5.0.0：平板 / 横屏大屏（宽 ≥ 840dp，非电视）左右两栏：左边海报信息，右边线路和选集
    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 840 && !LocalIsTv.current
    if (wide) Row(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(0.42f).fillMaxHeight()) {
            item { secHeader() }; item { secActions() }; if (secContentOn) item { secContent() }
        }
        LazyColumn(Modifier.weight(0.58f).fillMaxHeight().statusBarsPadding().padding(top = 8.dp)) {
            if (secLinesOn) item { secLines() }; item { secEps() }
        }
    } else LazyColumn(Modifier.fillMaxSize()) {
        item { secHeader() }; item { secActions() }; if (secContentOn) item { secContent() }; if (secLinesOn) item { secLines() }; item { secEps() }
    }

    if (showSwitch) {
        ModalBottomSheet(onDismissRequest = { showSwitch = false }, containerColor = C.Surface) { SwitchSourceSheet(v) { other -> showSwitch = false; nav.navigate(Routes.detail(other.siteKey, other.id)) } }
    }
}

fun enqueueDownload(ctx: android.content.Context, scope: kotlinx.coroutines.CoroutineScope, v: Vod, site: Source?, line: Int, lineName: String, ep: Int, e: Episode) {
    val meta = DlMeta(v.siteKey, v.siteName.ifBlank { site?.name.orEmpty() }, v.id, v.name, v.pic, line, lineName, ep, e.name, e.url)
    scope.launch {
        val t = runCatching { PlayResolver.resolve(ctx, e.url, site, lineName) }.getOrNull()
        if (t == null || !t.url.startsWith("http")) { Toast.makeText(ctx, "${e.name} 地址解析失败，无法下载", Toast.LENGTH_SHORT).show(); return@launch }
        Downloads.add("${v.name} ${e.name}", t.url, t.headers, toVault = com.ggaag.filmbox.data.Store.dlToVault, meta = meta)
    }
}

@Composable
private fun ActionIcon(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
    Column(Modifier.width(56.dp).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
        Text(label, color = C.Sub, fontSize = 11.sp)
    }
}

/** 换源：在其它片源里搜同名，匹配度 ≥80 的列出来 */
@Composable
private fun SwitchSourceSheet(v: Vod, onPick: (Vod) -> Unit) {
    val found = remember { mutableStateListOf<Vod>() }
    var done by remember { mutableIntStateOf(0) }
    val others = remember { Store.enabledSources().filter { it.key != v.siteKey } }
    LaunchedEffect(Unit) {
        CmsApi.searchAll(v.name, others).collect { r ->
            done++
            r.list.filter { CmsApi.matchScore(v.name, it.name) >= 80 }.forEach { found.add(it) }
        }
    }
    Column(Modifier.padding(horizontal = 20.dp).navigationBarsPadding()) {
        Text("换个片源 · ${v.name}", color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text(if (done < others.size) "正在搜索 $done/${others.size}…" else "共 ${found.size} 个结果", color = C.Sub, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.heightIn(max = 420.dp)) {
            itemsIndexed(found) { _, o ->
                Row(Modifier.fillMaxWidth().clickable { onPick(o) }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(o.name, color = C.Text, fontSize = 15.sp)
                        Text("${o.siteName} · ${o.remarks}", color = C.Sub, fontSize = 12.sp)
                    }
                    Icon(Icons.Default.ChevronRight, null, tint = C.Sub)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** 详情页加载中的骨架：海报 + 标题 + 简介 + 选集 */
@Composable
private fun DetailSkeleton() {
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row {
            Box(Modifier.width(120.dp).aspectRatio(0.7f).clip(RoundedCornerShape(10.dp)).shimmer())
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth(0.8f).height(20.dp).clip(RoundedCornerShape(4.dp)).shimmer())
                repeat(3) { Spacer(Modifier.height(10.dp)); Box(Modifier.fillMaxWidth(0.6f).height(12.dp).clip(RoundedCornerShape(4.dp)).shimmer()) }
            }
        }
        Spacer(Modifier.height(20.dp))
        repeat(3) { Box(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(4.dp)).shimmer()); Spacer(Modifier.height(8.dp)) }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) { repeat(4) { Box(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(8.dp)).shimmer()) } }
    }
}
