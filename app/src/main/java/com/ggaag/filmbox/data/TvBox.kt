package com.ggaag.filmbox.data

import android.util.Base64
import com.ggaag.filmbox.player.AdRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * TVBox / 影视仓配置兼容。
 * 能用的部分：
 *  - sites 里 type 0（XML 采集）、type 1（JSON 采集）、type 4（远程接口，参数和 JSON 采集基本一致）→ 片源；
 *    站点的 playUrl（站点专用解析前缀）→ 片源的 parser；header → 请求头
 *  - parses（解析接口）：type 0 网页解析（隐藏 WebView 嗅探）、type 1 JSON 解析，ext.flag 指定只解析哪些线路
 *  - flags：需要走解析的线路标识（qq、qiyi、youku、mgtv…）
 *  - rules：m3u8 去广告规则
 *  - 多仓配置 {"urls":[{"name","url"}]}：逐个拉取合并（最多 8 个仓）
 * 不支持：type 3 爬虫（csp_xxx，需要运行配置里的 jar/js 代码），导入时会统计跳过了几个。
 * 配置文本支持：纯 JSON、带 // 注释的 JSON、图片/文本后面拼 "**" + Base64 的伪装格式、整段 Base64。
 */
object TvBox {
    data class Parse(val name: String, val type: Int, val url: String, val flags: List<String>, val headers: Map<String, String>) {
        fun toJson(): JSONObject = JSONObject().put("name", name).put("type", type).put("url", url)
            .put("ext", JSONObject().put("flag", JSONArray(flags)).put("header", JSONObject(headers as Map<*, *>)))
    }

    data class Config(
        val sites: List<Source>,
        val skipped: Int,
        val parses: List<Parse>,
        val flags: List<String>,
        val rules: List<AdRules.Rule>,
        val repos: List<Pair<String, String>> = emptyList(),
    )

    /** 默认需要解析的线路标识（官方平台），配置里有 flags 时以配置为准 */
    val DEFAULT_FLAGS = listOf("qq", "腾讯", "qiyi", "爱奇艺", "奇艺", "youku", "优酷", "mgtv", "芒果", "letv", "乐视", "pptv", "PPTV", "sohu", "bilibili", "哔哩哔哩", "哔哩", "imgo", "m1905", "xigua", "西瓜", "migu", "咪咕", "fun", "风行", "renren", "人人")

    private val vipHosts = listOf("v.qq.com", "iqiyi.com", "youku.com", "mgtv.com", "bilibili.com", "le.com", "pptv.com", "tv.sohu.com", "1905.com", "ixigua.com", "miguvideo.com", "fun.tv")
    fun isVipPage(url: String) = url.startsWith("http") && vipHosts.any { url.contains(it) }

    fun looksLike(text: String): Boolean {
        val t = decode(text)
        return t.startsWith("{") && (t.contains("\"sites\"") || t.contains("\"urls\"")) && (t.contains("\"spider\"") || t.contains("\"parses\"") || t.contains("\"type\"") || t.contains("\"urls\""))
    }

    /** 各种「伪装」配置还原成 JSON 文本 */
    fun decode(raw: String): String {
        var t = raw.trim().removePrefix("\uFEFF")
        // 带注释的 JSON：去掉注释后就是 { 开头
        if (t.startsWith("//") || t.startsWith("/*")) stripComments(t).trim().let { if (it.startsWith("{") || it.startsWith("[")) return it }
        if (!t.startsWith("{") && !t.startsWith("[")) {
            val star = t.indexOf("**")
            if (star >= 0) runCatching { t = String(Base64.decode(t.substring(star + 2).trim(), Base64.DEFAULT), Charsets.UTF_8).trim() }
            else if (Regex("^[A-Za-z0-9+/=\\s]+$").matches(t)) runCatching { t = String(Base64.decode(t, Base64.DEFAULT), Charsets.UTF_8).trim() }
            else { val i = t.indexOf("{\""); if (i > 0) t = t.substring(i) }
        }
        return stripComments(t).trim()
    }

    /** 去掉整行 // 注释和 /* */ 注释（不碰字符串里的 http://） */
    private fun stripComments(t: String): String {
        val sb = StringBuilder(t.length); var i = 0; var inStr = false
        while (i < t.length) {
            val c = t[i]
            if (inStr) { sb.append(c); if (c == '\\' && i + 1 < t.length) { sb.append(t[i + 1]); i += 2; continue }; if (c == '"') inStr = false; i++; continue }
            if (c == '"') { inStr = true; sb.append(c); i++; continue }
            if (c == '/' && i + 1 < t.length && t[i + 1] == '/') { while (i < t.length && t[i] != '\n') i++; continue }
            if (c == '/' && i + 1 < t.length && t[i + 1] == '*') { val e = t.indexOf("*/", i + 2); i = if (e < 0) t.length else e + 2; continue }
            sb.append(c); i++
        }
        return sb.toString()
    }

