package com.ggaag.filmbox.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.navigation.NavHostController
import com.ggaag.filmbox.data.Net
import com.ggaag.filmbox.data.Shorts
import com.ggaag.filmbox.data.Stats
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.player.MediaCache
import com.ggaag.filmbox.player.NextPreloader
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.absoluteValue
import kotlin.math.roundToInt

/** 短视频列表状态：每个频道各自一份，切回来还在原位置 */
class ShortsVm : ViewModel() {
    class Feed {
        val items = mutableStateListOf<Shorts.Item>()
        var page = 0; var end = false
        var loading by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        var index = 0
    }
    private val feeds = HashMap<String, Feed>()
    var channel by mutableStateOf("rcmd")
    var query by mutableStateOf("")
    private var job: Job? = null

    fun feed(key: String = channel): Feed = feeds.getOrPut(key) { Feed() }

    fun ensure() { if (channel != FAV && feed().items.isEmpty() && !feed().loading) more() }

    fun more() {
        val key = channel; val f = feed(key)
        if (f.loading || f.end || key == FAV) return
        f.loading = true; f.error = null
        job = viewModelScope.launch {
            val r = runCatching {
                if (key == SEARCH) Shorts.search(query, f.page + 1)
                else Shorts.load(Shorts.CHANNELS.firstOrNull { it.key == key } ?: throw RuntimeException("这个源已经删除了"), f.page + 1)
            }
            r.onSuccess { l -> f.page++; if (l.isEmpty() && key != "rcmd" && !key.startsWith("a_") && !key.startsWith("c_")) f.end = true; f.items.addAll(l.filter { n -> f.items.none { it.bvid == n.bvid } }) }
                .onFailure { f.error = it.message ?: "加载失败" }
            f.loading = false
            // 推荐流过滤掉长视频后可能不够一屏，再拉一次
            if (r.isSuccess && (key == "rcmd" || key.startsWith("a_") || key.startsWith("c_")) && f.items.size < 4 && f.page < 4) more()
        }
    }

    fun refresh() { val f = feed(); if (channel == FAV) return; f.items.clear(); f.page = 0; f.end = false; f.index = 0; more() }

    fun search(q: String) { query = q.trim(); if (query.isEmpty()) return; feeds.remove(SEARCH); channel = SEARCH; more() }

    companion object { const val FAV = "fav"; const val SEARCH = "search" }
}

