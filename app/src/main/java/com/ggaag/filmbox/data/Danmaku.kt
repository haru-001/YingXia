package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** 一条弹幕：时间(ms)、类型(1 滚动 / 4 底部 / 5 顶部)、颜色(RGB)、内容 */
data class Dm(val time: Long, val mode: Int, val color: Int, val text: String)

/**
 * 弹幕 API（huangxd-/danmu_api，兼容弹弹play接口）：
 *  POST {base}/api/v2/match  {"fileName":"剧名 S01E02"} → matches[].episodeId
 *  GET  {base}/api/v2/search/anime?keyword=  → animes[]
 *  GET  {base}/api/v2/bangumi/{animeId}      → bangumi.episodes[]
 *  GET  {base}/api/v2/comment/{episodeId}?format=json → comments[{p:"秒,类型,颜色,[来源]", m:"内容"}]
 * base = 部署地址 + /TOKEN
 */
object Danmaku {
    const val DEFAULT_API = "https://gork2.us.ci/haru"
    /** 备用源：主源失败/没匹配到/没弹幕时依次尝试（公开的 LogVar danmu_api 实例，兼容弹弹play接口） */
    const val DEFAULT_BACKUP = "https://danmu.19781126.xyz/87654321"
    private val sp get() = Store.prefs()

    var api: String
        get() = sp.getString("dm_api", DEFAULT_API)!!.trim().trimEnd('/')
        set(v) { sp.edit().putString("dm_api", v.trim().trimEnd('/')).apply() }
    var backup: String
        get() = sp.getString("dm_backup", DEFAULT_BACKUP)!!; set(v) { sp.edit().putString("dm_backup", v.trim()).apply() }
    /** 主源 + 备用源（多个用换行/逗号分隔） */
    fun bases(): List<String> = (listOf(api) + backup.split(Regex("[\\s,，]+"))).map { it.trim().trimEnd('/') }.filter { it.startsWith("http") }.distinct()
    /** 当前请求使用的服务地址（匹配成功后，手动搜索/取弹幕都用这个源） */
    @Volatile var cur: String = ""
        get() = field.ifBlank { api }
    private fun tag(key: String) = if (cur == api) key else "${cur.hashCode()}_$key"
    var enabled: Boolean
        get() = sp.getBoolean("dm_on", true); set(v) { sp.edit().putBoolean("dm_on", v).apply() }
    var alpha: Float
        get() = sp.getFloat("dm_alpha", 0.85f); set(v) { sp.edit().putFloat("dm_alpha", v).apply() }
    var size: Float
        get() = sp.getFloat("dm_size", 1f); set(v) { sp.edit().putFloat("dm_size", v).apply() }
    var speed: Float
        get() = sp.getFloat("dm_speed", 1f); set(v) { sp.edit().putFloat("dm_speed", v).apply() }
    /** 显示区域：屏幕上方多少比例 */
    var area: Float
        get() = sp.getFloat("dm_area", 0.5f); set(v) { sp.edit().putFloat("dm_area", v).apply() }
    var showTop: Boolean
        get() = sp.getBoolean("dm_top", true); set(v) { sp.edit().putBoolean("dm_top", v).apply() }
    var showBottom: Boolean
        get() = sp.getBoolean("dm_bottom", true); set(v) { sp.edit().putBoolean("dm_bottom", v).apply() }
    var colorful: Boolean
        get() = sp.getBoolean("dm_color", true); set(v) { sp.edit().putBoolean("dm_color", v).apply() }
    var blockWords: String
        get() = sp.getString("dm_block", "")!!; set(v) { sp.edit().putString("dm_block", v).apply() }

    /** 每部剧的时间偏移（ms，正数=弹幕延后） */
    fun offset(key: String) = sp.getLong("dm_off_$key", 0)
    fun setOffset(key: String, v: Long) = sp.edit().putLong("dm_off_$key", v).apply()

