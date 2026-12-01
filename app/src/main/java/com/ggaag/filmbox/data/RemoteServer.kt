package com.ggaag.filmbox.data

import android.content.Context
import android.content.Intent
import com.ggaag.filmbox.PendingNav
import com.ggaag.filmbox.Routes
import com.ggaag.filmbox.cast.LanServer
import com.ggaag.filmbox.player.PlayQueue
import com.ggaag.filmbox.player.PlayerActivity
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * 手机扫码遥控电视（5.0.0）：电视上开一个局域网小网页，手机扫二维码打开后可以
 *  - 打字搜索（电视跳到搜索结果）
 *  - 推送视频地址到电视播放（m3u8 / mp4 / 网页地址都行）
 *  - 添加片源（CMS 接口）
 * 地址里带一次性口令，同一局域网的别人猜不到；App 退出就关。
 */
object RemoteServer {
    const val PORT = 9978
    @Volatile private var server: ServerSocket? = null
    val token: String by lazy { (1..8).map { "abcdefghjkmnpqrstuvwxyz23456789"[SecureRandom().nextInt(31)] }.joinToString("") }
    private lateinit var app: Context

    /** 手机要打开的地址；连不上局域网返回 null */
    fun url(): String? = LanServer.lanIp()?.let { "http://$it:$PORT/?k=$token" }

    @Synchronized fun start(ctx: Context) {
        app = ctx.applicationContext
        if (server != null) return
        val ss = runCatching { ServerSocket(PORT) }.getOrNull() ?: return
        server = ss
        thread(name = "remote", isDaemon = true) {
            while (!ss.isClosed) {
                val s = runCatching { ss.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { handle(s) }; runCatching { s.close() } }
            }
        }
    }
    @Synchronized fun stop() { runCatching { server?.close() }; server = null }

    private fun handle(s: Socket) {
        s.soTimeout = 10_000
        val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
        val line = r.readLine() ?: return
        val (method, path) = line.split(' ').let { (it.getOrNull(0) ?: "") to (it.getOrNull(1) ?: "/") }
        var len = 0
        while (true) { val h = r.readLine() ?: break; if (h.isEmpty()) break; if (h.startsWith("Content-Length:", true)) len = h.substringAfter(':').trim().toIntOrNull() ?: 0 }
        val body = if (method == "POST" && len in 1..65536) CharArray(len).let { c -> var n = 0; while (n < len) { val k = r.read(c, n, len - n); if (k < 0) break; n += k }; String(c, 0, n) } else ""
        val q = parseQuery(path.substringAfter('?', "")) + parseQuery(body)
        val out = s.getOutputStream()
        if (q["k"] != token) return send(out, 403, "text/plain", "口令不对，请重新扫描电视上的二维码")
        when (path.substringBefore('?')) {
            "/" -> send(out, 200, "text/html", PAGE.replace("__K__", token))
            "/api/search" -> { val wd = q["wd"].orEmpty().trim(); if (wd.isEmpty()) return send(out, 400, "text/plain", "空的"); PendingNav.route.value = Routes.search(wd)
                app.startActivity(Intent(app, com.ggaag.filmbox.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)); send(out, 200, "text/plain", "电视已开始搜索「$wd」") }
            "/api/play" -> {
                val u = q["url"].orEmpty().trim(); if (!u.startsWith("http")) return send(out, 400, "text/plain", "地址要以 http 开头")
                val title = q["title"].orEmpty().ifBlank { u.substringAfterLast('/').substringBefore('?').ifBlank { "手机推送" } }
                val media = Regex("\\.(m3u8|mp4|flv|mkv|m4v|mpd)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)
                PlayQueue.local(listOf(PlayQueue.Item(title, u, !media, title)), 0)
                app.startActivity(Intent(app, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                send(out, 200, "text/plain", "已推送到电视播放")
            }
            "/api/source" -> {
                val api = q["api"].orEmpty().trim(); if (!api.startsWith("http")) return send(out, 400, "text/plain", "接口地址要以 http 开头")
                val name = q["name"].orEmpty().ifBlank { api.substringAfter("://").substringBefore('/') }
                Store.upsertSource(Source(name.hashCode().toUInt().toString(16), name, api))
                send(out, 200, "text/plain", "已添加片源「$name」")
            }
            else -> send(out, 404, "text/plain", "没有这个页面")
        }
    }

    private fun parseQuery(q: String): Map<String, String> = q.split('&').mapNotNull { kv ->
        if (kv.isBlank()) null else kv.split('=', limit = 2).let { URLDecoder.decode(it[0], "UTF-8") to URLDecoder.decode(it.getOrElse(1) { "" }, "UTF-8") }
    }.toMap()

    private fun send(out: OutputStream, code: Int, type: String, body: String) {
        val b = body.toByteArray()
        out.write("HTTP/1.1 $code OK\r\nContent-Type: $type; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(b); out.flush()
    }

    private val PAGE = """<!doctype html><html lang="zh"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>影匣遥控</title><style>
body{margin:0;background:#0b0c10;color:#eee;font:16px/1.5 -apple-system,system-ui,sans-serif;padding:20px}
h1{color:#ff6a1f;font-size:22px;margin:0 0 4px}p.s{color:#888;margin:0 0 18px;font-size:13px}
.c{background:#15171d;border-radius:14px;padding:16px;margin-bottom:14px}.c h2{font-size:15px;margin:0 0 10px}
input{width:100%;box-sizing:border-box;background:#1f2129;border:0;border-radius:10px;color:#fff;padding:12px;font-size:16px;margin-bottom:8px}
button{width:100%;border:0;border-radius:24px;padding:12px;font-size:16px;color:#fff;background:linear-gradient(90deg,#ff6a1f,#ff2e63)}
#t{position:fixed;left:20px;right:20px;bottom:24px;background:#222;padding:12px;border-radius:10px;text-align:center;display:none}
</style></head><body><h1>影匣遥控</h1><p class="s">和电视连同一个 Wi-Fi 就能用</p>
<div class="c"><h2>搜索</h2><input id="wd" placeholder="片名，比如：繁花"><button onclick="go('search',{wd:wd.value})">在电视上搜索</button></div>
<div class="c"><h2>推送播放</h2><input id="url" placeholder="视频地址（m3u8 / mp4 / 网页）"><input id="title" placeholder="标题（可不填）"><button onclick="go('play',{url:url.value,title:title.value})">在电视上播放</button></div>
<div class="c"><h2>添加片源</h2><input id="nm" placeholder="名字"><input id="api" placeholder="CMS 接口地址"><button onclick="go('source',{name:nm.value,api:api.value})">添加到电视</button></div>
<div id="t"></div><script>
function go(a,p){p.k='__K__';fetch('/api/'+a,{method:'POST',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:new URLSearchParams(p)}).then(r=>r.text()).then(m=>{var t=document.getElementById('t');t.textContent=m;t.style.display='block';setTimeout(()=>t.style.display='none',2500)})}
</script></body></html>"""
}
