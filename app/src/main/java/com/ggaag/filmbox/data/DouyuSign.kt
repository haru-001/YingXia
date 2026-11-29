package com.ggaag.filmbox.data

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 斗鱼播放签名：homeH5Enc 返回一段混淆 JS，里面定义 ub98484234(rid, did, tt)，算出 "v=..&did=..&tt=..&sign=.."。
 * 它会调用 CryptoJS.MD5，这里在隐藏 WebView 里放一个 CryptoJS 替身，MD5 交给 Java 算。
 * 斗鱼换混淆方式也不用改代码，JS 每次都是现拿的。
 */
object DouyuSign {
    lateinit var app: Context
    fun init(ctx: Context) { app = ctx.applicationContext }

    private class Md5 {
        @JavascriptInterface fun hex(s: String): String = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun sign(encJs: String, rid: String, did: String, tt: Long): String = withTimeout(10_000) {
        suspendCancellableCoroutine { cont ->
            Handler(Looper.getMainLooper()).post {
                try {
                    val wv = WebView(app)
                    wv.settings.javaScriptEnabled = true
                    wv.addJavascriptInterface(Md5(), "__md5")
                    val js = "var CryptoJS={MD5:function(s){return {toString:function(){return __md5.hex(String(s));}}}};\n" +
                        encJs + "\n;ub98484234('" + rid + "','" + did + "'," + tt + ");"
                    // addJavascriptInterface 要等页面加载后才生效，先加载一个空页面
                    wv.webViewClient = object : android.webkit.WebViewClient() {
                        var done = false
                        override fun onPageFinished(view: WebView, url: String?) {
                            if (done) return; done = true
                            view.evaluateJavascript(js) { r ->
                                val out = r?.trim()?.removeSurrounding("\"")?.replace("\\u0026", "&").orEmpty()
                                view.destroy()
                                if (out.contains("sign=")) cont.resume(out) else cont.resumeWithException(IllegalStateException("斗鱼签名失败"))
                            }
                        }
                    }
                    wv.loadDataWithBaseURL("https://www.douyu.com/", "<html><body></body></html>", "text/html", "utf-8", null)
                } catch (e: Throwable) { if (cont.isActive) cont.resumeWithException(e) }
            }
        }
    }
}
