package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 链接识别（5.4.0）：剪贴板、「分享到影匣」、搜索框里粘贴的链接，直接在影匣里播。
 *  - B 站：BV 号 / av 号 / b23.tv 短链 / bilibili.com/video/… → 走现有 B 站接口（Shorts.playUrl），不经过第三方。
 *  - 抖音：v.douyin.com 短链 / douyin.com/video|note|slides / modal_id → 请求官方分享页
 *    iesdouyin.com/share/video/<id>/（手机 UA），读页面里的 window._ROUTER_DATA：
 *    视频取 play_addr（playwm → play 去水印），图文取 images[].url_list（实况图带 video），背景音乐取 music.play_url。
 *    分享页对海外 IP 可能不给数据，所以每一步都写进解析日志，方便真机排查。
 */
object LinkParse {
    const val DY_SCHEME = "douyin:"   // 交给全屏播放器：douyin:<aweme_id>，播放时现取地址（地址会过期）
    const val DY_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    const val DY_REFERER = "https://www.douyin.com/"
    val dyHeaders = mapOf("User-Agent" to DY_UA, "Referer" to DY_REFERER)

    sealed class Link(val label: String) {
        class Bili(val bvid: String, val page: Int = 1) : Link("B 站视频")
        class BiliShort(val url: String) : Link("B 站短链")
        class BiliAv(val aid: Long, val page: Int = 1) : Link("B 站视频")
        class Douyin(val url: String, val id: String?) : Link("抖音")
        class DouyinLive(val url: String) : Link("抖音直播")
        class TikTok(val url: String) : Link("TikTok")
    }

