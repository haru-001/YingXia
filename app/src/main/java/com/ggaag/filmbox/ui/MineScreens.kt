package com.ggaag.filmbox.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.ggaag.filmbox.BuildConfig
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.data.*
import com.ggaag.filmbox.download.Downloads
import com.ggaag.filmbox.vault.Vault
import kotlinx.coroutines.launch

@Composable
fun MineScreen(nav: NavHostController) {
    val history by Store.history.collectAsState()
    val favs by Store.favs.collectAsState()
    val sources by Store.sources.collectAsState()
    val tasks by Downloads.tasks.collectAsState()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(58.dp).clip(CircleShape).background(C.AccentBrush), contentAlignment = Alignment.Center) {
                Text("匣", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Black)
            }
            Spacer(Modifier.width(14.dp))
            Column {
                Text("影匣", color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text("自定义片源 · 本地 · VR 播放", color = C.Sub, fontSize = 12.sp)
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card).padding(vertical = 16.dp)) {
            Stat("${history.size}", "观看记录", Modifier.weight(1f)) { nav.navigate(Routes.HISTORY) }
            Stat("${favs.size}", "我的收藏", Modifier.weight(1f)) { nav.navigate(Routes.FAVS) }
            Stat("${tasks.size}", "下载", Modifier.weight(1f)) { nav.navigate(Routes.DL) }
            Stat("${sources.size}", "片源", Modifier.weight(1f)) { nav.navigate(Routes.SOURCES) }
        }
        Spacer(Modifier.height(16.dp))
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            // 观看记录 / 收藏 / 下载 / 片源管理 已经在上面的数字栏里，这里不重复
            MineRow(Icons.Default.Storefront, "源库", "订阅资源站或 TVBox 配置，测速后一键加入") { nav.navigate(Routes.HUB) }
            MineRow(Icons.Default.BarChart, "观看统计", "每周、每年看了多久，最爱看什么") { nav.navigate(Routes.STATS) }
            MineRow(Icons.Default.Devices, "多设备", "手机电视配对：进度接力、一键同步片源和设置、扫码遥控") { nav.navigate(Routes.REMOTE) }
            MineRow(Icons.Default.Settings, "设置", "播放、下载、私密空间、外观、备份") { nav.navigate(Routes.SETTINGS) }
            // 5.2.0：检查更新一点就查，不用再进设置
            val up = rememberUpdateChecker()
            MineRow(Icons.Default.SystemUpdate, if (up.checking) "正在检查更新…" else "检查更新", "当前 ${BuildConfig.VERSION_NAME}" + (up.result?.let { " · $it" } ?: ""),
                trailing = { if (up.checking) CircularProgressIndicator(Modifier.size(18.dp), color = C.Accent, strokeWidth = 2.dp) }) { up.check() }
            ClearCacheRow()
            if (Store.vaultEntryVisible) { val ctx = LocalContext.current; MineRow(Icons.Default.Lock, "私密空间") { com.ggaag.filmbox.vault.VaultActivity.open(ctx) } }
        }
        Spacer(Modifier.height(20.dp))
        Text("版本 ${BuildConfig.VERSION_NAME}${if (BuildConfig.TV) " 电视版" else ""} · by ${BuildConfig.AUTHOR}", color = C.Dim, fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterHorizontally).padding(8.dp))
        Spacer(Modifier.height(20.dp))
    }
}

@Composable private fun Stat(n: String, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(n, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold); Text(label, color = C.Sub, fontSize = 12.sp)
    }
}

/** 一键清除缓存（4.6.0）：显示当前缓存大小，点一下确认后清掉；历史、收藏、下载、私密空间不受影响 */
@Composable fun ClearCacheRow() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var size by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { size = com.ggaag.filmbox.data.CacheCleaner.size(ctx) }
    MineRow(Icons.Default.CleaningServices, if (busy) "正在清除…" else "清除缓存" + (size?.let { "（${com.ggaag.filmbox.data.CacheCleaner.fmt(it)}）" } ?: ""),
        "封面、片源列表、播放缓存、节目单、搜索结果；不影响历史、收藏、下载和私密空间") { if (!busy) ask = true }
    if (ask) AlertDialog(onDismissRequest = { ask = false }, containerColor = C.Card,
        title = { Text("清除缓存？", color = C.Text) },
        text = { Text("会清掉封面图片、片源列表、播放缓存、节目单和搜索结果，下次打开会重新加载。\n观看历史、收藏、下载、私密空间、片源设置都不受影响。", color = C.Sub, fontSize = 14.sp) },
        confirmButton = { TextButton(onClick = {
            ask = false; busy = true
            scope.launch {
                val freed = com.ggaag.filmbox.data.CacheCleaner.clear(ctx)
                size = com.ggaag.filmbox.data.CacheCleaner.size(ctx); busy = false
                Toast.makeText(ctx, "已清除 ${com.ggaag.filmbox.data.CacheCleaner.fmt(freed)} 缓存", Toast.LENGTH_SHORT).show()
            }
        }) { Text("清除", color = C.Accent) } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("取消", color = C.Sub) } })
}

@Composable fun MineRow(icon: ImageVector, title: String, sub: String? = null, trailing: (@Composable () -> Unit)? = null, keys: String = "", onClick: () -> Unit) {
    if (!settingMatch(LocalSettingQuery.current, title, sub, keys)) return   // 5.8.0 设置内搜索
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = C.Accent, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) { Text(title, color = C.Text, fontSize = 15.sp); if (sub != null) Text(sub, color = C.Sub, fontSize = 12.sp) }
        if (trailing != null) trailing() else Icon(Icons.Default.ChevronRight, null, tint = C.Dim)
    }
}

