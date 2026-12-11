package com.ggaag.filmbox

import androidx.compose.runtime.getValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.graphicsLayer
import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.ggaag.filmbox.download.Downloads
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import com.ggaag.filmbox.ui.*
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.dark(0xFF15171D.toInt()))
        super.onCreate(savedInstanceState)
        Downloads.onFinished = { Toast.makeText(this, "下载完成：${it.title}", Toast.LENGTH_SHORT).show() }
        setContent { FilmTheme { AppRoot() } }
        handleViewIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleViewIntent(intent) }

    /** 回到 App 时看看剪贴板里有没有 B 站 / 抖音链接（安卓 10+ 只有拿到焦点时才能读剪贴板） */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.postDelayed({ runCatching { LinkInbox.checkClipboard(this) } }, 300)
    }

    /** 从文件管理器“用其他应用打开”视频 */
    private fun handleViewIntent(i: Intent?) {
        if (i?.getStringExtra("open") == "favs") { PendingNav.route.value = Routes.FAVS; return }
        // 别的 App 里点「分享」→ 影匣（5.4.0）
        if (i?.action == Intent.ACTION_SEND) {
            val t = i.getStringExtra(Intent.EXTRA_TEXT).orEmpty() + " " + i.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
            if (!LinkInbox.offer(t, auto = true)) Toast.makeText(this, "没有识别到 B 站或抖音链接", Toast.LENGTH_SHORT).show()
            return
        }
        if (i?.action != Intent.ACTION_VIEW) return
        val uri = i.data ?: return
        // 5.8.0：filmbox://pair?h=ip:port&k=口令&n=设备名
        if (uri.scheme == "filmbox" && uri.host == "pair") {
            val h = uri.getQueryParameter("h").orEmpty(); val k = uri.getQueryParameter("k").orEmpty()
            if (h.isBlank() || k.isBlank()) { Toast.makeText(this, "配对链接不完整", Toast.LENGTH_SHORT).show(); return }
            lifecycleScope.launch {
                runCatching { com.ggaag.filmbox.data.DeviceLink.pairWithLink(h, k, uri.getQueryParameter("n").orEmpty()) }
                    .onSuccess { Toast.makeText(this@MainActivity, "已连接「${it.name}」，播放时点「更多 → 到其他设备接着看」", Toast.LENGTH_LONG).show(); PendingNav.route.value = Routes.REMOTE }
                    .onFailure { Toast.makeText(this@MainActivity, "连接失败：${it.message}", Toast.LENGTH_LONG).show() }
            }
            return
        }
        if ((uri.scheme == "http" || uri.scheme == "https") && LinkInbox.offer(uri.toString(), auto = true)) return
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "视频"
        PlayQueue.local(listOf(PlayQueue.Item(name, uri.toString(), uri.scheme == "http" || uri.scheme == "https", name)), 0)
        startActivity(Intent(this, PlayerActivity::class.java))
    }
}

/** 通知点进来要打开的页面 */
object PendingNav { val route = kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }

object Routes {
    const val HOME = "home"; const val LIVE = "live"; const val SEARCH = "search"; const val DL = "downloads"; const val LOCAL = "local"; const val MINE = "mine"
    const val DETAIL = "detail/{site}/{id}"; const val SOURCES = "sources"; const val HISTORY = "history"; const val FAVS = "favs"; const val SETTINGS = "settings"; const val HUB = "hub"
    const val SHORTS = "shorts"; const val DY_GALLERY = "dygallery"
    const val STATS = "stats"; const val REMOTE = "remote"
    fun detail(site: String, id: String) = "detail/${Uri.encode(site)}/${Uri.encode(id)}"
    fun search(q: String = "") = if (q.isEmpty()) SEARCH else "$SEARCH?q=${Uri.encode(q)}"
}

private data class Tab(val route: String, val label: String, val on: ImageVector, val off: ImageVector)
// 5.8.0：底部从 6 个标签减到 5 个——「下载」并进「本地」（本地页右上角进下载）；短视频、直播可在 设置→外观 里隐藏
private val allTabs = listOf(
    Tab(Routes.HOME, "首页", Icons.Filled.Home, Icons.Outlined.Home),
    Tab(Routes.SHORTS, "短视频", Icons.Filled.SmartDisplay, Icons.Outlined.SmartDisplay),
    Tab(Routes.LIVE, "直播", Icons.Filled.LiveTv, Icons.Outlined.LiveTv),
    Tab(Routes.LOCAL, "本地", Icons.Filled.VideoLibrary, Icons.Outlined.VideoLibrary),
    Tab(Routes.MINE, "我的", Icons.Filled.Person, Icons.Outlined.Person),
)
private fun tabsOf(hidden: Set<String>) = allTabs.filter { it.route !in hidden }

