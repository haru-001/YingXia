package com.ggaag.filmbox.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.ggaag.filmbox.data.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** 源库：订阅清单 → 分组 → 测速 → 一键加入 */
@Composable
fun SourceHubScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mine by Store.sources.collectAsState()
    var subs by remember { mutableStateOf(Store.hubSubs) }
    var subIdx by remember { mutableIntStateOf(0) }
    var groups by remember { mutableStateOf<List<SourceHub.Group>>(emptyList()) }
    var tab by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var managing by remember { mutableStateOf(false) }
    val pings = remember { mutableStateMapOf<String, Long>() }
    var sortBySpeed by remember { mutableStateOf(false) }

    fun reload() {
        val url = subs.getOrNull(subIdx) ?: return
        scope.launch {
            loading = true; error = null
            runCatching { SourceHub.load(url) }
                .onSuccess { groups = it; tab = 0; if (it.isEmpty()) error = "这个订阅里没有识别到苹果CMS接口" }
                .onFailure { error = "加载失败：${it.message ?: it.javaClass.simpleName}" }
            loading = false
        }
    }
    LaunchedEffect(subIdx, subs) { pings.clear(); reload() }

    fun isAdded(e: SourceHub.Entry) = mine.any { SourceHub.norm(it.api) == SourceHub.norm(e.api) }
    fun add(list: List<SourceHub.Entry>): Int {
        val existing = Store.sources.value
        val fresh = list.filter { e -> existing.none { SourceHub.norm(it.api) == SourceHub.norm(e.api) } }.map { it.toSource() }
        if (fresh.isNotEmpty()) Store.saveSources(existing + fresh)
        return fresh.size
    }
    fun speedTest(list: List<SourceHub.Entry>) = scope.launch {
        val sem = Semaphore(8)
        list.forEach { e -> launch { sem.withPermit { pings[e.api] = -2; pings[e.api] = CmsApi.ping(e.toSource()) } } }
    }

    val group = groups.getOrNull(tab)
    val entries = remember(group, sortBySpeed, pings.toMap()) {
        val l = group?.entries.orEmpty()
        if (!sortBySpeed) l else l.sortedBy { pings[it.api]?.takeIf { p -> p >= 0 } ?: Long.MAX_VALUE }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar("源库", onBack = { nav.popBackStack() }) {
            IconButton(onClick = { reload() }) { Icon(Icons.Default.Refresh, null, tint = C.Text) }
            IconButton(onClick = { managing = true }) { Icon(Icons.Default.Link, null, tint = C.Text) }
        }
        if (subs.size > 1) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(subs) { i, s -> Chip(subLabel(s), i == subIdx) { subIdx = i } }
        }
        if (groups.size > 1) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(groups) { i, g -> Chip("${g.title} (${g.entries.size})", i == tab) { tab = i } }
        }
        when {
            subs.isEmpty() -> { Empty("还没有订阅地址") { GradientButton("添加订阅") { managing = true } }; return@Column }
            loading -> { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = C.Accent) }; return@Column }
            error != null -> { Empty(error!!) { GradientButton("重试") { reload() } }; return@Column }
        }
        group ?: return@Column
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(group.tips.ifBlank { "点右侧 + 加入，加入后在首页切换片源使用" }, color = C.Sub, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { speedTest(group.entries); sortBySpeed = true }) { Icon(Icons.Default.Speed, null, tint = C.Accent, modifier = Modifier.size(18.dp)); Text(" 全部测速", color = C.Accent, fontSize = 13.sp) }
            TextButton(onClick = {
                val ok = group.entries.filter { (pings[it.api] ?: -1) >= 0 }
                if (ok.isEmpty()) Toast.makeText(ctx, "先测速，再加入可用的", Toast.LENGTH_SHORT).show()
                else Toast.makeText(ctx, "加入 ${add(ok)} 个可用片源", Toast.LENGTH_SHORT).show()
            }) { Text("加入可用", color = C.Accent, fontSize = 13.sp) }
            TextButton(onClick = { Toast.makeText(ctx, "加入 ${add(group.entries)} 个片源", Toast.LENGTH_SHORT).show() }) { Text("全部加入", color = C.Sub, fontSize = 13.sp) }
        }
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries, key = { it.api }) { e ->
                val added = isAdded(e)
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(C.Card)
                    .clickable { pings[e.api] = -2; scope.launch { pings[e.api] = CmsApi.ping(e.toSource()) } }
                    .padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(e.name, color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            if (e.needParser) { Spacer(Modifier.width(6.dp)); Tag("需解析", C.Gold) }
                            Spacer(Modifier.width(6.dp))
                            pings[e.api]?.let { p ->
                                when { p == -2L -> Text("测速中", color = C.Sub, fontSize = 11.sp); p < 0 -> Tag("失败", MaterialTheme.colorScheme.error)
                                    else -> Tag("${p}ms", if (p < 800) C.Green else C.Gold) }
                            }
                        }
                        if (e.remark.isNotBlank()) Text(e.remark, color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(e.api, color = C.Dim, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (added) IconButton(onClick = {
                        Store.sources.value.firstOrNull { SourceHub.norm(it.api) == SourceHub.norm(e.api) }?.let { Store.removeSource(it.key) }
                    }) { Icon(Icons.Default.CheckCircle, "已加入（点按移除）", tint = C.Green) }
                    else IconButton(onClick = { add(listOf(e)); Toast.makeText(ctx, "已加入 ${e.name}", Toast.LENGTH_SHORT).show() }) {
                        Icon(Icons.Default.AddCircle, "加入", tint = C.Accent)
                    }
                }
            }
        }
    }

    if (managing) {
        var text by remember { mutableStateOf(subs.joinToString("\n")) }
        AlertDialog(onDismissRequest = { managing = false }, containerColor = C.Surface,
            title = { Text("订阅地址", color = C.Text) },
            text = {
                Column {
                    Text("每行一个。支持 TVBox / 影视仓配置地址（含多仓、Base64 伪装格式；解析接口和去广告规则会一并导入，爬虫站不支持）、萌芽采集清单、sources.json，或“名称,接口”纯文本。", color = C.Sub, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(text, { text = it }, minLines = 3, maxLines = 8, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                    TextButton(onClick = { text = (text.lines() + SourceHub.MYCJ_FEED).filter { it.isNotBlank() }.distinct().joinToString("\n") }) { Text("恢复默认订阅", color = C.Accent) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val l = text.lines().map { it.trim() }.filter { it.startsWith("http") }.distinct()
                    Store.hubSubs = l; subs = l; subIdx = 0; managing = false
                }) { Text("保存", color = C.Accent) }
            },
            dismissButton = { TextButton(onClick = { managing = false }) { Text("取消", color = C.Sub) } })
    }
}

private fun subLabel(url: String) = if (url == SourceHub.MYCJ_FEED) "萌芽采集" else url.substringAfter("://").substringBefore('/')
