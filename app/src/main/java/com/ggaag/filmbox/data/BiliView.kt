package com.ggaag.filmbox.data

import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * B 站视频信息（标题、cid、分 P、宽高）。x/web-interface/view 从 2026 年 9 月起经常整页回 HTTP 412，
 * 所以按顺序试三层，哪层先拿到 code=0 就用哪层：
 *  1. x/web-interface/view（原来的接口，没被拦就最快）
 *  2. x/web-interface/wbi/view（网页现在用的，带 buvid3 Cookie + wbi 签名 w_rid）
 *  3. app.bilibili.com/x/v2/view（安卓客户端接口，appkey 签名，不看 Cookie；返回字段和网页版一致）
 * 视频本身不存在（-404 / 62002 等）时直接报错，不再往下试。
 * q 是 "bvid=BV..." 或 "aid=123"。返回 data 对象。
 */
object BiliView {
    private const val APP_KEY = "1d8b6e7d45233436"
    private const val APP_SEC = "560c52ccd288fed045859ed18bffd973"
    private const val APP_UA = "Mozilla/5.0 BiliDroid/7.80.0 (bbcallen@gmail.com) os/android model/Pixel mobi_app/android build/7800300 channel/master innerVer/7800300 osVer/12 network/2"
    private val MIXIN = intArrayOf(46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35, 27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4, 22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52)
    /** 视频确实不存在 / 不可看，换接口也没用 */
    private val GONE = setOf(-404, 62002, 62004, 62012)

    @Volatile private var buvid = ""
    @Volatile private var mixin = ""
    @Volatile private var mixinAt = 0L

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
    private fun query(m: Map<String, String>) = m.toSortedMap().entries.joinToString("&") { (k, v) -> k + "=" + enc(v) }

    /** 拿一个 JSON；HTTP 非 200 返回 null（412 拦截时 B 站回的是 HTML） */
    private fun get(url: String, ua: String = Shorts.UA, cookie: String? = null): JSONObject? {
        val b = Request.Builder().url(url).header("User-Agent", ua)
        if (ua == Shorts.UA) b.header("Referer", Shorts.REFERER)
        cookie?.let { b.header("Cookie", it) }
        return Net.strictClient.newCall(b.build()).execute().use { r ->
            if (!r.isSuccessful) null else runCatching { JSONObject(r.body!!.string()) }.getOrNull()
        }
    }

    /** wbi 签名用的 mixin key，6 小时换一次 */
    internal fun mixinKey(imgUrl: String, subUrl: String): String {
        fun stem(u: String) = u.substringAfterLast('/').substringBefore('.')
        val raw = stem(imgUrl) + stem(subUrl)
        return MIXIN.map { raw[it] }.joinToString("").take(32)
    }

    internal fun wbiSign(params: Map<String, String>, key: String): String {
        val q = query(params)
        return "$q&w_rid=${md5(q + key)}"
    }

    internal fun appSign(params: Map<String, String>): String {
        val q = query(params + mapOf("appkey" to APP_KEY))
        return "$q&sign=${md5(q + APP_SEC)}"
    }

    private fun wbi(kv: Pair<String, String>): JSONObject? {
        if (buvid.isBlank()) buvid = get("https://api.bilibili.com/x/frontend/finger/spi")?.optJSONObject("data")?.optString("b_3").orEmpty()
        val cookie = buvid.takeIf { it.isNotBlank() }?.let { "buvid3=$it" }
        if (mixin.isBlank() || System.currentTimeMillis() - mixinAt > 6 * 3600_000L) {
            val img = get("https://api.bilibili.com/x/web-interface/nav", cookie = cookie)?.optJSONObject("data")?.optJSONObject("wbi_img") ?: return null
            mixin = mixinKey(img.getString("img_url"), img.getString("sub_url")); mixinAt = System.currentTimeMillis()
        }
        val p = mapOf(kv, "wts" to (System.currentTimeMillis() / 1000).toString())
        return get("https://api.bilibili.com/x/web-interface/wbi/view?" + wbiSign(p, mixin), cookie = cookie)
    }

    private fun app(kv: Pair<String, String>): JSONObject? {
        val p = mapOf(kv, "ts" to (System.currentTimeMillis() / 1000).toString(), "build" to "7800300", "mobi_app" to "android", "platform" to "android")
        return get("https://app.bilibili.com/x/v2/view?" + appSign(p), ua = APP_UA)
    }

    fun view(q: String): JSONObject {
        val kv = q.substringBefore('=') to q.substringAfter('=')
        var last = "B 站暂时拦截了请求，稍后再试"
        val tries: List<Pair<String, () -> JSONObject?>> = listOf(
            "view" to { get("https://api.bilibili.com/x/web-interface/view?$q") },
            "wbi/view" to { wbi(kv) },
            "app view" to { app(kv) },
        )
        for ((name, f) in tries) {
            val o = runCatching { f() }.onFailure { LinkParse.log("B 站 $name 出错：${it.message}") }.getOrNull()
            if (o == null) { LinkParse.log("B 站 $name 被拦（HTTP 非 200），换下一个接口"); continue }
            val code = o.optInt("code", -1)
            if (code == 0 && o.optJSONObject("data") != null) return o.getJSONObject("data")
            val msg = o.optString("message").ifBlank { "B 站返回 $code" }
            if (code in GONE) throw RuntimeException(msg)
            LinkParse.log("B 站 $name 返回 $code $msg，换下一个接口")
            if (code != -352 && code != -412) last = msg
        }
        throw RuntimeException(last)
    }
}
