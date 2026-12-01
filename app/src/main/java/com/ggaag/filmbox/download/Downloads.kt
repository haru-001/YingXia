package com.ggaag.filmbox.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Environment
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ggaag.filmbox.MainActivity
import com.ggaag.filmbox.R
import com.ggaag.filmbox.data.Net
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

enum class DlStatus(val label: String) { WAITING("等待中"), RUNNING("下载中"), PAUSED("已暂停"), DONE("已完成"), FAILED("失败") }

/** 下载来源：哪个片源、哪部剧、哪条线路、第几集。用来回到详情页继续下载、把同一部剧折叠在一起、播放时接上在线剧集 */
data class DlMeta(
    val siteKey: String, val siteName: String, val vodId: String, val vodName: String, val pic: String,
    val line: Int, val lineName: String, val ep: Int, val epName: String, val epUrl: String,
) {
    val group get() = "$siteKey|$vodId"
    fun toJson() = JSONObject().apply {
        put("sk", siteKey); put("sn", siteName); put("vi", vodId); put("vn", vodName); put("pic", pic)
        put("l", line); put("ln", lineName); put("ep", ep); put("en", epName); put("eu", epUrl)
    }
    companion object {
        fun fromJson(o: JSONObject?) = o?.let {
            DlMeta(it.optString("sk"), it.optString("sn"), it.optString("vi"), it.optString("vn"), it.optString("pic"),
                it.optInt("l"), it.optString("ln"), it.optInt("ep"), it.optString("en"), it.optString("eu"))
        }
    }
}

data class DlTask(
    val id: String, val title: String, val url: String, val headers: Map<String, String>,
    val status: DlStatus = DlStatus.WAITING, val progress: Float = 0f, val bytes: Long = 0, val speed: Long = 0,
    val file: String = "", val error: String = "", val created: Long = System.currentTimeMillis(), val toVault: Boolean = false,
    val meta: DlMeta? = null,
) {
    val group get() = meta?.group ?: ("t|" + title.substringBeforeLast(' ', title).trim())
    val groupName get() = meta?.vodName ?: title.substringBeforeLast(' ', title).trim()
    fun toJson() = JSONObject().apply {
        put("id", id); put("title", title); put("url", url); put("h", JSONObject(headers as Map<*, *>)); put("st", status.name)
        put("p", progress.toDouble()); put("b", bytes); put("f", file); put("e", error); put("c", created); put("v", toVault)
        meta?.let { put("m", it.toJson()) }
    }
    companion object {
        fun fromJson(o: JSONObject): DlTask {
            val h = mutableMapOf<String, String>(); o.optJSONObject("h")?.let { j -> j.keys().forEach { h[it] = j.optString(it) } }
            var st = runCatching { DlStatus.valueOf(o.optString("st")) }.getOrDefault(DlStatus.PAUSED)
            if (st == DlStatus.RUNNING || st == DlStatus.WAITING) st = DlStatus.PAUSED
            return DlTask(o.getString("id"), o.optString("title"), o.optString("url"), h, st, o.optDouble("p", 0.0).toFloat(), o.optLong("b"), 0,
                o.optString("f"), o.optString("e"), o.optLong("c"), o.optBoolean("v"), DlMeta.fromJson(o.optJSONObject("m")))
        }
    }
}

/**
 * 下载：MP4 断点续传；M3U8 多线程下分片（自动选最高码率、AES-128 解密、fMP4 的 EXT-X-MAP、跳过插播广告段），
 * 下完合并成一个文件，可直接播放或移入加密库。下载目录在 App 自己的外部存储，不需要存储权限。
 */
object Downloads {
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = HashMap<String, Job>()
    private val _tasks = MutableStateFlow<List<DlTask>>(emptyList())
    val tasks: StateFlow<List<DlTask>> = _tasks
    var onFinished: ((DlTask) -> Unit)? = null
    private const val MAX_PARALLEL = 2

    val dir: File get() = File(app.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: app.filesDir, "YingXia").apply { mkdirs(); File(this, ".nomedia").let { if (!it.exists()) it.createNewFile() } }
    private val store get() = File(app.filesDir, "downloads.json")

    fun init(ctx: Context) {
        app = ctx.applicationContext
        // 5.0.0：任务列表放后台读，不拖慢冷启动；增删改前等它读完
        Thread({
            try { _tasks.value = runCatching { JSONArray(store.readText()).let { a -> (0 until a.length()).map { DlTask.fromJson(a.getJSONObject(it)) } } }.getOrDefault(emptyList()) }
            finally { loaded.countDown() }
            scope.launch { com.ggaag.filmbox.vault.Vault.unlocked.collect { moveDoneToVault() } }
        }, "dl-init").start()
    }