// ============================================================== 片源管理
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SourcesScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val sources by Store.sources.collectAsState()
    var edit by remember { mutableStateOf<Source?>(null) }
    var adding by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    val pings = remember { mutableStateMapOf<String, Long>() }
    var testing by remember { mutableStateOf(false) }
    var healthVer by remember { mutableIntStateOf(0) }
    val fileImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        val text = runCatching { ctx.contentResolver.openInputStream(uri)!!.bufferedReader().readText() }.getOrNull()
        importText(ctx, text)
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("片源管理", onBack = { nav.popBackStack() }) {
            IconButton(onClick = { nav.navigate(Routes.HUB) }) { Icon(Icons.Default.Storefront, null, tint = C.Gold) }
            IconButton(onClick = {
                if (testing) return@IconButton
                testing = true
                sources.filter { !it.disabled }.forEach { pings[it.key] = -2 }
                scope.launch {
                    val (n, bad) = HealthWorker.checkAll { k, p -> pings[k] = p }
                    testing = false; healthVer++
                    val fast = SourceHealth.fastest(Store.sources.value.map { it.key }, 1).firstOrNull()
                    val name = fast?.let { f -> Store.sources.value.firstOrNull { it.key == f.first }?.name }
                    Toast.makeText(ctx, "测了 $n 个源" + (if (name != null) "，最快：$name ${fast.second}ms" else "") + (if (bad > 0) "，$bad 个连不上" + (if (Store.sourceAutoSink) "（已挪到最后）" else "") else ""), Toast.LENGTH_LONG).show()
                }
            }) { Icon(Icons.Default.Speed, "全部测速", tint = C.Text) }
            IconButton(onClick = { importing = true }) { Icon(Icons.Default.FileDownload, null, tint = C.Text) }
            IconButton(onClick = { adding = true }) { Icon(Icons.Default.Add, null, tint = C.Accent) }
        }
        if (sources.isEmpty()) {
            Empty("支持苹果CMS(MacCMS) v8/v10 的 JSON 和 XML 采集接口\n例如 https://xxx.com/api.php/provide/vod/") {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { GradientButton("源库") { nav.navigate(Routes.HUB) }; GradientButton("手动添加") { adding = true }; GradientButton("导入") { importing = true } }
            }
            return@Column
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            // 5.8.0 片源健康度：告诉用户哪个源快、哪些挂了；后台定期测速、挂掉的自动沉底
            item(key = "health") {
                val fast = remember(healthVer, sources) { SourceHealth.fastest(sources.filter { !it.disabled }.map { it.key }, 3) }
                val deadN = remember(healthVer, sources) { sources.count { !it.disabled && SourceHealth.dead(it.key) } }
                var bg by remember { mutableStateOf(Store.sourceHealthCheck) }
                var sink by remember { mutableStateOf(Store.sourceAutoSink) }
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Card).padding(14.dp)) {
                    Text(if (fast.isEmpty()) "还没有测速数据，点右上角 ⚡ 测一次" else "最快：" + fast.joinToString("、") { (k, ms) -> (sources.firstOrNull { it.key == k }?.name ?: k) + " ${ms}ms" },
                        color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    val last = Store.sourceHealthLast
                    Text((if (deadN > 0) "$deadN 个源最近连不上。" else "") + (if (last > 0) "上次测速 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(last)) else "") + "。搜索和换源会优先用快的源。",
                        color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                    Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        com.ggaag.filmbox.player.ToggleChipPublic("后台定期测速", bg) { bg = it; Store.sourceHealthCheck = it; HealthWorker.schedule(ctx) }
                        com.ggaag.filmbox.player.ToggleChipPublic("挂掉的沉到最后", sink) { sink = it; Store.sourceAutoSink = it; if (it) SourceHealth.sink(Store.sources.value, { s -> s.key })?.let { l -> Store.saveSources(l) } }
                    }
                }
            }
            items(sources, key = { it.key }) { s ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Card).clickable { edit = s }.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            HealthDot(s.key); Spacer(Modifier.width(6.dp))
                            Text(s.name, color = if (s.disabled) C.Dim else C.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            if (SourceHealth.dead(s.key)) { Spacer(Modifier.width(6.dp)); Tag("连不上", MaterialTheme.colorScheme.error) }
                            Spacer(Modifier.width(8.dp))
                            val p = pings[s.key] ?: SourceHealth.stat(s.key)?.takeIf { it.failStreak == 0 && it.n > 0 }?.ms?.toLong()
                            p?.let { p ->
                                when { p == -2L -> Text("测速中", color = C.Sub, fontSize = 11.sp); p < 0 -> Tag("失败", MaterialTheme.colorScheme.error)
                                    else -> Tag("${p}ms", if (p < 800) C.Green else C.Gold) }
                            }
                        }
                        Text(s.api, color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = { Store.moveSource(s.key, -1) }) { Icon(Icons.Default.KeyboardArrowUp, null, tint = C.Sub) }
                    Switch(!s.disabled, { Store.upsertSource(s.copy(disabled = !it)) }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent))
                }
            }
            item {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.Center) {
                    TextButton(onClick = {
                        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("sources", Store.exportSources()))
                        Toast.makeText(ctx, "已复制 sources.json 到剪贴板", Toast.LENGTH_SHORT).show()
                    }) { Text("导出（复制 JSON）", color = C.Accent) }
                }
            }
        }
    }

    if (adding || edit != null) SourceEditor(edit, onDismiss = { adding = false; edit = null })
    if (importing) {
        var text by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { importing = false }, containerColor = C.Surface,
            title = { Text("导入片源", color = C.Text) },
            text = {
                Column {
                    Text("粘贴 sources.json 内容（TBox / 番剧站格式、TVBox 配置里的 CMS 源都可以），或填一个返回 JSON 的网址。", color = C.Sub, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(text, { text = it }, minLines = 4, maxLines = 8, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth(), placeholder = { Text("[ {\"key\":..., \"name\":..., \"api\":...} ] 或 https://...") })
                    TextButton(onClick = { importing = false; fileImport.launch(arrayOf("application/json", "text/*", "*/*")) }) { Text("从文件导入", color = C.Accent) }
                }
            },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    val t = text.trim()
                    if (t.startsWith("http")) scope.launch {
                        busy = true
                        val body = runCatching { Net.getText(t) }.getOrNull()
                        busy = false
                        if (body == null) Toast.makeText(ctx, "下载失败", Toast.LENGTH_SHORT).show()
                        else if (body.trimStart().startsWith("[") || body.trimStart().startsWith("{\"sites") || body.contains("\"api\"")) { importText(ctx, body); importing = false }
                        else { // 当成单个 CMS 接口地址
                            Store.upsertSource(Source(t.hashCode().toUInt().toString(16), t.substringAfter("://").substringBefore('/'), t)); importing = false
                            Toast.makeText(ctx, "已作为单个接口添加", Toast.LENGTH_SHORT).show()
                        }
                    } else { importText(ctx, t); importing = false }
                }) { Text(if (busy) "下载中…" else "导入", color = C.Accent) }
            },
            dismissButton = { TextButton(onClick = { importing = false }) { Text("取消", color = C.Sub) } })
    }
}

