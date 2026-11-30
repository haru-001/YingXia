package com.ggaag.filmbox.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.ConnectionSpec
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.Inflater

/**
 * 平台直播弹幕（只收不发，不用登录）。2026-11 实测：
 *  - 斗鱼：wss://danmuproxy.douyu.com:8506，STT 文本协议，loginreq + joingroup(gid=-9999)，45 秒一次 mrkl 心跳
 *  - B 站：先拿 buvid3，再用 WBI 签名请求 getDanmuInfo 拿 token 和服务器；认证包要带 buvid，否则收不到弹幕；30 秒一次心跳
 *  - 虎牙：wss://cdnws.api.huya.com，TARS 二进制协议；注册(iCmdType=1) + 订阅 live:/chat: 组(iCmdType=16)，弹幕是 iUri=1400
 *  - 网易 CC：暂不支持
 * 断线会自动重连（间隔 5 秒起，逐步加长）。
 */
object LiveDanmaku {
    fun supported(platform: String) = platform == LivePlatform.DOUYU || platform == LivePlatform.BILI || platform == LivePlatform.HUYA

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
    // 斗鱼弹幕服务器只支持 RSA 密钥交换的老套件，用兼容 TLS 配置
    private val client by lazy {
        Net.client.newBuilder().connectionSpecs(listOf(ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS).allEnabledCipherSuites().allEnabledTlsVersions().build(), ConnectionSpec.CLEARTEXT))
            .readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(25, TimeUnit.SECONDS).build()
    }

    /** 开始收某个房间的弹幕；取消返回的 Job 即断开 */
    fun connect(scope: CoroutineScope, platform: String, roomId: String, onStatus: (String) -> Unit, onMsg: (String) -> Unit): Job = scope.launch(Dispatchers.IO) {
        var wait = 5_000L
        while (isActive) {
            val closed = CompletableDeferred<String>()
            var ws: WebSocket? = null
            try {
                val opened = { onStatus("已连接弹幕"); wait = 5_000L }
                val s = when (platform) {
                    LivePlatform.DOUYU -> douyu(roomId, closed, opened, onMsg)
                    LivePlatform.BILI -> bili(roomId, closed, opened, onMsg)
                    LivePlatform.HUYA -> huya(roomId, closed, opened, onMsg)
                    else -> { onStatus("这个平台暂不支持弹幕"); return@launch }
                }
                val w = s.first; ws = w
                val hb = launch { while (isActive) { delay(s.third); s.second?.let { w.send(it) } } }
                val why = closed.await()
                hb.cancel()
                onStatus("弹幕断开（$why），${wait / 1000} 秒后重连")
            } catch (e: kotlinx.coroutines.CancellationException) {
                ws?.close(1000, null); throw e
            } catch (e: Exception) {
                onStatus("弹幕连接失败：${e.message ?: e.javaClass.simpleName}，${wait / 1000} 秒后重试")
            }
            runCatching { ws?.cancel() }
            delay(wait); wait = (wait * 2).coerceAtMost(60_000L)
        }
    }

    private fun open(url: String, origin: String?, closed: CompletableDeferred<String>, opened: () -> Unit, onOpen: (WebSocket) -> Unit, onBytes: (ByteArray) -> Unit): WebSocket =
        client.newWebSocket(Request.Builder().url(url).header("User-Agent", UA).apply { origin?.let { header("Origin", it) } }.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { onOpen(webSocket); opened() }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { runCatching { onBytes(bytes.toByteArray()) } }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { closed.complete("服务器关闭 $code") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { closed.complete(t.message ?: "网络错误") }
        })

    // ======================================================================== 斗鱼
    private fun dyPack(s: String): ByteString {
        val body = (s + "\u0000").toByteArray()
        val n = body.size + 8
        return ByteBuffer.allocate(n + 4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).putInt(n).putShort(689).put(0).put(0).put(body).array().toByteString()
    }

    private fun douyu(rid: String, closed: CompletableDeferred<String>, opened: () -> Unit, onMsg: (String) -> Unit): Triple<WebSocket, ByteString?, Long> {
        val buf = ByteArrayOutputStream()
        val ws = open("wss://danmuproxy.douyu.com:8506/", "https://www.douyu.com", closed, opened, { w ->
            w.send(dyPack("type@=loginreq/roomid@=$rid/")); w.send(dyPack("type@=joingroup/rid@=$rid/gid@=-9999/"))
        }) { bytes ->
            synchronized(buf) {
                buf.write(bytes)
                var all = buf.toByteArray(); var off = 0
                while (all.size - off >= 12) {
                    val len = ByteBuffer.wrap(all, off, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (len < 8 || all.size - off < len + 4) break
                    val body = String(all, off + 12, len - 8, Charsets.UTF_8).trimEnd('\u0000')
                    off += len + 4
                    if (body.startsWith("type@=chatmsg")) {
                        val m = body.split('/').mapNotNull { kv -> kv.split("@=", limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
                        m["txt"]?.replace("@S", "/")?.replace("@A", "@")?.takeIf { it.isNotBlank() }?.let(onMsg)
                    }
                }
                buf.reset(); if (off < all.size) buf.write(all, off, all.size - off)
            }
        }
        return Triple(ws, dyPack("type@=mrkl/"), 40_000L)
    }

    // ======================================================================== B 站
    private fun get(url: String, cookie: String = ""): JSONObject =
        client.newCall(Request.Builder().url(url).header("User-Agent", UA).header("Referer", "https://live.bilibili.com/").apply { if (cookie.isNotBlank()) header("Cookie", cookie) }.build())
            .execute().use { r -> check(r.isSuccessful) { "HTTP ${r.code}" }; JSONObject(r.body!!.string()) }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    @Volatile private var biliBuvid = ""
    @Volatile private var biliMixin = ""
    @Volatile private var biliMixinAt = 0L
    private val MIXIN = intArrayOf(46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52)

    private fun biliPack(op: Int, body: ByteArray): ByteString =
        ByteBuffer.allocate(16 + body.size).putInt(16 + body.size).putShort(16).putShort(1).putInt(op).putInt(1).put(body).array().toByteString()

    private fun bili(rid: String, closed: CompletableDeferred<String>, opened: () -> Unit, onMsg: (String) -> Unit): Triple<WebSocket, ByteString?, Long> {
        if (biliBuvid.isBlank()) biliBuvid = get("https://api.bilibili.com/x/frontend/finger/spi").getJSONObject("data").getString("b_3")
        val cookie = "buvid3=$biliBuvid"
        if (biliMixin.isBlank() || System.currentTimeMillis() - biliMixinAt > 6 * 3600_000L) {
            val img = get("https://api.bilibili.com/x/web-interface/nav", cookie).getJSONObject("data").getJSONObject("wbi_img")
            fun stem(u: String) = u.substringAfterLast('/').substringBefore('.')
            val raw = stem(img.getString("img_url")) + stem(img.getString("sub_url"))
            biliMixin = MIXIN.map { raw[it] }.joinToString("").take(32); biliMixinAt = System.currentTimeMillis()
        }
        val q = sortedMapOf("id" to rid, "type" to "0", "web_location" to "444.8", "wts" to (System.currentTimeMillis() / 1000).toString())
            .entries.joinToString("&") { (k, v) -> k + "=" + java.net.URLEncoder.encode(v, "UTF-8") }
        val info = get("https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?$q&w_rid=${md5(q + biliMixin)}", cookie)
        check(info.optInt("code") == 0) { "B 站弹幕信息 ${info.optInt("code")}" }
        val d = info.getJSONObject("data")
        val host = d.getJSONArray("host_list").getJSONObject(0)
        val auth = JSONObject().put("uid", 0).put("roomid", rid.toLong()).put("protover", 2).put("buvid", biliBuvid).put("platform", "web").put("type", 2).put("key", d.getString("token"))
        fun handle(data: ByteArray) {
            var off = 0
            while (off + 16 <= data.size) {
                val bb = ByteBuffer.wrap(data, off, 16)
                val len = bb.int; val hl = bb.short.toInt(); val ver = bb.short.toInt(); val op = bb.int
                if (len < 16 || off + len > data.size) break
                val body = data.copyOfRange(off + hl, off + len); off += len
                if (op == 8) authOk?.invoke(String(body))
                if (op != 5) continue
                if (ver == 2) { handle(inflate(body)); continue }
                if (ver != 0 && ver != 1) continue
                val j = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: continue
                if (j.optString("cmd").startsWith("DANMU_MSG")) j.optJSONArray("info")?.optString(1)?.takeIf { it.isNotBlank() }?.let(onMsg)
            }
        }
        val ws = open("wss://${host.getString("host")}:${host.optInt("wss_port", 443)}/sub", "https://live.bilibili.com", closed, opened,
            { w -> w.send(biliPack(7, auth.toString().toByteArray())) }) { handle(it) }
        return Triple(ws, biliPack(2, "[object Object]".toByteArray()), 30_000L)
    }

    internal var authOk: ((String) -> Unit)? = null
    private fun inflate(b: ByteArray): ByteArray {
        val inf = Inflater(); inf.setInput(b)
        val out = ByteArrayOutputStream(); val tmp = ByteArray(8192)
        while (!inf.finished()) { val n = inf.inflate(tmp); if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break; out.write(tmp, 0, n) }
        inf.end(); return out.toByteArray()
    }

    // ======================================================================== 虎牙（TARS）
    /** 极简 TARS 编码 / 解码，只覆盖弹幕要用到的类型 */
    internal class TarsOut {
        val o = ByteArrayOutputStream()
        private fun head(tag: Int, type: Int) { if (tag < 15) o.write((tag shl 4) or type) else { o.write(0xF0 or type); o.write(tag) } }
        fun long(tag: Int, v: Long): TarsOut {
            when {
                v == 0L -> head(tag, 12)
                v in -128..127 -> { head(tag, 0); o.write(v.toInt()) }
                v in -32768..32767 -> { head(tag, 1); o.write(ByteBuffer.allocate(2).putShort(v.toInt().toShort()).array()) }
                v in Int.MIN_VALUE..Int.MAX_VALUE -> { head(tag, 2); o.write(ByteBuffer.allocate(4).putInt(v.toInt()).array()) }
                else -> { head(tag, 3); o.write(ByteBuffer.allocate(8).putLong(v).array()) }
            }
            return this
        }
        fun bool(tag: Int, v: Boolean) = long(tag, if (v) 1 else 0)
        fun str(tag: Int, s: String): TarsOut {
            val b = s.toByteArray()
            if (b.size < 256) { head(tag, 6); o.write(b.size) } else { head(tag, 7); o.write(ByteBuffer.allocate(4).putInt(b.size).array()) }
            o.write(b); return this
        }
        fun strList(tag: Int, l: List<String>): TarsOut { head(tag, 9); long(0, l.size.toLong()); l.forEach { str(0, it) }; return this }
        fun bytes(tag: Int, b: ByteArray): TarsOut { head(tag, 13); head(0, 0); long(0, b.size.toLong()); o.write(b); return this }
        fun toBytes(): ByteArray = o.toByteArray()
    }

    /** 读出一层结构：tag → 值（Long / String / ByteArray / List / Map / 子结构 Map<Int, Any?>） */
    internal fun tarsRead(b: ByteArray): Map<Int, Any?> { val p = intArrayOf(0); return readStruct(b, p, false) }
    private fun readStruct(b: ByteArray, p: IntArray, nested: Boolean): Map<Int, Any?> {
        val out = HashMap<Int, Any?>()
        while (p[0] < b.size) {
            val (tag, type) = readHead(b, p)
            if (type == 11) { if (nested) break else continue }
            out[tag] = readValue(b, p, type)
        }
        return out
    }
    private fun readHead(b: ByteArray, p: IntArray): Pair<Int, Int> {
        val h = b[p[0]++].toInt() and 0xFF
        var tag = h shr 4; val type = h and 15
        if (tag == 15) tag = b[p[0]++].toInt() and 0xFF
        return tag to type
    }
    private fun readValue(b: ByteArray, p: IntArray, type: Int): Any? {
        fun bb(n: Int) = ByteBuffer.wrap(b, p[0], n).also { p[0] += n }
        return when (type) {
            0 -> b[p[0]++].toLong()
            1 -> bb(2).short.toLong()
            2 -> bb(4).int.toLong()
            3 -> bb(8).long
            4 -> { p[0] += 4; 0.0 }
            5 -> { p[0] += 8; 0.0 }
            6 -> { val n = b[p[0]++].toInt() and 0xFF; String(b, p[0], n, Charsets.UTF_8).also { p[0] += n } }
            7 -> { val n = bb(4).int; String(b, p[0], n, Charsets.UTF_8).also { p[0] += n } }
            8 -> { val n = (readValue(b, p, readHead(b, p).second) as Long).toInt(); (0 until n).associate { readValue(b, p, readHead(b, p).second) to readValue(b, p, readHead(b, p).second) } }
            9 -> { val n = (readValue(b, p, readHead(b, p).second) as Long).toInt(); (0 until n).map { readValue(b, p, readHead(b, p).second) } }
            10 -> readStruct(b, p, true)
            12 -> 0L
            13 -> { p[0]++; val n = (readValue(b, p, readHead(b, p).second) as Long).toInt(); b.copyOfRange(p[0], p[0] + n).also { p[0] += n } }
            else -> error("tars type $type")
        }
    }

    private fun huya(rid: String, closed: CompletableDeferred<String>, opened: () -> Unit, onMsg: (String) -> Unit): Triple<WebSocket, ByteString?, Long> {
        val d = client.newCall(Request.Builder().url("https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=$rid")
            .header("User-Agent", "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148").build())
            .execute().use { JSONObject(it.body!!.string()) }.getJSONObject("data")
        val s = d.getJSONObject("stream").getJSONArray("baseSteamInfoList").getJSONObject(0)
        val yy = d.optJSONObject("profileInfo")?.optLong("yyid") ?: 0L
        val tid = s.optLong("lChannelId"); val sid = s.optLong("lSubChannelId"); val pu = s.optLong("lPresenterUid")
        val user = TarsOut().long(0, yy).bool(1, true).str(2, "").str(3, "").long(4, tid).long(5, sid).long(6, 0).long(7, 0).toBytes()
        val reg = TarsOut().long(0, 1).bytes(1, user).toBytes()
        val group = TarsOut().long(0, 16).bytes(1, TarsOut().strList(0, listOf("live:$pu", "chat:$pu")).str(1, "").toBytes()).toBytes()
        val ws = open("wss://cdnws.api.huya.com", "https://www.huya.com", closed, opened, { w -> w.send(reg.toByteString()); w.send(group.toByteString()) }) { bytes ->
            val o = tarsRead(bytes)
            if (o[0] == 7L) {
                val push = tarsRead(o[1] as? ByteArray ?: return@open)
                if (push[1] == 1400L) {
                    val msg = tarsRead(push[2] as? ByteArray ?: return@open)
                    (msg[3] as? String)?.takeIf { it.isNotBlank() }?.let(onMsg)
                }
            }
        }
        // 虎牙不认 WebSocket ping 以外的心跳也能保持一段时间；断了会自动重连，所以这里重发订阅包当心跳
        return Triple(ws, group.toByteString(), 60_000L)
    }
}
