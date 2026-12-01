package com.ggaag.filmbox.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.firstOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 电视直播：订阅 GitHub 上持续更新的开源直播源（m3u / txt），点刷新重新拉取。
 *  - 多个源按频道名合并（CCTV-1、CCTV1 综合、CCTV-1高清 算同一个台），每个台保留所有线路
 *  - 每条线路记成功/失败，播放时好线路排前面；播放出错自动换下一条线路
 *  - 「测速」并发探测线路，挑出能连上的，放不了的台标灰
 *  - raw.githubusercontent.com 连不上时，自动用「下载加速前缀」（设置 → 检查更新里那个）再试一次
 */
object Live {
    data class Src(val name: String, val url: String, val on: Boolean = true, val builtin: Boolean = false)
    data class Channel(val name: String, val group: String, val logo: String, val urls: List<String>) {
        val key get() = norm(name)
    }

    /** 内置源：2026-11 实测仍在更新、能拉到的仓库。可在直播页「源」里关掉或加自己的 */
    val DEFAULTS = listOf(
        Src("vbskycn/iptv（每天更新）", "https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u", builtin = true),
        Src("hujingguang/ChinaIPTV（自动更新）", "https://raw.githubusercontent.com/hujingguang/ChinaIPTV/main/cnTV_AutoUpdate.m3u8", builtin = true),
        Src("Guovin/iptv-api（测速筛选）", "https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/result.m3u", builtin = true),
        Src("suxuang/myIPTV", "https://raw.githubusercontent.com/suxuang/myIPTV/main/ipv4.m3u", builtin = true),
        Src("fanmingming/live（IPv6）", "https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u", builtin = true),
        Src("iptv-org 中国频道（英文名，默认关）", "https://iptv-org.github.io/iptv/countries/cn.m3u", on = false, builtin = true),
    )

    private val sp get() = Store.prefs()
    private lateinit var cache: File

    val channels = MutableStateFlow<List<Channel>>(emptyList())
    val updatedAt = MutableStateFlow(0L)
    val refreshing = MutableStateFlow(false)
    /** 测速结果：频道 key → 是否有能连上的线路 */
    val alive = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /** 收藏的台（频道 key），在直播页最前面单独一组 */
    val favs = MutableStateFlow<Set<String>>(emptySet())
    /** 最近看过的台（频道 key，新的在前，最多 30 个）；第一个就是「上次看的台」 */
    val recent = MutableStateFlow<List<String>>(emptyList())

    fun init(ctx: Context) {
        cache = File(ctx.filesDir, "live.json")
        runCatching { favs.value = JSONArray(sp.getString("live_favs", "[]")).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }
        runCatching { recent.value = JSONArray(sp.getString("live_recent", "[]")).let { a -> (0 until a.length()).map { a.getString(it) } } }
        // 测速结果 24 小时内有效，下次打开直播页直接显示哪些台能连
        runCatching {
            if (System.currentTimeMillis() - sp.getLong("live_alive_t", 0) < 24 * 3600_000L) {
                val o = JSONObject(sp.getString("live_alive", "{}")!!)
                alive.value = o.keys().asSequence().associateWith { o.getBoolean(it) }
            }
        }
        // 5.0.0：频道缓存（几千个台）放后台读，冷启动不卡；读完再排后台刷新
        Thread({ runCatching {
            val o = JSONObject(cache.readText())
            updatedAt.value = o.optLong("t")
            val a = o.getJSONArray("c")
            channels.value = (0 until a.length()).map { a.getJSONObject(it) }.map { c ->
                Channel(c.optString("n"), c.optString("g"), c.optString("l"), c.getJSONArray("u").let { u -> (0 until u.length()).map { u.getString(it) } })
            }
        }; if (channels.value.isNotEmpty()) runCatching { LiveWorker.schedule(ctx.applicationContext) } }, "live-init").start()
    }

    // ---------------------------------------------------------------- 订阅源
    var sources: List<Src>
        get() = runCatching {
            val a = JSONArray(sp.getString("live_srcs", null) ?: return DEFAULTS)
            (0 until a.length()).map { a.getJSONObject(it) }.map { Src(it.optString("n"), it.optString("u"), it.optBoolean("on", true), it.optBoolean("b")) }
        }.getOrDefault(DEFAULTS)
        set(v) { sp.edit().putString("live_srcs", JSONArray().apply { v.forEach { put(JSONObject().put("n", it.name).put("u", it.url).put("on", it.on).put("b", it.builtin)) } }.toString()).apply() }

