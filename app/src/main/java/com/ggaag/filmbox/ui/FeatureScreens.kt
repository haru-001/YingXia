package com.ggaag.filmbox.ui

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import com.ggaag.filmbox.data.RemoteServer
import com.ggaag.filmbox.data.DeviceLink
import androidx.compose.foundation.clickable
import kotlinx.coroutines.launch
import com.ggaag.filmbox.data.Stats
import java.time.format.TextStyle
import java.util.Locale

// ======================= 观看统计（5.0.0） =======================
@Composable
fun StatsScreen(nav: NavHostController) {
    val week = remember { Stats.days(7) }
    val year = remember { Stats.days(365).filter { it.date.year == java.time.LocalDate.now().year } }
    val top = remember { Stats.topShows() }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        TopBar("观看统计", onBack = { nav.popBackStack() })
        val weekSec = week.sumOf { it.sec }; val yearSec = year.sumOf { it.sec }
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatTile("最近 7 天", Stats.fmt(weekSec), Modifier.weight(1f))
            StatTile("${java.time.LocalDate.now().year} 年", Stats.fmt(yearSec), Modifier.weight(1f))
        }
        SectionHeader("最近 7 天")
        // 柱状图：每天一根
        val max = (week.maxOfOrNull { it.sec } ?: 0).coerceAtLeast(60)
        Row(Modifier.fillMaxWidth().height(160.dp).padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
            week.forEach { d ->
                Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                    if (d.sec > 0) Text("${d.sec / 60}", color = C.Sub, fontSize = 10.sp)
                    Box(Modifier.fillMaxWidth().fillMaxHeight((d.sec.toFloat() / max * 0.8f).coerceAtLeast(0.02f)).clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp)).background(if (d.sec > 0) C.AccentBrush else androidx.compose.ui.graphics.SolidColor(C.Card)))
                    Spacer(Modifier.height(4.dp))
                    Text(d.date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.CHINA), color = C.Sub, fontSize = 11.sp)
                }
            }
        }
        Text("单位：分钟", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(start = 20.dp, top = 4.dp))
        val types = year.flatMap { it.types.entries }.groupBy({ it.key }, { it.value }).mapValues { it.value.sum() }.entries.sortedByDescending { it.value }.take(6)
        if (types.isNotEmpty()) {
            SectionHeader("今年最常看的类型")
            Column(Modifier.padding(horizontal = 20.dp)) {
                val tmax = types.first().value.coerceAtLeast(1)
                types.forEach { (k, v) ->
                    Row(Modifier.padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(k, color = C.Text, fontSize = 13.sp, modifier = Modifier.width(80.dp), maxLines = 1)
                        Box(Modifier.weight(1f).height(10.dp).clip(RoundedCornerShape(5.dp)).background(C.Card)) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth(v.toFloat() / tmax).background(C.AccentBrush))
                        }
                        Text(Stats.fmt(v), color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp).width(96.dp))
                    }
                }
            }
        }
        if (top.isNotEmpty()) {
            SectionHeader("今年看得最多")
            Column(Modifier.padding(horizontal = 20.dp)) {
                top.forEachIndexed { i, (n, sec) ->
                    Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("${i + 1}", color = if (i < 3) C.Accent else C.Dim, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(28.dp))
                        Text(n, color = C.Text, fontSize = 14.sp, modifier = Modifier.weight(1f), maxLines = 1)
                        Text(Stats.fmt(sec), color = C.Sub, fontSize = 12.sp)
                    }
                }
            }
        }
        if (yearSec == 0L) Empty("还没有观看记录，看点什么吧")
        Text("统计只存在本机，不会上传。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(20.dp))
    }
}

@Composable private fun StatTile(label: String, value: String, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(C.Card).padding(16.dp)) {
        Text(label, color = C.Sub, fontSize = 12.sp)
        Spacer(Modifier.height(6.dp))
        Text(value, color = C.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
    }
}

