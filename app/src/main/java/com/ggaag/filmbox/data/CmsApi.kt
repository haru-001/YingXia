package com.ggaag.filmbox.data

import android.net.Uri
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * MacCMS(苹果CMS v8/v10) 采集接口，逻辑移植自 TBox lib/Vod.php：
 *  - site_request_url：保留 api 自带的 query（如 ?ac=list、/at/json），再合并本次参数
 *  - normalize_api_data：兼容 {data:{list}} 包了一层的接口
 *  - parse_play_lines：vod_play_from 用 $$$ 分线路，vod_play_url 用 # 分集、$ 分名称和地址
 *  - 聚合搜索：按片源健康分排序，并发 12，每个源 10 秒超时，先到先显示；同名同年合并成一组
 * 额外支持 XML 格式（/api.php/provide/vod/at/xml、老版 ?ac=videolist）。
 */
object CmsApi {
    private val cache = object : LinkedHashMap<String, Pair<Long, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Pair<Long, String>>?) = size > 80
    }
    /** 一键清除缓存用：清内存缓存（磁盘那份在 cacheDir/cms，由 CacheCleaner 删） */
    fun clearCache() = synchronized(cache) { cache.clear() }

    fun requestUrl(site: Source, params: Map<String, String?>): String {
        val u = Uri.parse(site.api.trim())
        val merged = linkedMapOf<String, String>()
        u.queryParameterNames.forEach { n -> merged[n] = u.getQueryParameter(n) ?: "" }
        params.forEach { (k, v) -> if (!v.isNullOrEmpty()) merged[k] = v }
        val b = u.buildUpon().clearQuery()
        merged.forEach { (k, v) -> b.appendQueryParameter(k, v) }
        return b.build().toString()
    }

    /** 磁盘缓存目录（App 启动时设置）：分类和首页列表冷启动先显示上次的数据 */
    var diskDir: java.io.File? = null
    private fun diskFile(url: String) = diskDir?.let { d ->
        d.mkdirs(); java.io.File(d, java.security.MessageDigest.getInstance("MD5").digest(url.toByteArray()).joinToString("") { "%02x".format(it) })
    }

    private suspend fun fetch(site: Source, params: Map<String, String?>, ttlMs: Long = 120_000, timeout: Long = 15, disk: Boolean = false): String {
        val url = requestUrl(site, params)
        synchronized(cache) { cache[url]?.let { if (System.currentTimeMillis() - it.first < ttlMs) return it.second } }
        val body = Net.getText(url, site.headers, timeout)
        synchronized(cache) { cache[url] = System.currentTimeMillis() to body }
        if (disk) runCatching { diskFile(url)?.writeText(body) }
        return body
    }

    private fun diskRead(site: Source, params: Map<String, String?>): String? =
        runCatching { diskFile(requestUrl(site, params))?.takeIf { it.exists() }?.readText() }.getOrNull()

    /** 上次缓存的分类（没有返回空） */
    fun cachedCategories(site: Source): List<Category> = runCatching {
        val body = diskRead(site, mapOf("ac" to "list")) ?: return emptyList()
        parseCategories(body, site)
    }.getOrDefault(emptyList())

    /** 上次缓存的首页第一页 */
    fun cachedList(site: Source, typeId: String?): PageResult? = runCatching {
        diskRead(site, mapOf("ac" to "detail", "t" to typeId, "pg" to "1"))?.let { parsePage(it, site) }?.takeIf { it.list.isNotEmpty() }
    }.getOrNull()

    private fun parseCategories(body: String, site: Source): List<Category> {
        if (isXml(body)) return parseXml(body, site).second
        val root = normalize(JSONObject(body))
        val arr = root.optJSONArray("class") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("type_id"); val name = o.optString("type_name")
            if (id.isBlank() || name.isBlank()) null else Category(id, name)
        }
    }

    private fun isXml(body: String) = body.trimStart().startsWith("<")

    // ------------------------------------------------------------------ 分类
    suspend fun categories(site: Source): List<Category> = withContext(Dispatchers.IO) {
        parseCategories(fetch(site, mapOf("ac" to "list"), 600_000, disk = true), site)
    }

    /** 分类列表 / 最近更新。用 ac=detail 才能拿到封面 */
    suspend fun list(site: Source, typeId: String?, page: Int): PageResult = withContext(Dispatchers.IO) {
        try {
            val body = fetch(site, mapOf("ac" to "detail", "t" to typeId, "pg" to page.toString()), disk = page == 1)
            parsePage(body, site)
        } catch (e: Exception) {
            // 老接口可能只认 videolist
            try { parsePage(fetch(site, mapOf("ac" to "videolist", "t" to typeId, "pg" to page.toString())), site) }
            catch (e2: Exception) { PageResult(emptyList(), 1, 1, e.message ?: "加载失败") }
        }
    }

    suspend fun search(site: Source, wd: String, page: Int = 1, timeout: Long = 15): PageResult = withContext(Dispatchers.IO) {
        val body = fetch(site, mapOf("ac" to "detail", "wd" to wd, "pg" to page.toString()), 60_000, timeout)
        val r = parsePage(body, site)
        // 有的接口 ac=detail 不支持 wd，退回默认列表接口再补详情
        if (r.list.isEmpty() && r.error.isEmpty()) {
            val b2 = fetch(site, mapOf("ac" to null, "wd" to wd, "pg" to page.toString()), 60_000, timeout)
            val r2 = parsePage(b2, site)
            if (r2.list.isNotEmpty()) return@withContext r2
        }
        r
    }

    suspend fun detail(site: Source, id: String): Vod? = withContext(Dispatchers.IO) {
        val body = fetch(site, mapOf("ac" to "detail", "ids" to id), 300_000)
        parsePage(body, site).list.firstOrNull()
    }

    /** 测速：请求一次分类接口，返回毫秒，失败返回 -1 */
    suspend fun ping(site: Source): Long = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        try { Net.getText(requestUrl(site, mapOf("ac" to "list")), site.headers, 10); System.currentTimeMillis() - t0 } catch (e: Exception) { -1L }
    }

    // ------------------------------------------------------------------ 聚合搜索
    data class SiteResult(val site: Source, val list: List<Vod>, val error: String?, val ms: Long)

    /** 关键词序列：完整名 → 去“第X季/Season X” → 冒号或空格前主标题 */
    fun keywordVariants(name: String): List<String> {
        val out = linkedSetOf(name.trim())
        val noSeason = name.replace(Regex("(第[一二三四五六七八九十0-9]+[季部期]|[Ss]eason\\s*\\d+|S\\d+)$"), "").trim()
        if (noSeason.isNotEmpty()) out += noSeason
        val main = noSeason.split(Regex("[:：\\s]")).firstOrNull()?.trim().orEmpty()
        if (main.length >= 2) out += main
        return out.filter { it.isNotEmpty() }
    }

    fun searchAll(wd: String, sites: List<Source> = Store.enabledSources()): Flow<SiteResult> = channelFlow {
        // 按健康分排序：稳定又快的源先发请求、先出结果；并发 24（4.6.0 起，原 12），单站总超时 10 秒
        val ordered = sites.sortedByDescending { SourceHealth.score(it.key) }
        val sem = Semaphore(24)
        ordered.forEach { site ->
            launch(Dispatchers.IO) {
                sem.withPermit {
                    val t0 = System.currentTimeMillis()
                    val res = withTimeoutOrNull(10_000) {
                        runCatching {
                            var found = emptyList<Vod>()
                            for (k in keywordVariants(wd)) {
                                found = search(site, k, 1, 8).list
                                if (found.isNotEmpty()) break
                            }
                            found
                        }
                    }
                    val ms = System.currentTimeMillis() - t0
                    SourceHealth.record(site.key, res != null && res.isSuccess, ms)
                    when {
                        res == null -> send(SiteResult(site, emptyList(), "超时", ms))
                        res.isFailure -> send(SiteResult(site, emptyList(), res.exceptionOrNull()?.message ?: "失败", ms))
                        else -> send(SiteResult(site, res.getOrDefault(emptyList()), null, ms))
                    }
                }
            }
        }
    }

    /** 聚合：同一部片（名字归一 + 年份）合并成一组，组内按片源健康分排序 */
    data class Group(val key: String, val items: List<Vod>) { val main get() = items.first() }
    fun normName(s: String) = s.lowercase().replace(Regex("[\\s（）()\\[\\]【】·•_\\-:：,，.。!！?？'\"“”]"), "")
    fun group(list: List<Vod>, wd: String, speed: Map<String, Long> = emptyMap()): List<Group> {
        val out = ArrayList<Group>()
        list.groupBy { normName(it.name) }.forEach { (name, l) ->
            // 同名但年份明确不同（翻拍）就分开；没写年份的并到数量最多的那一组
            val byYear = l.filter { it.year.length >= 4 }.groupBy { it.year.take(4) }
            if (byYear.size <= 1) out += Group(name, l)
            else {
                val biggest = byYear.maxByOrNull { it.value.size }!!.key
                byYear.forEach { (y, g) -> out += Group("$name|$y", if (y == biggest) g + l.filter { it.year.length < 4 } else g) }
            }
        }
        // 组内排序：健康分 + 这次搜索的响应速度（0 秒加 10 分，10 秒以上不加），点卡片默认打开第一个
        fun rank(k: String) = SourceHealth.score(k) + (speed[k]?.let { (10 - it / 1000.0).coerceIn(0.0, 10.0) } ?: 0.0)
        return out.map { g -> g.copy(items = g.items.sortedByDescending { rank(it.siteKey) }) }
            .sortedWith(compareByDescending<Group> { matchScore(wd, it.main.name) }.thenByDescending { it.items.size })
    }

    fun matchScore(want: String, got: String): Int {
        fun n(s: String) = s.lowercase().replace(Regex("[\\s（）()\\[\\]【】·•_\\-:：]"), "")
        val a = n(want); val b = n(got)
        return when { a == b -> 100; a.isNotEmpty() && (b.contains(a) || a.contains(b)) -> 80; else -> 20 }
    }

    // ------------------------------------------------------------------ 解析
    private fun normalize(o: JSONObject): JSONObject {
        val inner = o.optJSONObject("data") ?: return o
        o.keys().forEach { k -> if (!inner.has(k)) inner.put(k, o.get(k)) }
        return inner
    }

    fun parsePage(body: String, site: Source): PageResult {
        if (isXml(body)) {
            val (pr, _) = parseXml(body, site); return pr
        }
        val root = try { normalize(JSONObject(body)) } catch (e: Exception) { return PageResult(emptyList(), 1, 1, "接口返回不是有效 JSON") }
        val arr = root.optJSONArray("list") ?: JSONArray()
        val list = (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let { vodFromJson(it, site) } }
        return PageResult(list, root.optInt("page", 1).coerceAtLeast(1), root.optInt("pagecount", 1).coerceAtLeast(1))
    }

    private fun vodFromJson(o: JSONObject, site: Source) = Vod(
        id = o.optString("vod_id"),
        name = o.optString("vod_name").trim(),
        pic = fixPic(o.optString("vod_pic"), site),
        remarks = o.optString("vod_remarks"),
        typeName = o.optString("type_name"),
        year = o.optString("vod_year"),
        area = o.optString("vod_area"),
        actor = o.optString("vod_actor"),
        director = o.optString("vod_director"),
        content = stripHtml(o.optString("vod_content").ifBlank { o.optString("vod_blurb") }),
        playFrom = o.optString("vod_play_from"),
        playUrl = o.optString("vod_play_url"),
        siteKey = site.key, siteName = site.name,
    )

    private fun fixPic(p: String, site: Source): String {
        val s = p.trim().replace("\\/", "/")
        if (s.isEmpty() || s.startsWith("http")) return s
        if (s.startsWith("//")) return "https:$s"
        val base = Uri.parse(site.api)
        return "${base.scheme}://${base.authority}/${s.trimStart('/')}"
    }

    private fun stripHtml(s: String) = s.replace(Regex("<[^>]+>"), "").replace("&nbsp;", " ").replace("&amp;", "&").trim()

    /** MacCMS XML：<rss><list page pagecount><video><id/><name/><pic/><note/><dl><dd flag="">..</dd></dl></video></list><class><ty id>名</ty></class></rss> */
    private fun parseXml(body: String, site: Source): Pair<PageResult, List<Category>> {
        val p = Xml.newPullParser(); p.setInput(StringReader(body))
        val vods = mutableListOf<Vod>(); val cats = mutableListOf<Category>()
        var page = 1; var pageCount = 1
        var cur: MutableMap<String, String>? = null
        val froms = mutableListOf<String>(); val urls = mutableListOf<String>()
        var tag = ""; var flag = ""; var tyId = ""
        while (p.eventType != XmlPullParser.END_DOCUMENT) {
            when (p.eventType) {
                XmlPullParser.START_TAG -> {
                    tag = p.name
                    when (tag) {
                        "list" -> { page = p.getAttributeValue(null, "page")?.toIntOrNull() ?: 1; pageCount = p.getAttributeValue(null, "pagecount")?.toIntOrNull() ?: 1 }
                        "video" -> { cur = mutableMapOf(); froms.clear(); urls.clear() }
                        "dd" -> flag = p.getAttributeValue(null, "flag") ?: ""
                        "ty" -> tyId = p.getAttributeValue(null, "id") ?: ""
                    }
                }
                XmlPullParser.TEXT -> {
                    val t = p.text ?: ""
                    val c = cur
                    if (tag == "ty") { if (t.isNotBlank()) cats += Category(tyId, t.trim()) }
                    else if (c != null) {
                        if (tag == "dd") { if (t.isNotBlank()) { froms += flag.ifBlank { "线路${froms.size + 1}" }; urls += t.trim() } }
                        else if (t.isNotBlank()) c[tag] = (c[tag] ?: "") + t
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (p.name == "video") {
                        cur?.let { c ->
                            vods += Vod(
                                id = c["id"].orEmpty().trim(), name = c["name"].orEmpty().trim(), pic = fixPic(c["pic"].orEmpty(), site),
                                remarks = c["note"].orEmpty().trim(), typeName = c["type"].orEmpty().trim(), year = c["year"].orEmpty().trim(),
                                area = c["area"].orEmpty().trim(), actor = c["actor"].orEmpty().trim(), director = c["director"].orEmpty().trim(),
                                content = stripHtml(c["des"].orEmpty()), playFrom = froms.joinToString("$$$"), playUrl = urls.joinToString("$$$"),
                                siteKey = site.key, siteName = site.name,
                            )
                        }
                        cur = null
                    }
                    tag = ""
                }
            }
            p.next()
        }
        return PageResult(vods, page, pageCount) to cats
    }

    fun parseLines(vod: Vod): List<PlayLine> {
        if (vod.playUrl.isBlank()) return emptyList()
        val froms = if (vod.playFrom.isBlank()) emptyList() else vod.playFrom.split("$$$")
        return vod.playUrl.split("$$$").mapIndexedNotNull { i, group ->
            val eps = group.split('#').mapNotNull { item ->
                val t = item.trim(); if (t.isEmpty()) return@mapNotNull null
                val idx = t.indexOf('$')
                val (n, u) = if (idx >= 0) t.substring(0, idx).trim() to t.substring(idx + 1).trim() else "播放" to t
                if (u.isEmpty()) null else Episode(n.ifBlank { "播放" }, u)
            }
            if (eps.isEmpty()) null else PlayLine(froms.getOrNull(i)?.trim()?.ifBlank { null } ?: "线路${i + 1}", eps)
        }
    }
}
