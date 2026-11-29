package com.ggaag.filmbox.cast

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.w3c.dom.Element
import java.io.File
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread

data class CastDevice(val name: String, val model: String, val control: String, val location: String)

/** DLNA / UPnP 投屏（电视、盒子、投影仪自带的“多屏互动 / DLNA / 投屏”接收端都支持） */
object Dlna {
    private const val AVT = "urn:schemas-upnp-org:service:AVTransport:1"

    suspend fun discover(ctx: Context, timeoutMs: Int = 4000, onFound: (CastDevice) -> Unit) = withContext(Dispatchers.IO) {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("filmbox-dlna").apply { setReferenceCounted(false); acquire() }
        val seen = HashSet<String>()
        try {
            MulticastSocket(null as java.net.SocketAddress?).use { sock ->
                sock.reuseAddress = true; sock.bind(InetSocketAddress(0)); sock.soTimeout = 600
                val group = InetAddress.getByName("239.255.255.250")
                for (st in listOf(AVT, "urn:schemas-upnp-org:device:MediaRenderer:1", "ssdp:all")) {
                    val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n".toByteArray()
                    repeat(2) { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
                }
                val end = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < end) {
                    val p = DatagramPacket(buf, buf.size)
                    try { sock.receive(p) } catch (e: SocketTimeoutException) { continue }
                    val text = String(p.data, 0, p.length)
                    val loc = Regex("(?im)^location:\\s*(\\S+)").find(text)?.groupValues?.get(1) ?: continue
                    if (!seen.add(loc)) continue
                    thread(isDaemon = true) { runCatching { describe(loc) }.getOrNull()?.let(onFound) }
                }
            }
        } finally { runCatching { lock.release() } }
    }

