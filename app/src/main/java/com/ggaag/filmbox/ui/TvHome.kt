package com.ggaag.filmbox.ui

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.navigation.NavHostController
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.data.*
import kotlinx.coroutines.delay

// ======================= 电视：左侧导航栏 =======================

private data class RailItem(val route: String, val label: String, val icon: ImageVector)
private val railItems = listOf(
    RailItem(Routes.SEARCH, "搜索", Icons.Default.Search),
    RailItem(Routes.HOME, "首页", Icons.Default.Home),
    RailItem(Routes.SHORTS, "短视频", Icons.Default.SmartDisplay),
    RailItem(Routes.LIVE, "直播", Icons.Default.LiveTv),
    RailItem(Routes.LOCAL, "本地", Icons.Default.VideoLibrary),
    RailItem(Routes.DL, "下载", Icons.Default.Download),
    RailItem(Routes.HISTORY, "记录", Icons.Default.History),
    RailItem(Routes.FAVS, "收藏", Icons.Default.Favorite),
    RailItem(Routes.MINE, "我的", Icons.Default.Person),
)
/** 这些页面显示左侧导航栏 */
val tvRailRoutes = setOf(Routes.HOME, Routes.SHORTS, Routes.LIVE, Routes.LOCAL, Routes.DL, Routes.MINE, Routes.HISTORY, Routes.FAVS, Routes.SEARCH + "?q={q}")

@Composable
fun TvRail(nav: NavHostController, route: String?) {
    Column(Modifier.fillMaxHeight().width(84.dp).background(Brush.horizontalGradient(listOf(Color(0xFF0B0C10), Color(0xFF111217)))).padding(vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text("影匣", color = C.Accent, fontSize = 20.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.height(18.dp))
        railItems.forEach { r ->
            val sel = route == r.route || (r.route == Routes.SEARCH && route?.startsWith(Routes.SEARCH) == true)
            val src = remember { MutableInteractionSource() }
            val focused by src.collectIsFocusedAsState()
            Column(Modifier.padding(vertical = 3.dp).width(68.dp).clip(RoundedCornerShape(12.dp))
                .background(when { focused -> C.Accent; sel -> Color(0x22FFFFFF); else -> Color.Transparent })
                .clickable(src, null) {
                    if (!sel) nav.navigate(if (r.route == Routes.SEARCH) Routes.search() else r.route) {
                        popUpTo(Routes.HOME) { saveState = true }; launchSingleTop = true; restoreState = true
                    }
                }.padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(r.icon, null, tint = when { focused -> Color.White; sel -> C.Accent; else -> C.Sub }, modifier = Modifier.size(24.dp))
                Spacer(Modifier.height(2.dp))
                Text(r.label, color = when { focused -> Color.White; sel -> C.Accent; else -> C.Sub }, fontSize = 12.sp)
            }
        }
    }
}

// ======================= 电视：首页 =======================

@Composable
fun TvHome(nav: NavHostController, vm: HomeVm) {
    val history by Store.history.collectAsState()
    val favs by Store.favs.collectAsState()
    val current by Store.currentSite.collectAsState()
    var showSites by remember { mutableStateOf(false) }
    // 上方大图跟随当前焦点的影片
    var hero by remember { mutableStateOf<Vod?>(null) }
    LaunchedEffect(vm.items.size) { if (hero == null || vm.items.none { it.id == hero?.id }) hero = vm.items.firstOrNull() }
    val firstFocus = remember { FocusRequester() }
    var focusedOnce by remember { mutableStateOf(false) }
    LaunchedEffect(vm.items.isNotEmpty()) {
        if (vm.items.isNotEmpty() && !focusedOnce) { delay(250); runCatching { firstFocus.requestFocus() }; focusedOnce = true }
    }
    val cols = 6

    // 5.0.0：整屏背景跟着焦点换成那部片的海报（模糊、压暗），类似 Netflix 电视版。焦点停 300ms 才换，遥控器连按不闪
    var backdrop by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(hero?.pic) { delay(300); backdrop = hero?.pic }
    Box(Modifier.fillMaxSize()) {
    Crossfade(backdrop, animationSpec = androidx.compose.animation.core.tween(500), label = "bd") { pic ->
        if (pic != null) Box(Modifier.fillMaxSize()) {
            Poster(pic, Modifier.fillMaxSize().graphicsLayer { alpha = 0.32f }.then(if (android.os.Build.VERSION.SDK_INT >= 31) Modifier.blur(40.dp) else Modifier))
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color(0x66000000), 0.5f to Color(0xCC000000), 1f to C.Bg)))
        }
    }
    Column(Modifier.fillMaxSize()) {
        // ---------- 顶部：焦点影片大图
        Box(Modifier.fillMaxWidth().height(190.dp)) {
            Crossfade(hero, label = "hero") { h ->
                Box(Modifier.fillMaxSize()) {
                    if (h != null) {
                        Box(Modifier.fillMaxHeight().fillMaxWidth(0.62f).align(Alignment.CenterEnd)) {
                            Poster(h.pic, Modifier.fillMaxSize())
                            Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(C.Bg, Color(0x99000000), Color.Transparent))))
                            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.55f to Color.Transparent, 1f to C.Bg)))
                        }
                        Column(Modifier.fillMaxHeight().fillMaxWidth(0.55f).padding(start = 28.dp, top = 22.dp)) {
                            Text(h.name, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Black, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (h.remarks.isNotBlank()) { Tag(h.remarks, C.Gold); Spacer(Modifier.width(8.dp)) }
                                Text(listOf(h.year, h.area, h.typeName).filter { it.isNotBlank() }.joinToString(" · "), color = C.Sub, fontSize = 14.sp, maxLines = 1)
                            }
                            if (h.actor.isNotBlank()) Text("主演：${h.actor}", color = C.Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
                            val blurb = h.content.replace(Regex("<[^>]+>"), "").trim()
                            if (blurb.isNotBlank()) Text(blurb, color = C.Dim, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 19.sp, modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                }
            }
        }

        // ---------- 分类 + 片源
        val catList = listOf<Category?>(null) + vm.cats.filter { com.ggaag.filmbox.data.Kids.allowCategory(it.name) }
        LazyRow(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            item { TvPill(Store.source(current)?.name ?: "片源", Icons.Default.Dns, false) { showSites = true } }
            items(catList) { c -> TvPill(c?.name ?: "推荐", null, vm.cat == c?.id) { vm.selectCat(c?.id) } }
        }

        // ---------- 海报墙
        val grid = rememberLazyGridState()
        val reachEnd by remember { derivedStateOf { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= grid.layoutInfo.totalItemsCount - cols * 2 } }
        LaunchedEffect(reachEnd) { if (reachEnd) vm.more() }
        LazyVerticalGrid(GridCells.Fixed(cols), state = grid, contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 32.dp),
            horizontalArrangement = Arrangement.spacedBy(18.dp), verticalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxSize()) {
            if (vm.cat == null && history.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        Text("继续观看", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 10.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp)) {
                            items(history.take(15), key = { it.siteKey + "|" + it.vodId }) { h -> TvContinueCard(h) { nav.navigate(Routes.detail(h.siteKey, h.vodId)) } }
                        }
                    }
                }
            }
            val ups = favs.filter { it.updated }
            if (vm.cat == null && ups.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Text("追更 · ${ups.size} 部有更新", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 10.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(vertical = 6.dp, horizontal = 4.dp)) {
                        items(ups, key = { it.key }) { f -> VodCard(f.name, f.pic, f.remarks, Modifier.width(150.dp), badge = "更新") { nav.navigate(Routes.detail(f.siteKey, f.vodId)) } }
                    }
                }
            }
            if (vm.cat == null && (history.isNotEmpty() || ups.isNotEmpty()))
                item(span = { GridItemSpan(maxLineSpan) }) { Text("最近更新", color = C.Text, fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            itemsIndexed(vm.items, key = { _, v -> v.siteKey + v.id }) { i, v ->
                VodCard(v.name, v.pic, v.remarks, modifier = if (i == 0) Modifier.focusRequester(firstFocus) else Modifier, sub = v.typeName, onFocus = { hero = v }) {
                    nav.navigate(Routes.detail(v.siteKey, v.id))
                }
            }
            if (vm.loading && vm.items.isEmpty()) items(cols * 2, contentType = { "sk" }) { SkeletonCard() }
            if (vm.loading && vm.items.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = C.Accent, modifier = Modifier.size(28.dp), strokeWidth = 2.dp) }
            }
            if (!vm.loading && vm.items.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Empty(vm.error?.let { "加载失败：$it" } ?: "这个分类暂时没有内容") { GradientButton("重新加载") { vm.reload() } }
            }
        }
    }
    }

    if (showSites) {
        AlertDialog(onDismissRequest = { showSites = false }, containerColor = C.Surface, title = { Text("切换片源", color = C.Text) },
            text = {
                androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(Store.enabledSources()) { s ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { Store.setCurrentSite(s.key); showSites = false }.padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(s.name, color = if (s.key == vm.siteKey) C.Accent else C.Text, fontSize = 15.sp, modifier = Modifier.weight(1f))
                            if (s.key == vm.siteKey) Icon(Icons.Default.Check, null, tint = C.Accent)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showSites = false; nav.navigate(Routes.SOURCES) }) { Text("管理片源", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { showSites = false }) { Text("关闭", color = C.Sub) } })
    }
}

