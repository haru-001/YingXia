package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object Net {
    const val UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    private val pool = okhttp3.ConnectionPool(16, 5, TimeUnit.MINUTES)
    private val dispatcher = okhttp3.Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 16 }

    /**
     * DNS：IPv4 优先 + 结果缓存 10 分钟（4.6.0）。
     * OkHttp 4 按 DNS 返回顺序逐个连，每个地址等满 connectTimeout；有的网络 IPv6 不通，原来要白等 8 秒才轮到 IPv4。
     * 只有 IPv6 的主机（如 IPv6 直播源）照常返回 IPv6。
     */
    object FastDns : okhttp3.Dns {
        private const val TTL = 10 * 60_000L
        private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<java.net.InetAddress>>>()
        override fun lookup(hostname: String): List<java.net.InetAddress> {
            val now = System.currentTimeMillis()
            cache[hostname]?.let { (t, l) -> if (now - t < TTL) return l }
            val all = okhttp3.Dns.SYSTEM.lookup(hostname)
            val sorted = order(all)
            cache[hostname] = now to sorted
            return sorted
        }
        fun order(all: List<java.net.InetAddress>): List<java.net.InetAddress> =
            all.filterIsInstance<java.net.Inet4Address>() + all.filter { it !is java.net.Inet4Address }
        fun clear() = cache.clear()
    }

    /**
     * 预连接：先跟视频服务器把 DNS / TCP / TLS 做完，连接留在连接池里（5 分钟），真正播放时直接复用。
     * 只读 1 个字节，失败就算了。
     */
    fun warm(url: String, headers: Map<String, String> = emptyMap()) {
        if (!url.startsWith("http", true)) return
        runCatching {
            val req = Request.Builder().url(url).apply { headersOf(headers).forEach { (k, v) -> header(k, v) } }.header("Range", "bytes=0-0").build()
            client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build().newCall(req).execute().use { it.body?.byteStream()?.read() }
        }
    }

    /** 片源、播放、下载、封面用。采集站证书经常不规范，默认不校验证书；设置里打开「严格校验证书」就换成正常校验 */
    val client: OkHttpClient get() = if (Store.strictTls) strictClient else laxClient

    private val laxClient: OkHttpClient by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true)
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .retryOnConnectionFailure(true)
            .connectionPool(pool).dispatcher(dispatcher).dns(FastDns)
            .build()
    }

    /** 正常校验证书：检查更新、安装包、WebDAV、豆瓣始终用它（防中间人） */
    val strictClient: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true).followSslRedirects(true).retryOnConnectionFailure(true)
            .connectionPool(pool).dispatcher(dispatcher).dns(FastDns).build()
    }

    fun headersOf(extra: Map<String, String>): Map<String, String> {
        val h = linkedMapOf("User-Agent" to UA)
        extra.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) h[k] = v }
        return h
    }

    suspend fun getText(url: String, headers: Map<String, String> = emptyMap(), timeoutSec: Long = 15): String = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).apply { headersOf(headers).forEach { (k, v) -> header(k, v) } }.build()
        val c = client.newBuilder().callTimeout(timeoutSec, TimeUnit.SECONDS).build()
        c.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            r.body?.string() ?: ""
        }
    }

    suspend fun getBytes(url: String, headers: Map<String, String> = emptyMap()): ByteArray = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).apply { headersOf(headers).forEach { (k, v) -> header(k, v) } }.build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RuntimeException("HTTP ${r.code}")
            r.body!!.bytes()
        }
    }

    fun absoluteUrl(rel: String, base: String): String {
        if (rel.startsWith("http://", true) || rel.startsWith("https://", true)) return rel
        val scheme = base.substringBefore("://", "http")
        if (rel.startsWith("//")) return "$scheme:$rel"
        val afterScheme = base.substringAfter("://")
        val host = afterScheme.substringBefore('/')
        if (rel.startsWith("/")) return "$scheme://$host$rel"
        val path = base.substringBefore('?')
        val dir = path.substring(0, path.lastIndexOf('/') + 1)
        return dir + rel
    }
}
