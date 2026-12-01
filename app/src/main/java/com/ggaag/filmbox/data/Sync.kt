package com.ggaag.filmbox.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 多设备自动同步（5.0.0）：观看记录、播放进度、收藏、收藏夹分组，通过 WebDAV 上的 filmbox-sync.json 合并。
 *  - 和「备份」是两个文件，互不影响；设置不同步（每台设备可以不一样）
 *  - 合并规则：同一部片取最新的那条记录；删掉的记录 / 收藏留「墓碑」，比墓碑早的不会被合并回来；进度本机没有才用远端的
 *  - 什么时候同步：打开 App、切到后台、每 6 小时一次（联网时），以及设置里手动点
 */
object Sync {
    private const val FILE = "filmbox-sync.json"
    private val lock = Mutex()

    private fun url(): String {
        val base = Store.davUrl.trim()
        require(base.startsWith("http")) { "先填写 WebDAV 地址" }
        return if (base.endsWith("/")) base + FILE else "$base/$FILE"
    }
    private fun Request.Builder.auth() = apply { if (Store.davUser.isNotBlank()) header("Authorization", Credentials.basic(Store.davUser, Store.davPass)) }

    data class Snapshot(val history: List<HistoryItem>, val favs: List<FavItem>, val tombs: Map<String, Long>, val positions: Map<String, Long>, val folders: Map<String, String>)

    fun local(): Snapshot {
        Store.flushHistory()
        val t = Store.tombs()
        return Snapshot(Store.history.value, Store.favs.value, t.keys().asSequence().associateWith { t.getLong(it) }, Store.positionsRaw(), Store.folders.value)
    }

    fun toJson(s: Snapshot): String = JSONObject().put("app", "filmbox-sync").put("v", 1).put("time", System.currentTimeMillis())
        .put("history", JSONArray().apply { s.history.forEach { put(it.toJson()) } })
        .put("favs", JSONArray().apply { s.favs.forEach { put(it.toJson()) } })
        .put("tombs", JSONObject(s.tombs as Map<*, *>))
        .put("pos", JSONObject(s.positions as Map<*, *>))
        .put("folders", JSONObject(s.folders as Map<*, *>)).toString()

    fun fromJson(text: String): Snapshot {
        val o = JSONObject(text)
        require(o.optString("app") == "filmbox-sync") { "不是影匣的同步文件" }
        fun <T> arr(k: String, f: (JSONObject) -> T) = o.optJSONArray(k)?.let { a -> (0 until a.length()).map { f(a.getJSONObject(it)) } } ?: emptyList()
        fun obj(k: String) = o.optJSONObject(k) ?: JSONObject()
        val t = obj("tombs"); val p = obj("pos"); val f = obj("folders")
        return Snapshot(arr("history") { HistoryItem.fromJson(it) }, arr("favs") { FavItem.fromJson(it) },
            t.keys().asSequence().associateWith { t.getLong(it) }, p.keys().asSequence().associateWith { p.getLong(it) }, f.keys().asSequence().associateWith { f.getString(it) })
    }

    /** 纯合并逻辑（单元测试直接测这里） */
    fun merge(a: Snapshot, b: Snapshot): Snapshot {
        val tombs = HashMap(a.tombs); b.tombs.forEach { (k, v) -> if (v > (tombs[k] ?: 0)) tombs[k] = v }
        val hist = (a.history + b.history).groupBy { it.siteKey + "|" + it.vodId }
            .mapNotNull { (k, l) -> l.maxByOrNull { it.time }?.takeIf { it.time > (tombs["h|$k"] ?: 0) } }
            .sortedByDescending { it.time }.take(300)
        val favs = (a.favs + b.favs).groupBy { it.key }
            .mapNotNull { (k, l) ->
                // 收藏的 time 是加入时间；「有更新」任意一边有就保留
                val f = l.maxByOrNull { it.time }!!.let { m -> m.copy(updated = l.any { it.updated }, epCount = l.maxOf { it.epCount }) }
                f.takeIf { it.time > (tombs["f|$k"] ?: 0) }
            }.sortedByDescending { it.time }
        val pos = HashMap(b.positions); pos.putAll(a.positions)          // 本机优先
        val folders = HashMap(b.folders); folders.putAll(a.folders)
        return Snapshot(hist, favs, tombs, pos, folders.filterKeys { k -> favs.any { it.key == k } })
    }

    /** 下载 → 合并 → 写回本机 → 上传。返回合并后记录数 + 收藏数 */
    suspend fun run(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        lock.withLock {
            val remote = Net.strictClient.newCall(Request.Builder().url(url()).auth().get().build()).execute().use { r ->
                when {
                    r.code == 404 -> null
                    r.isSuccessful -> runCatching { fromJson(r.body!!.string()) }.getOrNull()
                    else -> throw RuntimeException("下载同步文件失败 HTTP ${r.code}")
                }
            }
            val mine = local()
            val m = if (remote == null) mine else merge(mine, remote)
            withContext(Dispatchers.Main) {
                if (m.history != mine.history) Store.replaceHistory(m.history)
                if (m.favs != mine.favs) Store.replaceFavs(m.favs)
                if (m.folders != mine.folders) Store.replaceFolders(m.folders)
            }
            Store.saveTombs(JSONObject(m.tombs as Map<*, *>))
            Store.putPositionsRaw(m.positions.filterKeys { it !in mine.positions })
            Net.strictClient.newCall(Request.Builder().url(url()).auth().put(toJson(m).toRequestBody("application/json".toMediaType())).build()).execute().use { r ->
                check(r.isSuccessful) { "上传同步文件失败 HTTP ${r.code}" + if (r.code == 409) "（目录不存在，请先在网盘里建好）" else "" }
            }
            Store.davLastSync = System.currentTimeMillis()
            m.history.size to m.favs.size
        }
    }

    /** 打开 / 切后台时调用：开了自动同步、填了地址、离上次超过 2 分钟才跑，失败不打扰 */
    suspend fun auto(minGapMs: Long = 2 * 60_000) {
        if (!Store.davAutoSync || !Store.davUrl.startsWith("http")) return
        if (System.currentTimeMillis() - Store.davLastSync < minGapMs) return
        runCatching { run() }
    }
}

class SyncWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result { Sync.auto(); return Result.success() }
    companion object {
        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (!Store.davAutoSync) { wm.cancelUniqueWork("sync"); return }
            val req = PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            wm.enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
