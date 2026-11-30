package com.ggaag.filmbox.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 电视节目单（EPG）：频道卡片和播放页显示「正在播 / 下一档」。
 *  1) 主用 DIYP 接口 epg.112114.xyz（按台名查当天，覆盖央视、卫视和大部分地方台，2026-11 实测可用）
 *  2) 接口查不到或连不上时，用 GitHub 上每天更新的 fanmingming/live e.xml（约 120 个台，一天下载一次）
 * 节目时间一律按北京时间解析。
 */
object Epg {
    data class Prog(val start: Long, val end: Long, val title: String)

    private const val DIYP = "https://epg.112114.xyz/"
    private const val XML = "https://raw.githubusercontent.com/fanmingming/live/main/e.xml"
    private val CN = TimeZone.getTimeZone("Asia/Shanghai")
    private lateinit var dir: File
    fun init(ctx: Context) { dir = File(ctx.cacheDir, "epg").apply { mkdirs() } }

    private val client by lazy { Net.client.newBuilder().callTimeout(12, TimeUnit.SECONDS).build() }
    private val mem = ConcurrentHashMap<String, List<Prog>>()
    private val missAt = ConcurrentHashMap<String, Long>()
    fun clearCache() { mem.clear(); missAt.clear() }
    private val sem = Semaphore(4)

