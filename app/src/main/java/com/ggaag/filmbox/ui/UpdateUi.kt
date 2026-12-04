package com.ggaag.filmbox.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ggaag.filmbox.BuildConfig
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.data.Updater
import kotlinx.coroutines.launch

/** 发现的新版本（全局，设置页手动检查也用它弹窗） */
object UpdateState { var info by mutableStateOf<Updater.Info?>(null) }

/** 启动时自动检查：每 6 小时最多一次，忽略过的版本不再提示 */
@Composable
fun AutoUpdateCheck() {
    LaunchedEffect(Unit) {
        if (!Store.updateAuto || Store.updateUrl.isBlank()) return@LaunchedEffect
        if (System.currentTimeMillis() - Store.updateLastCheck < 6 * 3600_000L) return@LaunchedEffect
        Updater.check().getOrNull()?.let { if (it.force || it.name != Store.updateIgnored) UpdateState.info = it }
    }
    UpdateState.info?.let { UpdateDialog(it) { UpdateState.info = null } }
}

@Composable
fun UpdateDialog(info: Updater.Info, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var prog by remember { mutableStateOf<Float?>(null) }
    var err by remember { mutableStateOf<String?>(null) }
    var file by remember { mutableStateOf<java.io.File?>(null) }
    fun install(f: java.io.File) {
        if (!Updater.canInstall(ctx)) { Toast.makeText(ctx, "请允许影匣「安装未知应用」，返回后再点安装", Toast.LENGTH_LONG).show(); Updater.openInstallPermission(ctx) }
        else runCatching { Updater.install(ctx, f) }.onFailure { err = "无法打开安装程序：${it.message}" }
    }
    AlertDialog(
        onDismissRequest = { if (prog == null && !info.force) onClose() },
        containerColor = C.Surface,
        title = { Text("发现新版本 ${info.name}", color = C.Text) },
        text = {
            Column {
                Text("当前 ${BuildConfig.VERSION_NAME}" + (if (info.size > 0) " · 安装包 ${"%.1f".format(info.size / 1048576f)} MB" else ""), color = C.Dim, fontSize = 12.sp)
                if (info.notes.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(info.notes, color = C.Sub, fontSize = 14.sp, lineHeight = 21.sp, modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()))
                }
                prog?.let { Spacer(Modifier.height(14.dp)); LinearProgressIndicator(progress = { it }, color = C.Accent, trackColor = C.Card, modifier = Modifier.fillMaxWidth()); Text("下载中 ${(it * 100).toInt()}%", color = C.Dim, fontSize = 12.sp) }
                err?.let { Spacer(Modifier.height(10.dp)); Text(it, color = C.Accent2, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            TextButton(enabled = prog == null || file != null, onClick = {
                file?.let { install(it); return@TextButton }
                err = null; prog = 0f
                scope.launch {
                    runCatching { Updater.download(ctx, info) { p -> prog = p } }
                        .onSuccess { file = it; install(it) }
                        .onFailure { prog = null; err = it.message ?: "下载失败" }
                }
            }) { Text(if (file != null) "安装" else if (prog != null) "下载中…" else "立即更新", color = C.Accent) }
        },
        dismissButton = {
            if (!info.force && prog == null) Row {
                TextButton(onClick = { Store.updateIgnored = info.name; onClose() }) { Text("忽略此版本", color = C.Dim) }
                TextButton(onClick = onClose) { Text("稍后", color = C.Sub) }
            }
        })
}

/** 一点就检查（5.2.0）：「我的」页和设置页共用；有新版本直接弹更新窗，没有就提示已是最新 */
class UpdateChecker(private val ctx: android.content.Context, private val scope: kotlinx.coroutines.CoroutineScope) {
    var checking by mutableStateOf(false); private set
    var result by mutableStateOf<String?>(null); private set
    fun check() {
        if (checking) return
        checking = true; result = null
        scope.launch {
            Updater.check(Store.updateUrl).onSuccess { i ->
                Store.updateLastCheck = System.currentTimeMillis()
                if (i == null) { result = "已是最新"; Toast.makeText(ctx, "已经是最新版本 ${BuildConfig.VERSION_NAME}", Toast.LENGTH_SHORT).show() }
                else { result = "新版本 ${i.name}"; UpdateState.info = i }
            }.onFailure { result = "检查失败"; Toast.makeText(ctx, "检查失败：${it.message}", Toast.LENGTH_LONG).show() }
            checking = false
        }
    }
}
@Composable fun rememberUpdateChecker(): UpdateChecker {
    val ctx = LocalContext.current; val scope = rememberCoroutineScope()
    return remember { UpdateChecker(ctx, scope) }
}

/** 设置页：检查更新（一点就查）+ 更新地址 + 自动检查 */
@Composable
fun UpdateSettings(extra: @Composable () -> Unit = {}) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(Store.updateUrl) }
    var auto by remember { mutableStateOf(Store.updateAuto) }
    var checking by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    Text("关于与更新", color = C.Sub, fontSize = 13.sp, modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 6.dp))
    Column(Modifier.padding(horizontal = 16.dp)) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(C.Card)) {
            val up = rememberUpdateChecker()
            MineRow(androidx.compose.material.icons.Icons.Default.SystemUpdate, if (up.checking) "正在检查…" else "检查更新", "当前 ${BuildConfig.VERSION_NAME}" + (up.result?.let { " · $it" } ?: ""),
                trailing = { if (up.checking) CircularProgressIndicator(Modifier.size(18.dp), color = C.Accent, strokeWidth = 2.dp) }) {
                if (url.isBlank()) edit = true else up.check()
            }
            // 更新地址和自动检查合成一行：开关管自动检查，点这一行改地址
            MineRow(androidx.compose.material.icons.Icons.Default.Autorenew, "启动时自动检查", "更新地址：" + url.ifBlank { "未设置" } + "（点这里修改）",
                trailing = { Switch(auto, { auto = it; Store.updateAuto = it }, colors = SwitchDefaults.colors(checkedTrackColor = C.Accent)) }) { edit = true }
            extra()
        }
    }
    if (edit) {
        var t by remember { mutableStateOf(url) }
        var mirror by remember { mutableStateOf(Store.updateMirror) }
        AlertDialog(onDismissRequest = { edit = false }, containerColor = C.Surface, title = { Text("更新地址", color = C.Text) },
            text = {
                Column {
                    OutlinedTextField(t, { t = it }, singleLine = true, placeholder = { Text("https://github.com/用户/仓库") }, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text("填 GitHub 仓库地址（或「用户/仓库」），打 v 开头的 tag 发布 Release 后就能在线升级；也可以填自建 version.json 地址", color = C.Dim, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(mirror, { mirror = it }, singleLine = true, label = { Text("下载加速前缀（可选）") }, placeholder = { Text("https://ghfast.top/") }, colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text("国内直连 GitHub 下载慢或失败时填，会加在 github.com 下载地址前面", color = C.Dim, fontSize = 12.sp)
                }
            },
            confirmButton = { TextButton(onClick = { url = t.trim(); Store.updateUrl = url; Store.updateMirror = mirror; Store.updateLastCheck = 0; edit = false }) { Text("保存", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { edit = false }) { Text("取消", color = C.Sub) } })
    }
}