    /**
     * 手动绑定：这部剧对应弹幕库里的哪部（animeId）+ 集数偏移 + 在哪个弹幕源上绑的。
     * animeId 只在绑定时的那个源上有效，所以加载时会先去那个源（以前按「当前源」分开存，在备用源上绑的
     * 会被主源的自动匹配抢先，绑定等于没生效）。
     */
    data class Bind(val animeId: Long, val title: String, val shift: Int, val base: String = "")
    fun bind(key: String): Bind? = runCatching {
        (sp.getString("dm_bind_$key", null) ?: sp.getString("dm_bind_${tag(key)}", null))
            ?.let { JSONObject(it) }?.let { Bind(it.getLong("a"), it.optString("t"), it.optInt("s"), it.optString("b")) }
    }.getOrNull()
    fun setBind(key: String, b: Bind?) = sp.edit().apply {
        remove("dm_bind_${tag(key)}")
        if (b == null) remove("dm_bind_$key")
        else putString("dm_bind_$key", JSONObject().put("a", b.animeId).put("t", b.title).put("s", b.shift).put("b", b.base.ifBlank { cur }).toString())
    }.apply()
    /** 有绑定时把绑定所在的源排到最前 */
    fun basesFor(key: String): List<String> {
        val all = bases(); val b = bind(key)?.base?.trimEnd('/') ?: return all
        return if (b in all) listOf(b) + (all - b) else all
    }