    suspend fun load(url: String): Config = withContext(Dispatchers.IO) {
        val c = parse(Net.getText(url, emptyMap(), 25), url)
        if (c.repos.isEmpty()) return@withContext c
        // 多仓：逐个拉取合并
        val parts = c.repos.take(8).mapNotNull { (_, u) -> runCatching { parse(Net.getText(u, emptyMap(), 20), u) }.getOrNull() }
        Config(
            sites = parts.flatMap { it.sites }.distinctBy { it.api.trimEnd('/').lowercase() },
            skipped = parts.sumOf { it.skipped },
            parses = parts.flatMap { it.parses }.distinctBy { it.url },
            flags = parts.flatMap { it.flags }.distinct(),
            rules = parts.flatMap { it.rules }.distinctBy { it.name + it.hosts },
        )
    }

    fun parse(raw: String, base: String = ""): Config {
        val o = JSONObject(decode(raw))
        o.optJSONArray("urls")?.let { a ->
            val repos = (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { r -> r.optString("name") to r.optString("url") }?.takeIf { it.second.startsWith("http") } }
            if (repos.isNotEmpty() && o.optJSONArray("sites") == null) return Config(emptyList(), 0, emptyList(), emptyList(), emptyList(), repos)
        }
        val sites = ArrayList<Source>(); var skipped = 0
        o.optJSONArray("sites")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.optJSONObject(i) ?: continue
                val type = s.optInt("type", 1)
                val api = s.optString("api").trim().let { if (it.startsWith("./") && base.isNotBlank()) Net.absoluteUrl(it.removePrefix("./"), base) else it }
                if (type == 3 || !api.startsWith("http")) { skipped++; continue }
                val h = linkedMapOf<String, String>()
                (s.optJSONObject("header") ?: s.optJSONObject("headers"))?.let { ho -> ho.keys().forEach { k -> h[k] = ho.optString(k) } }
                val name = s.optString("name").ifBlank { api.substringAfter("://").substringBefore('/') }
                // 名字里常带 emoji 和 [直连] 之类的后缀，去掉更好看
                val clean = name.replace(Regex("[\\p{So}\\p{Cn}\\uFE0F]"), "").replace(Regex("[(\\[（【].*?[)\\]）】]"), "").replace("•", "").trim().ifBlank { name }
                val key = s.optString("key").ifBlank { clean }.let { "tvb_" + it.hashCode().toUInt().toString(16) }
                sites += Source(key, clean, api, h, s.optString("playUrl").takeIf { it.startsWith("http") }.orEmpty())
            }
        }
        val parses = ArrayList<Parse>()
        o.optJSONArray("parses")?.let { a ->
            for (i in 0 until a.length()) {
                val p = a.optJSONObject(i) ?: continue
                val url = p.optString("url").trim()
                val type = p.optInt("type", 0)
                if (!url.startsWith("http") || type !in 0..1) continue   // type 2/3（聚合、Demo）跳过
                val ext = p.optJSONObject("ext")
                val flags = ext?.optJSONArray("flag")?.let { f -> (0 until f.length()).map { f.optString(it) } }.orEmpty()
                val h = linkedMapOf<String, String>()
                ext?.optJSONObject("header")?.let { ho -> ho.keys().forEach { k -> h[k] = ho.optString(k) } }
                parses += Parse(p.optString("name").ifBlank { url.substringAfter("://").substringBefore('/') }, type, url, flags, h)
            }
        }
        val flags = o.optJSONArray("flags")?.let { f -> (0 until f.length()).map { f.optString(it) }.filter { it.isNotBlank() } }.orEmpty()
        val rules = AdRules.parse(o.optJSONArray("rules")?.toString() ?: "")
        return Config(sites, skipped, parses, flags, rules)
    }

    /** 把解析接口、线路标识、去广告规则存起来（站点由源库界面勾选后再加） */
    fun applyExtras(c: Config) {
        if (c.parses.isNotEmpty()) Store.saveParses((c.parses + Store.parses()).distinctBy { it.url })
        if (c.flags.isNotEmpty()) Store.vipFlags = (Store.vipFlags + c.flags).distinct()
        if (c.rules.isNotEmpty()) {
            val merged = LinkedHashMap<String, AdRules.Rule>()
            (AdRules.parse(Store.adRulesJson) + c.rules).forEach { merged[it.name.ifBlank { it.hosts.joinToString() }] = it }
            Store.adRulesJson = AdRules.toJson(merged.values.toList())
        }
    }

    fun parsesFromJson(text: String): List<Parse> = runCatching {
        val a = JSONArray(text)
        (0 until a.length()).mapNotNull { i ->
            val p = a.optJSONObject(i) ?: return@mapNotNull null
            val ext = p.optJSONObject("ext")
            val h = linkedMapOf<String, String>(); ext?.optJSONObject("header")?.let { ho -> ho.keys().forEach { k -> h[k] = ho.optString(k) } }
            Parse(p.optString("name"), p.optInt("type"), p.optString("url"), ext?.optJSONArray("flag")?.let { f -> (0 until f.length()).map { f.optString(it) } }.orEmpty(), h)
        }
    }.getOrDefault(emptyList())
}