    private val loaded = java.util.concurrent.CountDownLatch(1)
    private fun awaitLoaded() { if (loaded.count > 0) runCatching { loaded.await(10, java.util.concurrent.TimeUnit.SECONDS) } }
    private val vaultBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    /** 把标了「移入私密空间」且已下载完的任务加密搬进去；私密空间上锁时什么都不做，等下次解锁 */
    private fun moveDoneToVault() {
        if (!com.ggaag.filmbox.vault.Vault.canSeal() || !vaultBusy.compareAndSet(false, true)) return
        scope.launch {
            try {
                val tried = HashSet<String>()
                while (com.ggaag.filmbox.vault.Vault.canSeal()) {
                    val t = _tasks.value.firstOrNull { it.toVault && it.status == DlStatus.DONE && it.id !in tried && File(it.file).exists() } ?: break
                    tried += t.id
                    val f = File(t.file)
                    runCatching { com.ggaag.filmbox.vault.Vault.import(android.net.Uri.fromFile(f), f.name, deleteSourceFile = f) }
                        .onSuccess { remove(t.id, true) }
                        .onFailure { e -> update(t.id, true) { it.copy(toVault = false, error = "移入私密空间失败：${e.message}") } }
                }
            } finally { vaultBusy.set(false) }
        }
    }

    @Synchronized private fun save() { awaitLoaded(); runCatching { store.writeText(JSONArray().apply { _tasks.value.forEach { put(it.toJson()) } }.toString()) } }

    private fun update(id: String, persist: Boolean = false, f: (DlTask) -> DlTask) {
        awaitLoaded()
        synchronized(this) { _tasks.value = _tasks.value.map { if (it.id == id) f(it) else it } }
        if (persist) save()
    }

    fun add(title: String, url: String, headers: Map<String, String>, toVault: Boolean = false, meta: DlMeta? = null) {
        awaitLoaded()
        val id = (title + url).hashCode().toUInt().toString(16) + System.currentTimeMillis().toString(36).takeLast(4)
        if (_tasks.value.any { it.status != DlStatus.FAILED && (it.url == url || (meta != null && it.meta?.group == meta.group && it.meta.epUrl == meta.epUrl)) }) return
        _tasks.value = _tasks.value.filterNot { it.status == DlStatus.FAILED && meta != null && it.meta?.group == meta.group && it.meta.epUrl == meta.epUrl }
        _tasks.value = listOf(DlTask(id, title, url, headers, toVault = toVault, meta = meta)) + _tasks.value
        save(); schedule()
    }

    fun pause(id: String) { jobs.remove(id)?.cancel(); update(id, true) { it.copy(status = DlStatus.PAUSED, speed = 0) }; schedule() }
    fun resume(id: String) { update(id, true) { it.copy(status = DlStatus.WAITING, error = "") }; schedule() }
    fun remove(id: String, deleteFile: Boolean = true) {
        awaitLoaded()
        jobs.remove(id)?.cancel()
        val t = _tasks.value.firstOrNull { it.id == id }
        if (deleteFile && t != null) { File(t.file).delete(); File(dir, ".tmp_$id").deleteRecursively(); File(dir, "$id.part").delete() }
        _tasks.value = _tasks.value.filter { it.id != id }; save(); schedule()
    }
    fun markMovedToVault(id: String) = remove(id, true)

    /** 这部剧这一集是否已下载完成（返回本地文件） */
    fun localFor(siteKey: String, vodId: String, epUrl: String): File? = _tasks.value.firstOrNull {
        it.status == DlStatus.DONE && it.meta?.siteKey == siteKey && it.meta.vodId == vodId && it.meta.epUrl == epUrl
    }?.let { File(it.file) }?.takeIf { it.exists() && it.length() > 0 }

    /** 某一集当前的下载状态（详情页标记用） */
    fun statusFor(siteKey: String, vodId: String, epUrl: String, list: List<DlTask> = _tasks.value): DlStatus? =
        list.firstOrNull { it.meta?.siteKey == siteKey && it.meta.vodId == vodId && it.meta.epUrl == epUrl }?.status

