package com.ggaag.filmbox.ui

import com.ggaag.filmbox.data.Kids

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class HomeVm : ViewModel() {
    var siteKey by mutableStateOf("")
    var kids = Kids.on.value
    var cats by mutableStateOf<List<Category>>(emptyList())
    var cat by mutableStateOf<String?>(null)
    val items = mutableStateListOf<Vod>()
    var page = 1; var pageCount = 1
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    private var job: Job? = null

    fun ensure() {
        val s = Store.currentSource() ?: return
        if (s.key != siteKey) { siteKey = s.key; cats = emptyList(); cat = null; reload() }
    }

    fun reload() {
        val s = Store.source(siteKey) ?: return
        job?.cancel(); items.clear(); page = 1; pageCount = 1; error = null
        job = viewModelScope.launch {
            loading = true
            // 先显示上次缓存的内容（冷启动秒开），再后台刷新
            if (cats.isEmpty()) cats = CmsApi.cachedCategories(s)
            val cached = CmsApi.cachedList(s, cat)
            if (cached != null) { items.addAll(cached.list.filter(Kids::allow)); pageCount = cached.pageCount }
            runCatching { CmsApi.categories(s) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { cats = it }
            val r = CmsApi.list(s, cat, 1)
            if (r.error.isEmpty() || cached == null) { items.clear(); items.addAll(r.list.filter(Kids::allow)); pageCount = r.pageCount }
            error = if (items.isEmpty()) r.error.ifBlank { null } else null
            loading = false
        }
    }

    fun more() {
        if (loading || page >= pageCount) return
        val s = Store.source(siteKey) ?: return
        job = viewModelScope.launch {
            loading = true
            val r = CmsApi.list(s, cat, page + 1)
            if (r.error.isEmpty()) { page++; items.addAll(r.list.filter { n -> Kids.allow(n) && items.none { it.id == n.id } }) }
            loading = false
        }
    }

    fun selectCat(id: String?) { if (cat != id) { cat = id; reload() } }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(nav: NavHostController, vm: HomeVm = viewModel()) {
    val sources by Store.sources.collectAsState()
    val current by Store.currentSite.collectAsState()
    val history by Store.history.collectAsState()
    val favs by Store.favs.collectAsState()
    LaunchedEffect(sources, current) { vm.ensure() }
    val kidsOn by Kids.on.collectAsState()
    LaunchedEffect(kidsOn) { if (vm.kids != kidsOn) { vm.kids = kidsOn; vm.cat = null; vm.reload() } }
    var showSites by remember { mutableStateOf(false) }
    if (LocalIsTv.current && sources.isNotEmpty()) { TvHome(nav, vm); return }

    Column(Modifier.fillMaxSize()) {
        // ---------- 顶栏：Logo + 搜索框 + 片源
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            // 隐藏入口：长按 Logo 进入私密空间
            Text("影匣", fontSize = 23.sp, fontWeight = FontWeight.Black, color = C.Accent,
                modifier = Modifier.pointerInput(Unit) { detectTapGestures(onLongPress = { if (!Kids.on.value) com.ggaag.filmbox.vault.VaultActivity.open(ctx) }) }
                    // 电视遥控器：焦点移到 Logo 上长按确认键（无高亮，保持隐蔽）
                    .focusable().onPreviewKeyEvent { e ->
                        val k = e.nativeKeyEvent
                        if (k.action == android.view.KeyEvent.ACTION_DOWN && (k.keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER || k.keyCode == android.view.KeyEvent.KEYCODE_ENTER) && k.repeatCount == 3 && !Kids.on.value) {
                            com.ggaag.filmbox.vault.VaultActivity.open(ctx); true
                        } else false
                    })
            Spacer(Modifier.width(12.dp))
            Row(Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(50)).background(C.Card).clickable { nav.navigate(Routes.search()) }.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Search, null, tint = C.Sub, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("搜索影片、剧集、动漫", color = C.Dim, fontSize = 13.sp)
            }
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { showSites = true }) { Icon(Icons.Default.Dns, null, tint = C.Text) }
        }

        if (sources.isEmpty()) {
            Empty("还没有片源，去源库挑几个，或手动添加 CMS 接口") { GradientButton("打开源库") { nav.navigate(Routes.HUB) } }
            return@Column
        }

        // ---------- 分类
        val catList = listOf<Category?>(null) + vm.cats.filter { Kids.allowCategory(it.name) }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxWidth().height(40.dp)) {
            items(catList) { c ->
                val sel = vm.cat == c?.id
                Column(Modifier.fillMaxHeight().clickable { vm.selectCat(c?.id) }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(c?.name ?: "推荐", color = if (sel) C.Text else C.Sub, fontSize = if (sel) 17.sp else 15.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal)
                    Spacer(Modifier.height(3.dp))
                    Box(Modifier.width(16.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).background(if (sel) C.AccentBrush else Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))))
                }
            }
        }

        val gridState = rememberLazyGridState()
        val reachEnd by remember { derivedStateOf { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 >= gridState.layoutInfo.totalItemsCount - 6 } }
        LaunchedEffect(reachEnd) { if (reachEnd) vm.more() }

        PullToRefreshBox(isRefreshing = vm.loading && vm.items.isEmpty(), onRefresh = { vm.reload() }, modifier = Modifier.fillMaxSize()) {
            LazyVerticalGrid(GridCells.Adaptive(108.dp), state = gridState, contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxSize()) {
                if (vm.cat == null && !Kids.on.value) {
                    // 5.0.0：顶部大图改成豆瓣正在热播（带评分），点「播放」直接多源搜索；豆瓣连不上就用片源的最新内容
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        HeroCarousel(vm.items.take(6), onHot = { h -> nav.navigate(Routes.search(cleanKw(h.title))) }) { v -> nav.navigate(Routes.detail(v.siteKey, v.id)) }
                    }
                }
                if (vm.cat == null && history.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            SectionHeader("继续观看", "全部") { nav.navigate(Routes.HISTORY) }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
                                items(history.take(12), key = { it.siteKey + "|" + it.vodId }) { h -> ContinueCard(h) { nav.navigate(Routes.detail(h.siteKey, h.vodId)) } }
                            }
                        }
                    }
                }
                val ups = favs.filter { it.updated }
                if (vm.cat == null && ups.isNotEmpty()) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            SectionHeader("追更 · ${ups.size} 部有更新", "收藏") { nav.navigate(Routes.FAVS) }
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(horizontal = 4.dp)) {
                                items(ups, key = { it.key }) { f -> VodCard(f.name, f.pic, f.remarks, Modifier.width(104.dp), badge = "更新") { nav.navigate(Routes.detail(f.siteKey, f.vodId)) } }
                            }
                        }
                    }
                }
                if (vm.cat == null) item(span = { GridItemSpan(maxLineSpan) }) { SectionHeader("最近更新") }
                items(vm.items, key = { it.siteKey + it.id }, contentType = { "vod" }) { v ->
                    VodCard(v.name, v.pic, v.remarks, sub = v.typeName, sharedKey = v.siteKey + "|" + v.id) { nav.navigate(Routes.detail(v.siteKey, v.id)) }
                }
                if (vm.loading && vm.items.isEmpty()) items(12, contentType = { "sk" }) { SkeletonCard() }
                if (vm.loading && vm.items.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = C.Accent, modifier = Modifier.size(24.dp), strokeWidth = 2.dp) }
                }
                if (!vm.loading && vm.items.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    Empty(vm.error?.let { "加载失败：$it" } ?: "这个分类暂时没有内容") { GradientButton("重新加载") { vm.reload() } }
                }
            }
        }
    }

    if (showSites) {
        ModalBottomSheet(onDismissRequest = { showSites = false }, containerColor = C.Surface) {
            Text("切换片源", color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 20.dp))
            Spacer(Modifier.height(8.dp))
            Store.enabledSources().forEach { s ->
                Row(Modifier.fillMaxWidth().clickable { Store.setCurrentSite(s.key); showSites = false }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.name, color = if (s.key == vm.siteKey) C.Accent else C.Text, fontSize = 15.sp, modifier = Modifier.weight(1f))
                    if (s.key == vm.siteKey) Icon(Icons.Default.Check, null, tint = C.Accent)
                }
            }
            TextButton(onClick = { showSites = false; nav.navigate(Routes.SOURCES) }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("管理片源", color = C.Accent) }
            Spacer(Modifier.navigationBarsPadding().height(16.dp))
        }
    }
}