@OptIn(UnstableApi::class)
@Composable
fun ShortsScreen(nav: NavHostController, vm: ShortsVm = viewModel()) {
    val ctx = LocalContext.current
    val custom by Shorts.custom.collectAsState()
    val channels = remember(custom) { Shorts.CHANNELS }
    var sourcesOpen by remember { mutableStateOf(false) }
    LaunchedEffect(vm.channel) { vm.ensure() }
    val favs by Shorts.favs.collectAsState()
    var searching by remember { mutableStateOf(false) }
    // 收藏夹：网格；点一个就在收藏里上下滑着看
    var favPlayFrom by remember { mutableStateOf<Int?>(null) }

    // 整个页面共用一个播放器，滑到哪一条就把它挂到那一页
    val player = remember {
        val http = OkHttpDataSource.Factory(Net.client).setUserAgent(Shorts.UA)
        // 只有 B 站的地址带 Referer（随机接口的快手 CDN 不需要）
        val withRef = androidx.media3.datasource.ResolvingDataSource.Factory(http) { spec ->
            if (Shorts.needsReferer(spec.uri.host)) spec.withAdditionalHeaders(mapOf("Referer" to Shorts.REFERER))
            else if (com.ggaag.filmbox.data.LinkParse.needsDyReferer(spec.uri.host)) spec.withAdditionalHeaders(mapOf("Referer" to com.ggaag.filmbox.data.LinkParse.DY_REFERER)) else spec
        }
        ExoPlayer.Builder(ctx).setMediaSourceFactory(ProgressiveMediaSource.Factory(MediaCache.wrap(ctx, withRef))).build().apply {
            repeatMode = Player.REPEAT_MODE_ONE
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember { mutableStateOf(true) }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_PAUSE -> { resumed = false; player.pause() }
                Lifecycle.Event.ON_RESUME -> resumed = true
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); player.release(); Stats.flush() }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val showFavGrid = vm.channel == ShortsVm.FAV && favPlayFrom == null
        LaunchedEffect(showFavGrid) { if (showFavGrid) player.pause() }
        if (showFavGrid) {
            FavGrid(favs) { favPlayFrom = it }
        } else {
            val list: List<Shorts.Item> = if (vm.channel == ShortsVm.FAV) favs else vm.feed().items
            // 切频道：整页淡入
            AnimatedContent(vm.channel to (favPlayFrom ?: -1), transitionSpec = { fadeIn(tween(260)) togetherWith fadeOut(tween(180)) }, label = "ch") { (ch, from) ->
                ShortsPager(ch, if (ch == ShortsVm.FAV) favs else vm.feed(ch).items, if (ch == ShortsVm.FAV) from.coerceAtLeast(0) else vm.feed(ch).index,
                    player, resumed, onIndex = { if (ch != ShortsVm.FAV) vm.feed(ch).index = it },
                    onNearEnd = { if (ch == vm.channel) vm.more() })
            }
            val f = vm.feed()
            if (list.isEmpty() && vm.channel != ShortsVm.FAV) Box(Modifier.align(Alignment.Center)) {
                when {
                    f.loading -> CircularProgressIndicator(color = C.Accent, strokeWidth = 2.dp)
                    f.error != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(f.error!!, color = Color.White.copy(0.8f), fontSize = 14.sp)
                        Spacer(Modifier.height(12.dp)); GradientButton("重新加载") { vm.refresh() }
                    }
                    else -> Text("没有内容", color = Color.White.copy(0.7f))
                }
            }
        }

        // ---------- 顶栏：频道 + 搜索
        Column(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(Color(0xAA000000), Color.Transparent))).statusBarsPadding().padding(top = 4.dp, bottom = 14.dp)) {
            AnimatedContent(searching, transitionSpec = { (fadeIn() + slideInVertically { -it / 2 }) togetherWith fadeOut() }, label = "top") { s ->
                if (s) SearchBar(vm.query, onSearch = { vm.search(it); favPlayFrom = null }, onClose = { searching = false; if (vm.channel == ShortsVm.SEARCH) vm.channel = "rcmd" })
                else Row(verticalAlignment = Alignment.CenterVertically) {
                    LazyRow(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val tabs = channels.map { it.key to it.name } + (ShortsVm.FAV to "收藏")
                        itemsIndexed(tabs) { _, (k, n) -> ChannelTab(n, vm.channel == k) { if (vm.channel == k) { if (k != ShortsVm.FAV) vm.refresh() else favPlayFrom = null } else { vm.channel = k; favPlayFrom = null } } }
                    }
                    IconButton(onClick = { searching = true }) { Icon(Icons.Default.Search, null, tint = Color.White) }
                    IconButton(onClick = { sourcesOpen = true }) { Icon(Icons.Default.Tune, null, tint = Color.White) }
                }
            }
        }
        if (sourcesOpen) SourcesDialog(custom, onDone = { sourcesOpen = false }, onRemoved = { k -> if (vm.channel == k) vm.channel = "rcmd" })
        if (vm.channel == ShortsVm.FAV && favPlayFrom != null) {
            IconButton(onClick = { favPlayFrom = null }, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(top = 52.dp, start = 4.dp)) {
                Icon(Icons.Default.GridView, null, tint = Color.White)
            }
        }
    }
}

@Composable private fun ChannelTab(name: String, sel: Boolean, onClick: () -> Unit) {
    val size by animateFloatAsState(if (sel) 17f else 15f, spring(stiffness = Spring.StiffnessMediumLow), label = "sz")
    val bar by animateFloatAsState(if (sel) 1f else 0f, spring(dampingRatio = 0.6f), label = "bar")
    Column(Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(name, color = if (sel) Color.White else Color.White.copy(0.65f), fontSize = size.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal)
        Spacer(Modifier.height(3.dp))
        Box(Modifier.width(18.dp).height(3.dp).graphicsLayer { scaleX = bar; alpha = bar }.clip(RoundedCornerShape(2.dp)).background(C.AccentBrush))
    }
}