// ======================= 手机扫码遥控（5.0.0） =======================
@Composable
fun RemoteScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { RemoteServer.start(ctx) }
    val url = remember { RemoteServer.url() }
    val qr = remember(url) { url?.let { qrBitmap(it, 560) } }
    // 5.8.0：多设备——配对码、已连接设备、找设备、同步设置
    val pin = remember { RemoteServer.newPin() }
    val peers by DeviceLink.peers.collectAsState()
    var found by remember { mutableStateOf<List<DeviceLink.Found>?>(null) }
    var scanning by remember { mutableStateOf(false) }
    var pinFor by remember { mutableStateOf<DeviceLink.Found?>(null) }
    var pushTo by remember { mutableStateOf<DeviceLink.Peer?>(null) }
    DisposableEffect(Unit) {
        RemoteServer.onPaired = { p -> android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(ctx, "已和「${p.name}」配对", Toast.LENGTH_SHORT).show() } }
        onDispose { RemoteServer.onPaired = null }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar("多设备", onBack = { nav.popBackStack() })
        if (url == null || qr == null) { Empty("没连上局域网（Wi-Fi 或有线），连上后再打开这一页"); return@Column }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(14.dp)) { Image(qr, null, Modifier.size(220.dp)) }
        Spacer(Modifier.height(12.dp))
        Text("本机「${DeviceLink.deviceName()}」 配对码", color = C.Sub, fontSize = 13.sp)
        Text(pin, color = C.Accent, fontSize = 34.sp, fontWeight = FontWeight.Black, letterSpacing = 8.sp)
        Text("另一台设备打开这一页点「找设备」，输入这 4 位数；或用手机相机扫上面的码", color = C.Dim, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 24.dp))
        Spacer(Modifier.height(16.dp))
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card).padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("已连接的设备", color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    if (scanning) return@TextButton
                    scanning = true
                    scope.launch { found = runCatching { DeviceLink.scan() }.getOrDefault(emptyList()); scanning = false }
                }) { Text(if (scanning) "正在找…" else "找设备", color = C.Accent) }
            }
            if (peers.isEmpty()) Text("还没有。连好后，播放时点「更多 → 到其他设备接着看」就能接力。", color = C.Sub, fontSize = 12.sp)
            peers.forEach { p ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (p.tv) Icons.Default.Tv else Icons.Default.PhoneAndroid, null, tint = C.Accent)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) { Text(p.name, color = C.Text, fontSize = 14.sp); Text(p.host, color = C.Dim, fontSize = 11.sp) }
                    TextButton(onClick = { pushTo = p }) { Text("同步设置", color = C.Accent, fontSize = 13.sp) }
                    IconButton(onClick = { DeviceLink.remove(p) }) { Icon(Icons.Default.Close, "删除", tint = C.Sub) }
                }
            }
            found?.let { list ->
                Spacer(Modifier.height(6.dp))
                Text(if (list.isEmpty()) "没找到。确认两台设备连同一个 Wi-Fi，并且对方开着影匣。" else "找到 ${list.size} 台，点一下输入对方的配对码：", color = C.Sub, fontSize = 12.sp)
                list.forEach { f ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { pinFor = f }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (f.tv) Icons.Default.Tv else Icons.Default.PhoneAndroid, null, tint = C.Sub); Spacer(Modifier.width(10.dp))
                        Text(f.name, color = C.Text, fontSize = 14.sp, modifier = Modifier.weight(1f)); Text(f.host, color = C.Dim, fontSize = 11.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Column(Modifier.padding(horizontal = 24.dp).clip(RoundedCornerShape(16.dp)).background(C.Card).padding(16.dp)) {
            Text("能做什么：", color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("• 进度接力：手机看一半，电视从同一位置接着放（反过来也行）\n• 同步设置：片源、解析接口、去广告规则、短视频源一键发过去\n• 浏览器遥控：手机扫码后打字搜索、推送视频、加片源",
                color = C.Sub, fontSize = 13.sp, lineHeight = 22.sp, modifier = Modifier.padding(top = 6.dp))
            Text("App 运行期间一直可用；地址里带口令，同一 Wi-Fi 的别人连不上。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(24.dp))
    }
    pinFor?.let { f ->
        var code by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!busy) pinFor = null }, containerColor = C.Surface, title = { Text("连接「${f.name}」", color = C.Text) },
            text = { Column {
                Text("输入对方「多设备」页上显示的 4 位配对码", color = C.Sub, fontSize = 13.sp)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(code, { code = it.filter(Char::isDigit).take(4) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), colors = pwdFieldColors())
            } },
            confirmButton = { TextButton(enabled = code.length == 4 && !busy, onClick = {
                busy = true
                scope.launch {
                    runCatching { DeviceLink.pairWithPin(f, code) }
                        .onSuccess { Toast.makeText(ctx, "已连接「${it.name}」", Toast.LENGTH_SHORT).show(); pinFor = null; found = found?.filter { x -> x.host != f.host } }
                        .onFailure { Toast.makeText(ctx, it.message ?: "连接失败", Toast.LENGTH_LONG).show() }
                    busy = false
                }
            }) { Text(if (busy) "连接中…" else "连接", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { pinFor = null }) { Text("取消", color = C.Sub) } })
    }
    pushTo?.let { p ->
        var secrets by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!busy) pushTo = null }, containerColor = C.Surface, title = { Text("同步设置到「${p.name}」", color = C.Text) },
            text = { Column {
                Text("会发过去：片源（按接口地址合并，不会重复）、解析接口、去广告规则、短视频源。", color = C.Sub, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth().clickable { secrets = !secrets }.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(secrets, { secrets = it }, colors = CheckboxDefaults.colors(checkedColor = C.Accent))
                    Text("同时带上 WebDAV 账号和抖音解析服务器（含密钥，只在局域网里传）", color = C.Text, fontSize = 13.sp)
                }
            } },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    runCatching { DeviceLink.pushConfig(p, secrets) }
                        .onSuccess { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show(); pushTo = null }
                        .onFailure { Toast.makeText(ctx, it.message ?: "同步失败", Toast.LENGTH_LONG).show() }
                    busy = false
                }
            }) { Text(if (busy) "发送中…" else "发送", color = C.Accent) } },
            dismissButton = { TextButton(onClick = { pushTo = null }) { Text("取消", color = C.Sub) } })
    }
}

/** 二维码（zxing），黑白 */
fun qrBitmap(text: String, size: Int): ImageBitmap? = runCatching {
    val hints = mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8", com.google.zxing.EncodeHintType.MARGIN to 1)
    val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(size * size) { i -> if (m[i % size, i / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
}.getOrNull()

