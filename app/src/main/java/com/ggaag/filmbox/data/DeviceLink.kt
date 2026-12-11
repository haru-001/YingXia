package com.ggaag.filmbox.data

import android.content.Context
import android.content.Intent
import android.os.Build
import com.ggaag.filmbox.BuildConfig
import com.ggaag.filmbox.cast.LanServer
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 5.8.0 多端互通：手机和电视（或两台手机）在同一个局域网里配对，然后可以
 *  - 进度接力：手机看到一半，点「到电视接着看」，电视从同一位置接着放（反过来也行）
 *  - 一键同步设置：片源、解析接口、去广告规则、短视频源，可选带上 WebDAV 账号和抖音解析服务器
 * 配对方式两种：
 *  1. 电视「我的 → 多设备」页显示二维码和 4 位配对码；手机在同一页点「找设备」，自动搜到局域网里的影匣，输配对码即可
 *  2. 手机用系统相机扫电视上的二维码，打开的网页里点「用影匣 App 连接」（filmbox://pair 链接）
 * 配对后双方都记住对方（地址 + 口令），口令只在局域网里用。
 */
object DeviceLink {
    data class Peer(val name: String, val host: String, val key: String, val tv: Boolean) {
        fun toJson(): JSONObject = JSONObject().put("n", name).put("h", host).put("k", key).put("tv", tv)
        companion object { fun fromJson(o: JSONObject) = Peer(o.optString("n"), o.optString("h"), o.optString("k"), o.optBoolean("tv")) }
    }

    val peers = MutableStateFlow<List<Peer>>(emptyList())

    fun init() { peers.value = parsePeers(Store.prefs().getString("pair_peers", "[]") ?: "[]") }

    fun parsePeers(s: String): List<Peer> = runCatching { JSONArray(s).let { a -> (0 until a.length()).map { Peer.fromJson(a.getJSONObject(it)) } } }
        .getOrDefault(emptyList()).filter { it.host.isNotBlank() && it.key.isNotBlank() }

    /** 同一地址或同名设备只留最新的一条，最多 8 台 */
    fun merge(list: List<Peer>, p: Peer): List<Peer> = (listOf(p) + list.filter { it.host != p.host && it.name != p.name }).take(8)

    fun save(p: Peer) {
        val n = merge(peers.value, p); peers.value = n
        Store.prefs().edit().putString("pair_peers", JSONArray().apply { n.forEach { put(it.toJson()) } }.toString()).apply()
    }
    fun remove(p: Peer) {
        val n = peers.value.filter { it != p }; peers.value = n
        Store.prefs().edit().putString("pair_peers", JSONArray().apply { n.forEach { put(it.toJson()) } }.toString()).apply()
    }

    fun deviceName(): String = (Build.MODEL ?: "设备").trim() + if (BuildConfig.TV) "（电视）" else ""
    fun selfHost(): String? = LanServer.lanIp()?.let { "$it:${RemoteServer.PORT}" }