@Composable private fun SearchBar(init: String, onSearch: (String) -> Unit, onClose: () -> Unit) {
    var q by remember { mutableStateOf(init) }
    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { fr.requestFocus() } }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(q, { q = it }, singleLine = true, textStyle = TextStyle(color = Color.White, fontSize = 15.sp), cursorBrush = SolidColor(C.Accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { onSearch(q) }),
            modifier = Modifier.weight(1f).focusRequester(fr).clip(RoundedCornerShape(50)).background(Color(0x33FFFFFF)).padding(horizontal = 16.dp, vertical = 10.dp),
            decorationBox = { inner -> Box { if (q.isEmpty()) Text("搜短视频（10 分钟以内）", color = Color.White.copy(0.5f), fontSize = 15.sp); inner() } })
        Spacer(Modifier.width(8.dp))
        Text("搜索", color = C.Accent, fontWeight = FontWeight.SemiBold, modifier = Modifier.clickable { onSearch(q) }.padding(6.dp))
        Text("取消", color = Color.White.copy(0.8f), modifier = Modifier.clickable(onClick = onClose).padding(6.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class, UnstableApi::class)
@Composable
private fun ShortsPager(ch: String, items: List<Shorts.Item>, start: Int, player: ExoPlayer, resumed: Boolean, onIndex: (Int) -> Unit, onNearEnd: () -> Unit) {
    if (items.isEmpty()) return
    val ctx = LocalContext.current
    val pager = rememberPagerState(initialPage = start.coerceIn(0, items.size - 1)) { items.size }
    val cur = pager.settledPage
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var firstFrame by remember { mutableStateOf(false) }
    var userPaused by remember { mutableStateOf(false) }
    var current by remember { mutableStateOf<Shorts.Item?>(null) }
    var playing by remember { mutableStateOf("") }
    var vertical by remember { mutableStateOf<Boolean?>(null) }   // 按实际画面判断横竖（随机接口不给宽高）

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onRenderedFirstFrame() { firstFrame = true }
            override fun onVideoSizeChanged(v: androidx.media3.common.VideoSize) { if (v.width > 0 && v.height > 0) vertical = v.height > v.width * v.pixelWidthHeightRatio }
            override fun onPlayerError(e: PlaybackException) {
                // 地址过期（403）：丢掉缓存重新取一次；还不行就提示并 2 秒后自动下一条
                val it = current ?: return
                val http = e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS || e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                if (error == null && http) { Shorts.forget(it.bvid); error = "retry" } else error = "这条放不了，马上为你跳到下一条"
            }
        }
        player.addListener(l); onDispose { player.removeListener(l) }
    }

    // 滑到新的一条：取地址、开播；下一条先取地址并缓存开头
    LaunchedEffect(cur, items.getOrNull(cur)?.bvid) {
        val it = items.getOrNull(cur) ?: return@LaunchedEffect
        onIndex(cur); if (cur >= items.size - 3) onNearEnd()
        current = it; firstFrame = false; error = null; userPaused = false; vertical = null
        player.stop(); player.clearMediaItems()
        val url = runCatching { Shorts.playUrl(it) }.getOrElse { e -> error = e.message ?: "取地址失败"; return@LaunchedEffect }
        playing = url
        player.setMediaItem(MediaItem.fromUri(url)); player.prepare(); player.playWhenReady = resumed
        items.getOrNull(cur + 1)?.let { nx -> runCatching { val u = Shorts.playUrl(nx); NextPreloader.preload(ctx, u, if (nx.url.isBlank()) Shorts.headers else mapOf("User-Agent" to Shorts.UA)) } }
    }
    LaunchedEffect(error) {
        when (error) {
            null -> {}
            // B 站：重新取地址；随机接口：换快手 CDN 另一个镜像
            "retry" -> {
                val it = current ?: return@LaunchedEffect
                val u = if (it.url.isNotBlank()) Shorts.mirror(playing) else runCatching { Shorts.playUrl(it) }.getOrNull()
                if (u == null) { error = "这条放不了，马上为你跳到下一条"; return@LaunchedEffect }
                playing = u; error = null; player.setMediaItem(MediaItem.fromUri(u)); player.prepare(); player.play()
            }
            else -> { delay(2000); if (cur < items.size - 1) pager.animateScrollToPage(cur + 1) }
        }
    }
    LaunchedEffect(resumed) { if (resumed && !userPaused && player.mediaItemCount > 0) player.play() }
    // 统计观看时长
    LaunchedEffect(Unit) { while (true) { delay(500); if (player.isPlaying) { Stats.tick(500, "短视频", current?.author.orEmpty()) } } }

    val fr = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (isTv(ctx)) runCatching { fr.requestFocus() } }
    VerticalPager(pager, beyondViewportPageCount = 1, key = { items.getOrNull(it)?.bvid ?: it }, modifier = Modifier.fillMaxSize().focusRequester(fr).focusable()
        // 电视遥控器：上下换条，确定键暂停
        .onPreviewKeyEvent { e ->
            val k = e.nativeKeyEvent
            if (k.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
            when (k.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { scope.launch { pager.animateScrollToPage((cur + 1).coerceAtMost(items.size - 1)) }; true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { if (cur == 0) false else { scope.launch { pager.animateScrollToPage(cur - 1) }; true } }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { userPaused = player.isPlaying; if (player.isPlaying) player.pause() else player.play(); true }
                else -> false
            }
        }) { page ->
        val it = items[page]
        // 滑动时：离开的那页轻微缩小变暗，进来的那页放大
        val off = ((pager.currentPage - page) + pager.currentPageOffsetFraction).absoluteValue.coerceIn(0f, 1f)
        Box(Modifier.fillMaxSize().graphicsLayer { val s = 1f - 0.08f * off; scaleX = s; scaleY = s; alpha = 1f - 0.35f * off }) {
            ShortPage(it, page == cur, if (page == cur) player else null, firstFrame && page == cur, if (page == cur) error?.takeIf { e -> e != "retry" } else null,
                userPaused && page == cur, if (page == cur) playing else "", if (page == cur) vertical else null, onTogglePause = { userPaused = player.isPlaying; if (player.isPlaying) player.pause() else player.play() })
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun ShortPage(it: Shorts.Item, active: Boolean, player: ExoPlayer?, shown: Boolean, error: String?, paused: Boolean, playing: String, realVertical: Boolean?, onTogglePause: () -> Unit) {
    val ctx = LocalContext.current
    val favs by Shorts.favs.collectAsState()
    val fav = favs.any { f -> f.bvid == it.bvid }
    var item by remember(it.bvid) { mutableStateOf(it) }
    // 搜索结果没有宽高：补一下（决定铺满还是留黑）
    LaunchedEffect(it.bvid, active) { if (active && item.w == 0 && item.url.isBlank()) runCatching { Shorts.fill(item) }.onSuccess { f -> item = f } }
    val hearts = remember { mutableStateListOf<Pair<Long, Offset>>() }
    var speedUp by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }
    val coverAlpha by animateFloatAsState(if (shown) 0f else 1f, tween(280), label = "cover")

    Box(Modifier.fillMaxSize().pointerInput(it.bvid) {
        detectTapGestures(
            onTap = { onTogglePause() },
            onDoubleTap = { o -> hearts += System.nanoTime() to o; if (!Shorts.isFav(item.bvid)) Shorts.toggleFav(item) },
            onLongPress = { player?.setPlaybackSpeed(2f); speedUp = true },
            onPress = { tryAwaitRelease(); if (speedUp) { player?.setPlaybackSpeed(1f); speedUp = false } })
    }) {
        // 画面
        if (player != null) AndroidView(factory = { c ->
            PlayerView(c).apply { useController = false; setShutterBackgroundColor(android.graphics.Color.BLACK); setKeepContentOnPlayerReset(false) }
        }, update = { v ->
            v.player = player
            v.resizeMode = if (realVertical ?: item.vertical) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT
        }, onRelease = { v -> v.player = null }, modifier = Modifier.fillMaxSize())
        // 封面：第一帧出来前盖着，出来后淡出（横屏视频的封面放在中间，上下模糊铺满）
        if (coverAlpha > 0.01f) Box(Modifier.fillMaxSize().graphicsLayer { alpha = coverAlpha }) {
            Poster(item.pic, Modifier.fillMaxSize().graphicsLayer { alpha = 0.35f }, referer = Shorts.REFERER)
            Poster(item.pic, Modifier.fillMaxWidth().aspectRatio(16f / 10f).align(Alignment.Center), referer = Shorts.REFERER)
            if (active && error == null) CircularProgressIndicator(color = Color.White.copy(0.8f), strokeWidth = 2.dp, modifier = Modifier.size(32.dp).align(Alignment.Center))
        }
        // 暂停图标：缩放淡入
        AnimatedVisibility(paused, Modifier.align(Alignment.Center), enter = scaleIn(initialScale = 1.6f) + fadeIn(), exit = scaleOut(targetScale = 0.6f) + fadeOut()) {
            Icon(Icons.Default.PlayArrow, null, tint = Color.White.copy(0.75f), modifier = Modifier.size(84.dp))
        }
        if (speedUp) Text("2 倍速播放中", color = Color.White, fontSize = 13.sp, modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp)
            .clip(RoundedCornerShape(50)).background(Color(0x88000000)).padding(horizontal = 14.dp, vertical = 6.dp))
        error?.let { e -> Text(e, color = Color.White, fontSize = 14.sp, modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(Color(0xAA000000)).padding(16.dp)) }
        // 双击的爱心
        hearts.toList().forEach { (id, o) -> key(id) { HeartBurst(o) { hearts.removeAll { h -> h.first == id } } } }

        // 底部渐变 + 作者标题
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(240.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))))
        Column(Modifier.align(Alignment.BottomStart).fillMaxWidth(0.78f).padding(start = 14.dp, bottom = 22.dp)) {
            Text("@${item.author}", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(6.dp))
            Text(item.title, color = Color.White.copy(0.92f), fontSize = 14.sp, lineHeight = 20.sp, maxLines = if (expanded) 6 else 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.animateContentSize().clickable { expanded = !expanded })
            Spacer(Modifier.height(6.dp))
            Text(listOfNotNull(item.tname.takeIf { t -> t.isNotBlank() }, "▶ ${Shorts.fmtCount(item.play)}".takeIf { item.play > 0 }, Stats.fmt(item.duration.toLong())).joinToString(" · "),
                color = Color.White.copy(0.6f), fontSize = 12.sp)
        }
        // 右侧按钮
        Column(Modifier.align(Alignment.BottomEnd).padding(end = 10.dp, bottom = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Box(Modifier.size(46.dp).clip(CircleShape).background(Color.White).padding(2.dp)) { Box(Modifier.fillMaxSize().clip(CircleShape)) { Poster(item.face, Modifier.fillMaxSize(), referer = Shorts.REFERER) } }
            FavButton(fav, item.like) { val now = Shorts.toggleFav(item); Toast.makeText(ctx, if (now) "已收藏" else "已取消收藏", Toast.LENGTH_SHORT).show() }
            SideButton(Icons.Default.Fullscreen, "全屏") {
                player?.pause()
                PlayQueue.local(listOf(PlayQueue.Item(item.title, if (item.url.isNotBlank()) playing.ifBlank { item.url } else Shorts.scheme(item), item.url.isBlank(), item.title)), 0, player?.currentPosition ?: 0)
                ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
            }
            SideButton(Icons.Default.Link, "链接") {
                (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("bilibili", "https://www.bilibili.com/video/${item.bvid}"))
                Toast.makeText(ctx, "已复制视频链接", Toast.LENGTH_SHORT).show()
            }
        }
        // 底部细进度条
        if (active && player != null) ShortProgress(player, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable private fun FavButton(on: Boolean, likes: Long, onClick: () -> Unit) {
    // 点亮时弹一下
    val scale = remember { Animatable(1f) }
    LaunchedEffect(on) { if (on) { scale.animateTo(1.35f, tween(110)); scale.animateTo(1f, spring(dampingRatio = 0.35f, stiffness = 500f)) } }
    val tint by animateColorAsState(if (on) Color(0xFFFF2E63) else Color.White, tween(200), label = "c")
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick)) {
        Icon(if (on) Icons.Default.Favorite else Icons.Default.FavoriteBorder, null, tint = tint, modifier = Modifier.size(36.dp).graphicsLayer { scaleX = scale.value; scaleY = scale.value })
        Text(if (on) "已收藏" else if (likes > 0) Shorts.fmtCount(likes) else "收藏", color = Color.White, fontSize = 11.sp)
    }
}

@Composable private fun SideButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick)) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(32.dp))
        Text(label, color = Color.White, fontSize = 11.sp)
    }
}

