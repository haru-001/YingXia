package com.ggaag.filmbox.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.ggaag.filmbox.data.Net
import com.ggaag.filmbox.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap

/**
 * HLS 相关的两件提速（5.0.0），都写进播放缓存（MediaCache），播放器读的时候直接命中：
 *  - SegmentPrefetcher：播放中后台同时下载接下来的几个分片。Exo 自己一次只下一个分片，慢 CDN 上容易卡。
 *  - NextPreloader：本集快放完时，把下一集开头几个分片（或开头几 MB）先缓存好，连播不黑屏。
 * 缓存 key 用分片的绝对地址（和 Exo 一样用 UriUtil.resolve 拼），所以能对上。
 */
@OptIn(UnstableApi::class)
object HlsPlaylist {
    data class Seg(val url: String, val durMs: Long)
    data class Media(val segs: List<Seg>, val initUrl: String?, val live: Boolean)

    fun fetch(url: String, headers: Map<String, String>): String {
        val req = Request.Builder().url(url).apply { Net.headersOf(headers).forEach { (k, v) -> header(k, v) } }.build()
        return Net.client.newCall(req).execute().use { r -> if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}"); r.body!!.string() }
    }

    /** 主列表选码率最高的那条（和「默认最高画质」一致）；不锁最高画质时 Exo 会自适应，就不预取了 */
    fun resolveMedia(url: String, headers: Map<String, String>, depth: Int = 0): Pair<String, Media>? {
        val text = fetch(url, headers)
        if (text.contains("#EXT-X-STREAM-INF")) {
            if (depth > 2 || !Store.maxQuality) return null
            val lines = text.lines()
            var best: String? = null; var bw = -1L
            lines.forEachIndexed { i, l ->
                if (l.startsWith("#EXT-X-STREAM-INF")) {
                    val b = Regex("BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    val u = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
                    if (u != null && b > bw) { bw = b; best = u }
                }
            }
            return best?.let { resolveMedia(UriUtil.resolve(url, it), headers, depth + 1) }
        }
        return url to parse(text, url)
    }

    fun parse(text: String, base: String): Media {
        val segs = ArrayList<Seg>(); var dur = 0L; var init: String? = null
        if (text.contains("#EXT-X-BYTERANGE")) return Media(emptyList(), null, !text.contains("#EXT-X-ENDLIST"))
        for (raw in text.lines()) {
            val l = raw.trim()
            when {
                l.startsWith("#EXTINF:") -> dur = ((l.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0) * 1000).toLong()
                l.startsWith("#EXT-X-MAP:") -> Regex("URI=\"([^\"]+)\"").find(l)?.groupValues?.get(1)?.let { init = UriUtil.resolve(base, it) }
                l.isNotEmpty() && !l.startsWith("#") -> { segs += Seg(UriUtil.resolve(base, l), dur); dur = 0 }
            }
        }
        return Media(segs, init, !text.contains("#EXT-X-ENDLIST"))
    }

    fun cacheSource(ctx: Context, headers: Map<String, String>): CacheDataSource? {
        val c = MediaCache.get(ctx) ?: return null
        val http = OkHttpDataSource.Factory(Net.client).setUserAgent(headers["User-Agent"] ?: Net.UA)
            .setDefaultRequestProperties(headers.filterKeys { it != "User-Agent" })
        return CacheDataSource.Factory().setCache(c).setUpstreamDataSourceFactory(http).setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR).createDataSource()
    }

    /** 缓存一个地址；length = -1 整个下 */
    fun cache(ctx: Context, url: String, headers: Map<String, String>, length: Long = -1): Boolean = runCatching {
        val ds = cacheSource(ctx, headers) ?: return false
        CacheWriter(ds, DataSpec.Builder().setUri(Uri.parse(url)).setLength(length).build(), null, null).cache(); true
    }.getOrDefault(false)
}

class SegmentPrefetcher(private val ctx: Context, private val url: String, private val headers: Map<String, String>, private val position: () -> Long) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val done = ConcurrentHashMap.newKeySet<String>()
    private val sem = Semaphore(3)

    fun start() {
        scope.launch {
            val (_, media) = runCatching { HlsPlaylist.resolveMedia(url, headers) }.getOrNull() ?: return@launch
            if (media.live || media.segs.isEmpty()) return@launch
            val starts = media.segs.runningFold(0L) { a, s -> a + s.durMs }
            while (isActive) {
                val p = position()
                val cur = starts.indexOfLast { it <= p }.coerceIn(0, media.segs.size - 1)
                // 当前分片 Exo 正在下，预取后面 4 个
                for (i in cur + 1..(cur + AHEAD).coerceAtMost(media.segs.size - 1)) {
                    val s = media.segs[i]
                    if (done.add(s.url)) launch { sem.withPermit { if (!HlsPlaylist.cache(ctx, s.url, headers)) done.remove(s.url) } }
                }
                delay(2000)
            }
        }
    }

    fun stop() = scope.cancel()

    companion object { const val AHEAD = 4 }
}

/** 下一集预加载：HLS 缓存开头 3 个分片 + init，普通文件缓存开头 4MB */
object NextPreloader {
    private val doneFor = ConcurrentHashMap.newKeySet<String>()
    fun preload(ctx: Context, url: String, headers: Map<String, String>) {
        if (!url.startsWith("http", true) || MediaCache.get(ctx) == null || !doneFor.add(url)) return
        CoroutineScope(Dispatchers.IO).launch {
            val hls = Regex("\\.m3u8(\\?|$|#)", RegexOption.IGNORE_CASE).containsMatchIn(url) || url.contains("/m3u8", true)
            if (hls) {
                val (_, m) = runCatching { HlsPlaylist.resolveMedia(url, headers) }.getOrNull() ?: return@launch
                m.initUrl?.let { HlsPlaylist.cache(ctx, it, headers) }
                m.segs.take(3).forEach { HlsPlaylist.cache(ctx, it.url, headers) }
            } else HlsPlaylist.cache(ctx, url, headers, 4L shl 20)
        }
    }
}
