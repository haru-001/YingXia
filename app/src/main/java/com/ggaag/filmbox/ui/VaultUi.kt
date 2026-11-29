package com.ggaag.filmbox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ggaag.filmbox.vault.Vault
import com.ggaag.filmbox.vault.VaultBio
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.launch

@Composable
fun pwdFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = C.Accent, unfocusedBorderColor = C.CardHi, focusedTextColor = C.Text, unfocusedTextColor = C.Text,
    cursorColor = C.Accent, focusedContainerColor = C.Card, unfocusedContainerColor = C.Card, focusedLabelColor = C.Accent, unfocusedLabelColor = C.Sub,
)

/** 加密库门禁：首次设置密码 / 输入密码解锁 */
@Composable
fun VaultGate(modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val setup = !Vault.isSetUp()
    var p1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }

    Column(modifier.fillMaxWidth().padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(72.dp).clip(CircleShape).background(C.AccentBrush), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Lock, null, tint = androidx.compose.ui.graphics.Color.White, modifier = Modifier.size(34.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text(if (setup) "创建私密空间" else "私密空间已上锁", color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Text(if (setup) "视频会用 AES-256 加密后放进隐藏的库目录，相册和文件管理器都打不开，只能在影匣里输入密码播放。密码无法找回，请牢记。" else "输入密码查看加密视频",
            color = C.Sub, fontSize = 13.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        val vt = if (show) VisualTransformation.None else PasswordVisualTransformation()
        OutlinedTextField(p1, { p1 = it; msg = null }, label = { Text("密码（至少 4 位）") }, singleLine = true, visualTransformation = vt,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth(),
            trailingIcon = { IconButton(onClick = { show = !show }) { Icon(if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility, null, tint = C.Sub) } })
        if (setup) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(p2, { p2 = it; msg = null }, label = { Text("再输一次") }, singleLine = true, visualTransformation = vt,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
        }
        msg?.let { Spacer(Modifier.height(8.dp)); Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
        Spacer(Modifier.height(20.dp))
        val act = LocalContext.current as? FragmentActivity
        val bio = !setup && act != null && VaultBio.enabled()
        fun bioUnlock() { if (act != null) VaultBio.unlock(act) { ok, m -> if (!ok && m != null) msg = m } }
        if (bio) LaunchedEffect(Unit) { bioUnlock() }
        if (busy) CircularProgressIndicator(color = C.Accent)
        else GradientButton(if (setup) "创建并进入" else "解锁", Modifier.fillMaxWidth()) {
            when {
                p1.length < 4 -> msg = "密码至少 4 位"
                setup && p1 != p2 -> msg = "两次输入不一致"
                else -> scope.launch {
                    busy = true
                    if (setup) Vault.setUp(p1) else if (!Vault.unlock(p1)) msg = "密码不正确"
                    busy = false
                }
            }
        }
        if (bio && !busy) {
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = { bioUnlock() }) {
                Icon(Icons.Default.Fingerprint, null, tint = C.Accent); Spacer(Modifier.width(6.dp)); Text("指纹解锁", color = C.Accent)
            }
        }
    }
}


/** Android 11+：开「所有文件访问」后批量加密不再弹删除确认，还原能回到任意原文件夹 */
@Composable
fun AllFilesBanner(modifier: Modifier = Modifier) {
    if (android.os.Build.VERSION.SDK_INT < 30) return
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(android.os.Environment.isExternalStorageManager()) }
    var hidden by remember { mutableStateOf(com.ggaag.filmbox.data.Store.allFilesBannerHidden) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) { granted = android.os.Environment.isExternalStorageManager(); Vault.holdLock = false }
        }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    if (granted || hidden) return
    Row(modifier.fillMaxWidth().clip(androidx.compose.foundation.shape.RoundedCornerShape(10.dp)).background(C.Card).padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text("开启「所有文件访问」：几 GB 的视频也能秒级加密/还原，不占双倍空间，也不用逐个确认删除", color = C.Sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = {
            Vault.holdLock = true
            val pkg = android.net.Uri.parse("package:" + ctx.packageName)
            runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)) }
                .onFailure { runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
        }) { Text("去开启", color = C.Accent, fontSize = 12.sp) }
        TextButton(onClick = { hidden = true; com.ggaag.filmbox.data.Store.allFilesBannerHidden = true }) { Text("不用", color = C.Dim, fontSize = 12.sp) }
    }
}

/**
 * 加密前检查「所有文件访问」（Android 11+）。有了它导入只改名不复制，几 GB 也是一瞬间；
 * 没有就弹窗：去开启（回来后自动继续）或这次先用复制模式。返回 gate(action)。
 */
@Composable
fun rememberAllFilesGate(): ((() -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var ask by remember { mutableStateOf<(() -> Unit)?>(null) }
    var waiting by remember { mutableStateOf<(() -> Unit)?>(null) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) waiting?.let { a ->
                waiting = null; Vault.holdLock = false
                if (android.os.Build.VERSION.SDK_INT >= 30 && android.os.Environment.isExternalStorageManager()) a() else ask = a
            }
        }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    ask?.let { a ->
        AlertDialog(onDismissRequest = { ask = null }, containerColor = C.Surface,
            title = { Text("开启「所有文件访问」", color = C.Text) },
            text = { Text("开启后加密只是原地改名，几 GB 的视频也是一瞬间，还原也一样，不占额外空间。\n\n不开的话只能把整个视频复制一份再加密，大文件要等很久。", color = C.Sub, fontSize = 14.sp) },
            confirmButton = {
                TextButton(onClick = {
                    ask = null; waiting = a; Vault.holdLock = true
                    val pkg = android.net.Uri.parse("package:" + ctx.packageName)
                    runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)) }
                        .onFailure { runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
                }) { Text("去开启", color = C.Accent) }
            },
            dismissButton = { TextButton(onClick = { ask = null; a() }) { Text("这次先复制", color = C.Sub) } })
    }
    return { action ->
        if (android.os.Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) ask = action else action()
    }
}
