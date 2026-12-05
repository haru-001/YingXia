package com.ggaag.filmbox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.data.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SearchVm : ViewModel() {
    var query by mutableStateOf("")
    val results = mutableStateListOf<Vod>()
    val siteStats = mutableStateListOf<CmsApi.SiteResult>()
    /** 还有片源没回来（后台继续补结果） */
    var running by mutableStateOf(false)
    /** 主进度条：搜完八成，或已经有同名片，就先收起，不等最慢的源 */
    var busy by mutableStateOf(false)
    var searched by mutableStateOf(false)
    var filter by mutableStateOf<String?>(null)
    private var job: Job? = null

    /** 每个片源这次搜索用了多少毫秒 */
    fun speeds(): Map<String, Long> = siteStats.filter { it.error == null }.associate { it.site.key to it.ms }

    fun search(q: String, force: Boolean = false) {
        val k = q.trim(); if (k.isEmpty()) return
        // 结果已经在屏幕上、又按了一次搜索：当作「重新搜」，不走缓存
        val again = force || (k == query && searched && !running)
        query = k; searched = true; filter = null
        Store.searchHistory = listOf(k) + Store.searchHistory.filter { it != k }
        job?.cancel(); results.clear(); siteStats.clear()
        // 10 分钟内搜过同一个词：直接用上次的结果
        val ck = k + "|" + Store.enabledSources().joinToString(",") { it.key }.hashCode()
        if (!again) SearchCache.get(ck)?.let { (stats, list) -> siteStats.addAll(stats); results.addAll(list); running = false; busy = false; return }
        val total = Store.enabledSources().size.coerceAtLeast(1)
        job = viewModelScope.launch {
            running = true; busy = true
            CmsApi.searchAll(k).collect { r ->
                siteStats.add(r)
                // 按匹配度插入：同名排前面
                r.list.forEach { v -> results.add(v) }
                val sorted = results.sortedByDescending { CmsApi.matchScore(k, it.name) }
                results.clear(); results.addAll(sorted)
                if (busy && SearchCache.settled(k, siteStats.size, total, results)) busy = false
            }
            running = false; busy = false
            SearchCache.put(ck, siteStats.toList(), results.toList())
        }
    }
}

