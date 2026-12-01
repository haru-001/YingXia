package com.ggaag.filmbox.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import androidx.compose.animation.core.*
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import coil.request.ImageRequest
import com.ggaag.filmbox.data.Net

/**
 * 海报。占位图画在底下、图片盖在上面淡入：不用 SubcomposeAsyncImage（每张图一次子组合，列表滑动时很卡），
 * 加载过程中也不触发重组。
 */
@Composable
fun Poster(url: String, modifier: Modifier = Modifier, referer: String? = null) {
    val ctx = LocalContext.current
    val req = remember(url, referer) {
        ImageRequest.Builder(ctx).data(url.ifBlank { null }).addHeader("User-Agent", Net.UA)
            .apply { referer?.let { addHeader("Referer", it) } }.crossfade(220).build()
    }
    Box(modifier) {
        PosterPlaceholder()
        AsyncImage(model = req, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** 骨架屏的流光效果 */
fun Modifier.shimmer(): Modifier = composed {
    val t = rememberInfiniteTransition(label = "sh")
    val x by t.animateFloat(-1f, 2f, infiniteRepeatable(tween(1300, easing = LinearEasing)), label = "x")
    drawWithCache {
        val w = size.width
        val brush = Brush.linearGradient(listOf(C.Card, C.CardHi, C.Card), start = Offset(w * x - w, 0f), end = Offset(w * x, size.height))
        onDrawBehind { drawRect(brush) }
    }
}

/** 加载中的海报卡片骨架 */
@Composable
fun SkeletonCard(modifier: Modifier = Modifier) {
    Column(modifier) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.7f).clip(RoundedCornerShape(10.dp)).shimmer())
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth(0.8f).height(12.dp).clip(RoundedCornerShape(4.dp)).shimmer())
        Spacer(Modifier.height(5.dp))
        Box(Modifier.fillMaxWidth(0.5f).height(10.dp).clip(RoundedCornerShape(4.dp)).shimmer())
    }
}

/** 触屏按下时轻微缩小，松手回弹 */
@Composable
fun pressScale(src: androidx.compose.foundation.interaction.InteractionSource): Float {
    val pressed by src.collectIsPressedAsState()
    return animateFloatAsState(if (pressed) 0.95f else 1f, spring(dampingRatio = 0.6f, stiffness = 600f), label = "p").value
}

@Composable
fun PosterPlaceholder() {
    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(C.Card, C.CardHi))), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Movie, null, tint = C.Dim, modifier = Modifier.size(28.dp))
    }
}

/** 海报卡片：圆角海报 + 右下角更新标签 + 下方片名 */
@Composable
fun VodCard(name: String, pic: String, remarks: String, modifier: Modifier = Modifier, sub: String? = null, badge: String? = null, sharedKey: String? = null, onLongClick: (() -> Unit)? = null, onFocus: (() -> Unit)? = null, onClick: () -> Unit) {
    // 遥控器焦点：海报放大 + 橙色描边（触屏点击不触发）
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val scale by androidx.compose.animation.core.animateFloatAsState(if (focused) 1.08f else 1f, label = "s")
    val press = pressScale(src)
    LaunchedEffect(focused) { if (focused) onFocus?.invoke() }
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    val click = if (onLongClick != null) Modifier.combinedClickable(src, null, onLongClick = onLongClick, onClick = onClick) else Modifier.clickable(src, null, onClick = onClick)
    Column(modifier.zIndex(if (focused) 1f else 0f).then(click)) {
        Box(Modifier.fillMaxWidth().aspectRatio(0.7f).sharedPoster(sharedKey).graphicsLayer { scaleX = scale * press; scaleY = scale * press; shadowElevation = if (focused) 18f else 0f; shape = RoundedCornerShape(10.dp) }.clip(RoundedCornerShape(10.dp))
            .then(if (focused) Modifier.border(3.dp, C.Accent, RoundedCornerShape(10.dp)) else Modifier)) {
            Poster(pic, Modifier.fillMaxSize())
            if (!badge.isNullOrBlank()) Text(badge, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopStart).padding(5.dp).clip(RoundedCornerShape(4.dp)).background(Color(0xFFFF4D5E)).padding(horizontal = 5.dp, vertical = 1.dp))
            if (remarks.isNotBlank()) {
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))).padding(horizontal = 6.dp, vertical = 5.dp)) {
                    Text(remarks, color = Color.White, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.CenterEnd))
                }
            }
        }
        Spacer(Modifier.height(if (focused) 9.dp else 6.dp))
        Text(name, color = if (focused) C.Accent else C.Text, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
        if (!sub.isNullOrBlank()) Text(sub, color = C.Sub, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun TopBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().height(54.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = C.Text) }
        else Spacer(Modifier.width(12.dp))
        Text(title, color = C.Text, fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        actions()
    }
}