@Composable
private fun TvPill(text: String, icon: ImageVector?, selected: Boolean, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Row(Modifier.clip(RoundedCornerShape(50)).background(when { focused -> C.Accent; selected -> Color(0x33FFFFFF); else -> Color(0x14FFFFFF) })
        .clickable(src, null, onClick = onClick).padding(horizontal = 16.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)) }
        Text(text, color = if (focused || selected) Color.White else C.Sub, fontSize = 14.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun TvContinueCard(h: HistoryItem, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(if (focused) 1.07f else 1f, label = "s")
    Column(Modifier.width(220.dp).zIndex(if (focused) 1f else 0f).clickable(src, null, onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).graphicsLayer { scaleX = scale; scaleY = scale }.clip(RoundedCornerShape(10.dp))
            .then(if (focused) Modifier.border(3.dp, C.Accent, RoundedCornerShape(10.dp)) else Modifier)) {
            Poster(h.pic, Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.5f to Color.Transparent, 1f to Color(0xCC000000))))
            Text(h.epName, color = Color.White, fontSize = 12.sp, modifier = Modifier.align(Alignment.BottomStart).padding(8.dp))
            if (h.duration > 0) LinearProgressIndicator(progress = { (h.position.toFloat() / h.duration).coerceIn(0f, 1f) },
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp), color = C.Accent, trackColor = Color.White.copy(0.2f))
        }
        Spacer(Modifier.height(8.dp))
        Text(h.name, color = if (focused) C.Accent else C.Text, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