/** 双击爱心：放大 → 上飘 → 淡出 */
@Composable private fun HeartBurst(at: Offset, onDone: () -> Unit) {
    val p = remember { Animatable(0f) }
    LaunchedEffect(Unit) { p.animateTo(1f, tween(750, easing = LinearOutSlowInEasing)); onDone() }
    val d = LocalDensity.current
    val size = 96.dp
    val half = with(d) { (size / 2).toPx() }
    val rot = remember { (-18..18).random().toFloat() }
    Icon(Icons.Default.Favorite, null, tint = Color(0xFFFF2E63), modifier = Modifier.size(size)
        .offset { IntOffset((at.x - half).roundToInt(), (at.y - half - p.value * 120f).roundToInt()) }
        .graphicsLayer {
            val v = p.value
            val s = if (v < 0.2f) 0.4f + v / 0.2f * 0.9f else 1.3f - (v - 0.2f) * 0.25f
            scaleX = s; scaleY = s; rotationZ = rot; alpha = if (v < 0.6f) 1f else 1f - (v - 0.6f) / 0.4f
        })
}

/** 底部进度：细条，按住可拖动 */
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable private fun ShortProgress(player: ExoPlayer, modifier: Modifier) {
    var pos by remember { mutableFloatStateOf(0f) }
    var drag by remember { mutableStateOf<Float?>(null) }
    LaunchedEffect(player) { while (true) { val d = player.duration; if (d > 0 && drag == null) pos = (player.currentPosition.toFloat() / d).coerceIn(0f, 1f); delay(200) } }
    Box(modifier.fillMaxWidth().height(22.dp).navigationBarsPadding(), contentAlignment = Alignment.BottomCenter) {
        Slider(drag ?: pos, { drag = it }, onValueChangeFinished = { drag?.let { f -> player.seekTo((f * player.duration.coerceAtLeast(0)).toLong()) }; drag = null },
            modifier = Modifier.fillMaxWidth().height(22.dp),
            thumb = { Box(Modifier.size(if (drag != null) 14.dp else 6.dp).clip(CircleShape).background(Color.White)) },
            track = { st -> Box(Modifier.fillMaxWidth().height(if (drag != null) 4.dp else 2.dp).background(Color.White.copy(0.25f))) { Box(Modifier.fillMaxHeight().fillMaxWidth(st.value).background(Color.White.copy(0.9f))) } })
    }
}