    /** 只在 Wi-Fi 下载时，当前网络是否允许 */
    private fun netAllowed(): Boolean {
        if (!com.ggaag.filmbox.data.Store.dlWifiOnly) return true
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return !cm.isActiveNetworkMetered
    }
    fun waitingForWifi() = !netAllowed() && _tasks.value.any { it.status == DlStatus.WAITING }
    private var netCb = false
    private fun watchNetwork() {
        if (netCb || android.os.Build.VERSION.SDK_INT < 24) return
        netCb = true
        runCatching {
            (app.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).registerDefaultNetworkCallback(object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(n: android.net.Network, c: android.net.NetworkCapabilities) {
                    // 切到流量：正在跑的退回等待，回到 Wi-Fi 自动继续（分片/断点都保留）
                    if (!netAllowed()) synchronized(this@Downloads) {
                        _tasks.value.filter { it.status == DlStatus.RUNNING }.forEach { t -> jobs.remove(t.id)?.cancel(); update(t.id, true) { it.copy(status = DlStatus.WAITING, speed = 0) } }
                    } else schedule()
                }
            })
        }
    }
    /** 设置改了以后调用 */
    fun recheck() = schedule()

    @Synchronized private fun schedule() {
        watchNetwork()
        if (!netAllowed()) return
        val running = _tasks.value.count { it.status == DlStatus.RUNNING }
        val waiting = _tasks.value.filter { it.status == DlStatus.WAITING }.reversed()
        waiting.take((MAX_PARALLEL - running).coerceAtLeast(0)).forEach { start(it) }
        val active = _tasks.value.any { it.status == DlStatus.RUNNING || it.status == DlStatus.WAITING }
        if (active) ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
    }

    private fun start(t: DlTask) {
        update(t.id) { it.copy(status = DlStatus.RUNNING) }
        jobs[t.id] = scope.launch {
            try {
                val out = if (isHls(t.url)) downloadHls(t) else downloadFile(t)
                update(t.id, true) { it.copy(status = DlStatus.DONE, progress = 1f, file = out.path, speed = 0) }
                _tasks.value.firstOrNull { it.id == t.id }?.let { done ->
                    if (done.toVault) moveDoneToVault()
                    withContext(Dispatchers.Main) { onFinished?.invoke(done) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                update(t.id, true) { it.copy(status = DlStatus.FAILED, error = e.message ?: "下载失败", speed = 0) }
            } finally {
                jobs.remove(t.id); schedule()
            }
        }
    }

    private fun isHls(u: String) = Regex("\\.m3u8(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)
    private fun safeName(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), "_").trim(' ', '.', '_').take(80).ifBlank { "video" }

    private fun req(url: String, h: Map<String, String>, range: Long = -1) = Request.Builder().url(url).apply {
        Net.headersOf(h).forEach { (k, v) -> header(k, v) }
        if (range > 0) header("Range", "bytes=$range-")
    }.build()

    // ---------------------------------------------------------------- 普通文件（断点续传）
    private suspend fun downloadFile(t: DlTask): File {
        val ext = Regex("\\.(mp4|mkv|flv|avi|mov|ts|webm|m4v|rmvb|wmv)(\\?|$)", RegexOption.IGNORE_CASE).find(t.url)?.groupValues?.get(1)?.lowercase() ?: "mp4"
        val part = File(dir, "${t.id}.part"); val out = File(dir, "${safeName(t.title)}_${t.id.take(4)}.$ext")
        var have = if (part.exists()) part.length() else 0L
        Net.client.newCall(req(t.url, t.headers, have)).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            if (r.code != 206) have = 0
            val body = r.body ?: throw RuntimeException("空响应")
            val total = if (body.contentLength() > 0) body.contentLength() + have else -1
            RandomAccessFile(part, "rw").use { raf ->
                raf.setLength(have); raf.seek(have)
                val buf = ByteArray(1 shl 16); val src = body.byteStream()
                var done = have; var lastT = System.currentTimeMillis(); var lastB = done
                while (true) {
                    if (!coroutineContext.isActive) return@use
                    val n = src.read(buf); if (n < 0) break
                    raf.write(buf, 0, n); done += n
                    val now = System.currentTimeMillis()
                    if (now - lastT > 700) {
                        val sp = (done - lastB) * 1000 / (now - lastT); lastT = now; lastB = done
                        update(t.id) { it.copy(progress = if (total > 0) done.toFloat() / total else 0f, bytes = done, speed = sp) }
                    }
                }
            }
        }
        coroutineContext.ensureActiveCompat()
        part.renameTo(out); return out
    }

    // ---------------------------------------------------------------- HLS
    private data class Seg(val url: String, val keyUrl: String?, val iv: ByteArray?, val seq: Long, val disc: Int)

    private suspend fun downloadHls(t: DlTask): File {
        var url = t.url
        var text = Net.getText(url, t.headers, 20)
        if (!text.contains("#EXTM3U")) throw RuntimeException("不是有效的 m3u8")
        // 主列表：选带宽最高的
        if (text.contains("#EXT-X-STREAM-INF")) {
            val lines = text.lines(); var best = -1L; var bestUrl: String? = null
            lines.forEachIndexed { i, l ->
                if (l.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    if (next != null && bw >= best) { best = bw; bestUrl = Net.absoluteUrl(next.trim(), url) }
                }
            }
            url = bestUrl ?: throw RuntimeException("主列表里没有子列表")
            text = Net.getText(url, t.headers, 20)
        }
        // 下载也去插播广告（和播放用同一套规则）
        if (com.ggaag.filmbox.data.Store.hlsAdFilter) runCatching { com.ggaag.filmbox.player.HlsAdFilter.filter(text, url) }.getOrNull()?.let { text = it.text }
        val segs = mutableListOf<Seg>(); var mapUrl: String? = null
        var keyUrl: String? = null; var iv: ByteArray? = null; var seq = 0L; var disc = 0
        text.lines().forEach { raw ->
            val l = raw.trim()
            when {
                l.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> seq = l.substringAfter(':').trim().toLongOrNull() ?: 0
                l.startsWith("#EXT-X-DISCONTINUITY") && !l.startsWith("#EXT-X-DISCONTINUITY-SEQUENCE") -> disc++
                l.startsWith("#EXT-X-MAP:") -> Regex("URI=\"([^\"]+)\"").find(l)?.let { mapUrl = Net.absoluteUrl(it.groupValues[1], url) }
                l.startsWith("#EXT-X-KEY:") -> {
                    val method = Regex("METHOD=([A-Z0-9-]+)").find(l)?.groupValues?.get(1)
                    if (method == null || method == "NONE") { keyUrl = null; iv = null }
                    else if (method == "AES-128") {
                        keyUrl = Regex("URI=\"([^\"]+)\"").find(l)?.groupValues?.get(1)?.let { Net.absoluteUrl(it, url) }
                        iv = Regex("IV=0[xX]([0-9a-fA-F]+)").find(l)?.groupValues?.get(1)?.let { hex -> hex.padStart(32, '0').chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
                    } else throw RuntimeException("不支持的加密方式 $method")
                }
                l.isNotEmpty() && !l.startsWith("#") -> { segs += Seg(Net.absoluteUrl(l, url), keyUrl, iv, seq, disc); seq++ }
            }
        }
        if (segs.isEmpty()) throw RuntimeException("播放列表没有分片")
        val clean = dropAdSegments(segs)

        val tmp = File(dir, ".tmp_${t.id}").apply { mkdirs() }
        val keys = HashMap<String, ByteArray>()
        clean.mapNotNull { it.keyUrl }.distinct().forEach { k -> keys[k] = Net.getBytes(k, t.headers) }
        mapUrl?.let { m -> val f = File(tmp, "init.mp4"); if (!f.exists()) f.writeBytes(Net.getBytes(m, t.headers)) }

        val sem = Semaphore(com.ggaag.filmbox.data.Store.downloadThreads.coerceIn(1, 16))
        var doneCount = clean.indices.count { File(tmp, "%05d.ts".format(it)).exists() }
        var bytes = tmp.listFiles()?.sumOf { it.length() } ?: 0L
        var lastT = System.currentTimeMillis(); var lastB = bytes
        withContext(Dispatchers.IO) {
            clean.mapIndexed { i, s ->
                async {
                    val f = File(tmp, "%05d.ts".format(i))
                    if (f.exists()) return@async
                    sem.withPermit {
                        var err: Exception? = null
                        for (attempt in 0 until 4) {
                            try {
                                var data = Net.getBytes(s.url, t.headers)
                                if (s.keyUrl != null) data = aesDecrypt(data, keys[s.keyUrl]!!, s.iv ?: seqIv(s.seq))
                                val p = File(tmp, "%05d.part".format(i)); p.writeBytes(data); p.renameTo(f)
                                err = null; break
                            } catch (e: Exception) { err = e; delay(800L * (attempt + 1)) }
                        }
                        if (err != null) throw RuntimeException("分片 ${i + 1} 下载失败：${err!!.message}")
                        synchronized(this@Downloads) {
                            doneCount++; bytes += f.length()
                            val now = System.currentTimeMillis()
                            if (now - lastT > 700) {
                                val sp = (bytes - lastB) * 1000 / (now - lastT); lastT = now; lastB = bytes
                                update(t.id) { it.copy(progress = doneCount.toFloat() / clean.size, bytes = bytes, speed = sp) }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        // 合并
        val ext = if (mapUrl != null) "mp4" else "ts"
        val out = File(dir, "${safeName(t.title)}_${t.id.take(4)}.$ext")
        out.outputStream().buffered(1 shl 17).use { os ->
            File(tmp, "init.mp4").takeIf { it.exists() }?.inputStream()?.use { it.copyTo(os) }
            clean.indices.forEach { i -> File(tmp, "%05d.ts".format(i)).inputStream().use { it.copyTo(os) } }
        }
        tmp.deleteRecursively()
        // TS 转封装成 MP4（不重编码）；失败就保留 TS
        if (ext == "ts" && com.ggaag.filmbox.data.Store.hlsToMp4) {
            update(t.id) { it.copy(progress = 1f, speed = 0, error = "正在转成 MP4…") }
            val mp4 = File(dir, out.nameWithoutExtension + ".mp4")
            if (withContext(Dispatchers.IO) { Remux.tsToMp4(out, mp4) }) { out.delete(); update(t.id) { it.copy(error = "") }; return mp4 }
            mp4.delete(); update(t.id) { it.copy(error = "") }
        }
        return out
    }

    /** 采集站常在正片中间插入几段广告（用 DISCONTINUITY 隔开、域名或路径和正片不同）。只在能明确判断时才去掉 */
    private fun dropAdSegments(segs: List<Seg>): List<Seg> {
        val groups = segs.groupBy { it.disc }
        if (groups.size < 2) return segs
        fun prefix(u: String) = u.substringBeforeLast('/')
        val main = segs.groupingBy { prefix(it.url) }.eachCount().maxByOrNull { it.value }?.key ?: return segs
        val kept = segs.filter { prefix(it.url) == main }
        return if (kept.size >= segs.size * 0.7) kept else segs
    }

    private fun seqIv(seq: Long) = ByteArray(16).also { b -> for (i in 0 until 8) b[15 - i] = (seq shr (8 * i)).toByte() }
    private fun aesDecrypt(d: ByteArray, k: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding"); c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv)); return c.doFinal(d)
    }

    private fun kotlin.coroutines.CoroutineContext.ensureActiveCompat() { if (!isActive) throw kotlinx.coroutines.CancellationException() }

    fun hasActive() = _tasks.value.any { it.status == DlStatus.RUNNING || it.status == DlStatus.WAITING }
}

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("dl", "下载", NotificationManager.IMPORTANCE_LOW))
        ServiceCompat.startForeground(this, 7, build("准备下载…", 0), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        scope.launch {
            while (true) {
                val list = Downloads.tasks.value.filter { it.status == DlStatus.RUNNING || it.status == DlStatus.WAITING }
                if (list.isEmpty() || (list.none { it.status == DlStatus.RUNNING } && Downloads.waitingForWifi())) { ServiceCompat.stopForeground(this@DownloadService, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf(); break }
                val avg = list.map { it.progress }.average().toFloat()
                val speed = list.sumOf { it.speed }
                nm.notify(7, build("${list.size} 个任务 · ${fmtSpeed(speed)}", (avg * 100).toInt()))
                delay(1000)
            }
        }
        return START_NOT_STICKY
    }

    private fun build(text: String, p: Int): Notification = NotificationCompat.Builder(this, "dl")
        .setSmallIcon(R.drawable.ic_stat_download).setContentTitle("FilmBox 正在下载").setContentText(text)
        .setProgress(100, p, false).setOngoing(true).setOnlyAlertOnce(true)
        .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()

    override fun onDestroy() { scope.coroutineContext[Job]?.cancel(); super.onDestroy() }

    companion object {
        fun fmtSpeed(b: Long) = when { b > 1 shl 20 -> "%.1f MB/s".format(b / 1048576.0); b > 1024 -> "${b / 1024} KB/s"; else -> "$b B/s" }
    }
}