/** 搜索结果缓存（内存，10 分钟）；一键清除缓存会清掉 */
object SearchCache {
    private const val TTL = 10 * 60_000L
    private val map = object : LinkedHashMap<String, Triple<Long, List<CmsApi.SiteResult>, List<Vod>>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Triple<Long, List<CmsApi.SiteResult>, List<Vod>>>?) = size > 20
    }
    @Synchronized fun get(k: String) = map[k]?.takeIf { System.currentTimeMillis() - it.first < TTL }?.let { it.second to it.third }
    @Synchronized fun put(k: String, stats: List<CmsApi.SiteResult>, list: List<Vod>) { map[k] = Triple(System.currentTimeMillis(), stats, list) }
    @Synchronized fun clear() = map.clear()
    /** 什么时候可以先收起进度条：搜完 80%，或者已经有至少 2 个源搜到同名片 */
    fun settled(k: String, done: Int, total: Int, list: List<Vod>): Boolean =
        done * 5 >= total * 4 || list.filter { CmsApi.normName(it.name) == CmsApi.normName(k) }.map { it.siteKey }.distinct().size >= 2
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SearchScreen(nav: NavHostController, initial: String, vm: SearchVm = viewModel()) {
    var text by remember { mutableStateOf(initial.ifBlank { vm.query }) }
    val focus = remember { FocusRequester() }
    val kb = LocalSoftwareKeyboardController.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var history by remember { mutableStateOf(Store.searchHistory) }
    LaunchedEffect(Unit) { if (initial.isNotBlank() && initial != vm.query) vm.search(initial) else if (!vm.searched && !isTv(ctx)) focus.requestFocus() }
    // 输入联想（停顿 350ms 再查）
    var suggests by remember { mutableStateOf<List<Douban.Suggest>>(emptyList()) }
    LaunchedEffect(text) {
        if (text.isBlank() || (vm.searched && text == vm.query)) { suggests = emptyList(); return@LaunchedEffect }
        kotlinx.coroutines.delay(350)
        suggests = runCatching { Douban.suggest(text.trim()) }.getOrDefault(emptyList())
    }
    fun go(k: String) { if (com.ggaag.filmbox.ui.LinkInbox.offer(k, auto = true)) { kb?.hide(); return }; val kw = cleanKw(k); text = kw; suggests = emptyList(); kb?.hide(); vm.search(kw); history = Store.searchHistory }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(end = 12.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { nav.popBackStack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = C.Text) }
            Row(Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(50)).background(C.Card).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Search, null, tint = C.Sub, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (text.isEmpty()) Text("输入片名，全部片源一起搜", color = C.Dim, fontSize = 14.sp)
                    BasicTextField(text, { text = it; if (vm.searched && it != vm.query) vm.searched = false }, singleLine = true, textStyle = TextStyle(color = C.Text, fontSize = 14.sp), cursorBrush = SolidColor(C.Accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { kb?.hide(); if (!LinkInbox.offer(text, auto = true)) { vm.search(text); history = Store.searchHistory } }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus))
                }
                if (text.isNotEmpty()) Icon(Icons.Default.Close, null, tint = C.Sub, modifier = Modifier.size(18.dp).clickable { text = "" })
            }
            Spacer(Modifier.width(10.dp))
            Text("搜索", color = C.Accent, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.clickable { kb?.hide(); if (!LinkInbox.offer(text, auto = true)) { vm.search(text); history = Store.searchHistory } })
            // 电视上遥控器打字太累：手机扫码输入（5.0.0）
            if (LocalIsTv.current) { Spacer(Modifier.width(12.dp)); Text("📱 手机输入", color = C.Sub, fontSize = 14.sp, modifier = Modifier.clip(RoundedCornerShape(50)).clickable { nav.navigate(com.ggaag.filmbox.Routes.REMOTE) }.padding(horizontal = 10.dp, vertical = 6.dp)) }
        }

        if (!vm.searched && suggests.isNotEmpty() && text.isNotBlank()) {
            LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
                items(suggests) { sg ->
                    Row(Modifier.fillMaxWidth().clickable { go(sg.title) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Search, null, tint = C.Dim, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(sg.title, color = C.Text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(listOf(sg.year, sg.episode.takeIf { it.isNotBlank() }?.let { "${it}集" }).filterNotNull().filter { it.isNotBlank() }.joinToString(" · "), color = C.Dim, fontSize = 12.sp)
                    }
                }
            }
            return@Column
        }
        if (!vm.searched) {
          Column(Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            if (history.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("搜索历史", color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Icon(Icons.Default.DeleteOutline, null, tint = C.Sub, modifier = Modifier.clickable { Store.searchHistory = emptyList(); history = emptyList() })
                }
                FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    history.forEach { h -> Chip(h, false) { go(h) } }
                }
            }
            if (Store.enabledSources().isEmpty()) { Empty("还没有可用片源") { GradientButton("添加片源") { nav.navigate(Routes.SOURCES) } }; return@Column }
            HotBoard { go(it) }
          }
          return@Column
        }

        // 片源筛选（带结果数）
        val total = Store.enabledSources().size
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Chip("全部 ${vm.results.size}", vm.filter == null) { vm.filter = null } }
            items(vm.siteStats.filter { it.list.isNotEmpty() }) { s -> Chip("${s.site.name} ${s.list.size}", vm.filter == s.site.key) { vm.filter = s.site.key } }
        }
        if (vm.busy) LinearProgressIndicator(progress = { vm.siteStats.size.toFloat() / total.coerceAtLeast(1) }, modifier = Modifier.fillMaxWidth().height(2.dp), color = C.Accent, trackColor = C.Card)
        if (vm.running) Text("已搜 ${vm.siteStats.size}/$total 个片源" + if (!vm.busy) "，其余在后台继续补充" else "", color = C.Sub, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        val list = vm.results.filter { vm.filter == null || it.siteKey == vm.filter }
        // 同一部片合并成一张卡（按片源健康分选默认源），单个片源筛选时不合并
        val groups = remember(list.size, vm.filter, vm.query, vm.siteStats.size) { if (vm.filter == null) CmsApi.group(list, vm.query, vm.speeds()) else list.map { CmsApi.Group(it.siteKey + it.id, listOf(it)) } }
        val open = remember(vm.query) { mutableStateMapOf<String, Boolean>() }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(groups, key = { it.key }) { g ->
                Column {
                    val sp = vm.speeds()
                    SearchRow(g.main, g.items.size, g.items.mapNotNull { sp[it.siteKey] }.minOrNull()) { nav.navigate(Routes.detail(g.main.siteKey, g.main.id)) }
                    if (g.items.size > 1) {
                        val isOpen = open[g.key] == true
                        Text(if (isOpen) "收起其它片源 ▲" else "其它 ${g.items.size - 1} 个片源 ▼", color = C.Accent, fontSize = 12.sp,
                            modifier = Modifier.padding(start = 104.dp, top = 4.dp).clip(RoundedCornerShape(50)).clickable { open[g.key] = !isOpen }.padding(horizontal = 8.dp, vertical = 4.dp))
                        if (isOpen) g.items.drop(1).forEach { o ->
                            Row(Modifier.fillMaxWidth().padding(start = 104.dp).clip(RoundedCornerShape(8.dp)).clickable { nav.navigate(Routes.detail(o.siteKey, o.id)) }.padding(vertical = 8.dp, horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                HealthDot(o.siteKey); Spacer(Modifier.width(6.dp))
                                Text(o.siteName, color = C.Text, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1)
                                Text(o.remarks, color = C.Sub, fontSize = 12.sp, maxLines = 1)
                            }
                        }
                    }
                }
            }
            if (!vm.busy && !vm.running && list.isEmpty()) item {
                val failed = vm.siteStats.filter { it.error != null }
                if (failed.size == vm.siteStats.size && failed.isNotEmpty())
                    Empty("所有片源都请求失败了，检查网络或片源") { GradientButton("检查片源") { nav.navigate(Routes.SOURCES) } }
                else Empty("没有找到「${vm.query}」") { GradientButton("去源库添加更多片源") { nav.navigate(Routes.HUB) } }
            }
        }
    }
}

