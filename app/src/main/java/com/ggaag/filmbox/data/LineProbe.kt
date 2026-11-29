package com.ggaag.filmbox.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** 线路测速：取线路第一集，测首包延迟 + 前 512KB 下载速度（m3u8 会顺着找到第一个切片）。 */
object LineProbe {
    data class Result(val ms: Long, val bytesPerSec: Long) {
        val ok get() = ms >= 0
        fun label() = when {
            !ok -> "超时"
            bytesPerSec > 0 -> fmtRate(bytesPerSec)
            else -> "${ms}ms"
        }
        /** 越大越好 */
        fun score(): Double = if (!ok) -1.0 else if (bytesPerSec > 0) bytesPerSec.toDouble() else 1e6 / (ms + 1)
    }

    private fun fmtRate(b: Long) = if (b >= 1024 * 1024) String.format("%.1fMB/s", b / 1048576.0) else "${b / 1024}KB/s"

    fun isDirect(u: String) = u.startsWith("http") && Regex("\\.(m3u8|mp4|flv|mkv)(\\?|$)", RegexOption.IGNORE_CASE).containsMatchIn(u)

    suspend fun probe(url: String, headers: Map<String, String> = emptyMap()): Result = withContext(Dispatchers.IO) {
        withTimeoutOrNull(12_000) { runCatching { doProbe(url, headers) }.getOrNull() } ?: Result(-1, 0)
    }

    private fun get(url: String, headers: Map<String, String>, range: Boolean = false) =
        Request.Builder().url(url).apply { Net.headersOf(headers).forEach { (k, v) -> header(k, v) }; if (range) header("Range", "bytes=0-524287") }.build()

    private fun doProbe(url: String, headers: Map<String, String>): Result {
        val t0 = System.currentTimeMillis()
        var target = url
        if (url.contains(".m3u8", true)) {
            var u = url
            for (depth in 0 until 3) {
                var final = u
                val text = Net.client.newCall(get(u, headers)).execute().use { r ->
                    if (!r.isSuccessful) return Result(-1, 0)
                    final = r.request.url.toString(); r.body!!.string()
                }
                val first = text.lines().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: return Result(System.currentTimeMillis() - t0, 0)
                val abs = final.toHttpUrlOrNull()?.resolve(first)?.toString() ?: return Result(System.currentTimeMillis() - t0, 0)
                target = abs
                if (!text.contains("#EXT-X-STREAM-INF")) break
                u = abs
            }
        }
        val ms = System.currentTimeMillis() - t0
        val t1 = System.currentTimeMillis()
        var n = 0L
        Net.client.newCall(get(target, headers, true)).execute().use { r ->
            if (!r.isSuccessful) return Result(ms, 0)
            val src = r.body!!.byteStream(); val buf = ByteArray(32 * 1024)
            while (n < 524288) { val k = src.read(buf); if (k < 0) break; n += k }
        }
        val dt = (System.currentTimeMillis() - t1).coerceAtLeast(1)
        return Result(ms, if (n >= 64 * 1024) n * 1000 / dt else 0)
    }

}