private fun importText(ctx: Context, text: String?) {
    val list = runCatching { Source.parseList(text ?: "") }.getOrDefault(emptyList())
    if (list.isEmpty()) { Toast.makeText(ctx, "没有识别到可用的 CMS 片源", Toast.LENGTH_SHORT).show(); return }
    val existing = Store.sources.value
    val merged = existing + list.filter { n -> existing.none { it.api == n.api } }
    Store.saveSources(merged)
    Toast.makeText(ctx, "导入 ${merged.size - existing.size} 个片源", Toast.LENGTH_SHORT).show()
}

@Composable
private fun SourceEditor(src: Source?, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(src?.name ?: "") }
    var api by remember { mutableStateOf(src?.api ?: "") }
    var parser by remember { mutableStateOf(src?.parser ?: "") }
    var headers by remember { mutableStateOf(src?.headers?.filterKeys { it != "User-Agent" || src.headers[it] != Net.UA }?.entries?.joinToString("\n") { "${it.key}: ${it.value}" } ?: "") }
    var test by remember { mutableStateOf<String?>(null) }
    fun build() = Source(src?.key ?: (api.hashCode().toUInt().toString(16)), name.ifBlank { api.substringAfter("://").substringBefore('/') }, api.trim(),
        headers.lines().mapNotNull { l -> l.indexOf(':').takeIf { it > 0 }?.let { l.substring(0, it).trim() to l.substring(it + 1).trim() } }.toMap(), parser.trim(), src?.disabled ?: false)

    AlertDialog(onDismissRequest = onDismiss, containerColor = C.Surface, title = { Text(if (src == null) "添加片源" else "编辑片源", color = C.Text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name, { name = it }, label = { Text("名称") }, singleLine = true, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(api, { api = it }, label = { Text("接口地址") }, placeholder = { Text("https://xxx/api.php/provide/vod/") }, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(parser, { parser = it }, label = { Text("解析接口（可选）") }, placeholder = { Text("https://jx.xxx.com/?url=") }, singleLine = true, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(headers, { headers = it }, label = { Text("请求头（可选，每行 Key: Value）") }, minLines = 2, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                test?.let { Spacer(Modifier.height(8.dp)); Text(it, color = C.Sub, fontSize = 12.sp) }
                Row {
                    TextButton(onClick = {
                        scope.launch {
                            test = "测试中…"
                            val s = build()
                            test = runCatching {
                                val cats = CmsApi.categories(s); val r = CmsApi.list(s, null, 1)
                                if (r.error.isNotEmpty()) "失败：${r.error}" else "✓ 可用：${cats.size} 个分类，首页 ${r.list.size} 条，共 ${r.pageCount} 页"
                            }.getOrElse { "失败：${it.message}" }
                        }
                    }) { Text("测试接口", color = C.Accent) }
                    if (src != null) TextButton(onClick = { Store.removeSource(src.key); onDismiss() }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (!api.trim().startsWith("http")) { Toast.makeText(ctx, "接口地址要以 http 开头", Toast.LENGTH_SHORT).show(); return@TextButton }
                Store.upsertSource(build(), src?.key); onDismiss()
            }) { Text("保存", color = C.Accent) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消", color = C.Sub) } })
}

// ============================================================== 记录 / 收藏 / 设置
@Composable
fun HistoryScreen(nav: NavHostController) {
    val history by Store.history.collectAsState()
    Column(Modifier.fillMaxSize()) {
        TopBar("观看记录", onBack = { nav.popBackStack() }) { if (history.isNotEmpty()) TextButton(onClick = { Store.clearHistory() }) { Text("清空", color = C.Sub) } }
        if (history.isEmpty()) { Empty("还没有观看记录"); return@Column }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(history, key = { it.siteKey + it.vodId }) { h ->
                Row(Modifier.fillMaxWidth().clickable { nav.navigate(Routes.detail(h.siteKey, h.vodId)) }, verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(130.dp).aspectRatio(16f / 9).clip(RoundedCornerShape(10.dp))) {
                        Poster(h.pic, Modifier.fillMaxSize())
                        if (h.duration > 0) LinearProgressIndicator(progress = { (h.position.toFloat() / h.duration).coerceIn(0f, 1f) }, modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp), color = C.Accent, trackColor = Color.White.copy(0.2f))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(h.name, color = C.Text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("看到 ${h.epName} · ${com.ggaag.filmbox.player.PlayerActivity.fmt(h.position)}", color = C.Sub, fontSize = 12.sp)
                        Text(Store.source(h.siteKey)?.name ?: "", color = C.Dim, fontSize = 11.sp)
                    }
                    IconButton(onClick = { Store.removeHistory(h) }) { Icon(Icons.Default.Close, null, tint = C.Dim) }
                }
            }
        }
    }
}

@Composable
fun FavScreen(nav: NavHostController) {
    val favs by Store.favs.collectAsState()
    val folders by Store.folders.collectAsState()
    val history by Store.history.collectAsState()
    // 5.0.0：收藏夹分组：全部 / 想看 / 在追 / 看完；长按海报改分组
    var tab by rememberSaveable { mutableStateOf("") }
    var menuFor by remember { mutableStateOf<com.ggaag.filmbox.data.FavItem?>(null) }
    Column(Modifier.fillMaxSize()) {
        TopBar("我的收藏", onBack = { nav.popBackStack() })
        if (favs.isEmpty()) { Empty("还没有收藏"); return@Column }
        val byFolder = remember(favs, folders, history) { favs.groupBy { Store.folderOf(it) } }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { Chip("全部 ${favs.size}", tab == "") { tab = "" } }
            items(Store.FOLDERS) { (k, n) -> Chip("$n ${byFolder[k]?.size ?: 0}", tab == k) { tab = k } }
        }
        val list = (if (tab == "") favs else byFolder[tab].orEmpty()).sortedByDescending { it.updated }
        if (list.isEmpty()) { Empty("这个分组还没有片子，长按海报可以改分组"); return@Column }
        LazyVerticalGrid(GridCells.Adaptive(108.dp), contentPadding = PaddingValues(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(list, key = { it.siteKey + it.vodId }) { f ->
                VodCard(f.name, f.pic, f.remarks, sub = (Store.FOLDERS.firstOrNull { it.first == Store.folderOf(f) }?.second ?: "") + " · " + (Store.source(f.siteKey)?.name ?: ""),
                    badge = if (f.updated) "更新" else null, sharedKey = f.siteKey + "|" + f.vodId, onLongClick = { menuFor = f }) { nav.navigate(Routes.detail(f.siteKey, f.vodId)) }
            }
        }
    }
    menuFor?.let { f ->
        AlertDialog(onDismissRequest = { menuFor = null }, containerColor = C.Surface, title = { Text(f.name, color = C.Text, maxLines = 1) },
            text = {
                Column {
                    Store.FOLDERS.forEach { (k, n) ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { Store.setFolder(f.key, k); menuFor = null }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("移到「$n」", color = if (Store.folderOf(f) == k) C.Accent else C.Text, modifier = Modifier.weight(1f))
                            if (Store.folderOf(f) == k) Icon(Icons.Default.Check, null, tint = C.Accent)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { menuFor = null }) { Text("关闭", color = C.Sub) } })
    }
}

@Composable
fun SettingsScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var autoNext by remember { mutableStateOf(Store.autoNext) }
    var threads by remember { mutableIntStateOf(Store.downloadThreads) }
    var autoLock by remember { mutableStateOf(Store.vaultAutoLock) }
    var changePwd by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        TopBar("设置", onBack = { nav.popBackStack() })
        // 5.8.0：设置内搜索
        OutlinedTextField(query, { query = it }, singleLine = true, colors = pwdFieldColors(),
            leadingIcon = { Icon(Icons.Default.Search, null, tint = C.Sub) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "清空", tint = C.Sub) } },
            placeholder = { Text("搜索设置，比如：字幕、广告、同步、黑屏") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp))
        if (query.isNotBlank()) Text("只显示和「${query.trim()}」有关的设置", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(start = 20.dp, top = 2.dp, bottom = 4.dp))
        CompositionLocalProvider(LocalSettingQuery provides query) {
        SettingHeader("播放", 8)
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            MineRow(Icons.Default.SkipNext, "自动连播下一集", trailing = { Switch(autoNext, { autoNext = it; Store.autoNext = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { autoNext = !autoNext; Store.autoNext = autoNext }
            // 5.2.0：内核和 VLC 硬解合成一行，点一下轮换：自动 → VLC 硬解 → VLC 软解
            var eng by remember { mutableIntStateOf(Store.defaultEngine) }
            var vhw by remember { mutableStateOf(Store.vlcHw) }
            if (com.ggaag.filmbox.player.Vlc.available) {
                val st = if (eng == 0) 0 else if (vhw) 1 else 2
                val names = listOf("自动", "VLC 硬解", "VLC 软解")
                val subs = listOf("Exo 优先，解不了的编码自动切 VLC，并记住该视频", "所有视频都用 VLC（兼容最广）", "VLC 纯软解：黑屏、花屏、绿屏时用")
                MineRow(Icons.Default.Memory, "播放内核：${names[st]}", subs[st] + "（点击切换）", keys = "解码 exo vlc 硬解 软解 黑屏 花屏 绿屏 不能播") {
                    val n = (st + 1) % 3
                    eng = if (n == 0) 0 else 1; vhw = n != 2; Store.defaultEngine = eng; Store.vlcHw = vhw
                }
            }
            // 5.0.0
            val caps = listOf(0, 200, 500, 1000, 2000)
            var cap by remember { mutableIntStateOf(Store.mediaCacheMb) }
            MineRow(Icons.Default.Storage, "播放缓存：${if (cap == 0) "关闭" else if (cap >= 1000) "${cap / 1000} GB" else "$cap MB"}", "往回拖、重看同一集秒开；满了自动删最旧的。重启 App 生效（点击切换）") {
                cap = caps[(caps.indexOf(cap).coerceAtLeast(0) + 1) % caps.size]; Store.mediaCacheMb = cap
            }
            var seg by remember { mutableStateOf(Store.segPrefetch) }
            if (cap > 0) MineRow(Icons.Default.Speed, "分片并行预取", "m3u8 播放时后台同时下载后面几个分片，慢线路少卡顿",
                trailing = { Switch(seg, { seg = it; Store.segPrefetch = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { seg = !seg; Store.segPrefetch = seg }
            var stall by remember { mutableStateOf(Store.autoSwitchOnStall) }
            MineRow(Icons.Default.SwapHoriz, "卡住自动换源", "缓冲超过 8 秒，自动到其它片源找同一集，从当前位置接着播", keys = "卡顿 转圈 缓冲 片源",
                trailing = { Switch(stall, { stall = it; Store.autoSwitchOnStall = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { stall = !stall; Store.autoSwitchOnStall = stall }
            var tun by remember { mutableStateOf(Store.tunneling) }
            MineRow(Icons.Default.Tv, "隧道播放（电视盒子）", "解码直接送屏幕，4K 更流畅、音画更同步；不支持的盒子自动不用。出现黑屏就关掉", keys = "音画不同步 声音 卡顿",
                trailing = { Switch(tun, { tun = it; Store.tunneling = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { tun = !tun; Store.tunneling = tun }
            var tk by remember { mutableStateOf(Store.assrtToken) }
            var edit by remember { mutableStateOf(false) }
            MineRow(Icons.Default.Subtitles, "在线字幕（射手网 token）：${if (tk.isBlank()) "未填" else "已填"}", "到 assrt.net 免费注册，个人页面里复制 token") { edit = true }
            if (edit) {
                var t by remember { mutableStateOf(tk) }
                AlertDialog(onDismissRequest = { edit = false }, containerColor = C.Surface, title = { Text("射手网 token", color = C.Text) },
                    text = { OutlinedTextField(t, { t = it }, singleLine = true, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth()) },
                    confirmButton = { TextButton(onClick = { Store.assrtToken = t; tk = t.trim(); edit = false }) { Text("保存", color = C.Accent) } },
                    dismissButton = { TextButton(onClick = { edit = false }) { Text("取消", color = C.Sub) } })
            }
        }
        SettingHeader("下载")
        // 5.2.0：分片数和下载开关放进同一张卡片
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            SettingBlock("下载 m3u8 分片 线程 速度 保存位置 目录") { Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp)) {
                Text("M3U8 同时下载分片数：$threads", color = C.Text, fontSize = 15.sp)
                Slider(threads.toFloat(), { threads = it.toInt(); Store.downloadThreads = threads }, valueRange = 1f..16f, steps = 14, colors = SliderDefaults.colors(thumbColor = C.Accent, activeTrackColor = C.Accent))
                Text("保存位置：${Downloads.dir.path}", color = C.Sub, fontSize = 11.sp)
            } }
            var wifi by remember { mutableStateOf(Store.dlWifiOnly) }
            var mp4 by remember { mutableStateOf(Store.hlsToMp4) }
            var toVault by remember { mutableStateOf(Store.dlToVault) }
            MineRow(Icons.Default.Lock, "下载完自动移入私密空间", "下载完成就加密隐藏，不用先打开私密空间", trailing = { Switch(toVault, { toVault = it; Store.dlToVault = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { toVault = !toVault; Store.dlToVault = toVault }
            MineRow(Icons.Default.Wifi, "仅 Wi-Fi 下载", "用流量时自动暂停，连上 Wi-Fi 自动继续", trailing = { Switch(wifi, { wifi = it; Store.dlWifiOnly = it; Downloads.recheck() }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { wifi = !wifi; Store.dlWifiOnly = wifi; Downloads.recheck() }
            MineRow(Icons.Default.Movie, "M3U8 下载完转成 MP4", "只换封装不重编码，拖动更准、体积更小", trailing = { Switch(mp4, { mp4 = it; Store.hlsToMp4 = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { mp4 = !mp4; Store.hlsToMp4 = mp4 }
        }
        SettingHeader("片源与网络")
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            // 5.4.0：剪贴板 / 分享链接
            var clip by remember { mutableStateOf(Store.clipDetect) }
            var showLinkLog by remember { mutableStateOf(false) }
            MineRow(Icons.Default.ContentPaste, "识别剪贴板里的链接", "复制了 B 站 / 抖音链接，回到影匣时提示直接播放；点这里看解析日志",
                trailing = { Switch(clip, { clip = it; Store.clipDetect = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { showLinkLog = true }
            if (showLinkLog) LinkLogDialog { showLinkLog = false }
            var showHist by remember { mutableStateOf(false) }
            val histVer by com.ggaag.filmbox.data.LinkHistory.ver.collectAsState()
            val histN = remember(histVer) { com.ggaag.filmbox.data.LinkHistory.list().size }
            MineRow(Icons.Default.History, "解析记录：$histN 条", if (Store.linkHistoryMax > 0) "解析成功的链接自动保存，最多 ${Store.linkHistoryMax} 条，点一条再打开" else "已关闭保存，点这里改上限") { showHist = true }
            if (showHist) LinkHistoryDialog { showHist = false }
            var showDouk by remember { mutableStateOf(false) }
            var doukSet by remember { mutableStateOf(Store.doukKey.isNotBlank()) }
            MineRow(Icons.Default.Dns, "抖音解析服务器", if (doukSet) "已启用：${Store.doukServer.removePrefix("https://")}（抖音 / 直播 / TikTok 优先用它）" else "填自建 DouK 地址和密钥后，抖音更稳，还能看抖音直播和 TikTok") { showDouk = true }
            if (showDouk) DoukDialog { showDouk = false; doukSet = Store.doukKey.isNotBlank() }
            var parseN by remember { mutableIntStateOf(Store.parses().size) }
            MineRow(Icons.Default.Link, "解析接口：$parseN 个", if (parseN == 0) "在源库订阅里填 TVBox 配置地址会自动导入，用于腾讯/爱奇艺等需要解析的线路" else "来自 TVBox 配置，点击清空（播放器「更多」里可按线路单独选）") {
                if (parseN > 0) { Store.saveParses(emptyList()); parseN = 0; android.widget.Toast.makeText(ctx, "已清空解析接口", android.widget.Toast.LENGTH_SHORT).show() }
            }
            var ruleN by remember { mutableIntStateOf(com.ggaag.filmbox.player.AdRules.parse(Store.adRulesJson).size) }
            MineRow(Icons.Default.Block, "去广告规则：内置 ${com.ggaag.filmbox.player.AdRules.parse(com.ggaag.filmbox.player.AdRules.BUILTIN).size} 条 + 导入 $ruleN 条", if (ruleN > 0) "导入的来自 TVBox 配置，点击清空导入的规则" else "另有通用识别，对所有片源生效") {
                if (ruleN > 0) { Store.adRulesJson = ""; ruleN = 0 }
            }
            var strict by remember { mutableStateOf(Store.strictTls) }
            MineRow(Icons.Default.Security, "严格校验 HTTPS 证书", "片源、播放、下载、封面也校验证书，更安全，但证书不规范的片源会连不上（封面重启后生效）",
                trailing = { Switch(strict, { strict = it; Store.strictTls = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { strict = !strict; Store.strictTls = strict }
        }
        SettingHeader("私密空间")
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            var visible by remember { mutableStateOf(Store.vaultEntryVisible) }
            MineRow(Icons.Default.Visibility, "在「我的」页显示入口", "关闭时只能长按首页「影匣」Logo 进入", trailing = { Switch(visible, { visible = it; Store.vaultEntryVisible = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { visible = !visible; Store.vaultEntryVisible = visible }
            // 5.2.0：自动上锁和上锁时机合成一行，点击轮换：立即 → 30 秒 → 1 分钟 → 5 分钟 → 不自动锁
            run {
                val delays = listOf(0, 30, 60, 300)
                var dl by remember { mutableIntStateOf(Store.vaultLockDelay) }
                val label = if (!autoLock) "不自动上锁" else if (dl == 0) "立即" else if (dl < 60) "${dl} 秒后" else "${dl / 60} 分钟后"
                MineRow(Icons.Default.Timer, "离开 App 上锁：$label", "切出去回个消息再回来不用重新输密码（点击切换）") {
                    val i = if (!autoLock) -1 else delays.indexOf(dl).coerceAtLeast(0)
                    if (i == delays.size - 1) { autoLock = false; Store.vaultAutoLock = false }
                    else { val n = delays[i + 1]; dl = n; Store.vaultLockDelay = n; autoLock = true; Store.vaultAutoLock = true }
                }
            }
            if (Vault.isSetUp()) MineRow(Icons.Default.Key, "修改私密空间密码", "秒级完成，不用重新加密视频") { changePwd = true }
            var disguise by remember { mutableStateOf(com.ggaag.filmbox.Disguise.isOn(ctx)) }
            MineRow(Icons.Default.Calculate, "桌面图标伪装成「计算器」", "只换图标和名字，部分桌面要过几秒才刷新",
                trailing = { Switch(disguise, { disguise = it; com.ggaag.filmbox.Disguise.set(ctx, it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) {
                disguise = !disguise; com.ggaag.filmbox.Disguise.set(ctx, disguise)
            }
        }
        SettingHeader("外观")
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            SettingBlock("主题 外观 颜色 皮肤 配色") { ThemePicker() }
            // 5.8.0：底部标签可以隐藏短视频 / 直播
            val hiddenTabs by Store.hiddenTabs.collectAsState()
            for ((r, n) in listOf(Routes.SHORTS to "短视频", Routes.LIVE to "直播")) {
                val on = r !in hiddenTabs
                MineRow(Icons.Default.ViewWeek, "底部显示「$n」", "不看$n 可以关掉，底部更宽松", keys = "标签 底部 导航",
                    trailing = { Switch(on, { Store.setTabHidden(r, !it) }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { Store.setTabHidden(r, on) }
            }
            var mode by remember { mutableIntStateOf(Store.uiMode) }
            val names = listOf("自动识别", "手机界面", "电视界面")
            MineRow(Icons.Default.Tv, "界面模式：${names[mode]}", "自动识别：电视/盒子用横版大屏界面（左侧导航 + 海报墙）。重启 App 生效") {
                mode = (mode + 1) % 3; Store.uiMode = mode
                Toast.makeText(ctx, "已切换为「${names[mode]}」，重新打开 App 后生效", Toast.LENGTH_SHORT).show()
            }
        }
        SettingHeader("追更")
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            var follow by remember { mutableStateOf(Store.followCheck) }
            var checking by remember { mutableStateOf(false) }
            fun checkNow() {
                if (checking) return
                scope.launch {
                    checking = true
                    val ups = runCatching { FollowWorker.check() }.getOrDefault(emptyList())
                    checking = false
                    Toast.makeText(ctx, if (ups.isEmpty()) "收藏的剧暂时都没有新集" else "${ups.size} 部有更新：${ups.joinToString("、") { it.name }}", Toast.LENGTH_LONG).show()
                }
            }
            val last = Store.followLastCheck
            MineRow(Icons.Default.NotificationsActive, "收藏有更新时提醒", if (last > 0) "上次检查：${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(last))}" else "每天联网时检查收藏的剧有没有新集",
                trailing = { Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { checkNow() }) { Text(if (checking) "检查中…" else "查一次", color = C.Accent, fontSize = 13.sp) }
                    Switch(follow, { follow = it; Store.followCheck = it; FollowWorker.schedule(ctx) }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent))
                } }) { follow = !follow; Store.followCheck = follow; FollowWorker.schedule(ctx) }
        }
        BackupSettings()
        UpdateSettings { CrashRow() }
        }
        Spacer(Modifier.height(30.dp))
    }
    if (changePwd) {
        var old by remember { mutableStateOf("") }; var new by remember { mutableStateOf("") }
        var prog by remember { mutableStateOf<Float?>(null) }
        AlertDialog(onDismissRequest = { if (prog == null) changePwd = false }, containerColor = C.Surface, title = { Text("修改密码", color = C.Text) },
            text = {
                Column {
                    OutlinedTextField(old, { old = it }, label = { Text("原密码") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), colors = pwdFieldColors())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(new, { new = it }, label = { Text("新密码（至少 4 位）") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), colors = pwdFieldColors())
                    prog?.let { Spacer(Modifier.height(10.dp)); LinearProgressIndicator(progress = { it }, color = C.Accent, modifier = Modifier.fillMaxWidth()) }
                }
            },
            confirmButton = {
                TextButton(enabled = prog == null, onClick = {
                    if (new.length < 4) { Toast.makeText(ctx, "新密码至少 4 位", Toast.LENGTH_SHORT).show(); return@TextButton }
                    scope.launch {
                        prog = 0f
                        val ok = Vault.changePassword(old, new) { p -> prog = p }
                        prog = null
                        Toast.makeText(ctx, if (ok) "密码已修改" else "原密码不正确", Toast.LENGTH_SHORT).show()
                        if (ok) changePwd = false
                    }
                }) { Text("确定", color = C.Accent) }
            },
            dismissButton = { TextButton(onClick = { changePwd = false }) { Text("取消", color = C.Sub) } })
    }
}


// ============================================================== 备份与同步
@Composable
private fun BackupSettings() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    var davDialog by remember { mutableStateOf(false) }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching { ctx.contentResolver.openOutputStream(uri)!!.use { it.write(Backup.export(ctx).toByteArray()) } }
            .onSuccess { Toast.makeText(ctx, "已导出备份", Toast.LENGTH_SHORT).show() }
            .onFailure { Toast.makeText(ctx, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
    }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        runCatching { Backup.import(ctx, ctx.contentResolver.openInputStream(uri)!!.bufferedReader().readText()) }
            .onSuccess { Toast.makeText(ctx, "已恢复 $it 项数据", Toast.LENGTH_SHORT).show() }
            .onFailure { Toast.makeText(ctx, "恢复失败：${it.message}", Toast.LENGTH_LONG).show() }
    }
    SettingHeader("备份与同步")
    Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card)) {
        MineRow(Icons.Default.Upload, "导出到文件", "片源、收藏、记录、进度和设置（不含私密空间）") {
            saveFile.launch("影匣备份-${java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.CHINA).format(java.util.Date())}.json")
        }
        MineRow(Icons.Default.Download, "从文件恢复") { openFile.launch(arrayOf("application/json", "text/*", "*/*")) }
        MineRow(Icons.Default.Cloud, "WebDAV 网盘", if (Store.davUrl.isBlank()) "坚果云、NAS 等，换机/手机电视同步进度" else Store.davUrl) { davDialog = true }
        if (Store.davUrl.isNotBlank()) {
            fun run(label: String, block: suspend () -> String) {
                if (busy != null) return
                scope.launch { busy = label; val m = runCatching { block() }.getOrElse { "失败：${it.message}" }; busy = null; Toast.makeText(ctx, m, Toast.LENGTH_LONG).show() }
            }
            MineRow(Icons.Default.CloudUpload, if (busy == "up") "上传中…" else "备份到网盘") { run("up") { Backup.davUpload(ctx); "已备份到网盘" } }
            MineRow(Icons.Default.CloudDownload, if (busy == "down") "下载中…" else "从网盘恢复") { run("down") { "已恢复 ${Backup.davDownload(ctx)} 项数据" } }
            // 5.0.0：多设备自动同步
            var auto by remember { mutableStateOf(Store.davAutoSync) }
            val last = Store.davLastSync
            MineRow(Icons.Default.Sync, "多设备自动同步", "观看记录、进度、收藏自动合并；打开 App、切后台、每 6 小时同步" + if (last > 0) "。上次 " + java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(last)) else "",
                trailing = { Switch(auto, { auto = it; Store.davAutoSync = it; com.ggaag.filmbox.data.SyncWorker.schedule(ctx); if (it) run("sync") { val (h, f) = com.ggaag.filmbox.data.Sync.run(); "已同步：$h 条记录、$f 个收藏" } }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) {
                auto = !auto; Store.davAutoSync = auto; com.ggaag.filmbox.data.SyncWorker.schedule(ctx)
            }
            if (auto) MineRow(Icons.Default.Refresh, if (busy == "sync") "同步中…" else "现在同步一次") { run("sync") { val (h, f) = com.ggaag.filmbox.data.Sync.run(); "已同步：$h 条记录、$f 个收藏" } }
        }
    }
    if (davDialog) {
        var url by remember { mutableStateOf(Store.davUrl) }
        var user by remember { mutableStateOf(Store.davUser) }
        var pass by remember { mutableStateOf(Store.davPass) }
        var testing by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!testing) davDialog = false }, containerColor = C.Surface, title = { Text("WebDAV 网盘", color = C.Text) },
            text = {
                Column {
                    // 5.8.0：常用网盘一键填地址
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 8.dp)) {
                        com.ggaag.filmbox.player.ToggleChipPublic("坚果云", url.contains("jianguoyun")) { url = "https://dav.jianguoyun.com/dav/影匣/" }
                    }
                    if (url.contains("jianguoyun")) Text("坚果云：账号填邮箱；密码到 坚果云网页 → 账户信息 → 安全选项 → 第三方应用管理 里生成。", color = C.Gold, fontSize = 11.sp, modifier = Modifier.padding(bottom = 6.dp))
                    OutlinedTextField(url, { url = it }, label = { Text("目录地址") }, placeholder = { Text("https://dav.jianguoyun.com/dav/影匣/") }, singleLine = true, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(user, { user = it }, label = { Text("账号") }, singleLine = true, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(pass, { pass = it }, label = { Text("密码 / 应用密码") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                    Text("点「测试并保存」会检查账号，目录不存在会自动建好，并打开多设备自动同步。", color = C.Sub, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
                }
            },
            confirmButton = { TextButton(enabled = !testing, onClick = {
                Store.davUrl = url.trim(); Store.davUser = user.trim(); Store.davPass = pass
                testing = true
                scope.launch {
                    runCatching { Backup.davTest() }
                        .onSuccess { m ->
                            Store.davAutoSync = true; com.ggaag.filmbox.data.SyncWorker.schedule(ctx)
                            val r = runCatching { com.ggaag.filmbox.data.Sync.run() }.getOrNull()
                            Toast.makeText(ctx, m + "，已打开自动同步" + (r?.let { (h, f) -> "（同步了 $h 条记录、$f 个收藏）" } ?: ""), Toast.LENGTH_LONG).show()
                            davDialog = false
                        }
                        .onFailure { Toast.makeText(ctx, it.message ?: "连不上", Toast.LENGTH_LONG).show() }
                    testing = false
                }
            }) { Text(if (testing) "测试中…" else "测试并保存", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { davDialog = false }) { Text("取消", color = C.Sub) } })
    }
}



/** 主题选择：一排色块，点一下立即生效，不用重启 */
@Composable
private fun ThemePicker() {
    val cur = C.palette
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text("主题：${cur.name}", color = C.Text, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))
        androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(Themes.all.size, key = { Themes.all[it].id }) { i ->
                val t = Themes.all[i]
                val sel = t.id == cur.id
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { C.setTheme(t) }.padding(4.dp)) {
                    Box(Modifier.size(46.dp).clip(androidx.compose.foundation.shape.CircleShape).background(t.bg)
                        .border(if (sel) 2.5.dp else 1.dp, if (sel) t.accent else Color(0x33FFFFFF), androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center) {
                        Box(Modifier.size(26.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(t.accent, t.accent2))))
                        if (sel) Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(t.name, color = if (sel) C.Text else C.Sub, fontSize = 11.sp)
                }
            }
        }
    }
}

/** 崩溃日志（5.2.0 移到「关于与更新」里，没有日志时不显示） */
@Composable private fun CrashRow() {
    val ctx = LocalContext.current
            var crashN by remember { mutableIntStateOf(com.ggaag.filmbox.data.CrashLog.list().size) }
            if (crashN > 0) MineRow(Icons.Default.BugReport, "崩溃日志（$crashN 份）", "点击分享最近一份给作者；只存在本机，不会自动上传",
                trailing = { TextButton(onClick = { com.ggaag.filmbox.data.CrashLog.clear(); crashN = 0 }) { Text("清空", color = C.Sub) } }) {
                com.ggaag.filmbox.data.CrashLog.latestText()?.let { t ->
                    ctx.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain").putExtra(android.content.Intent.EXTRA_TEXT, t), "分享崩溃日志"))
                }
            }
}