    private val client by lazy { Net.client.newBuilder().callTimeout(30, TimeUnit.SECONDS).build() }

    private fun fetch(url: String): String {
        val tries = mutableListOf(url)
        val m = Store.updateMirror.trim()
        if (m.startsWith("http") && (url.startsWith("https://raw.githubusercontent.com/") || url.startsWith("https://github.com/"))) tries += m.trimEnd('/') + "/" + url
        var last: Exception? = null
        for (u in tries) {
            try {
                return client.newCall(Request.Builder().url(u).header("User-Agent", "okhttp/4.12.0").build()).execute().use { r ->
                    check(r.isSuccessful) { "HTTP ${r.code}" }; r.body!!.string()
                }
            } catch (e: Exception) { last = e }
        }
        throw last ?: IllegalStateException("拉取失败")
    }

    /** 拉取所有启用的源并合并。返回 (频道数, 失败的源) */
    suspend fun refresh(): Pair<Int, List<String>> = withContext(Dispatchers.IO) {
        refreshing.value = true
        try {
            val srcs = sources.filter { it.on }
            val results = coroutineScope { srcs.map { s -> async { s to runCatching { parse(fetch(s.url)) } } }.awaitAll() }
            val fail = results.filter { it.second.isFailure || it.second.getOrNull().isNullOrEmpty() }.map { it.first.name }
            val all = results.mapNotNull { it.second.getOrNull() }.flatten()
            if (all.isEmpty()) error("所有直播源都没拉到（${fail.joinToString()}）。国内连不上 GitHub 的话，在 设置 → 检查更新 里填下载加速前缀")
            val merged = merge(all)
            // 频道 key 是按台名归一的，刷新后基本不变，之前的测速结果继续用（只保留还存在的台）
            val keys = merged.mapTo(HashSet()) { it.key }
            channels.value = merged; updatedAt.value = System.currentTimeMillis(); alive.value = alive.value.filterKeys { it in keys }
            runCatching {
                cache.writeText(JSONObject().put("t", updatedAt.value).put("c", JSONArray().apply {
                    merged.forEach { c -> put(JSONObject().put("n", c.name).put("g", c.group).put("l", c.logo).put("u", JSONArray(c.urls))) }
                }).toString())
            }
            merged.size to fail
        } finally { refreshing.value = false }
    }

    // ---------------------------------------------------------------- 收藏 / 最近
    fun toggleFav(key: String): Boolean {
        val on = key !in favs.value
        favs.value = if (on) favs.value + key else favs.value - key
        sp.edit().putString("live_favs", JSONArray(favs.value.toList()).toString()).apply()
        return on
    }
    fun addRecent(key: String) {
        if (key.isBlank()) return
        recent.value = (listOf(key) + recent.value.filter { it != key }).take(30)
        sp.edit().putString("live_recent", JSONArray(recent.value).toString()).apply()
    }
    fun byKey(key: String): Channel? = channels.value.firstOrNull { it.key == key }

    /** 直播页的分组：收藏、最近 两个虚拟组排最前（有内容才显示） */
    const val FAV = "收藏"; const val RECENT = "最近"
    fun inGroup(group: String): List<Channel> = when (group) {
        FAV -> channels.value.filter { it.key in favs.value }
        RECENT -> recent.value.mapNotNull { k -> channels.value.firstOrNull { it.key == k } }
        else -> channels.value.filter { it.group == group }
    }

    // ---------------------------------------------------------------- 解析
    private class Raw(val group: String, val name: String, val logo: String, val url: String)

