package com.ggaag.filmbox.data

import org.json.JSONArray
import org.json.JSONObject

/** 片源（与 TBox / 番剧站 sources.json 同格式：key/name/api/headers/parser/disabled） */
data class Source(
    val key: String,
    val name: String,
    val api: String,
    val headers: Map<String, String> = emptyMap(),
    val parser: String = "",
    val disabled: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key); put("name", name); put("api", api)
        put("headers", JSONObject(headers as Map<*, *>))
        put("parser", parser)
        if (disabled) put("disabled", true)
    }

    companion object {
        fun fromJson(o: JSONObject): Source? {
            val api = o.optString("api").trim()
            if (api.isEmpty()) return null
            val h = mutableMapOf<String, String>()
            o.optJSONObject("headers")?.let { ho -> ho.keys().forEach { k -> h[k] = ho.optString(k) } }
            val name = o.optString("name").ifBlank { api.substringAfter("://").substringBefore('/') }
            val key = o.optString("key").ifBlank { name.hashCode().toUInt().toString(16) }
            return Source(key, name, api, h, o.optString("parser"), o.optBoolean("disabled"))
        }

        /** 兼容：纯数组 / {sites:[...]} / {list:[...]} / TVBox 的 {sites:[{key,name,api,type}]} */
        fun parseList(text: String): List<Source> {
            val t = text.trim()
            val arr: JSONArray = when {
                t.startsWith("[") -> JSONArray(t)
                t.startsWith("{") -> {
                    val o = JSONObject(t)
                    o.optJSONArray("sites") ?: o.optJSONArray("list") ?: o.optJSONArray("sources") ?: JSONArray().put(o)
                }
                else -> JSONArray()
            }
            val out = mutableListOf<Source>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                // TVBox 的 type 0/1 是 CMS（xml/json），3 是爬虫 jar，不支持
                if (o.has("type") && o.optInt("type") == 3) continue
                val api = o.optString("api")
                if (!api.startsWith("http")) continue
                fromJson(o)?.let { out += it }
            }
            return out
        }
    }
}

data class Category(val id: String, val name: String)

data class Vod(
    val id: String,
    val name: String,
    val pic: String = "",
    val remarks: String = "",
    val typeName: String = "",
    val year: String = "",
    val area: String = "",
    val actor: String = "",
    val director: String = "",
    val content: String = "",
    val playFrom: String = "",
    val playUrl: String = "",
    val siteKey: String = "",
    val siteName: String = "",
)

data class Episode(val name: String, val url: String)
data class PlayLine(val from: String, val episodes: List<Episode>)

data class PageResult(val list: List<Vod>, val page: Int, val pageCount: Int, val error: String = "")

@androidx.room.Entity(tableName = "history", primaryKeys = ["siteKey", "vodId"])
data class HistoryItem(
    val siteKey: String, val vodId: String, val name: String, val pic: String,
    val line: Int, val ep: Int, val epName: String, val position: Long, val duration: Long, val time: Long,
) {
    fun toJson() = JSONObject().apply {
        put("s", siteKey); put("v", vodId); put("n", name); put("p", pic); put("l", line); put("e", ep)
        put("en", epName); put("pos", position); put("dur", duration); put("t", time)
    }
    companion object {
        fun fromJson(o: JSONObject) = HistoryItem(
            o.optString("s"), o.optString("v"), o.optString("n"), o.optString("p"), o.optInt("l"), o.optInt("e"),
            o.optString("en"), o.optLong("pos"), o.optLong("dur"), o.optLong("t")
        )
    }
}

@androidx.room.Entity(tableName = "favs", primaryKeys = ["siteKey", "vodId"])
data class FavItem(val siteKey: String, val vodId: String, val name: String, val pic: String, val remarks: String, val time: Long,
                   val epCount: Int = -1, val updated: Boolean = false) {
    val key get() = "$siteKey|$vodId"
    fun toJson() = JSONObject().apply { put("s", siteKey); put("v", vodId); put("n", name); put("p", pic); put("r", remarks); put("t", time); put("ec", epCount); put("u", updated) }
    companion object {
        fun fromJson(o: JSONObject) = FavItem(o.optString("s"), o.optString("v"), o.optString("n"), o.optString("p"), o.optString("r"), o.optLong("t"),
            o.optInt("ec", -1), o.optBoolean("u"))
    }
}
