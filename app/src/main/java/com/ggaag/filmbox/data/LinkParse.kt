package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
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
                host.endsWith("douyin.com") || host.endsWith("iesdouyin.com") -> return Link.Douyin(u, dyId(u))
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
    ) { val isGallery get() = images.isNotEmpty() }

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
        throw RuntimeException(last ?: "分享页没有返回作品数据（海外网络或作品已删除/私密）")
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