@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(text, color = if (selected) Color.White else C.Sub, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier.clip(RoundedCornerShape(50)).then(if (selected) Modifier.background(C.AccentBrush) else Modifier.background(C.Card))
            .clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 7.dp))
}

@Composable
fun GradientButton(text: String, modifier: Modifier = Modifier, height: Dp = 44.dp, brush: Brush? = null, onClick: () -> Unit) {
    val src = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Box(modifier.height(height).clip(RoundedCornerShape(50)).background(brush ?: C.AccentBrush)
        .then(if (focused) Modifier.border(3.dp, Color.White, RoundedCornerShape(50)) else Modifier)
        .clickable(src, androidx.compose.foundation.LocalIndication.current, onClick = onClick).padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center) { Text(text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun Empty(text: String, modifier: Modifier = Modifier, action: (@Composable () -> Unit)? = null) {
    // 5.0.0：空状态插画——渐变光圈 + 按文案选的图标，轻轻上下浮动
    val icon = when {
        text.contains("失败") || text.contains("连不上") || text.contains("网络") -> androidx.compose.material.icons.Icons.Default.CloudOff
        text.contains("没有找到") || text.contains("搜") -> androidx.compose.material.icons.Icons.Default.SearchOff
        text.contains("下载") -> androidx.compose.material.icons.Icons.Default.DownloadForOffline
        text.contains("收藏") -> androidx.compose.material.icons.Icons.Default.FavoriteBorder
        text.contains("记录") || text.contains("历史") -> androidx.compose.material.icons.Icons.Default.History
        text.contains("片源") -> androidx.compose.material.icons.Icons.Default.Dns
        else -> Icons.Default.Movie
    }
    val t = rememberInfiniteTransition(label = "e")
    val dy by t.animateFloat(0f, -8f, infiniteRepeatable(tween(1600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "dy")
    Column(modifier.fillMaxWidth().padding(vertical = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(120.dp).graphicsLayer { translationY = dy * density }, contentAlignment = Alignment.Center) {
            Box(Modifier.matchParentSize().clip(androidx.compose.foundation.shape.CircleShape).background(Brush.radialGradient(listOf(C.Accent.copy(0.22f), C.Accent.copy(0.06f), Color.Transparent))))
            Box(Modifier.size(72.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Brush.linearGradient(listOf(C.CardHi, C.Card))), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = C.Accent.copy(0.85f), modifier = Modifier.size(34.dp))
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(text, color = C.Sub, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.padding(horizontal = 32.dp))
        if (action != null) { Spacer(Modifier.height(18.dp)); action() }
    }
}

/** 统一的圆角和间距（5.0.0 起新写的界面都用这里的值） */
object Dimens {
    val RadiusS = 8.dp; val Radius = 12.dp; val RadiusL = 16.dp
    val Gap = 10.dp; val PagePad = 16.dp
}

@Composable
fun SectionHeader(title: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(4.dp).height(16.dp).clip(RoundedCornerShape(2.dp)).background(C.AccentBrush))
        Spacer(Modifier.width(8.dp))
        Text(title, color = C.Text, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        if (action != null) Text(action, color = C.Sub, fontSize = 13.sp, modifier = Modifier.clickable(onClick = onAction))
    }
}

fun fmtSize(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / 1073741824.0)
    b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}


/**
 * 海报取色（5.0.0）：从海报里挑一个有存在感的颜色，详情页背景渐变和按钮跟着这部片变。
 * 取不到（没图、加载失败）返回 null，用主题色。
 */
@Composable
fun rememberPosterColor(url: String): Color? {
    val ctx = LocalContext.current
    var c by remember(url) { mutableStateOf<Color?>(null) }
    LaunchedEffect(url) {
        if (url.isBlank()) return@LaunchedEffect
        val req = ImageRequest.Builder(ctx).data(url).addHeader("User-Agent", Net.UA).allowHardware(false).size(96, 136).build()
        val bmp = (coil.Coil.imageLoader(ctx).execute(req).drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return@LaunchedEffect
        c = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val p = androidx.palette.graphics.Palette.from(bmp).maximumColorCount(16).generate()
            val sw = p.vibrantSwatch ?: p.darkVibrantSwatch ?: p.mutedSwatch ?: p.dominantSwatch
            sw?.rgb?.let { Color(it) }
        }
    }
    return c
}

/** 颜色压暗（做背景用），t = 0~1 越大越暗 */
fun Color.darken(t: Float): Color = Color(red * (1 - t), green * (1 - t), blue * (1 - t), alpha)
