package com.ggaag.filmbox.data

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * 播放地址解析（移植 resolve_play_url + detect_play_target）：
 * 1. 直链 m3u8 / mp4 直接播
 * 2. 非 http 的地址交给片源的 parser（解析接口），读 JSON 的 url / data.url，或纯文本地址
 * 3. 普通网页：抓 HTML 找 <source>/<video>/m3u8/mp4
 * 4. 仍找不到：用隐藏 WebView 打开页面，拦截网络请求嗅探视频地址（替代 PHP 版的 iframe）
 */
object PlayResolver {
    data class Target(val url: String, val headers: Map<String, String>)

    private val mediaRe = Regex("\\.(m3u8|mp4|flv|mkv|m4v|mpd)(\\?|$|#)", RegexOption.IGNORE_CASE)
    fun isMedia(url: String) = mediaRe.containsMatchIn(url)

    // 解析结果缓存 15 分钟：预加载下一集、切回来重播都不用再解析
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Target>>()
    private fun cached(raw: String) = cache[raw.trim()]?.takeIf { System.currentTimeMillis() - it.first < 15 * 60_000 }?.second
    private fun remember(raw: String, t: Target): Target { if (t.url.startsWith("http") && isMedia(t.url)) cache[raw.trim()] = System.currentTimeMillis() to t; return t }

    /** 预解析（播放当前集时为下一集准备地址），不启动 WebView，失败就算了 */
    suspend fun prefetch(raw: String, site: Source?, flag: String = "") {
        if (cached(raw) != null) return
        if (needsVipParse(raw, flag)) { jsonParses(raw, flag)?.let { remember(raw, it) }; return }
        val headers = Net.headersOf(site?.headers ?: emptyMap())
        var url = raw.trim()
        if (isMedia(url) && url.startsWith("http")) return
        val parser = site?.parser.orEmpty()
        if (!url.startsWith("http", true) && parser.isNotBlank()) parseApi(parser, url, headers)?.let { url = it }
        if (isMedia(url) && url.startsWith("http")) { remember(raw, Target(url, headers)); return }
        if (url.startsWith("http")) sniffHtml(url, headers)?.let { remember(raw, Target(it, headers + ("Referer" to url))) }
    }