@Composable
fun AppRoot() {
    val nav = rememberNavController()
    val back by nav.currentBackStackEntryAsState()
    val route = back?.destination?.route
    val hidden by com.ggaag.filmbox.data.Store.hiddenTabs.collectAsState()
    val tabs = tabsOf(hidden)
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS) }
    val pendingRoute by PendingNav.route.collectAsState()
    LaunchedEffect(pendingRoute) { pendingRoute?.let { r -> PendingNav.route.value = null; runCatching { nav.navigate(r) } } }

    // 在首页按返回：弹窗确认再退出；其他标签页返回先回首页
    var askExit by remember { mutableStateOf(false) }
    val activity = androidx.compose.ui.platform.LocalContext.current as? android.app.Activity
    BackHandler(enabled = route == Routes.HOME) { askExit = true }
    if (askExit) AlertDialog(onDismissRequest = { askExit = false }, containerColor = C.Surface,
        title = { Text("退出影匣？", color = C.Text) },
        text = { Text(if (Downloads.hasActive()) "还有下载任务在进行，退出后会在后台继续下载。" else "确定要退出吗？", color = C.Sub) },
        confirmButton = { TextButton(onClick = { askExit = false; activity?.finish() }) { Text("退出", color = C.Accent) } },
        dismissButton = { TextButton(onClick = { askExit = false }) { Text("取消", color = C.Sub) } })

    AutoUpdateCheck()
    LinkPrompt()
    val ctx0 = androidx.compose.ui.platform.LocalContext.current
    val tv = remember { useTvUi(ctx0) }
    CompositionLocalProvider(LocalIsTv provides tv) {
    Scaffold(
        containerColor = C.Bg,
        contentWindowInsets = WindowInsets(0),
        bottomBar = { if (!tv && tabs.any { it.route == route }) BottomBar(nav, route, hidden) },
    ) { pad ->
      Row(Modifier.padding(pad).fillMaxSize()) {
        if (tv && route in tvRailRoutes) TvRail(nav, route)
        // 页面切换：标签页之间只淡入淡出；进入详情等二级页从右侧轻推入，返回时反向
        val isTab = { r: String? -> allTabs.any { it.route == r } }
        // 5.0.0：海报飞入详情页（共享元素）。电视和低内存机器不开
        val lowRam = remember { (ctx0.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager).let { it.isLowRamDevice || it.memoryClass <= 128 } }
        com.ggaag.filmbox.ui.SharedHost(enabled = !tv && !lowRam, modifier = Modifier.weight(1f).fillMaxHeight()) {
        NavHost(nav, startDestination = Routes.HOME, modifier = Modifier.fillMaxSize(),
            enterTransition = {
                if (tv || isTab(targetState.destination.route)) androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180))
                else androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(220)) + androidx.compose.animation.slideInHorizontally(androidx.compose.animation.core.tween(260)) { it / 6 }
            },
            exitTransition = { androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)) },
            popEnterTransition = { androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)) },
            popExitTransition = {
                if (tv || isTab(initialState.destination.route)) androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160))
                else androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(200)) + androidx.compose.animation.slideOutHorizontally(androidx.compose.animation.core.tween(240)) { it / 6 }
            }) {
            composable(Routes.HOME) { com.ggaag.filmbox.ui.WithAnim(this) { HomeScreen(nav) } }
            composable(Routes.LIVE) { LiveScreen(nav) }
            composable(Routes.SHORTS) { ShortsScreen(nav) }
            composable(Routes.DY_GALLERY) { DyGalleryScreen(nav) }
            composable(Routes.SEARCH + "?q={q}", arguments = listOf(navArgument("q") { type = NavType.StringType; defaultValue = "" })) {
                com.ggaag.filmbox.ui.WithAnim(this) { SearchScreen(nav, it.arguments?.getString("q").orEmpty()) }
            }
            composable(Routes.DETAIL) { com.ggaag.filmbox.ui.WithAnim(this) { DetailScreen(nav, Uri.decode(it.arguments?.getString("site").orEmpty()), Uri.decode(it.arguments?.getString("id").orEmpty())) } }
            composable(Routes.DL) { DownloadScreen(nav) }
            composable(Routes.LOCAL) { LocalScreen(nav) }
            composable(Routes.MINE) { MineScreen(nav) }
            composable(Routes.SOURCES) { SourcesScreen(nav) }
            composable(Routes.HISTORY) { HistoryScreen(nav) }
            composable(Routes.FAVS) { com.ggaag.filmbox.ui.WithAnim(this) { FavScreen(nav) } }
            composable(Routes.STATS) { StatsScreen(nav) }
            composable(Routes.REMOTE) { RemoteScreen(nav) }
            composable(Routes.SETTINGS) { SettingsScreen(nav) }
            composable(Routes.HUB) { SourceHubScreen(nav) }
        }
        }
      }
    }
    }
}

@Composable
private fun BottomBar(nav: NavHostController, route: String?, hidden: Set<String>) {
    val tabs = tabsOf(hidden)
    Column(Modifier.fillMaxWidth().background(C.Surface)) {
      Box(Modifier.fillMaxWidth().height(0.5.dp).background(C.CardHi))
      Row(Modifier.fillMaxWidth().navigationBarsPadding().height(60.dp), verticalAlignment = Alignment.CenterVertically) {
        tabs.forEach { t ->
            val sel = route == t.route
            val tint by androidx.compose.animation.animateColorAsState(if (sel) C.Accent else C.Sub, androidx.compose.animation.core.tween(200), label = "t")
            val pill by androidx.compose.animation.core.animateFloatAsState(if (sel) 1f else 0f, androidx.compose.animation.core.spring(dampingRatio = 0.7f, stiffness = 500f), label = "p")
            Column(Modifier.weight(1f).fillMaxHeight().clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) {
                if (!sel) nav.navigate(t.route) { popUpTo(Routes.HOME) { saveState = true }; launchSingleTop = true; restoreState = true }
            }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Box(Modifier.width(56.dp).height(30.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.matchParentSize().graphicsLayer { scaleX = 0.5f + pill * 0.5f; alpha = pill }.clip(RoundedCornerShape(50)).background(C.Accent.copy(alpha = 0.16f)))
                    Icon(if (sel) t.on else t.off, null, tint = tint, modifier = Modifier.size(23.dp))
                }
                Spacer(Modifier.height(2.dp))
                Text(t.label, color = tint, fontSize = 11.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
      }
    }
}
