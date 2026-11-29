package com.ggaag.filmbox.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.ggaag.filmbox.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * 应用内更新。服务器上放一个 version.json：
 * {"versionCode":12,"versionName":"2.0.0","apk":"YingXia-2.0.0.apk","notes":"更新内容","force":false,"sha256":"可选"}
 * apk 可以是完整地址，也可以是相对 version.json 的文件名；分包发布时可再写 apk_arm64 / apk_armv7，精简版读 apk_lite_arm64 / apk_lite_armv7。
 * 也兼容 GitHub：https://api.github.com/repos/<用户>/<仓库>/releases/latest（tag 写 v2.0.0 或 2.0.0+12）。
 */
object Updater {
    data class Info(val code: Int, val name: String, val apk: String, val notes: String, val force: Boolean, val sha256: String, val size: Long)

    suspend fun check(url: String = Store.updateUrl): Result<Info?> = withContext(Dispatchers.IO) {
        runCatching {
            require(url.startsWith("http")) { "还没设置更新地址" }
            val body = Net.strictClient.newCall(Request.Builder().url(url).header("Cache-Control", "no-cache").header("Accept", "application/json").build())
                .execute().use { r -> check(r.isSuccessful) { "HTTP ${r.code}" }; r.body!!.string() }
            val j = JSONObject(body)
            val info = if (j.has("assets")) github(j) else Info(
                j.optInt("versionCode", j.optInt("code")), j.optString("versionName", j.optString("name")),
                resolve(url, j.optString(abiKey()).ifBlank { j.optString("apk", j.optString("url")) }), j.optString("notes", j.optString("changelog")),
                j.optBoolean("force"), j.optString("sha256").lowercase(), j.optLong("size"))
            Store.updateLastCheck = System.currentTimeMillis()
            require(info.apk.startsWith("http")) { "version.json 里没有 apk 地址" }
            if (info.code > BuildConfig.VERSION_CODE) info else null
        }
    }

    private fun github(j: JSONObject): Info {
        val tag = j.optString("tag_name")
        val a = j.getJSONArray("assets")
        val apks = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("name").endsWith(".apk") }
        val tag64 = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
        val lite = BuildConfig.FLAVOR == "lite"
        fun abiOk(n: String) = if (tag64) "arm64" in n else "armeabi" in n || "v7a" in n
        // 精简版只认文件名带 lite 的包，完整版不选 lite 包，避免互相覆盖
        val apk = apks.firstOrNull { it.optString("name").let { n -> abiOk(n) && ("lite" in n.lowercase()) == lite } }
            ?: apks.firstOrNull { ("lite" in it.optString("name").lowercase()) == lite } ?: error("Release 里没有对应的 APK")
        // tag 例：v2.0.0+12 / 2.0.0(12) / v2.0.0 —— 没写 versionCode 时按版本号比较
        val name = tag.removePrefix("v").substringBefore('+').substringBefore('(')
        val code = Regex("""[+(](\d+)""").find(tag)?.groupValues?.get(1)?.toInt() ?: if (newer(name, BuildConfig.VERSION_NAME)) BuildConfig.VERSION_CODE + 1 else 0
        return Info(code, name, apk.optString("browser_download_url"), j.optString("body"), false, "", apk.optLong("size"))
    }

    /** version.json 可以分别给 apk_arm64 / apk_armv7，没有就用通用的 apk */
    private fun abiKey() = (if (BuildConfig.FLAVOR == "lite") "apk_lite_" else "apk_") + if (Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a") "arm64" else "armv7"

    private fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { s -> s.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }; val y = b.split('.').map { s -> s.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) { val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }; if (d != 0) return d > 0 }
        return false
    }

    private fun resolve(base: String, s: String): String = if (s.isBlank() || s.startsWith("http")) s else runCatching { java.net.URI(base).resolve(s).toString() }.getOrDefault(s)

    private fun file(ctx: Context) = File(File(ctx.cacheDir, "update").apply { mkdirs() }, "update.apk")

    /** 下载并校验，返回 APK 文件 */
    suspend fun download(ctx: Context, info: Info, progress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val f = file(ctx); val tmp = File(f.path + ".part")
        tmp.delete()
        Net.strictClient.newCall(Request.Builder().url(info.apk).build()).execute().use { r ->
            check(r.isSuccessful) { "下载失败 HTTP ${r.code}" }
            val total = r.body!!.contentLength().takeIf { it > 0 } ?: info.size
            val md = MessageDigest.getInstance("SHA-256")
            r.body!!.byteStream().use { inp ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024); var done = 0L; var last = 0L
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (total > 0 && done - last > 256 * 1024) { last = done; progress(done.toFloat() / total) }
                    }
                }
            }
            if (info.sha256.isNotBlank()) {
                val got = md.digest().joinToString("") { "%02x".format(it) }
                check(got == info.sha256) { "安装包校验失败（SHA-256 不一致）" }
            }
        }
        // 确认是本 App 的新版本，避免装错包
        val pi = ctx.packageManager.getPackageArchiveInfo(tmp.path, 0) ?: run { tmp.delete(); error("下载的文件不是有效的安装包") }
        if (pi.packageName != ctx.packageName) { tmp.delete(); error("安装包不是影匣（${pi.packageName}）") }
        // 签名必须和当前安装的一致（否则系统也装不上，提前拦下被篡改的包）
        if (!sameSigner(ctx, tmp.path)) { tmp.delete(); error("安装包签名和当前版本不一致，已拦截") }
        f.delete(); tmp.renameTo(f); progress(1f)
        f
    }

    @Suppress("DEPRECATION")
    private fun sameSigner(ctx: Context, apk: String): Boolean = runCatching {
        val pm = ctx.packageManager
        fun sigs(p: android.content.pm.PackageInfo?): Set<String> = if (Build.VERSION.SDK_INT >= 28)
            p?.signingInfo?.let { si -> (if (si.hasMultipleSigners()) si.apkContentsSigners else si.signingCertificateHistory)?.map { it.toCharsString() }?.toSet() } ?: emptySet()
            else p?.signatures?.map { it.toCharsString() }?.toSet() ?: emptySet()
        val flag = if (Build.VERSION.SDK_INT >= 28) android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES else android.content.pm.PackageManager.GET_SIGNATURES
        val mine = sigs(pm.getPackageInfo(ctx.packageName, flag))
        val other = sigs(pm.getPackageArchiveInfo(apk, flag))
        if (mine.isEmpty() || other.isEmpty()) true else mine.intersect(other).isNotEmpty()
    }.getOrDefault(true)

    /** 能否直接拉起安装（Android 8+ 需要「安装未知应用」权限） */
    fun canInstall(ctx: Context) = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) runCatching {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun install(ctx: Context, f: File) {
        val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f) else Uri.fromFile(f)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