    /**
     * 详情页提前准备（4.6.0）：解析出「点播放会放的那一集」的地址，再跟视频服务器预连接。
     * 点播放时解析直接命中缓存，连接也是现成的。不启动 WebView，失败不影响正常播放。
     */
    suspend fun prepare(raw: String, site: Source?, flag: String = "") = withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { prefetch(raw, site, flag) }
        val t = cached(raw)
        val u = t?.url ?: raw.trim().takeIf { it.startsWith("http") && isMedia(it) } ?: return@withContext
        Net.warm(u, t?.headers ?: site?.headers.orEmpty())
    }

    /** 只看缓存，不解析 */
    fun peek(raw: String): Target? = cached(raw)

    /** 清缓存用 */
    fun clearCache() = cache.clear()

    suspend fun resolve(ctx: Context, raw: String, site: Source?, flag: String = ""): Target {
        if (raw.startsWith(Shorts.SCHEME)) return Shorts.resolveScheme(raw)   // 短视频全屏（5.1.0）
        if (raw.startsWith(LinkParse.DY_SCHEME)) return LinkParse.resolveScheme(raw)   // 抖音分享链接（5.4.0）
        cached(raw)?.let { return it }
        if (needsVipParse(raw, flag)) vipResolve(ctx, raw, flag)?.let { return remember(raw, it) }
        return remember(raw, resolveRaw(ctx, raw, site))
    }

    /** 换解析接口后要重新解析 */
    fun forget(raw: String) { cache.remove(raw.trim()) }

    // ---------------------------------------------------------------- 线路级解析（TVBox parses + flags）

    /** 这条线路要不要走解析接口：线路标识在 flags 里，或者地址是官方平台的网页 */
    fun needsVipParse(raw: String, flag: String): Boolean {
        val u = raw.trim()
        if (u.startsWith("http") && isMedia(u)) return false
        if (Store.parses().isEmpty()) return false
        return com.ggaag.filmbox.data.TvBox.isVipPage(u) || (flag.isNotBlank() && Store.vipFlags.any { it.equals(flag, true) || flag.contains(it, true) })
    }

    /** 适用于这条线路的解析接口：用户给这条线路选过的排第一，其次 ext.flag 包含该线路的，再其次没限定线路的 */
    fun parsesFor(flag: String): List<TvBox.Parse> {
        val all = Store.parses()
        val pick = Store.parseFor(flag)
        val fit = all.filter { p -> p.flags.isEmpty() || p.flags.any { it.equals(flag, true) } }
        return (all.filter { it.name == pick } + fit.filter { it.flags.isNotEmpty() } + fit).distinctBy { it.url }
    }

    /** JSON 解析接口并发请求，谁先给出能播的地址用谁（最多 4 个，10 秒） */
    private suspend fun jsonParses(raw: String, flag: String): Target? = kotlinx.coroutines.coroutineScope {
        val list = parsesFor(flag).filter { it.type == 1 }.take(4)
        if (list.isEmpty()) return@coroutineScope null
        val pick = Store.parseFor(flag)
        // 用户选定的接口优先等 6 秒，不行再并发
        list.firstOrNull { it.name == pick }?.let { p -> withTimeoutOrNull(6_000) { jsonParse(p, raw) }?.let { return@coroutineScope it } }
        val ch = kotlinx.coroutines.channels.Channel<Target?>(list.size)
        val jobs = list.map { p -> launch(Dispatchers.IO) { ch.send(runCatching { jsonParse(p, raw) }.getOrNull()) } }
        val r = withTimeoutOrNull(10_000) { var got: Target? = null; repeat(list.size) { if (got == null) got = ch.receive() }; got }
        jobs.forEach { it.cancel() }
        r
    }

    private suspend fun jsonParse(p: TvBox.Parse, raw: String): Target? {
        val body = Net.getText(p.url + raw.trim(), Net.headersOf(p.headers), 8).trim()
        if (!body.startsWith("{")) return null
        val o = JSONObject(body)
        val u = o.optString("url").ifBlank { o.optJSONObject("data")?.optString("url").orEmpty() }.trim()
        if (!u.startsWith("http")) return null
        val h = LinkedHashMap(Net.headersOf(p.headers))
        (o.optJSONObject("header") ?: o.optJSONObject("headers"))?.let { ho -> ho.keys().forEach { k -> h[k] = ho.optString(k) } }
        o.optString("ua").takeIf { it.isNotBlank() }?.let { h["User-Agent"] = it }
        o.optString("referer").takeIf { it.isNotBlank() }?.let { h["Referer"] = it }
        return Target(u, h)
    }

    private suspend fun vipResolve(ctx: Context, raw: String, flag: String): Target? {
        jsonParses(raw, flag)?.let { return it }
        // 网页解析：隐藏 WebView 打开「解析地址+原地址」，拦截视频请求
        for (p in parsesFor(flag).filter { it.type == 0 }.take(3)) {
            webSniff(ctx, p.url + raw.trim(), 15_000)?.let { return Target(it, Net.headersOf(p.headers) + ("Referer" to p.url)) }
        }
        return null
    }

    private suspend fun resolveRaw(ctx: Context, raw: String, site: Source?): Target {
        val headers = Net.headersOf(site?.headers ?: emptyMap())
        var url = raw.trim()
        if (isMedia(url) && url.startsWith("http")) return Target(url, headers)

        val parser = site?.parser.orEmpty()
        if (!url.startsWith("http", true) && parser.isNotBlank()) {
            parseApi(parser, url, headers)?.let { url = it }
        }
        if (isMedia(url)) return Target(url, headers)

        if (url.startsWith("http")) {
            sniffHtml(url, headers)?.let { return Target(it, headers + ("Referer" to url)) }
            // 有的源 http 页面也要走解析接口
            if (parser.isNotBlank()) {
                parseApi(parser, url, headers)?.let { if (isMedia(it)) return Target(it, headers) }
            }
            webSniff(ctx, url)?.let { return Target(it, headers + ("Referer" to url)) }
            if (parser.isNotBlank()) webSniff(ctx, parser + java.net.URLEncoder.encode(url, "UTF-8"))?.let { return Target(it, headers) }
        } else if (parser.isNotBlank()) {
            webSniff(ctx, parser + url)?.let { return Target(it, headers) }
        }
        // 交给播放器试试（有些地址没有后缀但其实是 m3u8）
        return Target(url, headers)
    }

    private suspend fun parseApi(parser: String, url: String, headers: Map<String, String>): String? = runCatching {
        val api = if (parser.contains("?")) parser + url else "$parser?url=$url"
        val body = Net.getText(api, headers, 8).trim()
        if (body.startsWith("{")) {
            val o = JSONObject(body)
            o.optString("url").ifBlank { o.optJSONObject("data")?.optString("url").orEmpty() }.ifBlank { null }
        } else if (body.startsWith("http")) body.lineSequence().first().trim() else null
    }.getOrNull()

    private suspend fun sniffHtml(url: String, headers: Map<String, String>): String? = withContext(Dispatchers.IO) {
        val html = runCatching { Net.getText(url, headers, 8) }.getOrNull() ?: return@withContext null
        if (html.trimStart().startsWith("#EXTM3U")) return@withContext url
        val pats = listOf(
            Regex("<source[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("<video[^>]+src=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE),
            Regex("https?:\\\\?/\\\\?/[^\\s\"'<>]+\\.m3u8[^\\s\"'<>]*", RegexOption.IGNORE_CASE),
            Regex("https?:\\\\?/\\\\?/[^\\s\"'<>]+\\.mp4[^\\s\"'<>]*", RegexOption.IGNORE_CASE),
        )
        for (p in pats) {
            val m = p.find(html) ?: continue
            val v = (if (m.groupValues.size > 1) m.groupValues[1] else m.value).replace("\\/", "/")
            return@withContext Net.absoluteUrl(v, url)
        }
        null
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun webSniff(ctx: Context, pageUrl: String, timeoutMs: Long = 20_000): String? = withContext(Dispatchers.Main) {
        var wv: WebView? = null
        val r = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<String?> { cont ->
                val done = java.util.concurrent.atomic.AtomicBoolean(false)
                val w = WebView(ctx.applicationContext); wv = w
                w.settings.javaScriptEnabled = true
                w.settings.domStorageEnabled = true
                w.settings.mediaPlaybackRequiresUserGesture = false
                w.settings.userAgentString = Net.UA
                w.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                        val u = request?.url?.toString() ?: return null
                        if (isMedia(u) && !u.contains(".mp4.js") && done.compareAndSet(false, true)) cont.resume(u)
                        return null
                    }
                }
                w.loadUrl(pageUrl)
                cont.invokeOnCancellation { }
            }
        }
        wv?.apply { stopLoading(); destroy() }
        r
    }
}
