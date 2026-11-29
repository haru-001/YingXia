package com.ggaag.filmbox.player

import org.json.JSONArray
import org.json.JSONObject

/**
 * 去广告站点规则，格式和 TVBox / 影视仓配置的 "rules" 一样：
 * {"name":"非凡","hosts":["vip.ffzy","hd.ffzy"],"regex":["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6\\.666667,[\\s\\S]*?#EXT-X-DISCONTINUITY","25.1"]}
 * 内置规则整理自 GitHub 上公开的 TVBox 配置（qist/tvbox、guxiangbin/tvbox2、yeyinly/TVBoxSE 等）的 rules 段；
 * 导入 TVBox 配置或在设置里填「去广告规则地址」后，会和内置规则合并（同名的以导入的为准）。
 */
object AdRules {
    data class Rule(val name: String, val hosts: List<String>, val regex: List<String>)

    const val BUILTIN = """[
{"name":"暴风","hosts":["bfzy","bfbfvip","bfengbf"],"regex":["#EXTINF.*?\\s+.*?adjump.*?\\.ts\\s+","#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:3,[\\s\\S]*?#EXT-X-DISCONTINUITY"]},
{"name":"量子","hosts":["vip.lz","hd.lz",".cdnlz","v.cdnlz","lzcdn","vip1.lz"],"regex":["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6\\.433333,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:7\\.166667,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:4\\.066667,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6\\.666667,[\\s\\S]*?#EXT-X-DISCONTINUITY","18.5333","17.19"]},
{"name":"非凡","hosts":["vip.ffzy","hd.ffzy","super.ffzy","svipsvip.ffzy","ffzy-play"],"regex":["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6\\.400000,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:6\\.666667,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:7\\.400000,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXTINF.*?\\s+.*?1170(20|32).*?\\.ts\\s+","#EXTINF.*?\\s+.*?116977.*?\\.ts\\s+","#EXTINF.*?\\s+.*?1171057.*?\\.ts\\s+","#EXTINF.*?\\s+.*?6d7b077.*?\\.ts\\s+","#EXTINF.*?\\s+.*?6718a403.*?\\.ts\\s+","20.52","25.1","17.99","14.45"]},
{"name":"索尼","hosts":["suonizy"],"regex":["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:1\\.000000,[\\s\\S]*?#EXT-X-DISCONTINUITY","#EXTINF.*?\\s+.*?p1ayer.*?\\.ts\\s+","#EXTINF.*?\\s+.*?\\/video\\/original.*?\\.ts\\s+","15.1666","15.2666"]},
{"name":"海外看","hosts":["haiwaikan"],"regex":["8.16","8.1748","10.0099","10.3333","10.85","12.33","16.0599"]},
{"name":"星星","hosts":["aws.ulivetv.net"],"regex":["#EXT-X-DISCONTINUITY\\r*\\n*#EXTINF:8,[\\s\\S]*?#EXT-X-DISCONTINUITY"]}
]"""

    /** 导入的规则（JSON 数组文本），App 启动时由 Store 设置 */
    @Volatile var imported: String = ""

    @Volatile private var cacheKey: String? = null
    @Volatile private var cache: List<Rule> = emptyList()

    fun all(): List<Rule> {
        val key = imported
        if (key == cacheKey) return cache
        val map = LinkedHashMap<String, Rule>()
        (parse(BUILTIN) + parse(key)).forEach { map[it.name.ifBlank { it.hosts.joinToString() }] = it }
        cache = map.values.toList(); cacheKey = key
        return cache
    }

    /** 播放地址命中的规则里的全部 regex */
    fun forUrl(url: String): List<String> {
        if (url.isBlank()) return emptyList()
        val u = url.lowercase()
        return all().filter { r -> r.hosts.any { h -> h.trim('*', ' ').lowercase().let { it.isNotEmpty() && u.contains(it) } } }.flatMap { it.regex }.distinct()
    }

    fun parse(text: String): List<Rule> = runCatching {
        val t = text.trim()
        if (t.isEmpty()) return emptyList()
        val arr = if (t.startsWith("[")) JSONArray(t) else JSONObject(t).optJSONArray("rules") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val hosts = strings(o.optJSONArray("hosts")) + listOfNotNull(o.optString("host").takeIf { it.isNotBlank() })
            val regex = strings(o.optJSONArray("regex"))
            // 只要去广告规则（含 #EXT 标签或纯数字），嗅探/代理类规则跳过
            val ad = regex.filter { r -> r.contains("#EXT") || r.toDoubleOrNull()?.let { it != 0.0 } == true }
            if (hosts.isEmpty() || ad.isEmpty()) null else Rule(o.optString("name"), hosts, ad)
        }
    }.getOrDefault(emptyList())

    fun toJson(list: List<Rule>): String = JSONArray().apply {
        list.forEach { r -> put(JSONObject().put("name", r.name).put("hosts", JSONArray(r.hosts)).put("regex", JSONArray(r.regex))) }
    }.toString()

    private fun strings(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
}
