package com.ggaag.filmbox.data

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 源库：从「订阅地址」拉取片源清单，分组展示后一键加入。
 * 支持格式：
 *  - 萌芽采集插件(mycj) cjdata.json（data 字段 AES-128-CBC 加密，list.{zanzhu,m3u8,offi}.rows）
 *  - TVBox / 本应用 sources.json（{sites:[...]} 或数组）
 *  - 纯文本：每行 “名称,接口地址”
 */
object SourceHub {
    data class Entry(
        val name: String,
        val api: String,
        val remark: String = "",
        val needParser: Boolean = false,
        val home: String = "",
        val parser: String = "",
        val headers: Map<String, String> = emptyMap(),
    ) {
        fun toSource() = Source(api.hashCode().toUInt().toString(16), name, api, headers, parser)
    }
    data class Group(val title: String, val tips: String, val entries: List<Entry>)

    const val MYCJ_FEED = "https://static.mycj.cc/collect/v10/cjdata.json"

    /** 归一化接口地址用于去重比较 */
    fun norm(api: String) = api.trim().substringAfter("://").trimEnd('/').lowercase()
    fun added(api: String) = Store.sources.value.any { norm(it.api) == norm(api) }

    suspend fun load(url: String): List<Group> = withContext(Dispatchers.IO) {
        val u = if (url.contains("mycj.cc") || url.contains("mycj.pro")) url + (if ('?' in url) "&" else "?") + "t=" + System.currentTimeMillis() else url
        val text = Net.getText(u, emptyMap(), 20)
        if (TvBox.looksLike(text)) {
            val c0 = TvBox.parse(text, url)
            val c = if (c0.repos.isNotEmpty()) TvBox.load(url) else c0
            TvBox.applyExtras(c)
            val tips = buildList {
                add("TVBox 配置：${c.sites.size} 个采集站可用")
                if (c.skipped > 0) add("${c.skipped} 个爬虫站（type 3）不支持，已跳过")
                if (c.parses.isNotEmpty()) add("已导入 ${c.parses.size} 个解析接口")
                if (c.rules.isNotEmpty()) add("已导入 ${c.rules.size} 条去广告规则")
            }.joinToString("；")
            return@withContext listOf(Group("TVBox 配置", tips, c.sites.map { Entry(it.name, it.api, if (it.parser.isNotBlank()) "站点自带解析" else "", it.parser.isNotBlank(), parser = it.parser, headers = it.headers) }))
        }
        parse(text)
    }

    fun parse(text: String): List<Group> {
        val t = text.trim().removePrefix("\uFEFF")
        if (t.startsWith("{")) {
            val o = JSONObject(t)
            val data = o.opt("data")
            if (data is String && data.length > 64) {
                val plain = decryptMycj(data)
                return parseMycj(JSONObject(plain))
            }
            if (o.has("list") && o.opt("list") is JSONObject) return parseMycj(o)
        }
        if (t.startsWith("{") || t.startsWith("[")) {
            val l = Source.parseList(t)
            return if (l.isEmpty()) emptyList() else listOf(Group("订阅片源", "", l.map { Entry(it.name, it.api) }))
        }
        val lines = t.lines().mapNotNull { line ->
            val p = line.split(',', '，', '|', '\t').map { it.trim() }
            val api = p.firstOrNull { it.startsWith("http") } ?: return@mapNotNull null
            Entry(p.firstOrNull { !it.startsWith("http") && it.isNotEmpty() } ?: api.substringAfter("://").substringBefore('/'), api)
        }
        return if (lines.isEmpty()) emptyList() else listOf(Group("订阅片源", "", lines))
    }

    private fun decryptMycj(b64: String): String {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec("msqmEd4S6W5EBRLn".toByteArray(), "AES"), IvParameterSpec("8848474575383635".toByteArray()))
        return String(c.doFinal(Base64.decode(b64, Base64.DEFAULT)), Charsets.UTF_8)
    }

    private val html = Regex("<[^>]+>")
    private fun clean(s: String) = s.replace(html, "").replace("&nbsp;", " ").trim()

    private fun parseMycj(root: JSONObject): List<Group> {
        val list = root.optJSONObject("list") ?: return emptyList()
        val order = listOf("zanzhu", "m3u8", "offi") + list.keys().asSequence().toList()
        val seenKeys = HashSet<String>()
        val out = mutableListOf<Group>()
        for (k in order) {
            if (!seenKeys.add(k)) continue
            val g = list.optJSONObject(k) ?: continue
            val rows: JSONArray = g.optJSONArray("rows") ?: g.optJSONArray("list") ?: g.keys().asSequence().mapNotNull { g.optJSONArray(it) }.firstOrNull() ?: continue
            val entries = mutableListOf<Entry>()
            val seenApi = HashSet<String>()
            for (i in 0 until rows.length()) {
                val r = rows.optJSONObject(i) ?: continue
                if (r.optInt("mid", 1) != 1) continue // 只要视频(mid=1)，跳过资讯/明星
                val api = r.optString("apis").ifBlank { r.optString("api") }.trim()
                if (!api.startsWith("http") || !seenApi.add(norm(api))) continue
                val coll = r.optString("coll")
                val official = k == "offi" || Regex("\\b(qq|qiyi|youku|mgtv|bilibili|sohu|letv|pptv|m1905)\\b").containsMatchIn(coll.substringAfter(','))
                    && !coll.contains("m3u8")
                val lines = coll.split('|').mapNotNull { it.split(',').firstOrNull()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                entries += Entry(
                    name = clean(r.optString("name")).ifBlank { api.substringAfter("://").substringBefore('/') },
                    api = api,
                    remark = listOf(clean(r.optString("rema")), lines.joinToString(" / ")).filter { it.isNotEmpty() }.joinToString(" · "),
                    needParser = official,
                    home = r.optString("zylink"),
                )
            }
            val dupNames = entries.groupBy { it.name }.filterValues { it.size > 1 }.keys
            for (i in entries.indices) {
                val e = entries[i]
                if (e.name in dupNames) {
                    val tag = e.remark.substringAfter(" · ", e.remark).split(" / ").firstOrNull().orEmpty().take(8)
                    if (tag.isNotEmpty()) entries[i] = e.copy(name = "${e.name}·$tag")
                }
            }
            if (entries.isNotEmpty()) out += Group(clean(g.optString("head")).ifBlank { k }, clean(g.optString("tips")), entries)
        }
        return out
    }
}