/** 首页大图轮播：豆瓣热播（剧集 + 电影各取前几部，有封面的） */
@Composable
private fun HeroCarousel(fallback: List<Vod>, onHot: (com.ggaag.filmbox.data.Douban.Hot) -> Unit, onVod: (Vod) -> Unit) {
    var hots by remember { mutableStateOf<List<com.ggaag.filmbox.data.Douban.Hot>?>(null) }
    LaunchedEffect(Unit) {
        hots = runCatching {
            val tv = com.ggaag.filmbox.data.Douban.hot("tv"); val mv = com.ggaag.filmbox.data.Douban.hot("movie")
            (tv.take(5).zip(mv.take(5)).flatMap { listOf(it.first, it.second) }).filter { it.cover.isNotBlank() }.take(8)
        }.getOrDefault(emptyList())
    }
    val h = hots
    when {
        h == null -> Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp).aspectRatio(16f / 8.5f).clip(RoundedCornerShape(16.dp)).shimmer())
        h.isNotEmpty() -> HotBanner(h, onHot)
        fallback.size >= 3 -> Banner(fallback, onVod)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HotBanner(list: List<com.ggaag.filmbox.data.Douban.Hot>, onClick: (com.ggaag.filmbox.data.Douban.Hot) -> Unit) {
    val pager = rememberPagerState { list.size }
    LaunchedEffect(pager) { while (true) { delay(5000); pager.animateScrollToPage((pager.currentPage + 1) % list.size) } }
    Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp)) {
        HorizontalPager(pager, contentPadding = PaddingValues(horizontal = 4.dp), pageSpacing = 10.dp) { i ->
            val v = list[i]
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 8.5f).clip(RoundedCornerShape(16.dp)).clickable { onClick(v) }) {
                // 竖版封面：背景放大模糊铺满，右侧放清晰的海报
                Poster(v.cover, Modifier.fillMaxSize().then(if (android.os.Build.VERSION.SDK_INT >= 31) Modifier.blur(24.dp) else Modifier), referer = "https://movie.douban.com/")
                Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color(0xEE000000), Color(0x88000000), Color(0x33000000)))))
                Box(Modifier.align(Alignment.CenterEnd).padding(14.dp).fillMaxHeight().aspectRatio(0.7f).clip(RoundedCornerShape(10.dp))) {
                    Poster(v.cover, Modifier.fillMaxSize(), referer = "https://movie.douban.com/")
                }
                Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(0.58f).padding(start = 18.dp)) {
                    Text("豆瓣热播", color = C.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(v.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (v.rate.isNotBlank()) { Text("★ ${v.rate}", color = C.Gold, fontSize = 14.sp, fontWeight = FontWeight.Bold); Spacer(Modifier.width(8.dp)) }
                        if (v.info.isNotBlank()) Text(v.info, color = Color.White.copy(0.75f), fontSize = 12.sp, maxLines = 1)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("▶ 播放", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(50)).background(C.AccentBrush).padding(horizontal = 16.dp, vertical = 7.dp))
                }
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(list.size) { i ->
                Box(Modifier.height(4.dp).width(if (i == pager.currentPage) 14.dp else 4.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (i == pager.currentPage) C.Accent else Color.White.copy(0.5f)))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Banner(list: List<Vod>, onClick: (Vod) -> Unit) {
    val pager = rememberPagerState { list.size }
    LaunchedEffect(pager) { while (true) { delay(4500); pager.animateScrollToPage((pager.currentPage + 1) % list.size) } }
    Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp)) {
        HorizontalPager(pager, contentPadding = PaddingValues(horizontal = 4.dp), pageSpacing = 10.dp) { i ->
            val v = list[i]
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 8.5f).clip(RoundedCornerShape(14.dp)).clickable { onClick(v) }) {
                Poster(v.pic, Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to Color(0xEE000000))))
                Column(Modifier.align(Alignment.BottomStart).padding(14.dp)) {
                    Text(v.name, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(listOf(v.typeName, v.year, v.remarks).filter { it.isNotBlank() }.joinToString(" · "), color = Color.White.copy(0.75f), fontSize = 12.sp, maxLines = 1)
                }
            }
        }
        Row(Modifier.align(Alignment.BottomEnd).padding(14.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(list.size) { i ->
                Box(Modifier.height(4.dp).width(if (i == pager.currentPage) 14.dp else 4.dp).clip(RoundedCornerShape(2.dp))
                    .background(if (i == pager.currentPage) C.Accent else Color.White.copy(0.5f)))
            }
        }
    }
}

@Composable
private fun ContinueCard(h: HistoryItem, onClick: () -> Unit) {
    Column(Modifier.width(150.dp).clickable(onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(10.dp))) {
            Poster(h.pic, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.5f to Color.Transparent, 1f to Color(0xCC000000))))
            Text(h.epName, color = Color.White, fontSize = 11.sp, modifier = Modifier.align(Alignment.BottomStart).padding(6.dp))
            if (h.duration > 0) LinearProgressIndicator(progress = { (h.position.toFloat() / h.duration).coerceIn(0f, 1f) },
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp), color = C.Accent, trackColor = Color.White.copy(0.2f))
        }
        Spacer(Modifier.height(5.dp))
        Text(h.name, color = C.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