    private fun day(t: Long = System.currentTimeMillis()) = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = CN }.format(t)

    /** 已经查到的（不发请求），给列表滚动时用 */
    fun cached(key: String): List<Prog>? = mem["$key|${day()}"]

    /** 当天节目单；查不到返回空表（10 分钟内不再重复查） */
    suspend fun today(key: String): List<Prog> {
        val d = day(); val k = "$key|$d"
        mem[k]?.let { return it }
        if (System.currentTimeMillis() - (missAt[k] ?: 0) < 10 * 60_000L) return emptyList()
        return sem.withPermit {
            mem[k] ?: run {
                val r = runCatching { diyp(key, d) }.getOrDefault(emptyList()).ifEmpty { runCatching { fromXml(key, d) }.getOrDefault(emptyList()) }
                if (r.isEmpty()) missAt[k] = System.currentTimeMillis() else mem[k] = r
                r
            }
        }
    }

    /** 正在播 + 下一档 */
    fun nowNext(list: List<Prog>, t: Long = System.currentTimeMillis()): Pair<Prog?, Prog?> {
        val i = list.indexOfFirst { t >= it.start && t < it.end }
        if (i < 0) return null to list.firstOrNull { it.start > t }
        return list[i] to list.getOrNull(i + 1)
    }

    fun hm(t: Long) = SimpleDateFormat("HH:mm", Locale.US).format(t)

    private fun at(d: String, hm: String, plusDay: Boolean = false): Long? {
        val m = Regex("""^(\d{1,2}):(\d{2})""").find(hm.trim()) ?: return null
        val c = Calendar.getInstance(CN)
        c.time = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = CN }.parse(d)!!
        c.add(Calendar.MINUTE, m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt())
        if (plusDay) c.add(Calendar.DAY_OF_MONTH, 1)
        return c.timeInMillis
    }

    /** 「精彩节目」「暂无节目」这类占位不算节目单 */
    private fun clean(l: List<Prog>): List<Prog> {
        val real = l.filter { it.title.isNotBlank() && !Regex("精彩节目|暂无节目|节目以实际|^\\s*$").containsMatchIn(it.title) }
        return if (real.size * 2 < l.size) emptyList() else l.sortedBy { it.start }
    }

    private suspend fun diyp(key: String, d: String): List<Prog> = withContext(Dispatchers.IO) {
        val url = DIYP.toHttpUrl().newBuilder().addQueryParameter("ch", key).addQueryParameter("date", d).build()
        val o = client.newCall(Request.Builder().url(url).header("User-Agent", "okhttp/4.12.0").build()).execute().use { r ->
            check(r.isSuccessful) { "HTTP ${r.code}" }; JSONObject(r.body!!.string())
        }
        val a = o.optJSONArray("epg_data") ?: return@withContext emptyList()
        clean((0 until a.length()).mapNotNull { a.optJSONObject(it) }.mapNotNull { p ->
            val s = at(d, p.optString("start")) ?: return@mapNotNull null
            var e = at(d, p.optString("end")) ?: return@mapNotNull null
            if (e <= s) e = at(d, p.optString("end"), plusDay = true) ?: return@mapNotNull null
            Prog(s, e, p.optString("title").trim())
        })
    }

    // ---------------------------------------------------------------- GitHub XMLTV 备用
    private val xmlLock = Mutex()
    @Volatile private var xmlDay = ""
    @Volatile private var xmlMap: Map<String, List<Prog>> = emptyMap()

    private suspend fun fromXml(key: String, d: String): List<Prog> {
        xmlLock.withLock {
            if (xmlDay != d) {
                xmlMap = withContext(Dispatchers.IO) { loadXml(d) }
                xmlDay = d
            }
        }
        return xmlMap[key].orEmpty()
    }

    private fun loadXml(d: String): Map<String, List<Prog>> {
        val f = File(dir, "e-$d.xml")
        if (!f.exists() || f.length() < 1000) {
            dir.listFiles()?.filter { it.name.startsWith("e-") }?.forEach { it.delete() }
            val urls = mutableListOf(XML)
            Store.updateMirror.trim().takeIf { it.startsWith("http") }?.let { urls += it.trimEnd('/') + "/" + XML }
            urls += Live.tvgUrls.value.filter { it.endsWith(".xml") }
            for (u in urls) {
                val ok = runCatching {
                    client.newBuilder().callTimeout(60, TimeUnit.SECONDS).build().newCall(Request.Builder().url(u).build()).execute().use { r ->
                        check(r.isSuccessful); val t = File(dir, "tmp.xml"); r.body!!.byteStream().use { i -> t.outputStream().use { i.copyTo(it) } }; t.renameTo(f)
                    }
                }.isSuccess
                if (ok) break
            }
        }
        if (!f.exists()) return emptyMap()
        val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val dayStart = at(d, "00:00")!!; val dayEnd = dayStart + 24 * 3600_000L
        val names = HashMap<String, String>()   // channel id → 归一后的台名
        val out = HashMap<String, MutableList<Prog>>()
        val p = android.util.Xml.newPullParser()
        f.inputStream().buffered().use { input ->
            p.setInput(input, "UTF-8")
            var chId = ""; var progCh = ""; var ps = 0L; var pe = 0L; var inTitle = false; var inName = false
            var ev = p.eventType
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> when (p.name) {
                        "channel" -> { chId = p.getAttributeValue(null, "id").orEmpty(); names[chId] = Live.norm(chId) }
                        "display-name" -> inName = true
                        "programme" -> {
                            progCh = p.getAttributeValue(null, "channel").orEmpty()
                            ps = runCatching { fmt.parse(p.getAttributeValue(null, "start"))!!.time }.getOrDefault(0)
                            pe = runCatching { fmt.parse(p.getAttributeValue(null, "stop"))!!.time }.getOrDefault(0)
                        }
                        "title" -> inTitle = true
                    }
                    org.xmlpull.v1.XmlPullParser.TEXT -> {
                        if (inName && chId.isNotBlank() && names[chId] == chId) names[chId] = Live.norm(p.text)
                        if (inTitle && pe > dayStart && ps < dayEnd) out.getOrPut(names[progCh] ?: Live.norm(progCh)) { ArrayList() } += Prog(ps, pe, p.text.trim())
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> when (p.name) { "display-name" -> inName = false; "title" -> inTitle = false }
                }
                ev = p.next()
            }
        }
        return out.mapValues { clean(it.value) }
    }
}
