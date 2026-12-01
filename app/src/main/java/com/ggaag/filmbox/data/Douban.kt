package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** 豆瓣热门（热搜榜）+ 搜索联想。只用来给搜索框出词，不涉及播放。 */
object Douban {
    data class Hot(val title: String, val info: String, val rate: String, val cover: String = "")
    data class Suggest(val title: String, val year: String, val sub: String, val episode: String)

    private const val UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"
    private fun req(url: String) = Request.Builder().url(url).header("User-Agent", UA).header("Referer", "https://movie.douban.com/").build()
    private val cache = HashMap<String, Pair<Long, List<Hot>>>()
    fun clearCache() = synchronized(cache) { cache.clear() }

    /** type: tv / movie */
    suspend fun hot(type: String): List<Hot> = withContext(Dispatchers.IO) {
        cache[type]?.takeIf { System.currentTimeMillis() - it.first < 30 * 60_000 }?.let { return@withContext it.second }
        val tag = URLEncoder.encode("热门", "UTF-8")
        val body = Net.strictClient.newCall(req("https://movie.douban.com/j/search_subjects?type=$type&tag=$tag&page_limit=30&page_start=0")).execute().use { it.body!!.string() }
        val a = JSONObject(body).optJSONArray("subjects") ?: JSONArray()
        (0 until a.length()).map { a.getJSONObject(it) }.map { Hot(it.optString("title"), it.optString("episodes_info"), it.optString("rate"), it.optString("cover")) }
            .filter { it.title.isNotBlank() }.also { cache[type] = System.currentTimeMillis() to it }
    }

    suspend fun suggest(q: String): List<Suggest> = withContext(Dispatchers.IO) {
        val body = Net.strictClient.newCall(req("https://movie.douban.com/j/subject_suggest?q=" + URLEncoder.encode(q, "UTF-8"))).execute().use { it.body!!.string() }
        val a = JSONArray(body)
        (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("type") == "movie" || it.has("episode") }
            .map { Suggest(it.optString("title"), it.optString("year"), it.optString("sub_title"), it.optString("episode")) }.filter { it.title.isNotBlank() }
    }
}
