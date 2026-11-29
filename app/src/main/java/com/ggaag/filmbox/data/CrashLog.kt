package com.ggaag.filmbox.data

import android.content.Context
import android.os.Build
import com.ggaag.filmbox.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 本地崩溃日志：只写在本机 files/crash 里，最多留 10 份；设置里可以复制或分享，不上传任何地方 */
object CrashLog {
    private lateinit var dir: File

    fun install(ctx: Context) {
        dir = File(ctx.filesDir, "crash").apply { mkdirs() }
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { write(t, e) }
            prev?.uncaughtException(t, e)
        }
    }

    private fun write(t: Thread, e: Throwable) {
        val sw = StringWriter(); e.printStackTrace(PrintWriter(sw))
        val time = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        File(dir, "crash-$time.txt").writeText(buildString {
            appendLine("影匣 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${if (BuildConfig.TV) "TV" else "Phone"}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL} · ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("线程：${t.name}")
            appendLine(); append(sw)
        })
        list().drop(10).forEach { it.delete() }
    }

    fun list(): List<File> = if (::dir.isInitialized) (dir.listFiles()?.filter { it.name.endsWith(".txt") } ?: emptyList()).sortedByDescending { it.name } else emptyList()
    fun latestText(): String? = list().firstOrNull()?.readText()
    fun clear() { list().forEach { it.delete() } }
}