/** 片源健康小圆点：绿 好 / 黄 一般 / 红 差 / 灰 没数据 */
@Composable
fun HealthDot(siteKey: String) {
    val c = when (SourceHealth.level(siteKey)) { 0 -> C.Green; 1 -> C.Gold; 2 -> androidx.compose.ui.graphics.Color(0xFFFF5A5F); else -> C.Dim }
    Box(Modifier.size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(c))
}

@Composable
private fun SearchRow(v: Vod, sources: Int = 1, fastestMs: Long? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)) {
        Box(Modifier.width(92.dp).aspectRatio(0.7f).sharedPoster(v.siteKey + "|" + v.id).clip(RoundedCornerShape(10.dp))) { Poster(v.pic, Modifier.fillMaxSize()) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(vertical = 2.dp)) {
            Text(v.name, color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Text(listOf(v.year, v.area, v.typeName).filter { it.isNotBlank() }.joinToString(" / "), color = C.Sub, fontSize = 12.sp, maxLines = 1)
            if (v.actor.isNotBlank()) Text("主演：${v.actor}", color = C.Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Tag(v.siteName, C.Accent)
                if (sources > 1) Tag("$sources 个源" + (fastestMs?.let { " · 最快 %.1f 秒".format(it / 1000.0) } ?: ""), C.Green)
                else if (fastestMs != null) Tag("%.1f 秒".format(fastestMs / 1000.0), C.Green)
                if (v.remarks.isNotBlank()) Tag(v.remarks, C.Gold)
            }
        }
    }
}

@Composable
fun Tag(t: String, color: androidx.compose.ui.graphics.Color) {
    Text(t, color = color, fontSize = 11.sp, maxLines = 1, modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(color.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 2.dp))
}


/** 豆瓣片名 → 片源搜索词：去掉「第一季」、中文间空格 */
fun cleanKw(t: String): String = t.trim().replace(Regex("""\s*第[一1]季$"""), "").replace(Regex("""(?<=[\u4e00-\u9fa5])\s+(?=[\u4e00-\u9fa5第])"""), "")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HotBoard(onPick: (String) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var list by remember { mutableStateOf<List<Douban.Hot>?>(null) }
    var err by remember { mutableStateOf(false) }
    LaunchedEffect(tab) { list = null; err = false; runCatching { Douban.hot(if (tab == 0) "tv" else "movie") }.onSuccess { list = it }.onFailure { err = true } }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("热搜榜", color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        listOf("剧集", "电影").forEachIndexed { i, t ->
            Text(t, color = if (i == tab) C.Accent else C.Sub, fontSize = 13.sp, fontWeight = if (i == tab) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable { tab = i }.padding(horizontal = 10.dp, vertical = 5.dp))
        }
    }
    val l = list
    when {
        err -> Text("热搜加载失败（豆瓣连不上）", color = C.Dim, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp))
        l == null -> LinearProgressIndicator(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(2.dp), color = C.Accent, trackColor = C.Card)
        else -> Column(Modifier.padding(horizontal = 12.dp)) {
            l.take(30).chunked(2).forEachIndexed { r, pair ->
                Row {
                    pair.forEachIndexed { c, h ->
                        val n = r * 2 + c + 1
                        Row(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable { onPick(h.title) }.padding(horizontal = 6.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("$n", color = when (n) { 1 -> C.Accent2; 2 -> C.Accent; 3 -> C.Gold; else -> C.Dim }, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(24.dp))
                            Column(Modifier.weight(1f)) {
                                Text(h.title, color = C.Text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val sub = listOf(h.rate.takeIf { it.isNotBlank() }?.let { "$it 分" }, h.info.takeIf { it.isNotBlank() }).filterNotNull().joinToString(" · ")
                                if (sub.isNotBlank()) Text(sub, color = C.Dim, fontSize = 11.sp, maxLines = 1)
                            }
                        }
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
    Spacer(Modifier.height(24.dp))
}
