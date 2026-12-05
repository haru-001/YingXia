package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * 短视频（5.1.0）：数据来自 B 站公开接口，不用登录、不用动态签名，实测稳定：
 *  - 推荐：x/web-interface/index/top/feed/rcmd（首页推荐流，每次刷新不一样）
 *  - 热门：x/web-interface/popular
 *  - 分区排行：x/web-interface/ranking/v2?rid=（要带 buvid3 Cookie，从 x/frontend/finger/spi 免费领）
 *  - 搜索：x/web-interface/search/type（同样要 buvid3，duration=1 只要 10 分钟以内）
 *  - 播放地址：x/player/playurl?platform=html5 → 单个 mp4（最高 720P，不用登录），约 2 小时有效，播放要带 Referer
 * 抖音 / 快手 / 西瓜要动态签名，好看视频海外 IP 直接拒绝，梨视频接口已失效。
 * 只取 10 分钟以内的视频（排行里超长的过滤掉）。
 *
 * 5.2.0 加「随机视频接口」：每请求一次返回一条 mp4（JSON 里某个字段，或直接 302 / 纯文本地址），
 * 内置几个实测可用的（视频在快手 CDN kwimgs.com，txmov2 / alimov2 两个镜像互换可救活一部分），
 * 也可以自己添加接口，或者导入 GitHub 上的源列表（JSON）。
 */
object Shorts {
    const val SCHEME = "bshort:"           // 交给全屏播放器时的地址：bshort:<bvid>:<cid>
    const val REFERER = "https://www.bilibili.com/"
    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
    const val MAX_SEC = 600

    data class Item(
        val bvid: String, val cid: Long, val title: String, val pic: String, val author: String, val face: String,
        val duration: Int, val w: Int = 0, val h: Int = 0, val play: Long = 0, val like: Long = 0, val tname: String = "",
        val url: String = "",        // 随机接口来的：直接就是 mp4 地址
    ) {
        /** 竖屏视频铺满，横屏的上下留黑 */
        val vertical get() = h > w && w > 0
        fun toJson() = JSONObject().put("b", bvid).put("c", cid).put("t", title).put("p", pic).put("a", author).put("f", face)
            .put("d", duration).put("w", w).put("h", h).put("pl", play).put("l", like).put("tn", tname).put("u", url)
        companion object {
            fun fromJson(o: JSONObject) = Item(o.optString("b"), o.optLong("c"), o.optString("t"), o.optString("p"), o.optString("a"), o.optString("f"),
                o.optInt("d"), o.optInt("w"), o.optInt("h"), o.optLong("pl"), o.optLong("l"), o.optString("tn"), o.optString("u"))
        }
    }

    /** 频道：key, 名字, 分区 id（0 = 不是排行）；q = 按关键词搜 B 站；api = 随机视频接口，jsonKey 为空表示接口直接跳转到视频 */
    data class Channel(val key: String, val name: String, val rid: Int = 0, val q: String = "", val api: String = "", val jsonKey: String = "") {
        fun toJson() = JSONObject().put("name", name).put("api", api).put("key", jsonKey)
    }
    /** 内置随机接口（2026-12-04 实测可用） */
    val API_CHANNELS = listOf(
        Channel("a_xjj", "小姐姐", api = "https://api.kuleu.com/api/MP4_xiaojiejie?type=json", jsonKey = "mp4_video"),
        Channel("a_mn", "美女", api = "https://api.yujn.cn/api/xjj.php?type=json", jsonKey = "data"),
        Channel("a_nd", "女大", api = "https://api.yujn.cn/api/nvda.php?type=json", jsonKey = "data"),
        Channel("a_zz", "穿搭", api = "https://api.yujn.cn/api/zzxjj.php?type=json", jsonKey = "data"),
        Channel("a_mz", "漫展", api = "https://api.yujn.cn/api/manzhan.php?type=json", jsonKey = "data"),
    )
    val BUILTIN = listOf(
        Channel("rcmd", "推荐"), Channel("hot", "热门"),
    ) + API_CHANNELS + listOf(
        Channel("q_yz", "颜值", q = "颜值 竖屏"), Channel("q_zw", "宅舞", q = "宅舞 竖屏"),
        Channel("r211", "美食", 211), Channel("r217", "萌宠", 217), Channel("r160", "生活", 160), Channel("r129", "舞蹈", 129),
        Channel("r3", "音乐", 3), Channel("r119", "鬼畜", 119), Channel("r36", "知识", 36), Channel("r188", "科技", 188),
        Channel("r4", "游戏", 4), Channel("r1", "动画", 1), Channel("r181", "影视", 181),
    )
    /** 内置 + 用户添加的（添加的排在热门后面） */
    private val _custom = MutableStateFlow<List<Channel>>(emptyList())
    val custom: StateFlow<List<Channel>> = _custom
    val CHANNELS get() = BUILTIN.take(2) + _custom.value + BUILTIN.drop(2)

