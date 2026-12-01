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
import com.ggaag.filmbox.data.Kids
import com.ggaag.filmbox.data.RemoteServer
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
    LaunchedEffect(Unit) { RemoteServer.start(ctx) }
    val url = remember { RemoteServer.url() }
    val qr = remember(url) { url?.let { qrBitmap(it, 560) } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        TopBar("手机扫码遥控", onBack = { nav.popBackStack() })
        if (url == null || qr == null) { Empty("没连上局域网（Wi-Fi 或有线），连上后再打开这一页"); return@Column }
        Spacer(Modifier.height(8.dp))
        Box(Modifier.clip(RoundedCornerShape(16.dp)).background(Color.White).padding(14.dp)) { Image(qr, null, Modifier.size(240.dp)) }
        Spacer(Modifier.height(14.dp))
        Text("用手机扫一扫（和这台设备连同一个 Wi-Fi）", color = C.Text, fontSize = 15.sp)
        Text(url, color = C.Sub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
        Spacer(Modifier.height(18.dp))
        Column(Modifier.padding(horizontal = 24.dp).clip(RoundedCornerShape(16.dp)).background(C.Card).padding(16.dp)) {
            Text("手机上可以：", color = C.Text, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            Text("• 打字搜索，电视直接跳到结果\n• 推送视频地址到电视播放\n• 添加片源（CMS 接口）", color = C.Sub, fontSize = 13.sp, lineHeight = 22.sp, modifier = Modifier.padding(top = 6.dp))
            Text("App 运行期间一直可用；地址里带口令，别人猜不到。", color = C.Dim, fontSize = 11.sp, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

/** 二维码（zxing），黑白 */
fun qrBitmap(text: String, size: Int): ImageBitmap? = runCatching {
    val hints = mapOf(com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8", com.google.zxing.EncodeHintType.MARGIN to 1)
    val m = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints)
    val px = IntArray(size * size) { i -> if (m[i % size, i / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
}.getOrNull()

// ======================= 儿童模式（5.0.0） =======================
@Composable
fun KidsScreen(nav: NavHostController) {
    val ctx = LocalContext.current
    val on by Kids.on.collectAsState()
    var pin by remember { mutableStateOf("") }
    var pin2 by remember { mutableStateOf("") }
    var limit by remember { mutableIntStateOf(Kids.dailyLimitMin) }
    val first = !Kids.hasPin()
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        TopBar("儿童模式", onBack = { nav.popBackStack() })
        Column(Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(C.Card).padding(16.dp)) {
            Text(if (on) "儿童模式进行中" else "开启后：", color = C.Text, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Text("• 首页和搜索只显示动画、少儿、亲子类内容\n• 直播只有少儿频道\n• 「我的」页里设置、片源、私密空间都隐藏\n• 到了每天时长自动暂停，家长输密码可以再看 30 分钟",
                color = C.Sub, fontSize = 13.sp, lineHeight = 22.sp, modifier = Modifier.padding(top = 6.dp))
            if (on) Text("今天已看 ${Kids.usedMin()} 分钟" + if (Kids.dailyLimitMin > 0) " / ${Kids.dailyLimitMin} 分钟" else "", color = C.Accent, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
        }
        if (!on) {
            Text("每天最多看", color = C.Sub, fontSize = 13.sp, modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 6.dp))
            val opts = listOf(30, 60, 90, 120, 0)
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                opts.forEach { m -> Chip(if (m == 0) "不限" else "$m 分钟", limit == m) { limit = m } }
            }
        }
        Spacer(Modifier.height(16.dp))
        Column(Modifier.padding(horizontal = 16.dp)) {
            OutlinedTextField(pin, { if (it.length <= 4 && it.all(Char::isDigit)) pin = it }, label = { Text(if (first && !on) "设置 4 位家长密码" else "家长密码") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), visualTransformation = PasswordVisualTransformation(), colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
            if (first && !on) {
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(pin2, { if (it.length <= 4 && it.all(Char::isDigit)) pin2 = it }, label = { Text("再输一次") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), visualTransformation = PasswordVisualTransformation(), colors = pwdFieldColors(), modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(16.dp))
            GradientButton(if (on) "退出儿童模式" else "开启儿童模式", Modifier.fillMaxWidth()) {
                when {
                    pin.length != 4 -> Toast.makeText(ctx, "密码要 4 位数字", Toast.LENGTH_SHORT).show()
                    on -> if (Kids.disable(pin)) { Toast.makeText(ctx, "已退出儿童模式", Toast.LENGTH_SHORT).show(); nav.popBackStack() } else Toast.makeText(ctx, "密码不对", Toast.LENGTH_SHORT).show()
                    first && pin != pin2 -> Toast.makeText(ctx, "两次密码不一样", Toast.LENGTH_SHORT).show()
                    !first && !Kids.checkPin(pin) -> Toast.makeText(ctx, "密码不对", Toast.LENGTH_SHORT).show()
                    else -> { Kids.dailyLimitMin = limit; Kids.enable(pin); Toast.makeText(ctx, "已开启儿童模式", Toast.LENGTH_SHORT).show(); nav.popBackStack() }
                }
            }
        }
    }
}
