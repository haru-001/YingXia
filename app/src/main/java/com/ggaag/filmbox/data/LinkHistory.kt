package com.ggaag.filmbox.data

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 5.6.0：链接解析记录。成功解析一次记一条，同一链接只留最新一条，最多 Store.linkHistoryMax 条（默认 10，0 = 不保存） */
object LinkHistory {
    data class Entry(val url: String, val label: String, val title: String, val cover: String = "", val author: String = "", val kind: String = "", val time: Long = System.currentTimeMillis())

    val ver = MutableStateFlow(0)
    val MAX_CHOICES = listOf(10, 20, 50, 100, 0)

    private val urlRe = Regex("""https?://[^\s，。、"'<>]+""")
    /** 分享文案里取第一个链接；没有就原样（BV 号之类） */
    fun keyOf(text: String) = urlRe.find(text)?.value?.trimEnd('/', ')', '）') ?: text.trim().take(200)

    fun list(): List<Entry> = runCatching { parse(Store.linkHistoryJson) }.getOrDefault(emptyList())

    fun add(e: Entry) {
        val max = Store.linkHistoryMax
        if (max <= 0) return
        Store.linkHistoryJson = dump(merge(list(), e, max)); ver.value++
    }
    fun remove(url: String) { Store.linkHistoryJson = dump(list().filterNot { it.url == url }); ver.value++ }
    fun clear() { Store.linkHistoryJson = "[]"; ver.value++ }
    fun setMax(n: Int) { Store.linkHistoryMax = n; Store.linkHistoryJson = dump(if (n <= 0) emptyList() else list().take(n)); ver.value++ }

    // ---- 纯函数，单测用
    fun merge(old: List<Entry>, e: Entry, max: Int): List<Entry> = (listOf(e) + old.filterNot { it.url == e.url }).take(max.coerceAtLeast(0))
    fun dump(l: List<Entry>): String = JSONArray().also { a -> l.forEach { e ->
        a.put(JSONObject().put("url", e.url).put("label", e.label).put("title", e.title).put("cover", e.cover).put("author", e.author).put("kind", e.kind).put("time", e.time)) } }.toString()
    fun parse(s: String): List<Entry> { val a = JSONArray(s); return (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { o ->
        Entry(o.optString("url"), o.optString("label"), o.optString("title"), o.optString("cover"), o.optString("author"), o.optString("kind"), o.optLong("time")) }?.takeIf { it.url.isNotBlank() } } }
}