    // ---------------- 解析日志：最近 200 行，设置页和解析失败时都能看、能复制
    private val logLines = ArrayDeque<String>()
    val logVer = MutableStateFlow(0)
    fun log(s: String) {
        synchronized(logLines) {
            logLines.addLast(SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date()) + "  " + s)
            while (logLines.size > 200) logLines.removeFirst()
        }
        logVer.value++
    }
    fun logText(): String = synchronized(logLines) { logLines.joinToString("\n") }
    fun clearLog() { synchronized(logLines) { logLines.clear() }; logVer.value++ }

    private val URL_RE = Regex("https?://[^\\s<>\"'，。、！？】）]+")
    private val BV_RE = Regex("(?<![A-Za-z0-9])(BV1[0-9A-Za-z]{9})(?![A-Za-z0-9])")
    private val AV_RE = Regex("(?<![A-Za-z0-9])av(\\d{4,12})(?![0-9])", RegexOption.IGNORE_CASE)
    private val DY_ID_RES = listOf(
        Regex("/(?:video|note|slides)/(\\d{15,21})"), Regex("/share/(?:video|note|slides)/(\\d{15,21})"),
        Regex("[?&](?:modal_id|aweme_id|item_ids|vid)=(\\d{15,21})"),
    )

    fun dyId(s: String): String? = DY_ID_RES.firstNotNullOfOrNull { it.find(s)?.groupValues?.get(1) }
    private fun page(u: String) = Regex("[?&]p=(\\d+)").find(u)?.groupValues?.get(1)?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    /** 从一段文字里找出能播的链接（抖音、B 站分享出来的都是「标题 + 链接」的一段话）；没有返回 null */
    fun detect(text: String?): Link? {
        val t = text?.trim().orEmpty()
        if (t.isEmpty() || t.length > 3000) return null
        for (m in URL_RE.findAll(t)) {
            val u = m.value.trimEnd('.', ',', ')', ']')
            val host = runCatching { java.net.URI(u).host?.lowercase() }.getOrNull() ?: continue
            when {
                host == "b23.tv" || host.endsWith(".b23.tv") || host == "bili2233.cn" -> return Link.BiliShort(u)
                host.endsWith("bilibili.com") -> {
                    BV_RE.find(u)?.let { return Link.Bili(it.groupValues[1], page(u)) }
                    AV_RE.find(u)?.let { return Link.BiliAv(it.groupValues[1].toLong(), page(u)) }
                }
                host == "live.douyin.com" || host == "webcast.amemv.com" -> return Link.DouyinLive(u)
                host.endsWith("douyin.com") || host.endsWith("iesdouyin.com") -> return Link.Douyin(u, dyId(u))
                host.endsWith("tiktok.com") -> return Link.TikTok(u)
            }
        }
        BV_RE.find(t)?.let { return Link.Bili(it.groupValues[1]) }
        return null
    }

    // ---------------- 结果
    data class Image(val url: String, val live: String = "")
    data class Post(
        val id: String, val title: String, val author: String, val cover: String,
        val video: String = "",                 // 视频（无水印）
        val images: List<Image> = emptyList(),  // 图文
        val music: String = "", val w: Int = 0, val h: Int = 0,
        val direct: Boolean = false,            // 地址直接能播（直播 / TikTok / 解析服务器给的），不再走 douyin:<id>
    ) { val isGallery get() = images.isNotEmpty() }

    // ---------------- 自建解析服务器（DouK Lite，5.4.1）：设置里填地址和密钥后优先用它，官方分享页兜底
    private fun doukOn() = runCatching { Store.doukServer.isNotBlank() && Store.doukKey.isNotBlank() }.getOrDefault(false)

    /** 调 DouK 接口，返回 data；code != 0 抛中文原因 */
    fun douk(path: String, q: Map<String, String>, server: String = Store.doukServer, key: String = Store.doukKey): JSONObject {
        val base = server.trim().trimEnd('/').let { if (it.startsWith("http")) it else "https://$it" }
        val url = base.toHttpUrl().newBuilder().also { b ->
            path.trim('/').split('/').forEach { b.addPathSegment(it) }
            q.forEach { (k, v) -> b.addQueryParameter(k, v) }
        }.build()
        log("解析服务器：${url.encodedPath}${q.values.firstOrNull()?.let { " ← " + it.take(80) } ?: ""}")
        val text = Net.strictClient.newBuilder().readTimeout(40, java.util.concurrent.TimeUnit.SECONDS).build()
            .newCall(Request.Builder().url(url).header("X-API-Key", key).header("User-Agent", "YingXia").build()).execute().use { r ->
                log("解析服务器 → HTTP ${r.code}"); r.body!!.string()
            }
        val o = runCatching { JSONObject(text) }.getOrElse { throw RuntimeException("解析服务器返回的不是 JSON（${text.take(60)}）") }
        if (o.optInt("code", -1) != 0) throw RuntimeException(o.optString("msg").ifBlank { "解析服务器返回 ${o.optInt("code")}" }.also { log("解析服务器失败：$it") })
        return o.optJSONObject("data") ?: JSONObject()
    }

    /** 设置页「测试」：返回密钥名或抛错 */
    suspend fun doukCheck(server: String, key: String): String = withContext(Dispatchers.IO) { douk("api/auth/check", emptyMap(), server, key).optString("name").ifBlank { "密钥有效" } }

    /** DouK 作品 JSON → Post */
    fun fromDouk(d: JSONObject): Post {
        val v = d.optJSONObject("video")
        val imgs = d.optJSONArray("images")?.let { a -> (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { im ->
            val u = im.optString("url"); if (u.isBlank()) null else Image(u, im.optString("live_video").ifBlank { im.optString("live_download") }) } } }.orEmpty()
        val m = d.optJSONObject("music")
        val tk = d.optString("platform") == "tiktok"
        val video = v?.let { if (tk) it.optString("play").ifBlank { it.optString("url") } else it.optString("url").ifBlank { it.optString("play") } }.orEmpty()
        return Post(d.optString("id"), d.optString("desc").ifBlank { if (tk) "TikTok 作品" else "抖音作品" }, d.optJSONObject("author")?.optString("nickname").orEmpty(),
            d.optString("cover"), if (imgs.isEmpty()) video else "", imgs, m?.optString("url")?.ifBlank { m.optString("download") }.orEmpty(),
            v?.optInt("width") ?: 0, v?.optInt("height") ?: 0, direct = tk)
    }

    /** DouK 直播 JSON → Post（直接地址） */
    fun fromDoukLive(d: JSONObject): Post {
        if (!d.optBoolean("living")) throw RuntimeException("主播没在直播（${d.optString("title").ifBlank { "抖音直播" }}）")
        fun pick(k: String) = d.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it) } }.orEmpty()
        val s = (pick("flv") + pick("hls")).firstOrNull { it.optString("url").isNotBlank() } ?: throw RuntimeException("没拿到拉流地址")
        log("抖音直播：${s.optString("quality")} ${s.optString("url").take(100)}")
        return Post(d.optString("web_rid").ifBlank { d.optString("room_id") }, d.optString("title").ifBlank { "抖音直播" } + " · " + d.optJSONObject("anchor")?.optString("nickname").orEmpty(),
            d.optJSONObject("anchor")?.optString("nickname").orEmpty(), d.optString("cover"), s.optString("url"), direct = true)
    }

    suspend fun viaDouk(l: Link): Post = withContext(Dispatchers.IO) {
        when (l) {
            is Link.DouyinLive -> fromDoukLive(douk("api/douyin/live", mapOf("url" to l.url)))
            is Link.TikTok -> fromDouk(douk("api/tiktok/detail", mapOf("url" to l.url)))
            is Link.Douyin -> fromDouk(douk("api/douyin/detail", if (l.id != null) mapOf("id" to l.id) else mapOf("url" to l.url)))
            else -> throw IllegalArgumentException()
        }.also { log("解析服务器成功：${if (it.isGallery) "图文 ${it.images.size} 张" else "视频"}「${it.title.take(30)}」") }
    }

    /** 统一入口：有解析服务器先用它，失败再走官方分享页（直播 / TikTok 只能靠服务器） */
    suspend fun open(l: Link): Post {
        if (l is Link.DouyinLive || l is Link.TikTok) {
            if (!doukOn()) throw RuntimeException("${l.label}要用解析服务器，先到 设置 → 片源与网络 → 抖音解析服务器 填地址和密钥")
            return viaDouk(l)
        }
        val dl = l as Link.Douyin
        if (!doukOn()) log("没配置解析服务器（设置 → 片源与网络 → 抖音解析服务器），只能试官方分享页")
        if (doukOn()) {
            val r = runCatching { viaDouk(dl) }
            r.getOrNull()?.let { p -> if (p.id.isNotBlank()) postCache[p.id] = System.currentTimeMillis() to p; return p }
            log("解析服务器失败，改用官方分享页：${r.exceptionOrNull()?.message}")
        }
        return douyin(dl)
    }

    /** 跳转：短链 → 真实地址（不跟到底也没关系，拿到 Location 里的 id 就行） */
    private fun follow(url: String, ua: String): String {
        var cur = url
        repeat(6) {
            val r = Net.strictClient.newBuilder().followRedirects(false).followSslRedirects(false).build()
                .newCall(Request.Builder().url(cur).header("User-Agent", ua).build()).execute()
            r.use {
                val loc = it.header("Location") ?: return cur
                cur = it.request.url.resolve(loc)?.toString() ?: return cur
                log("跳转 → ${cur.take(160)}")
                if (dyId(cur) != null || BV_RE.containsMatchIn(cur)) return cur
            }
        }
        return cur
    }

    /** B 站：返回 bshort:<bv>:<cid> 和标题 */
    suspend fun bili(l: Link): Pair<String, String> = withContext(Dispatchers.IO) {
        val (bv, p) = when (l) {
            is Link.Bili -> l.bvid to l.page
            is Link.BiliShort -> {
                log("B 站短链：${l.url}")
                val real = follow(l.url, Shorts.UA)
                (BV_RE.find(real)?.groupValues?.get(1) ?: AV_RE.find(real)?.groupValues?.get(1)?.let { "av$it" }
                    ?: throw RuntimeException("短链里没找到 BV 号")) to page(real)
            }
            is Link.BiliAv -> "av${l.aid}" to l.page
            else -> throw IllegalArgumentException()
        }
        val q = if (bv.startsWith("av")) "aid=${bv.removePrefix("av")}" else "bvid=$bv"
        log("B 站：查 $q 第 $p P")
        val text = Net.strictClient.newCall(Request.Builder().url("https://api.bilibili.com/x/web-interface/view?$q")
            .header("User-Agent", Shorts.UA).header("Referer", Shorts.REFERER).build()).execute().use { it.body!!.string() }
        val o = JSONObject(text)
        if (o.optInt("code") != 0) throw RuntimeException(o.optString("message").ifBlank { "B 站返回 ${o.optInt("code")}" }.also { log("B 站失败：$it") })
        val d = o.getJSONObject("data")
        val pages = d.optJSONArray("pages")
        val pg = pages?.optJSONObject((p - 1).coerceIn(0, (pages.length() - 1).coerceAtLeast(0)))
        val cid = pg?.optLong("cid")?.takeIf { it > 0 } ?: d.optLong("cid")
        val title = d.optString("title") + if ((pages?.length() ?: 0) > 1) " · P$p ${pg?.optString("part").orEmpty()}" else ""
        log("B 站：${d.optString("bvid")} cid=$cid「${title.take(40)}」")
        "${Shorts.SCHEME}${d.optString("bvid")}:$cid" to title
    }

    // ---------------- 抖音
    private val postCache = ConcurrentHashMap<String, Pair<Long, Post>>()

    suspend fun douyin(l: Link.Douyin): Post = withContext(Dispatchers.IO) {
        log("抖音链接：${l.url.take(160)}")
        val id = l.id ?: dyId(follow(l.url, DY_UA)) ?: throw RuntimeException("链接里没找到作品 id").also { log("失败：没找到 id") }
        douyinById(id)
    }

    suspend fun douyinById(id: String, fresh: Boolean = false): Post = withContext(Dispatchers.IO) {
        if (!fresh) postCache[id]?.takeIf { System.currentTimeMillis() - it.first < 30 * 60_000 }?.let { return@withContext it.second }
        if (doukOn()) runCatching { viaDouk(Link.Douyin("", id)) }.getOrNull()?.takeIf { it.video.isNotBlank() || it.isGallery }?.let {
            postCache[id] = System.currentTimeMillis() to it; return@withContext it
        }
        var last: String? = null
        for (kind in listOf("video", "note", "slides")) {
            val url = "https://www.iesdouyin.com/share/$kind/$id/"
            val hr = runCatching {
                Net.strictClient.newCall(Request.Builder().url(url).header("User-Agent", DY_UA).header("Referer", DY_REFERER).build()).execute().use { r ->
                    log("请求 $url → HTTP ${r.code}"); r.body!!.string()
                }
            }
            val html = hr.getOrNull()
            if (html == null) { log("请求失败：${hr.exceptionOrNull()?.message}"); last = hr.exceptionOrNull()?.message; continue }
            val pr = runCatching { parseShare(html, id) }
            pr.exceptionOrNull()?.let { log("页面解析失败：${it.message}"); last = it.message }
            val p = pr.getOrNull()
            if (p != null) {
                log("成功：${if (p.isGallery) "图文 ${p.images.size} 张" else "视频"}「${p.title.take(30)}」 @${p.author}")
                postCache[id] = System.currentTimeMillis() to p
                return@withContext p
            }
        }
        throw RuntimeException((last ?: "分享页没有返回作品数据") + if (!doukOn()) "。抖音官方分享页现在基本不给数据，请到 设置 → 片源与网络 → 抖音解析服务器 填密钥" else "")
    }

    /** 分享页 HTML → 作品。页面没数据返回 null（抛错表示页面格式变了） */
    fun parseShare(html: String, id: String = ""): Post? {
        val start = html.indexOf("window._ROUTER_DATA")
        if (start < 0) { log("页面里没有 _ROUTER_DATA（${html.length} 字节）"); return null }
        val jsStart = html.indexOf('{', start)
        val end = html.indexOf("</script>", jsStart)
        val root = JSONObject(html.substring(jsStart, end).trim().trimEnd(';'))
        val ld = root.optJSONObject("loaderData") ?: return null
        var item: JSONObject? = null
        for (k in ld.keys()) {
            val info = ld.optJSONObject(k)?.optJSONObject("videoInfoRes") ?: continue
            item = info.optJSONArray("item_list")?.optJSONObject(0)
            if (item == null) log("videoInfoRes 里没有作品（filter_list=${info.optJSONArray("filter_list")?.toString()?.take(120)}）")
        }
        if (item == null) { log("分享页没给作品数据（loaderData：${ld.keys().asSequence().joinToString()}）"); return null }
        return parseItem(item)
    }

    private fun first(a: JSONArray?): String = a?.let { (0 until it.length()).map { i -> it.optString(i) }.firstOrNull { s -> s.startsWith("http") } }.orEmpty()

    fun parseItem(o: JSONObject): Post {
        val id = o.optString("aweme_id").ifBlank { o.optString("aweme_id_str") }
        val v = o.optJSONObject("video")
        val author = o.optJSONObject("author")?.optString("nickname").orEmpty()
        val cover = first(v?.optJSONObject("origin_cover")?.optJSONArray("url_list")).ifBlank { first(v?.optJSONObject("cover")?.optJSONArray("url_list")) }
        val music = first(o.optJSONObject("music")?.optJSONObject("play_url")?.optJSONArray("url_list"))
        val imgs = o.optJSONArray("images")?.let { a ->
            (0 until a.length()).mapNotNull { i ->
                val im = a.optJSONObject(i) ?: return@mapNotNull null
                val u = first(im.optJSONArray("url_list")).ifBlank { first(im.optJSONArray("download_url_list")) }
                val live = first(im.optJSONObject("video")?.optJSONObject("play_addr")?.optJSONArray("url_list")).let(::noWatermark)
                if (u.isBlank()) null else Image(u, live)
            }
        }.orEmpty()
        val pa = v?.optJSONObject("play_addr")
        val uri = pa?.optString("uri").orEmpty()
        val video = if (imgs.isNotEmpty()) "" else first(pa?.optJSONArray("url_list")).let(::noWatermark).ifBlank {
            if (uri.isNotBlank() && !uri.startsWith("http")) "https://www.iesdouyin.com/aweme/v1/play/?video_id=$uri&ratio=1080p&line=0" else ""
        }
        return Post(id, o.optString("desc").ifBlank { "抖音作品" }, author, cover, video, imgs, music, v?.optInt("width") ?: 0, v?.optInt("height") ?: 0)
    }

    /** 抖音的 playwm 是带水印的，换成 play 就是原片 */
    fun noWatermark(u: String) = u.replace("/playwm/", "/play/")

    /** 全屏播放器：douyin:<id> → 现取地址 */
    suspend fun resolveScheme(raw: String): PlayResolver.Target {
        val id = raw.removePrefix(DY_SCHEME).substringBefore(':')
        val p = douyinById(id)
        if (p.video.isBlank()) throw RuntimeException("这条是图文，没有视频")
        return PlayResolver.Target(p.video, dyHeaders)
    }

    /** 抖音的 CDN 要带 Referer（不带部分节点 403） */
    fun needsDyReferer(host: String?) = host != null && (host.contains("douyin") || host.contains("douyinvod") || host.contains("douyinpic") || host.contains("snssdk") || host.contains("amemv") || host.contains("bytecdn") || host.contains("365yg"))

    /** 打开图文页时用 */
    val gallery = MutableStateFlow<Post?>(null)
}
