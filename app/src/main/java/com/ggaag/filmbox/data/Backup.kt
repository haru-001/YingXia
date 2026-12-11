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
    /** 5.8.0：只属于这台设备、不该跟着备份走的（配对的设备、迁移标记） */
    private val LOCAL_ONLY = setOf("pair_peers", "lan_remote")

    /** 已经不用的旧设置：儿童模式（5.3.0 删除）的 kids_*；迁移标记 */
    fun obsolete(key: String) = key.startsWith("kids_") || key == "kids" || key.startsWith("mig_")

    /** 导出 / 导入时要不要这一项 */
    fun keep(key: String) = key !in SKIP && key !in LOCAL_ONLY && !obsolete(key)
    private const val FILE = "filmbox-backup.json"

    fun export(ctx: Context): String {
        Store.flushHistory()
        // v2（5.8.0）：格式和 v1 一样，只是不再带旧的儿童模式设置和本机配对信息；旧版本导入 v2 不受影响
        val root = JSONObject().put("app", "filmbox").put("v", 2).put("time", System.currentTimeMillis())
        val prefs = JSONObject()
        PREFS.forEach { name ->
            val sp = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
            if (sp.all.isEmpty()) return@forEach
            val o = JSONObject()
            sp.all.forEach { (k, v) ->
                if (!keep(k)) return@forEach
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
                if (!keep(k)) return@forEach   // 旧备份里的 kids_* 等不再导入
                val e = o.optJSONObject(k) ?: return@forEach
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
        runCatching { Shorts.initSources() }
        return n
    }

    private fun davUrl(): String {
        val base = Store.davUrl.trim()
        require(base.startsWith("http")) { "先填写 WebDAV 地址" }
        return if (base.endsWith("/")) base + FILE else "$base/$FILE"
    }
    private fun Request.Builder.auth() = apply { if (Store.davUser.isNotBlank()) header("Authorization", Credentials.basic(Store.davUser, Store.davPass)) }

    /**
     * 5.8.0 WebDAV 傻瓜化：「测试并保存」——账号密码对不对、目录在不在，不在就自动建（MKCOL），
     * 不用再先去网盘里手动建目录。返回给用户看的结果。
     */
    suspend fun davTest(): String = withContext(Dispatchers.IO) {
        val base = Store.davUrl.trim().let { if (it.endsWith("/")) it else "$it/" }
        require(base.startsWith("http")) { "目录地址要以 http 开头" }
        val mk = Request.Builder().url(base).auth().method("MKCOL", null).build()
        Net.strictClient.newCall(mk).execute().use { r ->
            when (r.code) {
                201 -> "连接成功，已在网盘里建好目录"
                405, 301, 302 -> "连接成功"            // 405 = 目录已存在
                401, 403 -> error("账号或密码不对（坚果云要用「第三方应用密码」，不是登录密码）")
                409 -> error("上一级目录不存在，换个地址，比如 …/dav/影匣/")
                else -> if (r.isSuccessful) "连接成功" else error("连不上：HTTP ${r.code}")
            }
        }
    }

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