    private fun describe(location: String): CastDevice? {
        val conn = URL(location).openConnection() as HttpURLConnection
        conn.connectTimeout = 3000; conn.readTimeout = 3000
        val doc = conn.inputStream.use { DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }.newDocumentBuilder().parse(it) }
        val services = doc.getElementsByTagName("service")
        for (i in 0 until services.length) {
            val s = services.item(i) as Element
            val type = s.getElementsByTagName("serviceType").item(0)?.textContent?.trim() ?: continue
            if (!type.startsWith("urn:schemas-upnp-org:service:AVTransport")) continue
            val ctrl = s.getElementsByTagName("controlURL").item(0)?.textContent?.trim() ?: continue
            val base = doc.getElementsByTagName("URLBase").item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() } ?: location
            val name = doc.getElementsByTagName("friendlyName").item(0)?.textContent?.trim() ?: "未知设备"
            val model = doc.getElementsByTagName("modelName").item(0)?.textContent?.trim() ?: ""
            return CastDevice(name, model, URL(URL(base), ctrl).toString(), location)
        }
        return null
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun soap(d: CastDevice, action: String, args: String): String {
        val body = """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$action xmlns:u="$AVT"><InstanceID>0</InstanceID>$args</u:$action></s:Body></s:Envelope>"""
        val c = URL(d.control).openConnection() as HttpURLConnection
        c.connectTimeout = 4000; c.readTimeout = 6000; c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"$AVT#$action\"")
        c.outputStream.use { it.write(body.toByteArray()) }
        val code = c.responseCode
        val resp = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
        if (code !in 200..299) error("电视返回错误 $code")
        return resp
    }

    suspend fun play(d: CastDevice, url: String, title: String) = withContext(Dispatchers.IO) {
        val mime = when {
            Regex("\\.m3u8", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "application/vnd.apple.mpegurl"
            Regex("\\.mkv", RegexOption.IGNORE_CASE).containsMatchIn(url) -> "video/x-matroska"
            else -> "video/mp4"
        }
        val didl = """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/"><item id="1" parentID="0" restricted="1"><dc:title>${esc(title)}</dc:title><upnp:class>object.item.videoItem</upnp:class><res protocolInfo="http-get:*:$mime:*">${esc(url)}</res></item></DIDL-Lite>"""
        runCatching { soap(d, "Stop", "") }
        soap(d, "SetAVTransportURI", "<CurrentURI>${esc(url)}</CurrentURI><CurrentURIMetaData>${esc(didl)}</CurrentURIMetaData>")
        soap(d, "Play", "<Speed>1</Speed>")
    }

    suspend fun resume(d: CastDevice) = withContext(Dispatchers.IO) { soap(d, "Play", "<Speed>1</Speed>") }
    suspend fun pause(d: CastDevice) = withContext(Dispatchers.IO) { soap(d, "Pause", "") }
    suspend fun stop(d: CastDevice) = withContext(Dispatchers.IO) { runCatching { soap(d, "Stop", "") } }
    suspend fun seek(d: CastDevice, ms: Long) = withContext(Dispatchers.IO) { soap(d, "Seek", "<Unit>REL_TIME</Unit><Target>${hms(ms)}</Target>") }

    /** (当前位置, 总时长) 毫秒 */
    suspend fun position(d: CastDevice): Pair<Long, Long>? = withContext(Dispatchers.IO) {
        runCatching {
            val r = soap(d, "GetPositionInfo", "")
            val rel = Regex("<RelTime>([^<]*)</RelTime>").find(r)?.groupValues?.get(1) ?: ""
            val dur = Regex("<TrackDuration>([^<]*)</TrackDuration>").find(r)?.groupValues?.get(1) ?: ""
            parse(rel) to parse(dur)
        }.getOrNull()
    }

    private fun hms(ms: Long): String { val s = ms / 1000; return "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60) }
    private fun parse(t: String): Long {
        val p = t.trim().split(':'); if (p.size != 3) return 0
        return ((p[0].toLongOrNull() ?: 0) * 3600 + (p[1].toLongOrNull() ?: 0) * 60 + (p[2].substringBefore('.').toLongOrNull() ?: 0)) * 1000
    }
}

/** 局域网文件服务：把手机本地视频（content:// 或文件路径）以 http 提供给电视，支持 Range 拖动 */
object LanServer {
    private var server: ServerSocket? = null
    private val token = UUID.randomUUID().toString().take(12)
    private val files = HashMap<String, Uri>()
    private lateinit var app: Context

    fun lanIp(): String? = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { it.isUp && !it.isLoopback }
        .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress

    @Synchronized fun urlFor(ctx: Context, uri: Uri, name: String): String {
        val (ip, port) = ensureServer(ctx)
        val id = UUID.randomUUID().toString().take(8); files[id] = uri
        val ext = name.substringAfterLast('.', "mp4").take(5)
        return "http://$ip:$port/$token/$id/video.$ext"
    }

    // ---------------------------------------------------------------- 投屏中转（在线视频）
    private class Relay(val url: String, val headers: Map<String, String>, val relaySegs: Boolean) {
        @Volatile var playlist: String? = null; @Volatile var time = 0L
    }
    private val relays = java.util.concurrent.ConcurrentHashMap<String, Relay>()

    private fun ensureServer(ctx: Context): Pair<String, Int> {
        app = ctx.applicationContext
        val ip = lanIp() ?: error("手机没有连接局域网（Wi-Fi）")
        val s = synchronized(this) {
            server ?: ServerSocket(0, 32).also { ss ->
                server = ss
                thread(isDaemon = true, name = "lan-http") {
                    while (!ss.isClosed) { val c = runCatching { ss.accept() }.getOrNull() ?: break; thread(isDaemon = true) { handle(c) } }
                }
            }
        }
        return ip to s.localPort
    }

    /**
     * 在线 m3u8 投屏：电视拿到的是手机转发的列表 ——
     * 主列表直接选最高码率（电视自己选常常挑第一条也就是最低的）、去掉插播广告、相对地址改绝对地址；
     * relaySegs=true 或片源要求特殊请求头时，切片也经手机转发（电视连不上 CDN、证书不规范时也有用）。
     */
    fun hlsUrl(ctx: Context, url: String, headers: Map<String, String>, relaySegs: Boolean): String {
        val (ip, port) = ensureServer(ctx)
        val id = UUID.randomUUID().toString().take(8)
        relays[id] = Relay(url, headers, relaySegs || headers.keys.any { !it.equals("User-Agent", true) })
        if (relays.size > 50) relays.keys.take(relays.size - 50).forEach { relays.remove(it) }
        return "http://$ip:$port/$token/h/$id/index.m3u8"
    }

    /** 需要请求头的 mp4 等直链：整条流经手机转发 */
    fun proxyUrl(ctx: Context, url: String, headers: Map<String, String>): String {
        val (ip, port) = ensureServer(ctx)
        val id = UUID.randomUUID().toString().take(8)
        relays[id] = Relay(url, headers, true)
        val ext = Regex("\\.(mp4|mkv|flv|m4v|webm)(\\?|$)", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1) ?: "mp4"
        return "http://$ip:$port/$token/p/$id/${b64(url)}.$ext"
    }

    private fun b64(s: String) = android.util.Base64.encodeToString(s.toByteArray(), android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    private fun unb64(s: String) = String(android.util.Base64.decode(s, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING))

    private fun fetchText(url: String, h: Map<String, String>): String {
        val rb = okhttp3.Request.Builder().url(url)
        com.ggaag.filmbox.data.Net.headersOf(h).forEach { (k, v) -> rb.header(k, v) }
        com.ggaag.filmbox.data.Net.client.newCall(rb.build()).execute().use { r -> if (!r.isSuccessful) error("HTTP ${r.code}"); return r.body!!.string() }
    }

    private fun buildPlaylist(r: Relay, id: String): String {
        r.playlist?.takeIf { System.currentTimeMillis() - r.time < 10 * 60_000 }?.let { return it }
        var url = r.url
        var text = fetchText(url, r.headers)
        // 主列表：选带宽最高（同带宽选分辨率高）的子列表，最多跟两层
        repeat(2) {
            if (!text.contains("#EXT-X-STREAM-INF")) return@repeat
            val lines = text.lines(); var best = -1L; var bestUrl: String? = null
            lines.forEachIndexed { i, l ->
                if (l.startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("[^-]BANDWIDTH=(\\d+)").find(l)?.groupValues?.get(1)?.toLongOrNull() ?: 0
                    val res = Regex("RESOLUTION=(\\d+)x(\\d+)").find(l)?.let { it.groupValues[1].toLong() * it.groupValues[2].toLong() } ?: 0
                    val score = res * 1_000_000_000L + bw
                    val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                    if (next != null && score >= best) { best = score; bestUrl = com.ggaag.filmbox.player.HlsAdFilter.resolve(url, next.trim()) }
                }
            }
            url = bestUrl ?: return@repeat
            text = fetchText(url, r.headers)
        }
        val filtered = if (com.ggaag.filmbox.data.Store.hlsAdFilter) runCatching { com.ggaag.filmbox.player.HlsAdFilter.filter(text, url)?.text }.getOrNull() else null
        var out = filtered ?: com.ggaag.filmbox.player.HlsAdFilter.absolutize(text.replace("\r\n", "\n"), url)
        if (r.relaySegs) {
            val (ip, port) = lanIp()!! to server!!.localPort
            fun relay(u: String): String {
                val ext = Regex("\\.(ts|m4s|mp4|aac|key|m4a|jpg|png|image)(\\?|$)", RegexOption.IGNORE_CASE).find(u)?.groupValues?.get(1) ?: "ts"
                return "http://$ip:$port/$token/p/$id/${b64(u)}.$ext"
            }
            out = out.lines().joinToString("\n") { l ->
                when {
                    l.isBlank() -> l
                    l.startsWith("#EXT-X-KEY") || l.startsWith("#EXT-X-MAP") -> Regex("URI=\"([^\"]+)\"").replace(l) { m -> "URI=\"" + relay(m.groupValues[1]) + "\"" }
                    l.startsWith("#") -> l
                    else -> relay(l.trim())
                }
            }
        }
        r.playlist = out; r.time = System.currentTimeMillis()
        return out
    }

    private fun serveRelay(kind: String, id: String, file: String, first: String, range: String?, out: java.io.OutputStream) {
        val r = relays[id] ?: run { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
        if (kind == "h") {
            val body = buildPlaylist(r, id).toByteArray()
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${body.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n").toByteArray())
            if (!first.startsWith("HEAD")) out.write(body)
            return
        }
        // p：转发切片 / 整条视频，Range 原样带上
        val target = unb64(file.substringBeforeLast('.'))
        val rb = okhttp3.Request.Builder().url(target)
        com.ggaag.filmbox.data.Net.headersOf(r.headers).forEach { (k, v) -> rb.header(k, v) }
        if (range != null) rb.header("Range", range)
        if (first.startsWith("HEAD")) rb.head()
        com.ggaag.filmbox.data.Net.client.newCall(rb.build()).execute().use { resp ->
            val sb = StringBuilder("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
            for (h in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges")) resp.header(h)?.let { sb.append("$h: $it\r\n") }
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray())
            if (!first.startsWith("HEAD")) resp.body?.byteStream()?.use { it.copyTo(out, 1 shl 16) }
        }
    }

    private fun handle(sock: Socket) = sock.use { s ->
        runCatching {
            val rd = s.getInputStream().bufferedReader()
            val first = rd.readLine() ?: return@runCatching
            var range: String? = null
            while (true) { val l = rd.readLine() ?: break; if (l.isEmpty()) break; if (l.startsWith("Range:", true)) range = l.substringAfter(':').trim() }
            val parts = (first.split(' ').getOrNull(1) ?: "").trim('/').split('/')
            val out = s.getOutputStream()
            if (parts.size >= 4 && parts[0] == token && (parts[1] == "h" || parts[1] == "p")) { serveRelay(parts[1], parts[2], parts[3], first, range, out); out.flush(); return@runCatching }
            val uri = if (parts.size >= 2 && parts[0] == token) files[parts[1]] else null
            if (uri == null) { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return@runCatching }
            val size = if (uri.scheme == "file" || uri.scheme == null) File(uri.path!!).length()
                else app.contentResolver.openAssetFileDescriptor(uri, "r")!!.use { it.length }
            var start = 0L; var end = size - 1
            range?.removePrefix("bytes=")?.split('-')?.let { r ->
                r.getOrNull(0)?.toLongOrNull()?.let { start = it }
                r.getOrNull(1)?.toLongOrNull()?.let { end = minOf(it, size - 1) }
            }
            val len = end - start + 1
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(parts.last().substringAfterLast('.')) ?: "video/mp4"
            val head = if (range != null) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/$size\r\n" else "HTTP/1.1 200 OK\r\n"
            out.write((head + "Content-Type: $mime\r\nAccept-Ranges: bytes\r\nContent-Length: $len\r\ntransferMode.dlna.org: Streaming\r\nConnection: close\r\n\r\n").toByteArray())
            if (first.startsWith("HEAD")) return@runCatching
            val input = if (uri.scheme == "file" || uri.scheme == null) File(uri.path!!).inputStream() else app.contentResolver.openInputStream(uri)!!
            input.use { inp ->
                var skip = start; while (skip > 0) { val n = inp.skip(skip); if (n <= 0) break; skip -= n }
                val buf = ByteArray(1 shl 16); var left = len
                while (left > 0) { val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n <= 0) break; out.write(buf, 0, n); left -= n }
            }
            out.flush()
        }
    }
}