@Composable private fun FavGrid(favs: List<Shorts.Item>, onPick: (Int) -> Unit) {
    if (favs.isEmpty()) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Empty("还没有收藏的短视频，双击画面或点 ❤ 就能收藏") }; return }
    LazyVerticalGrid(GridCells.Adaptive(118.dp), contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 96.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxSize().statusBarsPadding()) {
        itemsIndexed(favs, key = { _, f -> f.bvid }) { i, f ->
            // 进场：依次淡入上浮
            val a = remember { Animatable(0f) }
            LaunchedEffect(Unit) { delay((i % 12) * 30L); a.animateTo(1f, tween(260)) }
            Box(Modifier.aspectRatio(0.72f).graphicsLayer { alpha = a.value; translationY = (1 - a.value) * 40f }.clip(RoundedCornerShape(6.dp)).clickable { onPick(i) }) {
                Poster(f.pic, Modifier.fillMaxSize(), referer = Shorts.REFERER)
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.6f to Color.Transparent, 1f to Color(0xCC000000))))
                Text(f.title, color = Color.White, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.BottomStart).padding(6.dp))
            }
        }
    }
}

/** 管理短视频源：添加随机视频接口，或者导入 GitHub 上的源列表 */
@Composable private fun SourcesDialog(list: List<Shorts.Channel>, onDone: () -> Unit, onRemoved: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = onDone, confirmButton = { TextButton(onClick = onDone) { Text("完成") } },
        title = { Text("短视频源") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                var promo by remember { mutableStateOf(Store.shortsSkipPromo) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("跳过带货和推广", fontSize = 14.sp); Text("标题里有推广、同款、领券、小黄车之类的自动划走（下次刷新生效）", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Switch(promo, { promo = it; Store.shortsSkipPromo = it })
                }
                HorizontalDivider()
                Text("填一个随机视频接口（每次请求返回一条视频），或一个 GitHub 源列表地址（JSON：[{\"name\",\"api\",\"key\"}]），整批导入。", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(url, { url = it }, label = { Text("接口或源列表地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(name, { name = it }, label = { Text("名字（单个接口时用）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(enabled = !busy && url.isNotBlank(), onClick = { busy = true; msg = null; scope.launch { msg = Shorts.addSource(url, name); busy = false; if (msg!!.startsWith("已")) { url = ""; name = "" } } }) { Text(if (busy) "检测中…" else "添加") }
                    Spacer(Modifier.width(10.dp))
                    AnimatedVisibility(msg != null, enter = fadeIn() + expandHorizontally()) { Text(msg.orEmpty(), fontSize = 12.sp) }
                }
                if (list.isNotEmpty()) {
                    HorizontalDivider()
                    list.forEach { c ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) { Text(c.name, fontSize = 14.sp); Text(c.api, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                            IconButton(onClick = { Shorts.removeSource(c.key); onRemoved(c.key); Toast.makeText(ctx, "已删除「${c.name}」", Toast.LENGTH_SHORT).show() }) { Icon(Icons.Default.Delete, null) }
                        }
                    }
                }
            }
        })
}
