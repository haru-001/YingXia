package com.ggaag.filmbox.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * 备份 / 恢复：片源、收藏、观看记录、播放进度、看过的集、跳片头片尾、各项设置、片源健康分。
 * 私密空间的数据不进备份（只在本机）。WebDAV 密码本身也不进备份。
 * 支持导出成文件，或上传到 WebDAV（坚果云、NAS 等）。
 */
object Backup {
    private val PREFS = listOf("filmbox", "positions", "watched", "source_health", "danmaku")
    private val SKIP = setOf("dav_pass")
    private const val FILE = "filmbox-backup.json"

    fun export(ctx: Context): String {
        Store.flushHistory()
        val root = JSONObject().put("app", "filmbox").put("v", 1).put("time", System.currentTimeMillis())
        val prefs = JSONObject()
        PREFS.forEach { name ->
            val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            if (sp.all.isEmpty()) return@forEach
            val o = JSONObject()
            sp.all.forEach { (k, v) ->
                if (k in SKIP) return@forEach
                o.put(k, when (v) {
                    is Boolean -> JSONObject().put("t", "b").put("v", v)
                    is Int -> JSONObject().put("t", "i").put("v", v)
                    is Long -> JSONObject().put("t", "l").put("v", v)
                    is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                    is String -> JSONObject().put("t", "s").put("v", v)
                    is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray(v.map { it.toString() }))
                    else -> return@forEach
                })
            }
            prefs.put(name, o)
        }
        // 记录和收藏在数据库里，按旧版的键名放进 filmbox 一节，新旧版本互相能导入
        val main = prefs.optJSONObject("filmbox") ?: JSONObject().also { prefs.put("filmbox", it) }
        main.put("history", JSONObject().put("t", "s").put("v", Store.historyJson()))
        main.put("favs", JSONObject().put("t", "s").put("v", Store.favsJson()))
        return root.put("prefs", prefs).toString()
    }

    /** 导入：merge=true 时只覆盖备份里有的键 */
    fun import(ctx: Context, text: String): Int {
        val root = JSONObject(text)
        require(root.optString("app") == "filmbox") { "不是影匣的备份文件" }
        val prefs = root.getJSONObject("prefs")
        var n = 0
        prefs.keys().forEach { name ->
            if (name !in PREFS) return@forEach
            val o = prefs.getJSONObject(name)
            val ed: SharedPreferences.Editor = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
            o.keys().forEach { k ->
                if (k in SKIP) return@forEach
                val e = o.getJSONObject(k)
                when (e.optString("t")) {
                    "b" -> ed.putBoolean(k, e.getBoolean("v"))
                    "i" -> ed.putInt(k, e.getInt("v"))
                    "l" -> ed.putLong(k, e.getLong("v"))
                    "f" -> ed.putFloat(k, e.getDouble("v").toFloat())
                    "s" -> ed.putString(k, e.getString("v"))
                    "ss" -> ed.putStringSet(k, e.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() })
                }
                n++
            }
            ed.commit()
        }
        Store.reload()
        SourceHealth.init(ctx)
        return n
    }

    private fun davUrl(): String {
        val base = Store.davUrl.trim()
        require(base.startsWith("http")) { "先填写 WebDAV 地址" }
        return if (base.endsWith("/")) base + FILE else "$base/$FILE"
    }
    private fun Request.Builder.auth() = apply { if (Store.davUser.isNotBlank()) header("Authorization", Credentials.basic(Store.davUser, Store.davPass)) }

    suspend fun davUpload(ctx: Context) = withContext(Dispatchers.IO) {
        val body = export(ctx).toRequestBody("application/json".toMediaType())
        Net.strictClient.newCall(Request.Builder().url(davUrl()).auth().put(body).build()).execute().use { r ->
            check(r.isSuccessful) { "上传失败 HTTP ${r.code}" + if (r.code == 409) "（目录不存在，请先在网盘里建好）" else "" }
        }
    }

    suspend fun davDownload(ctx: Context): Int = withContext(Dispatchers.IO) {
        val text = Net.strictClient.newCall(Request.Builder().url(davUrl()).auth().get().build()).execute().use { r ->
            check(r.isSuccessful) { if (r.code == 404) "网盘里还没有备份" else "下载失败 HTTP ${r.code}" }
            r.body!!.string()
        }
        import(ctx, text)
    }
}