    private fun http(url: String, cookie: Boolean = false): JSONObject {
        val b = Request.Builder().url(url).header("User-Agent", UA).header("Referer", REFERER)
        if (cookie) buvid()?.let { b.header("Cookie", "buvid3=$it") }
        val text = Net.strictClient.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("B 站接口 HTTP ${r.code}")
            r.body!!.string()
        }
        val o = JSONObject(text)
        val code = o.optInt("code", 0)
        if (code != 0) throw RuntimeException(when (code) { -352, -412 -> "B 站暂时拦截了请求，稍后再试"; else -> o.optString("message").ifBlank { "B 站返回 $code" } })
        return o
    }

    // ---------------- buvid3（排行、搜索要），存 prefs，30 天换一次
    @Volatile private var buvid: String? = null
    private fun buvid(): String? {
        buvid?.let { return it }
        val sp = runCatching { Store.prefs() }.getOrNull()
        sp?.getString("short_buvid", null)?.takeIf { System.currentTimeMillis() - sp.getLong("short_buvid_t", 0) < 30L * 86400_000 }?.let { buvid = it; return it }
        val b = runCatching {
            JSONObject(Net.strictClient.newCall(Request.Builder().url("https://api.bilibili.com/x/frontend/finger/spi").header("User-Agent", UA).build()).execute().use { it.body!!.string() })
                .getJSONObject("data").getString("b_3")
        }.getOrNull() ?: return null
        buvid = b; sp?.edit()?.putString("short_buvid", b)?.putLong("short_buvid_t", System.currentTimeMillis())?.apply()
        return b
    }

    private fun parseDur(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.split(':').fold(0) { a, s -> a * 60 + (s.toIntOrNull() ?: 0) }
        else -> 0
    }
    private fun https(u: String) = if (u.startsWith("//")) "https:$u" else u.replaceFirst("http://", "https://")
    private fun clean(t: String) = t.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")

    /** popular / ranking 的条目格式一样 */
    private fun fromArchive(o: JSONObject): Item? {
        val bv = o.optString("bvid"); val cid = o.optLong("cid")
        if (bv.isBlank() || cid <= 0) return null
        val owner = o.optJSONObject("owner"); val stat = o.optJSONObject("stat"); val dim = o.optJSONObject("dimension")
        val (w, h) = (dim?.optInt("width") ?: 0) to (dim?.optInt("height") ?: 0)
        val rot = dim?.optInt("rotate") == 1
        return Item(bv, cid, clean(o.optString("title")), https(o.optString("pic")), owner?.optString("name").orEmpty(), https(owner?.optString("face").orEmpty()),
            parseDur(o.opt("duration")), if (rot) h else w, if (rot) w else h, stat?.optLong("view") ?: 0, stat?.optLong("like") ?: 0, o.optString("tname"))
    }

    private val rcmdIdx = ConcurrentHashMap<String, Int>()
    private val seen = ConcurrentHashMap.newKeySet<String>()

    /** 拉一页。page 从 1 开始；推荐每次都是新的一批 */
    suspend fun load(ch: Channel, page: Int): List<Item> = withContext(Dispatchers.IO) {
        if (page == 1) seen.clear()
        val list = when {
            ch.key == "rcmd" -> {
                val idx = rcmdIdx.merge("rcmd", 1, Int::plus)!!
                val a = http("https://api.bilibili.com/x/web-interface/index/top/feed/rcmd?ps=20&fresh_type=4&fresh_idx=$idx&fresh_idx_1h=$idx&brush=$idx").getJSONObject("data").optJSONArray("item") ?: JSONArray()
                (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("goto") == "av" }.mapNotNull { o ->
                    val owner = o.optJSONObject("owner"); val stat = o.optJSONObject("stat")
                    val bv = o.optString("bvid"); val cid = o.optLong("cid")
                    if (bv.isBlank() || cid <= 0) null else Item(bv, cid, clean(o.optString("title")), https(o.optString("pic")), owner?.optString("name").orEmpty(),
                        https(owner?.optString("face").orEmpty()), o.optInt("duration"), play = stat?.optLong("view") ?: 0, like = stat?.optLong("like") ?: 0)
                }
            }
            ch.key == "hot" -> {
                val a = http("https://api.bilibili.com/x/web-interface/popular?ps=20&pn=$page").getJSONObject("data").optJSONArray("list") ?: JSONArray()
                (0 until a.length()).mapNotNull { fromArchive(a.getJSONObject(it)) }
            }
            ch.api.isNotBlank() -> return@withContext randomBatch(ch)
            ch.q.isNotBlank() -> search(ch.q, page)
            ch.rid > 0 -> {
                if (page > 1) emptyList() else {   // 排行一次 100 条，前端分批显示
                    val a = http("https://api.bilibili.com/x/web-interface/ranking/v2?rid=${ch.rid}&type=all", cookie = true).getJSONObject("data").optJSONArray("list") ?: JSONArray()
                    (0 until a.length()).mapNotNull { fromArchive(a.getJSONObject(it)) }
                }
            }
            else -> emptyList()
        }
        list.filter { it.duration in 1..MAX_SEC && !(skipPromo() && isPromo(it.title)) && seen.add(it.bvid) }
    }

    /** 带货 / 推广（5.4.0）：标题里有这些词的跳过。设置在短视频 ⚙ 里 */
    private val PROMO = Regex("推广|广告|带货|同款|链接在|购物车|小黄车|领券|优惠券|券后|下单|好物推荐|好物分享|种草|团购|秒杀|直播间|拼多多|淘宝|京东|天猫|抖音商城|闭眼入|已补货|限时折扣|福利价")
    fun isPromo(title: String) = PROMO.containsMatchIn(title)
    private fun skipPromo() = runCatching { Store.shortsSkipPromo }.getOrDefault(true)

    /** 搜索：只要 10 分钟以内的。搜索结果没有 cid，播放前再查 */
    suspend fun search(q: String, page: Int): List<Item> = withContext(Dispatchers.IO) {
        val a = http("https://api.bilibili.com/x/web-interface/search/type?search_type=video&duration=1&page=$page&keyword=" + URLEncoder.encode(q, "UTF-8"), cookie = true)
            .getJSONObject("data").optJSONArray("result") ?: JSONArray()
        (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            Item(o.optString("bvid"), 0, clean(o.optString("title")), https(o.optString("pic")), o.optString("author"), https(o.optString("upic")),
                parseDur(o.opt("duration")), play = o.optLong("play"), like = o.optLong("like"), tname = o.optString("typename"))
        }.filter { it.bvid.isNotBlank() }
    }

    /** 搜索结果补 cid 和宽高 */
    suspend fun fill(it: Item): Item = withContext(Dispatchers.IO) {
        if (it.cid > 0 && it.w > 0) return@withContext it
        val d = http("https://api.bilibili.com/x/web-interface/view?bvid=${it.bvid}", cookie = true).getJSONObject("data")
        fromArchive(d)?.let { f -> it.copy(cid = f.cid, w = f.w, h = f.h, face = it.face.ifBlank { f.face }) } ?: it
    }

    // ---------------- 播放地址：缓存 90 分钟（B 站给的地址 2 小时过期）
    private val urlCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val urlLock = Mutex()
    val headers = mapOf("User-Agent" to UA, "Referer" to REFERER)

    suspend fun playUrl(it: Item): String = if (it.url.isNotBlank()) it.url else playUrl(it.bvid, it.cid)

    suspend fun playUrl(bvid: String, cid0: Long): String = withContext(Dispatchers.IO) {
        urlCache[bvid]?.takeIf { System.currentTimeMillis() - it.first < 90 * 60_000 }?.let { return@withContext it.second }
        urlLock.withLock {
            urlCache[bvid]?.takeIf { System.currentTimeMillis() - it.first < 90 * 60_000 }?.let { return@withContext it.second }
            val cid = if (cid0 > 0) cid0 else fill(Item(bvid, 0, "", "", "", "", 0)).cid
            val d = http("https://api.bilibili.com/x/player/playurl?bvid=$bvid&cid=$cid&qn=64&platform=html5&high_quality=1", cookie = true).getJSONObject("data")
            val u = d.optJSONArray("durl")?.optJSONObject(0)?.optString("url").orEmpty()
            if (u.isBlank()) throw RuntimeException("这个视频没有可播放的地址")
            urlCache[bvid] = System.currentTimeMillis() to u
            u
        }
    }
    fun forget(bvid: String) { urlCache.remove(bvid) }

    /** 全屏播放器用：bshort:BV..:cid */
    fun scheme(it: Item) = if (it.url.isNotBlank()) it.url else "$SCHEME${it.bvid}:${it.cid}"
    /** B 站的地址要带 Referer，别的不带 */
    fun needsReferer(host: String?) = host != null && (host.contains("bilivideo") || host.contains("hdslb") || host.contains("bilibili") || host.contains("akamaized"))
    suspend fun resolveScheme(raw: String): PlayResolver.Target {
        val (bv, cid) = raw.removePrefix(SCHEME).split(':').let { it[0] to (it.getOrNull(1)?.toLongOrNull() ?: 0) }
        return PlayResolver.Target(playUrl(bv, cid), headers)
    }

    // ---------------- 收藏（存 prefs，会跟着备份走）
    private val _favs = MutableStateFlow<List<Item>>(emptyList())
    val favs: StateFlow<List<Item>> = _favs
    fun initFavs() { _favs.value = runCatching { JSONArray(Store.prefs().getString("short_favs", "[]")).let { a -> (0 until a.length()).map { Item.fromJson(a.getJSONObject(it)) } } }.getOrDefault(emptyList()) }
    fun isFav(bvid: String) = _favs.value.any { it.bvid == bvid }
    /** 返回切换后是否已收藏 */
    fun toggleFav(it: Item): Boolean {
        val l = _favs.value.toMutableList()
        val now = if (l.removeAll { f -> f.bvid == it.bvid }) false else { l.add(0, it); true }
        _favs.value = l
        Store.prefs().edit().putString("short_favs", JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()).apply()
        return now
    }

    // ---------------- 随机视频接口
    private val apiSeen = ConcurrentHashMap.newKeySet<String>()

    /** 从接口返回里找视频地址：先按字段名，找不到就在 JSON 里找第一个 .mp4 / .m3u8 地址；接口直接跳转的取最终地址 */
    fun extractUrl(body: String, key: String): String? {
        val t = body.trim()
        if (t.startsWith("http")) return t.lineSequence().first().trim()
        val o = runCatching { JSONObject(t) }.getOrNull() ?: return null
        if (key.isNotBlank()) {
            var cur: Any? = o
            for (k in key.split('.')) cur = (cur as? JSONObject)?.opt(k) ?: (cur as? JSONArray)?.opt(k.toIntOrNull() ?: 0)
            (cur as? String)?.trim()?.takeIf { it.startsWith("http") }?.let { return it }
        }
        return Regex("https?:\\\\?/\\\\?/[^\"\\s]+?\\.(mp4|m3u8)[^\"\\s]*", RegexOption.IGNORE_CASE).find(t)?.value?.replace("\\/", "/")
    }

    /** 快手 CDN 两个镜像互换 */
    fun mirror(u: String): String? = when {
        "//txmov2." in u -> u.replace("//txmov2.", "//alimov2.")
        "//alimov2." in u -> u.replace("//alimov2.", "//txmov2.")
        else -> null
    }

    private fun alive(u: String): Boolean = runCatching {
        Net.strictClient.newCall(Request.Builder().url(u).header("User-Agent", UA).header("Range", "bytes=0-1").build()).execute().use { it.code in 200..299 }
    }.getOrDefault(false)

    /** 取一条：请求接口 → 拿地址 → 试一下能不能下（不行换镜像） */
    private fun fetchOne(ch: Channel): String? = runCatching {
        val (body, final) = Net.strictClient.newCall(Request.Builder().url(ch.api).header("User-Agent", UA).build()).execute().use { r ->
            val ct = r.header("Content-Type").orEmpty()
            if (ct.startsWith("video/")) "" to r.request.url.toString() else r.body!!.string() to r.request.url.toString()
        }
        val u = if (body.isEmpty()) final else extractUrl(body, ch.jsonKey) ?: return null
        when { alive(u) -> u; else -> mirror(u)?.takeIf { alive(it) } }
    }.getOrNull()

    /** 并发请求 8 次，去重后返回能播的 */
    suspend fun randomBatch(ch: Channel, n: Int = 8): List<Item> = kotlinx.coroutines.coroutineScope {
        (1..n).map { async(Dispatchers.IO) { fetchOne(ch) } }.mapNotNull { it.await() }
            .distinct().filter { apiSeen.add(it.substringBefore('?')) }
            .map { u -> Item("api:" + Integer.toHexString(u.substringBefore('?').hashCode()) + u.length, 0, ch.name, "", ch.name, "", 0, url = u, tname = "随机") }
            .also { if (it.isEmpty() && apiSeen.size > 3000) apiSeen.clear() }
    }

    // ---------------- 用户添加的接口 / 导入 GitHub 源列表
    fun initSources() {
        _custom.value = runCatching { JSONArray(Store.prefs().getString("short_sources", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) }.mapNotNull { chFrom(it) } } }.getOrDefault(emptyList())
    }
    private fun chFrom(o: JSONObject): Channel? {
        val api = o.optString("api").ifBlank { o.optString("url") }.trim()
        if (!api.startsWith("http")) return null
        return Channel("c_" + Integer.toHexString(api.hashCode()), o.optString("name").ifBlank { "自定义" }, api = api, jsonKey = o.optString("key"))
    }
    private fun saveSources(l: List<Channel>) {
        _custom.value = l
        Store.prefs().edit().putString("short_sources", JSONArray().apply { l.forEach { put(it.toJson()) } }.toString()).apply()
    }
    fun removeSource(key: String) = saveSources(_custom.value.filter { it.key != key })

    /**
     * 添加：地址返回源列表（JSON 数组，或 {"sources":[...]}，每项 name / api / key）就整批导入；
     * 否则当成一个随机接口，先试取一条，能取到才加。返回提示文字。
     */
    suspend fun addSource(url0: String, name: String): String = withContext(Dispatchers.IO) {
        val url = url0.trim().replace("://github.com/", "://raw.githubusercontent.com/").replace("/blob/", "/")
        if (!url.startsWith("http")) return@withContext "地址要以 http 开头"
        val body = runCatching { Net.strictClient.newCall(Request.Builder().url(url).header("User-Agent", UA).build()).execute().use { r ->
            if (r.header("Content-Type").orEmpty().startsWith("video/")) "" else r.body!!.string() } }.getOrElse { return@withContext "打不开：${it.message}" }
        val t = body.trim()
        val arr = runCatching { if (t.startsWith("[")) JSONArray(t) else JSONObject(t).optJSONArray("sources") }.getOrNull()
        val listed = arr?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::chFrom) } }.orEmpty()
        if (listed.isNotEmpty()) {
            val before = _custom.value.size
            val merged = (_custom.value + listed).distinctBy { it.api }
            saveSources(merged); return@withContext "已导入 ${merged.size - before} 个新源（共 ${merged.size} 个）"
        }
        val ch = Channel("c_" + Integer.toHexString(url.hashCode()), name.ifBlank { "自定义" }, api = url)
        if (fetchOne(ch) == null) return@withContext "没从这个接口取到能播的视频"
        saveSources((_custom.value.filter { it.api != url } + ch)); "已添加「${ch.name}」"
    }

    fun fmtCount(n: Long): String = when { n >= 100_000_000 -> "%.1f亿".format(n / 1e8); n >= 10_000 -> "%.1f万".format(n / 1e4); else -> n.toString() }
}