    private val client by lazy { Net.client.newBuilder().callTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build() }
    private suspend fun get(path: String): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(cur + path).build()).execute().use { r ->
            if (r.code == 429) throw RuntimeException("请求太频繁，弹幕服务限流了（1 分钟 3 次），稍后再试")
            if (!r.isSuccessful) throw RuntimeException("弹幕服务 HTTP ${r.code}")
            JSONObject(r.body!!.string())
        }
    }
    private suspend fun post(path: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(cur + path).post(body.toString().toRequestBody("application/json".toMediaType())).build()).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("弹幕服务 HTTP ${r.code}")
            JSONObject(r.body!!.string())
        }
    }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    // ---------------- 名称处理
    private val cnNum = mapOf('一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10)
    private fun cn(s: String): Int? = s.toIntOrNull() ?: when {
        s.isEmpty() -> null
        s.length == 1 -> cnNum[s[0]]
        s.startsWith("十") -> 10 + (cnNum[s[1]] ?: 0)
        s.length == 2 && s[1] == '十' -> (cnNum[s[0]] ?: 0) * 10
        s.length == 3 && s[1] == '十' -> (cnNum[s[0]] ?: 0) * 10 + (cnNum[s[2]] ?: 0)
        else -> null
    }
    private val seasonRe = Regex("""\s*(?:第\s*([0-9一二两三四五六七八九十]+)\s*季|[Ss]eason\s*(\d+)|[Ss](\d{1,2})(?![0-9Ee]))\s*""")

    /** 片名 → (纯剧名, 季) */
    fun splitName(raw: String): Pair<String, Int> {
        var name = raw.replace(Regex("""[\[【(（][^\]】)）]*(?:版|字幕|中字|国语|粤语|高清|蓝光|1080|4K|HD)[^\]】)）]*[\]】)）]"""), "").trim()
        var season = 1
        seasonRe.find(name)?.let { m -> season = cn(m.groupValues[1]) ?: m.groupValues[2].toIntOrNull() ?: m.groupValues[3].toIntOrNull() ?: 1; name = name.removeRange(m.range).trim() }
            ?: Regex("""(?<=[\u4e00-\u9fa5])\s*([2-9])$""").find(name)?.let { m -> season = m.groupValues[1].toInt(); name = name.removeRange(m.range).trim() }
        return name.ifBlank { raw } to season
    }

    /** 集名 → 集数：第12集 > S01E12 > EP12 > 纯数字 */
    fun epNumber(title: String): Int? {
        val t = title.replace(Regex("""[\[【][^\]】]*[\]】]"""), " ")
        Regex("""第\s*([0-9一二两三四五六七八九十]+)\s*[集话期回]""").find(t)?.let { m -> cn(m.groupValues[1])?.let { return it } }
        Regex("""[Ss]\d{1,2}\s*[Ee][Pp]?(\d{1,4})""").find(t)?.let { return it.groupValues[1].toInt() }
        Regex("""(?i)(?<![a-z])(?:ep|e)\s*(\d{1,4})""").find(t)?.let { return it.groupValues[1].toInt() }
        val nums = Regex("""(?<![0-9.])(\d{1,4})(?![0-9.pPkK])""").findAll(t).map { it.groupValues[1].toInt() }.filter { it !in 1900..2100 && it != 1080 && it != 720 }.toList()
        return nums.lastOrNull()
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("""[\s·・:：,，.。!！?？'"“”‘’\-_()（）\[\]【】《》<>]"""), "")

    // ---------------- 匹配
    data class Anime(val id: Long, val title: String, val count: Int, val type: String)
    data class Ep(val id: Long, val title: String)
    /** 匹配结果：弹幕库里的剧 + 这一集在其剧集列表里的位置 */
    data class Match(val animeId: Long, val animeTitle: String, val epId: Long, val epTitle: String, val epIndex: Int, val num: Int?, val sure: Boolean)

    suspend fun search(keyword: String): List<Anime> {
        val a = get("/api/v2/search/anime?keyword=${enc(keyword)}").optJSONArray("animes") ?: JSONArray()
        return (0 until a.length()).map { a.getJSONObject(it) }.map { Anime(it.optLong("animeId"), it.optString("animeTitle"), it.optInt("episodeCount"), it.optString("typeDescription")) }
    }

    private val epCache = HashMap<String, List<Ep>>()
    fun clearCache() = synchronized(epCache) { epCache.clear() }
    suspend fun episodes(animeId: Long): List<Ep> = epCache["$cur#$animeId"] ?: run {
        val a = get("/api/v2/bangumi/$animeId").optJSONObject("bangumi")?.optJSONArray("episodes") ?: JSONArray()
        (0 until a.length()).map { a.getJSONObject(it) }.map { Ep(it.optLong("episodeId"), it.optString("episodeTitle")) }.also { epCache["$cur#$animeId"] = it }
    }

    /** 自动选中的剧（按这部剧记住，保证每集都来自同一个弹幕源） */
    private fun autoPick(key: String) = sp.getLong("dm_auto_${tag(key)}", 0L)
    private fun setAutoPick(key: String, id: Long) = sp.edit().apply { if (id == 0L) remove("dm_auto_${tag(key)}") else putLong("dm_auto_${tag(key)}", id) }.apply()
    fun clearAuto(key: String) = setAutoPick(key, 0)

    /** "庆余年 第二季(2024)【国产剧】from tencent" → (庆余年 第二季, 2024, 国产剧) */
    fun parseAnimeTitle(t: String): Triple<String, Int?, String> {
        val type = Regex("""【([^】]*)】""").find(t)?.groupValues?.get(1).orEmpty()
        val year = Regex("""\((\d{4})\)""").find(t)?.groupValues?.get(1)?.toIntOrNull()
        val base = t.replace(Regex("""\s*from\s+\S+\s*$"""), "").replace(Regex("""【[^】]*】"""), "").replace(Regex("""\(\d{4}\)"""), "").trim()
        return Triple(base, year, type)
    }

    private fun score(a: Anime, name: String, season: Int, year: Int?, movie: Boolean, num: Int?): Int {
        val (base, ay, type) = parseAnimeTitle(a.title)
        val (an, aseason) = splitName(base)
        val n1 = norm(an); val n2 = norm(name)
        var s = when {
            n1 == n2 -> 100
            n1.startsWith(n2) || n2.startsWith(n1) -> 45
            n1.contains(n2) || n2.contains(n1) -> 25
            else -> return Int.MIN_VALUE
        }
        s += if (aseason == season) 50 else -70
        if (year != null && ay != null) s += when (kotlin.math.abs(year - ay)) { 0 -> 25; 1 -> 12; 2 -> 0; else -> -25 }
        val aMovie = type.contains("电影") || type.contains("剧场版")
        s += if (aMovie == movie) 20 else -40
        if (num != null && a.count in 1 until num) s -= 60
        if (a.count > 0) s += minOf(a.count, 10)
        return s
    }

    /** 在这部剧的剧集列表里找第 num 集（优先按集名里的集数，其次按顺序） */
    private fun pickEp(eps: List<Ep>, animeBase: String, num: Int?, shift: Int = 0, byIndex: Boolean = false): Int {
        if (eps.isEmpty()) return -1
        if (num == null) return shift.coerceIn(0, eps.size - 1)
        if (!byIndex) {
            val stripped = eps.map { e -> e.title.replace(Regex("""【[^】]*】"""), " ").replace(animeBase, " ") }
            val k = stripped.indexOfFirst { epNumber(it) == num }
            if (k >= 0) return k
        }
        return (num - 1 + shift).takeIf { it in eps.indices } ?: -1
    }

    private suspend fun fromAnime(animeId: Long, animeTitle: String, num: Int?, shift: Int, sure: Boolean, byIndex: Boolean = false): Match? {
        val eps = episodes(animeId)
        val base = parseAnimeTitle(animeTitle).first
        val k = pickEp(eps, base, num, shift, byIndex)
        if (k < 0) return null
        val e = eps[k]
        return Match(animeId, animeTitle, e.id, e.title.replace(Regex("""^【[^】]*】\s*"""), ""), k, num, sure)
    }

    /**
     * 找到这一集对应的弹幕：
     * 1) 手动绑定（剧 + 集数偏移）
     * 2) 之前自动选过的剧
     * 3) 搜索候选，按 剧名 / 季 / 年份 / 电影或剧集 / 总集数 打分选最像的，再按集数定位到这一集
     * 4) 都不行再交给服务端 match，并核对返回的集数
     */
    fun numberOf(epTitle: String, epIndex: Int, isSeries: Boolean, rawFile: String?): Int? =
        if (rawFile != null) epNumber(rawFile) else if (isSeries) (epNumber(epTitle) ?: (epIndex + 1)) else null

    suspend fun findEpisode(key: String, vodName: String, epTitle: String, epIndex: Int, isSeries: Boolean, rawFile: String? = null, year: Int? = null, total: Int? = null): Match? {
        val num = numberOf(epTitle, epIndex, isSeries, rawFile)
        val movie = num == null
        bind(key)?.takeIf { it.base.isBlank() || it.base.trimEnd('/') == cur }?.let { b -> fromAnime(b.animeId, b.title, num, b.shift, true, byIndex = true)?.let { return it } }
        val (name, season) = if (rawFile != null) {
            val base = rawFile.replace(Regex("""(?i)[ ._\-]*(S\d{1,2})?E[Pp]?\d{1,4}.*$|[ ._\-]*第\s*[0-9一二三四五六七八九十]+\s*[集话].*$"""), "")
                .replace(Regex("""(?i)[._]((19|20)\d{2}|1080p|2160p|720p|4k|web-?dl|bluray|hdr|h\.?26[45]|x26[45]).*$"""), "").replace('.', ' ').replace('_', ' ').trim()
            val sm = Regex("""[Ss](\d{1,2})[Ee]\d""").find(rawFile)?.groupValues?.get(1)?.toIntOrNull()
            val (n, s0) = splitName(base.ifBlank { rawFile }); n to (sm ?: s0)
        } else splitName(vodName)
        val fileYear = year ?: rawFile?.let { Regex("""(?<!\d)((?:19|20)\d{2})(?!\d)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }

        autoPick(key).takeIf { it != 0L }?.let { id ->
            val title = sp.getString("dm_autot_${tag(key)}", "") ?: ""
            runCatching { fromAnime(id, title, num, 0, true) }.getOrNull()?.let { return it }
        }
        val cands = runCatching { search(name) }.getOrDefault(emptyList())
        val best = cands.map { it to score(it, name, season, fileYear, movie, num) }.filter { it.second > 60 }.maxByOrNull { it.second }?.first
        if (best != null) {
            fromAnime(best.id, best.title, num, 0, true)?.let { m ->
                setAutoPick(key, best.id); sp.edit().putString("dm_autot_${tag(key)}", best.title).apply()
                return m
            }
        }
        // 「第二季」在弹幕库里常常叫「XX篇」（鬼灭之刃 第二季 = 游郭篇 / 无限列车篇 + 游郭篇），按篇章顺序和总集数对上
        if (num != null && season >= 2) runCatching { arcMatch(cands, name, season, num, total) }.getOrNull()?.let { m ->
            setAutoPick(key, 0); return m
        }
        // 兜底：服务端自动匹配
        val fileName = rawFile ?: if (num != null) "%s S%02dE%02d".format(name, season, num) else name
        val ms = runCatching { post("/api/v2/match", JSONObject().put("fileName", fileName)).optJSONArray("matches") }.getOrNull() ?: return null
        if (ms.length() == 0) return null
        val m = ms.getJSONObject(0)
        val et = m.optString("episodeTitle")
        val base = parseAnimeTitle(m.optString("animeTitle")).first
        // 服务端匹配常把「第二季」配成第一季、或配到名字相近的别的剧：剧名对不上或季数不同就不用，免得放错弹幕
        val (an, aseason) = splitName(base)
        val n1 = norm(an); val n2 = norm(name)
        if (n1.isEmpty() || !(n1 == n2 || n1.startsWith(n2) || n2.startsWith(n1)) || (num != null && aseason != season)) return null
        val gotNum = epNumber(et.replace(Regex("""【[^】]*】"""), " ").replace(base, " "))
        return Match(m.optLong("animeId"), m.optString("animeTitle"), m.optLong("episodeId"), et.replace(Regex("""^【[^】]*】\s*"""), ""), -1, num, num == null || gotNum == num)
    }

    /**
     * 按「篇章」找续作：同名开头、以「篇」结尾、不是配音版 / 特别篇 / 电影的条目，按年份排成第 2、3、4… 季。
     * 知道这一季总集数时，找总集数对得上的连续几篇（比如 7 + 11 = 18 集的「第二季」）；
     * 不知道时跳过 8 集以下的短篇（常是电影改的 TV 版），取第 season-1 篇。
     */
    private suspend fun arcMatch(cands: List<Anime>, name: String, season: Int, num: Int, total: Int?): Match? {
        val n2 = norm(name)
        class Arc(val a: Anime, val arc: String, val year: Int, val order: Long)
        val raw = cands.mapNotNull { a ->
            val (base, y, type) = parseAnimeTitle(a.title)
            if (type.contains("电影") || type.contains("剧场")) return@mapNotNull null
            val nb = norm(base)
            if (nb == n2 || !nb.startsWith(n2)) return@mapNotNull null
            val rest = nb.removePrefix(n2)
            if (!rest.endsWith("篇") || a.count < 5 || Regex("中配|粤配|国语|日语|配音|版|特别|总集|音乐会|交响").containsMatchIn(rest)) return@mapNotNull null
            Arc(a, rest, y ?: 9999, a.id)
        }
        val arcs = raw.groupBy { it.arc }.map { (_, l) ->
            val rep = l.maxByOrNull { it.a.count }!!
            Arc(rep.a, rep.arc, l.minOf { it.year }, l.minOf { it.order })
        }.sortedWith(compareBy({ it.year }, { it.order }))
        if (arcs.isEmpty()) return null
        val long = arcs.filter { it.a.count > 8 }
        val target = long.getOrNull(season - 2)?.let { arcs.indexOf(it) } ?: (season - 2)
        var window: List<Arc>? = null
        if (total != null && total > 0) {
            val found = ArrayList<Pair<List<Arc>, Int>>()
            for (i in arcs.indices) {
                var sum = 0
                for (j in i until arcs.size) {
                    sum += arcs[j].a.count
                    if (kotlin.math.abs(sum - total) <= 1) found += arcs.subList(i, j + 1) to i
                    if (sum > total + 1) break
                }
            }
            // 只认包含「这一季应在的那一篇」的组合（集数对上别的季不算），多个时取篇数少的
            window = found.filter { (w, i) -> target in i until i + w.size }.minByOrNull { it.first.size }?.first
        }
        if (window == null) window = listOf(long.getOrNull(season - 2) ?: return null)
        var k = num
        for (arc in window) {
            if (k <= arc.a.count) return fromAnime(arc.a.id, arc.a.title, k, 0, total != null)
            k -= arc.a.count
        }
        return null
    }

    /** 弹幕服务第一次请求某集时常常现去源站抓，先返回 0 条；空的话隔一会再要，最多 3 次 */
    suspend fun comments(episodeId: Long): List<Dm> {
        repeat(2) {
            parseComments(episodeId).takeIf { it.isNotEmpty() }?.let { return it }
            kotlinx.coroutines.delay(1500)
        }
        return parseComments(episodeId)
    }

    private suspend fun parseComments(episodeId: Long): List<Dm> {
        val a = get("/api/v2/comment/$episodeId?format=json").optJSONArray("comments") ?: return emptyList()
        val out = ArrayList<Dm>(a.length())
        for (k in 0 until a.length()) {
            val o = a.optJSONObject(k) ?: continue
            val p = o.optString("p").split(',')
            val t = ((p.getOrNull(0)?.toDoubleOrNull() ?: continue) * 1000).toLong()
            val mode = p.getOrNull(1)?.toIntOrNull() ?: 1
            val color = p.getOrNull(2)?.toIntOrNull() ?: 0xFFFFFF
            val text = o.optString("m").replace('\u200a', ' ').trim()
            if (text.isNotEmpty()) out += Dm(t, if (mode == 4 || mode == 5) mode else 1, color and 0xFFFFFF, text)
        }
        out.sortBy { it.time }
        return out
    }

    /** 屏蔽词：逗号分隔，/正则/ 写法也支持 */
    fun filter(list: List<Dm>): List<Dm> {
        val rules = blockWords.split(',', '，', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { r ->
            if (r.length > 2 && r.startsWith("/") && r.endsWith("/")) runCatching { Regex(r.substring(1, r.length - 1)) }.getOrNull()?.let { re -> { s: String -> re.containsMatchIn(s) } } ?: { s: String -> s.contains(r) }
            else { s: String -> s.contains(r) }
        }
        if (rules.isEmpty()) return list
        return list.filter { d -> rules.none { it(d.text) } }
    }
}
