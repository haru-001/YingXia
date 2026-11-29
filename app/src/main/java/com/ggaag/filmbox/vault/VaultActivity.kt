package com.ggaag.filmbox.vault

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.WindowManager
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import com.ggaag.filmbox.player.PlayerActivity.Companion.fmt
import com.ggaag.filmbox.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 私密空间：独立入口（首页长按「影匣」Logo，或设置里打开显示入口）。
 * 禁止截屏/录屏，不出现在最近任务里；视频加密后放在隐藏的库目录（.FilmBoxVault，带 .nomedia），相册和文件管理器都打不开。
 */
class VaultActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.dark(0xFF0B0C10.toInt()))
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { FilmTheme { VaultScreen(onClose = { finish() }) } }
    }

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, VaultActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VaultScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val unlocked by Vault.unlocked.collectAsState()
    val items by Vault.items.collectAsState()
    var progress by remember { mutableStateOf<Pair<String, Float>?>(null) }
    var menuFor by remember { mutableStateOf<VaultItem?>(null) }
    var renameFor by remember { mutableStateOf<VaultItem?>(null) }
    var confirmDelete by remember { mutableStateOf<VaultItem?>(null) }
    var confirmDeleteMany by remember { mutableStateOf<List<VaultItem>?>(null) }
    var restoring by remember { mutableStateOf<Pair<String, Float>?>(null) }
    val deleter = rememberOriginalDeleter { failed ->
        if (failed > 0) Toast.makeText(ctx, "有 $failed 个原文件没能删除，请到相册/文件管理里手动删除", Toast.LENGTH_LONG).show()
        else Toast.makeText(ctx, "已加密，原文件已从相册移除", Toast.LENGTH_SHORT).show()
    }
    var pendingRestoreAfterPerm: (() -> Unit)? = null
    val restorePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { g ->
        Vault.holdLock = false
        if (g) pendingRestoreAfterPerm?.invoke()
    }
    var selecting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    androidx.activity.compose.BackHandler(enabled = selecting) { selecting = false; selected = emptySet() }
    var pendingRestore by remember { mutableStateOf<List<VaultItem>?>(null) }
    fun restore(list: List<VaultItem>) {
        if (list.isEmpty()) return
        selecting = false; selected = emptySet()
        if (MediaOps.needLegacyWrite(ctx)) { pendingRestore = list; Vault.holdLock = true; restorePerm.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE); return }
        scope.launch {
            restoring = "准备中…" to 0f
            val (ok, fail) = Vault.restoreMany(list) { n, p -> restoring = n to p }
            restoring = null
            if (fail.isNotEmpty()) Toast.makeText(ctx, "${fail.size} 个还原失败：${fail.first()}", Toast.LENGTH_LONG).show()
            if (ok.isNotEmpty()) Toast.makeText(ctx, if (ok.size == 1) "已还原到 ${ok[0]}" else "已还原 ${ok.size} 个视频到原文件夹", Toast.LENGTH_LONG).show()
        }
    }
    pendingRestoreAfterPerm = { pendingRestore?.let { l -> pendingRestore = null; restore(l) } }
    var confirmRestore by remember { mutableStateOf<List<VaultItem>?>(null) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) { Vault.holdLock = false; return@rememberLauncherForActivityResult }
        scope.launch {
            progress = "准备中…" to 0f
            val r = Vault.importMany(uris.map { it to null }) { n, p -> progress = n to p }
            if (r.fail.isNotEmpty()) Toast.makeText(ctx, "${r.fail.size} 个导入失败：${r.fail.first()}", Toast.LENGTH_LONG).show()
            progress = null; Vault.holdLock = false
            // 同分区的已经直接搬进来了；复制模式的才需要删原文件
            if (r.toDelete.isNotEmpty()) deleter(r.toDelete)
            else if (r.okCount > 0) Toast.makeText(ctx, "已加密 ${r.okCount} 个视频，原文件已从相册移除", Toast.LENGTH_SHORT).show()
        }
    }

    Column(Modifier.fillMaxSize()) {
        if (selecting && unlocked) Row(Modifier.fillMaxWidth().statusBarsPadding().height(54.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { selecting = false; selected = emptySet() }) { Icon(Icons.Default.Close, null, tint = C.Text) }
            Text("已选 ${selected.size} 个", color = C.Text, fontSize = 17.sp, modifier = Modifier.weight(1f))
            val all = items.isNotEmpty() && items.all { it.id in selected }
            TextButton(onClick = { selected = if (all) emptySet() else items.map { it.id }.toSet() }) { Text(if (all) "取消全选" else "全选", color = C.Accent) }
        } else TopBar("私密空间", onBack = onClose) {
            if (unlocked && items.isNotEmpty()) TextButton(onClick = { selecting = true }) { Text("多选", color = C.Accent) }
            if (unlocked) IconButton(onClick = { Vault.lock() }) { Icon(Icons.Default.Lock, null, tint = C.Accent) }
        }
        if (!unlocked) { VaultGate(Modifier.padding(top = 20.dp)); return@Column }
        Box(Modifier.fillMaxSize()) {
            Column {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${items.size} 个视频 · ${fmtSize(items.sumOf { it.size })}", color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    val act = ctx as? FragmentActivity
                    if (act != null && VaultBio.available(act)) {
                        var bioOn by remember { mutableStateOf(VaultBio.enabled()) }
                        TextButton(onClick = {
                            if (bioOn) { VaultBio.disable(); bioOn = false; Toast.makeText(ctx, "已关闭指纹解锁", Toast.LENGTH_SHORT).show() }
                            else VaultBio.enable(act) { ok, m ->
                                bioOn = ok
                                if (ok) Toast.makeText(ctx, "已开启指纹解锁", Toast.LENGTH_SHORT).show()
                                else if (m != null) Toast.makeText(ctx, "开启失败：$m", Toast.LENGTH_SHORT).show()
                            }
                        }) {
                            Icon(Icons.Default.Fingerprint, null, tint = if (bioOn) C.Accent else C.Sub, modifier = Modifier.size(18.dp))
                            Text(if (bioOn) " 指纹已开" else " 开启指纹", color = if (bioOn) C.Accent else C.Sub, fontSize = 12.sp)
                        }
                    }
                    if (items.isNotEmpty()) TextButton(onClick = { confirmRestore = items }) { Text("全部解密还原", color = C.Accent, fontSize = 12.sp) }
                }
                val seal by VaultSealer.state.collectAsState()
                seal?.let { (left, p) ->
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(progress = { p }, color = C.Accent, strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                        Text("  后台补全完整加密 · 剩 $left 个 · ${(p * 100).toInt()}%", color = C.Sub, fontSize = 11.sp)
                    }
                }
                AllFilesBanner(Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                if (items.isEmpty()) Empty("这里还是空的\n点右下角导入视频：开了「所有文件访问」时秒级完成，\n原文件从相册消失，解密还原后回到原来的文件夹")
                LazyVerticalGrid(GridCells.Adaptive(160.dp), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 90.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(items, key = { it.id }) { v ->
                        val isSel = v.id in selected
                        Column(Modifier.combinedClickable(onClick = {
                            if (selecting) { selected = if (isSel) selected - v.id else selected + v.id; return@combinedClickable }
                            PlayQueue.local(items.map { PlayQueue.Item(it.name, "vault://${it.id}", false, it.name) }, items.indexOf(v))
                            ctx.startActivity(Intent(ctx, PlayerActivity::class.java))
                        }, onLongClick = { if (!selecting) { selecting = true; selected = setOf(v.id) } else selected = selected + v.id })) {
                            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9).clip(RoundedCornerShape(10.dp)).background(C.Card)) {
                                val bmp by produceState<android.graphics.Bitmap?>(null, v.id) { value = withContext(Dispatchers.IO) { Vault.thumb(v.id) } }
                                bmp?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                                Text(fmt(v.duration), color = Color.White, fontSize = 10.sp, modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                                    .clip(RoundedCornerShape(4.dp)).background(Color(0x99000000)).padding(horizontal = 5.dp, vertical = 1.dp))
                                if (selecting) Icon(if (isSel) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null,
                                    tint = if (isSel) C.Accent else Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(5.dp).size(22.dp))
                                else Icon(Icons.Default.MoreVert, null, tint = Color.White, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(20.dp).clickable { menuFor = v })
                                if (!v.full) Text("快速加密", color = Color.White, fontSize = 9.sp, modifier = Modifier.align(Alignment.BottomStart).padding(5.dp)
                                    .clip(RoundedCornerShape(4.dp)).background(C.Gold.copy(0.85f)).padding(horizontal = 4.dp, vertical = 1.dp))
                                if (isSel) Box(Modifier.matchParentSize().background(C.Accent.copy(0.18f)))
                            }
                            Spacer(Modifier.height(5.dp))
                            Text(v.name, color = C.Text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(fmtSize(v.size), color = C.Dim, fontSize = 10.sp)
                        }
                    }
                }
            }
            if (selecting) Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(C.Surface).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val sel = items.filter { it.id in selected }
                Button(onClick = { restore(sel) }, enabled = sel.isNotEmpty(), modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = C.Accent)) {
                    Icon(Icons.Default.LockOpen, null); Spacer(Modifier.width(6.dp)); Text("还原 ${sel.size} 个")
                }
                OutlinedButton(onClick = { confirmDeleteMany = sel }, enabled = sel.isNotEmpty(), modifier = Modifier.weight(1f)) {
                    Text("永久删除", color = MaterialTheme.colorScheme.error)
                }
            } else ExtendedFloatingActionButton(onClick = { Vault.holdLock = true; pick.launch(arrayOf("video/*")) }, containerColor = C.Accent, contentColor = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(18.dp), icon = { Icon(Icons.Default.Add, null) }, text = { Text("导入视频") })
        }
    }

    menuFor?.let { v ->
        AlertDialog(onDismissRequest = { menuFor = null }, containerColor = C.Surface, title = { Text(v.name, color = C.Text, fontSize = 15.sp, maxLines = 2) },
            text = {
                Column {
                    MenuRow(Icons.Default.LockOpen, "解密还原（回到 ${v.orig.ifBlank { "Movies/影匣/" }}）") { menuFor = null; restore(listOf(v)) }
                    MenuRow(Icons.Default.Edit, "重命名") { menuFor = null; renameFor = v }
                    MenuRow(Icons.Default.Delete, "永久删除", MaterialTheme.colorScheme.error) { menuFor = null; confirmDelete = v }
                }
            }, confirmButton = {})
    }
    confirmDeleteMany?.let { list ->
        AlertDialog(onDismissRequest = { confirmDeleteMany = null }, containerColor = C.Surface,
            title = { Text("永久删除 ${list.size} 个？", color = C.Text) }, text = { Text("删除后无法恢复。想放回相册请用「还原」。", color = C.Sub) },
            confirmButton = { TextButton(onClick = { list.forEach { Vault.delete(it) }; confirmDeleteMany = null; selecting = false; selected = emptySet() }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDeleteMany = null }) { Text("取消", color = C.Sub) } })
    }
    confirmDelete?.let { v ->
        AlertDialog(onDismissRequest = { confirmDelete = null }, containerColor = C.Surface,
            title = { Text("永久删除？", color = C.Text) }, text = { Text("「${v.name}」删除后无法恢复。", color = C.Sub) },
            confirmButton = { TextButton(onClick = { Vault.delete(v); confirmDelete = null }) { Text("删除", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消", color = C.Sub) } })
    }
    renameFor?.let { v ->
        var name by remember { mutableStateOf(v.name) }
        AlertDialog(onDismissRequest = { renameFor = null }, containerColor = C.Surface, title = { Text("重命名", color = C.Text) },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, colors = pwdFieldColors()) },
            confirmButton = { TextButton(onClick = { Vault.rename(v, name.trim().ifBlank { v.name }); renameFor = null }) { Text("确定", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { renameFor = null }) { Text("取消", color = C.Sub) } })
    }
    confirmRestore?.let { list ->
        AlertDialog(onDismissRequest = { confirmRestore = null }, containerColor = C.Surface,
            title = { Text("解密还原？", color = C.Text) },
            text = { Text(if (list.size == 1) "「${list[0].name}」会解密放回 ${list[0].orig.ifBlank { "Movies/影匣/" }}，相册里重新可见，并从私密空间移除。"
                else "${list.size} 个视频会解密放回各自原来的文件夹，相册里重新可见，并从私密空间移除。", color = C.Sub) },
            confirmButton = { TextButton(onClick = { confirmRestore = null; restore(list) }) { Text("还原", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { confirmRestore = null }) { Text("取消", color = C.Sub) } })
    }
    restoring?.let { (n, p) ->
        AlertDialog(onDismissRequest = {}, containerColor = C.Surface, title = { Text("正在解密还原", color = C.Text) },
            text = { Column { Text(n, color = C.Sub, fontSize = 13.sp, maxLines = 1); Spacer(Modifier.height(10.dp)); LinearProgressIndicator(progress = { p }, color = C.Accent, modifier = Modifier.fillMaxWidth()) } },
            confirmButton = {})
    }
    progress?.let { (n, p) ->
        AlertDialog(onDismissRequest = {}, containerColor = C.Surface, title = { Text("正在加密", color = C.Text) },
            text = { Column { Text(n, color = C.Sub, fontSize = 13.sp, maxLines = 1); Spacer(Modifier.height(10.dp)); LinearProgressIndicator(progress = { p }, color = C.Accent, modifier = Modifier.fillMaxWidth()) } },
            confirmButton = {})
    }
}
