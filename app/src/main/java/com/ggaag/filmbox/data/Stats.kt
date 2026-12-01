package com.ggaag.filmbox.data

import org.json.JSONObject
import java.time.LocalDate

/**
 * 观看统计（5.0.0）：只在本机记，不上传。
 *  - 每天看了多少秒、按类型（国产剧 / 动漫 / 电影…）分多少
 *  - 每年每部片看了多少秒（年度最爱）
 * 播放中每 0.5 秒 tick 一次，内存里攒着，30 秒或切后台写一次 prefs。保留 400 天。
 */
object Stats {
    private const val KEY_DAY = "stats_day"   // { "2026-12-01": { "s": 秒, "t": { 类型: 秒 } } }
    private const val KEY_YEAR = "stats_year" // { "2026": { 片名: 秒 } }
    private var pendMs = 0L
    private val pendType = HashMap<String, Long>()
    private val pendShow = HashMap<String, Long>()
    private var lastFlush = 0L

    @Synchronized fun tick(ms: Long, type: String, show: String) {
        pendMs += ms
        val t = type.ifBlank { "其它" }; pendType[t] = (pendType[t] ?: 0) + ms
        if (show.isNotBlank()) pendShow[show] = (pendShow[show] ?: 0) + ms
        if (System.currentTimeMillis() - lastFlush > 30_000) flush()
    }

    @Synchronized fun flush() {
        lastFlush = System.currentTimeMillis()
        if (pendMs < 1000) return
        runCatching {
            val sp = Store.prefs()
            val today = LocalDate.now().toString()
            val days = JSONObject(sp.getString(KEY_DAY, "{}")!!)
            val d = days.optJSONObject(today) ?: JSONObject().also { days.put(today, it) }
            d.put("s", d.optLong("s") + pendMs / 1000)
            val types = d.optJSONObject("t") ?: JSONObject().also { d.put("t", it) }
            pendType.forEach { (k, v) -> types.put(k, types.optLong(k) + v / 1000) }
            val cut = LocalDate.now().minusDays(400).toString()
            days.keys().asSequence().toList().filter { it < cut }.forEach { days.remove(it) }
            val years = JSONObject(sp.getString(KEY_YEAR, "{}")!!)
            val y = years.optJSONObject(today.take(4)) ?: JSONObject().also { years.put(today.take(4), it) }
            pendShow.forEach { (k, v) -> y.put(k, y.optLong(k) + v / 1000) }
            sp.edit().putString(KEY_DAY, days.toString()).putString(KEY_YEAR, years.toString()).apply()
        }
        pendMs = 0; pendType.clear(); pendShow.clear()
    }

    data class Day(val date: LocalDate, val sec: Long, val types: Map<String, Long>)

    fun days(n: Int): List<Day> {
        flush()
        val o = runCatching { JSONObject(Store.prefs().getString(KEY_DAY, "{}")!!) }.getOrDefault(JSONObject())
        return (n - 1 downTo 0).map { LocalDate.now().minusDays(it.toLong()) }.map { d ->
            val j = o.optJSONObject(d.toString())
            Day(d, j?.optLong("s") ?: 0, j?.optJSONObject("t")?.let { t -> t.keys().asSequence().associateWith { t.getLong(it) } } ?: emptyMap())
        }
    }

    /** 今年每部片的时长，从多到少 */
    fun topShows(year: Int = LocalDate.now().year, n: Int = 10): List<Pair<String, Long>> {
        val o = runCatching { JSONObject(Store.prefs().getString(KEY_YEAR, "{}")!!).optJSONObject(year.toString()) }.getOrNull() ?: return emptyList()
        return o.keys().asSequence().map { it to o.getLong(it) }.sortedByDescending { it.second }.take(n).toList()
    }

    fun fmt(sec: Long): String = when {
        sec >= 3600 -> "${sec / 3600} 小时 ${sec % 3600 / 60} 分"
        sec >= 60 -> "${sec / 60} 分钟"
        else -> "$sec 秒"
    }
}