    private val http: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build() }
    private val quick: OkHttpClient by lazy { OkHttpClient.Builder().connectTimeout(700, TimeUnit.MILLISECONDS).readTimeout(1200, TimeUnit.MILLISECONDS).build() }

    // ------------------------------------------------------------------ 发现

    data class Found(val name: String, val host: String, val tv: Boolean)

    /** 扫同一网段（/24）里开着影匣的设备，约 3 秒 */
    suspend fun scan(): List<Found> = withContext(Dispatchers.IO) {
        val ip = LanServer.lanIp() ?: return@withContext emptyList()
        val prefix = ip.substringBeforeLast('.')
        val sem = Semaphore(48)
        coroutineScope {
            (1..254).map { i -> "$prefix.$i" }.filter { it != ip }.map { h ->
                async {
                    sem.withPermit {
                        runCatching {
                            quick.newCall(Request.Builder().url("http://$h:${RemoteServer.PORT}/api/hello").build()).execute().use { r ->
                                if (!r.isSuccessful) return@use null
                                val o = JSONObject(r.body!!.string())
                                if (o.optString("app") != "filmbox") null else Found(o.optString("name", h), "$h:${RemoteServer.PORT}", o.optBoolean("tv"))
                            }
                        }.getOrNull()
                    }
                }
            }.awaitAll().filterNotNull()
        }
    }

    // ------------------------------------------------------------------ 配对

    /** 用对方屏幕上的 4 位配对码配对；成功后双方互相记住 */
    suspend fun pairWithPin(f: Found, pin: String): Peer = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().add("pin", pin.trim()).add("name", deviceName()).add("host", selfHost().orEmpty())
            .add("key", RemoteServer.token).add("tv", BuildConfig.TV.toString()).build()
        http.newCall(Request.Builder().url("http://${f.host}/api/pair").post(body).build()).execute().use { r ->
            val t = r.body?.string().orEmpty()
            check(r.isSuccessful) { if (r.code == 403) "配对码不对，或已过期（重新打开对方的「多设备」页）" else "配对失败：HTTP ${r.code}" }
            val o = JSONObject(t)
            Peer(o.optString("name", f.name), f.host, o.getString("key"), o.optBoolean("tv", f.tv)).also { save(it) }
        }
    }

    /** 扫二维码打开 filmbox://pair?h=..&k=..&n=.. 时：已经拿到口令，回报一下自己，让对方也记住 */
    suspend fun pairWithLink(host: String, key: String, name: String): Peer = withContext(Dispatchers.IO) {
        val p = Peer(name.ifBlank { host }, host, key, true)
        val body = FormBody.Builder().add("k", key).add("name", deviceName()).add("host", selfHost().orEmpty())
            .add("key", RemoteServer.token).add("tv", BuildConfig.TV.toString()).build()
        runCatching { http.newCall(Request.Builder().url("http://$host/api/pair_ack").post(body).build()).execute().close() }
        save(p); p
    }

    private suspend fun post(p: Peer, path: String, data: String): String = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().add("k", p.key).add("data", data).build()
        http.newCall(Request.Builder().url("http://${p.host}$path").post(body).build()).execute().use { r ->
            val t = r.body?.string().orEmpty()
            check(r.isSuccessful) { if (r.code == 403) "「${p.name}」不认识这台设备了，请重新配对" else t.ifBlank { "HTTP ${r.code}" } }
            t
        }
    }

    // ------------------------------------------------------------------ 进度接力

    object Handoff {
        /** 在线剧集：带上整条线路的剧集列表和片源，对方没有这个片源也能放 */
        fun vod(vod: Vod, site: Source?, line: Int, lineName: String, eps: List<kotlin.Pair<String, String>>, index: Int, pos: Long): String =
            JSONObject().put("t", "vod").put("pos", pos).put("i", index).put("line", line).put("ln", lineName)
                .put("vod", JSONObject().put("id", vod.id).put("name", vod.name).put("pic", vod.pic).put("sk", vod.siteKey).put("sn", vod.siteName))
                .apply { site?.let { put("site", it.toJson()) } }
                .put("eps", JSONArray().apply { eps.forEach { (n, u) -> put(JSONArray().put(n).put(u)) } }).toString()

        /** 直接地址（本地文件经手机局域网服务、直播、链接解析出来的视频） */
        fun url(title: String, url: String, headers: Map<String, String>, pos: Long, live: Boolean = false): String =
            JSONObject().put("t", "url").put("title", title).put("url", url).put("pos", pos).put("live", live)
                .put("h", JSONObject(headers as Map<*, *>)).toString()

        sealed class Msg {
            data class VodMsg(val vod: Vod, val site: Source?, val line: Int, val lineName: String, val eps: List<kotlin.Pair<String, String>>, val index: Int, val pos: Long) : Msg()
            data class UrlMsg(val title: String, val url: String, val headers: Map<String, String>, val pos: Long, val live: Boolean) : Msg()
        }

        fun decode(s: String): Msg? = runCatching {
            val o = JSONObject(s)
            when (o.optString("t")) {
                "vod" -> {
                    val v = o.getJSONObject("vod")
                    val eps = o.getJSONArray("eps").let { a -> (0 until a.length()).map { a.getJSONArray(it).let { e -> e.getString(0) to e.getString(1) } } }
                    if (eps.isEmpty()) null
                    else Msg.VodMsg(Vod(v.getString("id"), v.optString("name"), v.optString("pic"), siteKey = v.optString("sk"), siteName = v.optString("sn")),
                        o.optJSONObject("site")?.let { Source.fromJson(it) }, o.optInt("line"), o.optString("ln"), eps,
                        o.optInt("i").coerceIn(0, eps.size - 1), o.optLong("pos").coerceAtLeast(0))
                }
                "url" -> {
                    val h = o.optJSONObject("h"); val hm = h?.keys()?.asSequence()?.associateWith { h.getString(it) } ?: emptyMap()
                    val u = o.getString("url"); if (!u.startsWith("http")) null
                    else Msg.UrlMsg(o.optString("title").ifBlank { "接力播放" }, u, hm, o.optLong("pos").coerceAtLeast(0), o.optBoolean("live"))
                }
                else -> null
            }
        }.getOrNull()
    }

    suspend fun sendHandoff(p: Peer, payload: String) = post(p, "/api/handoff", payload)

    /** 收到接力：在本机打开播放器 */
    fun receiveHandoff(ctx: Context, data: String): String {
        val m = Handoff.decode(data) ?: error("内容看不懂")
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            PlayerActivity.closeCurrent()
            when (m) {
                is Handoff.Msg.VodMsg -> {
                    val site = m.site ?: Store.source(m.vod.siteKey)
                    PlayQueue.online(m.vod, site, m.line, m.eps, m.index, m.pos, m.lineName)
                }
                is Handoff.Msg.UrlMsg -> {
                    PlayQueue.local(listOf(PlayQueue.Item(m.title, m.url, false, m.title)), 0, m.pos)
                    PlayerActivity.pendingHeaders = m.headers.takeIf { it.isNotEmpty() }
                }
            }
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return when (m) { is Handoff.Msg.VodMsg -> "${m.vod.name} ${m.eps[m.index].first}"; is Handoff.Msg.UrlMsg -> m.title }
    }

    // ------------------------------------------------------------------ 同步设置

    private val CONFIG_KEYS = listOf("tvb_parses", "ad_rules", "short_sources")
    private val SECRET_KEYS = listOf("dav_url", "dav_user", "dav_pass", "dav_auto_sync", "douk_server", "douk_key")

    fun exportConfig(withSecrets: Boolean): String {
        val sp = Store.prefs()
        val o = JSONObject().put("sources", Store.exportSources())
        (CONFIG_KEYS + if (withSecrets) SECRET_KEYS else emptyList()).forEach { k -> sp.all[k]?.let { v -> o.put(k, v) } }
        return o.toString()
    }

    /** 片源按接口地址合并（不重复）；其它有值的才覆盖；返回新增片源数 */
    fun importConfig(data: String): Int {
        val o = JSONObject(data)
        var added = 0
        o.optString("sources").takeIf { it.isNotBlank() }?.let { s ->
            val incoming = runCatching { Source.parseList(s) }.getOrDefault(emptyList())
            val have = Store.sources.value
            val newOnes = incoming.filter { n -> have.none { it.api.trimEnd('/') == n.api.trimEnd('/') } }
            added = newOnes.size
            if (newOnes.isNotEmpty()) Store.saveSources(have + newOnes)
        }
        val ed = Store.prefs().edit()
        (CONFIG_KEYS + SECRET_KEYS).forEach { k ->
            if (!o.has(k)) return@forEach
            when (val v = o.get(k)) {
                is Boolean -> ed.putBoolean(k, v)
                is String -> if (v.isNotBlank() && v != "[]") ed.putString(k, v)
                else -> ed.putString(k, v.toString())
            }
        }
        ed.commit()
        val sources = Store.sources.value
        Store.reload(); if (Store.sources.value.size < sources.size) Store.saveSources(sources)
        runCatching { Shorts.initSources() }
        return added
    }

    suspend fun pushConfig(p: Peer, withSecrets: Boolean) = post(p, "/api/config", exportConfig(withSecrets))
}