    /** 支持 m3u（#EXTINF）和 txt（「分组,#genre#」+「频道,地址」，一行多个地址用 # 隔开） */
    private fun parse(text: String): List<Raw> {
        val out = ArrayList<Raw>()
        val t = text.removePrefix("\uFEFF")
        if (t.trimStart().startsWith("#EXTM3U") || t.contains("#EXTINF")) {
            Regex("""(?:x-tvg-url|url-tvg)="([^"]+)"""").find(t.lineSequence().firstOrNull().orEmpty())?.groupValues?.get(1)
                ?.split(',')?.map { it.trim() }?.filter { it.startsWith("http") }?.let { us -> tvgUrls.value = (tvgUrls.value + us).distinct().take(6) }
            var name: String? = null; var group = ""; var logo = ""
            for (line0 in t.lineSequence()) {
                val l = line0.trim()
                when {
                    l.startsWith("#EXTINF") -> {
                        name = l.substringAfterLast(',').trim()
                        group = Regex("""group-title="([^"]*)"""").find(l)?.groupValues?.get(1).orEmpty()
                        logo = Regex("""tvg-logo="([^"]*)"""").find(l)?.groupValues?.get(1).orEmpty()
                    }
                    l.isNotEmpty() && !l.startsWith("#") && name != null -> { if (l.contains("://")) out += Raw(group, name!!, logo, l); name = null }
                }
            }
        } else {
            var group = ""
            for (line0 in t.lineSequence()) {
                val l = line0.trim(); if (l.isEmpty() || !l.contains(',')) continue
                val n = l.substringBefore(','); val rest = l.substringAfter(',').trim()
                if (rest.startsWith("#genre#")) { group = n.trim(); continue }
                rest.split('#').map { it.trim() }.filter { it.contains("://") }.forEach { out += Raw(group, n.trim(), "", it) }
            }
        }
        // 「更新时间」之类的假频道
        return out.filter { !it.group.contains("更新") && !Regex("""^\d{4}[-/年.]""").containsMatchIn(it.name) }
    }

    private val cctvNames = mapOf("1" to "综合", "2" to "财经", "3" to "综艺", "4" to "中文国际", "5" to "体育", "5+" to "体育赛事", "6" to "电影", "7" to "国防军事",
        "8" to "电视剧", "9" to "纪录", "10" to "科教", "11" to "戏曲", "12" to "社会与法", "13" to "新闻", "14" to "少儿", "15" to "音乐", "16" to "奥林匹克", "17" to "农业农村")

    /** 频道名归一：去空格横线、去「高清/HD」等后缀；CCTV 统一成 CCTV5+ 这种 */
    fun norm(name: String): String {
        var n = name.uppercase().replace(Regex("""[\s\-_·]|\(.*?\)|（.*?）|\[.*?]"""), "")
        Regex("""^CCTV0?(\d{1,2}\+?)""").find(n)?.let { return "CCTV" + it.groupValues[1] }
        n = n.replace(Regex("""(超高清|高清|标清|超清|蓝光|FHD|UHD|HD|SD|频道|台)$"""), "")
        return n.ifBlank { name }
    }

    private fun display(raw: String, key: String): String {
        Regex("""^CCTV(\d{1,2}\+?)$""").matchEntire(key)?.let { m -> return "CCTV-${m.groupValues[1]}" + (cctvNames[m.groupValues[1]]?.let { " $it" } ?: "") }
        return raw.replace(Regex("""\s*[(（\[][^)）\]]*[)）\]]"""), "").replace(Regex("""\s*(超高清|高清|标清|超清|蓝光|FHD|UHD|HD|SD)\s*$""", RegexOption.IGNORE_CASE), "").trim().ifBlank { raw }
    }

    val GROUPS = listOf("央视", "卫视", "地方", "港澳台", "影视", "少儿", "体育", "4K", "其他")

    /** m3u 头里带的节目单地址（x-tvg-url / url-tvg），给 Epg 当备用 */
    val tvgUrls = MutableStateFlow<List<String>>(emptyList())

    private fun groupOf(key: String, g: String, name: String): String = when {
        key.startsWith("CCTV") || key.startsWith("CGTN") -> "央视"
        name.contains("卫视") -> "卫视"
        Regex("4K|8K", RegexOption.IGNORE_CASE).containsMatchIn(name + g) -> "4K"
        Regex("港|澳|台湾|凤凰|TVB|翡翠|明珠|无线|香港|澳门|台视|中视|华视|民视|东森").containsMatchIn(name + g) -> "港澳台"
        Regex("少儿|动画|卡通|动漫|儿童|炫动|哈哈").containsMatchIn(name + g) -> "少儿"
        Regex("体育|足球|篮球|赛事|五星|NBA").containsMatchIn(name + g) -> "体育"
        Regex("电影|影院|剧场|CHC|影视|NEWTV|IHOT").containsMatchIn((name + g).uppercase()) -> "影视"
        Regex("地方|频道|省|市|☘").containsMatchIn(g) || Regex("新闻综合|都市|公共|生活|经济|文旅").containsMatchIn(name) -> "地方"
        else -> "其他"
    }

    private fun merge(all: List<Raw>): List<Channel> {
        val map = LinkedHashMap<String, MutableList<Raw>>()
        all.forEach { r -> map.getOrPut(norm(r.name)) { ArrayList() } += r }
        val order = GROUPS.withIndex().associate { it.value to it.index }
        return map.map { (k, rs) ->
            val first = rs.first()
            val group = rs.map { groupOf(k, it.group, it.name) }.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
            Channel(display(rs.minByOrNull { it.name.length }!!.name, k), group, rs.firstOrNull { it.logo.isNotBlank() }?.logo.orEmpty(), rs.map { it.url }.distinct())
        }.sortedWith(compareBy<Channel>({ order[it.group] ?: 99 }, { cctvOrder(it.key) }, { it.name }))
    }

    private fun cctvOrder(k: String): Int = Regex("""^CCTV(\d+)(\+?)$""").matchEntire(k)?.let { it.groupValues[1].toInt() * 2 + if (it.groupValues[2].isNotEmpty()) 1 else 0 } ?: 1000

    // ---------------------------------------------------------------- 线路好坏
    private fun scoreMap(): JSONObject = runCatching { JSONObject(sp.getString("live_score", "{}")!!) }.getOrDefault(JSONObject())
    private fun saveScore(o: JSONObject) {
        if (o.length() > 3000) { val ks = o.keys().asSequence().toList(); ks.take(o.length() - 2500).forEach { o.remove(it) } }
        sp.edit().putString("live_score", o.toString()).apply()
    }
    @Synchronized fun markOk(url: String) { val o = scoreMap(); o.put(url, (o.optInt(url) + 1).coerceIn(1, 5)); saveScore(o) }
    @Synchronized fun markBad(url: String) { val o = scoreMap(); o.put(url, (o.optInt(url) - 1).coerceIn(-5, 0)); saveScore(o) }
    /** 好线路排前，失败过的排后 */
    fun lines(c: Channel): List<String> { val o = scoreMap(); return c.urls.sortedByDescending { o.optInt(it) } }

    /** 地址里带的请求头：url|User-Agent=xx&Referer=yy；txt 里的 url$线路名 */
    fun split(u0: String): Pair<String, Map<String, String>> {
        val u = u0.substringBefore('$').trim()
        if (!u.contains('|')) return u to emptyMap()
        val h = u.substringAfter('|').split('&').mapNotNull { kv -> kv.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0].trim() to it[1].trim() } }.toMap()
        return u.substringBefore('|') to h
    }

    private val probeClient by lazy { Net.client.newBuilder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(4, TimeUnit.SECONDS).callTimeout(6, TimeUnit.SECONDS).build() }
    private fun probeOne(u0: String): Boolean = runCatching {
        val (u, h) = split(u0)
        probeClient.newCall(Request.Builder().url(u).apply { h.forEach { (k, v) -> header(k, v) } }.header("Range", "bytes=0-2047").build()).execute().use { r ->
            r.isSuccessful && (r.body?.byteStream()?.read(ByteArray(256)) ?: -1) > 0
        }
    }.getOrDefault(false)

    /**
     * 抢先连（4.6.0）：同时连前几条线路，谁先返回数据就用谁，其余立刻放弃。
     * 返回赢的下标；都不通或 5 秒没结果返回 null（照常按顺序播、失败再换）
     */
    suspend fun race(urls: List<String>, timeoutMs: Long = 5000): Int? = withContext(Dispatchers.IO) {
        if (urls.size < 2) return@withContext null
        withTimeoutOrNull(timeoutMs) {
            kotlinx.coroutines.flow.channelFlow {
                urls.forEachIndexed { i, u -> launch(Dispatchers.IO) { if (probeOne(u)) send(i) } }
            }.firstOrNull()
        }
    }

    /** 测速：每个台最多试 3 条线路（好的优先），并发 24。结果记进线路分和 alive */
    suspend fun probe(list: List<Channel>, onProgress: (Int, Int) -> Unit = { _, _ -> }): Int = withContext(Dispatchers.IO) {
        val sem = Semaphore(24); var done = 0; var ok = 0
        val res = coroutineScope {
            list.map { c ->
                async {
                    sem.withPermit {
                        var good = false
                        for (u in lines(c).take(3)) { if (probeOne(u)) { markOk(u); good = true; break } else markBad(u) }
                        synchronized(this@Live) { done++; if (good) ok++; onProgress(done, list.size) }
                        c.key to good
                    }
                }
            }.awaitAll()
        }
        alive.value = alive.value + res.toMap()
        runCatching { sp.edit().putString("live_alive", JSONObject(alive.value).toString()).putLong("live_alive_t", System.currentTimeMillis()).apply() }
        ok
    }
}
