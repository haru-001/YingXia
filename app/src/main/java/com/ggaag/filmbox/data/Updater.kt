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
 * 应用内更新，两种来源：
 *  1) GitHub Releases（推荐）：更新地址填 https://github.com/用户/仓库 或直接 用户/仓库。
 *     GitHub Actions 编译的包会自动填上自己的仓库，打 v4.2.0 这样的 tag 发布后，App 就能检查到。
 *     先走 api.github.com（带更新说明）；被限流或连不上时，改用 github.com/…/releases/latest 跳转拿到 tag，按文件名拼下载地址。
 *     可选「下载加速前缀」（如 https://ghfast.top/），国内直连 github.com 慢时用。
 *  2) 自建 version.json：{"versionCode":18,"versionName":"4.2.0","apk_phone":"…","apk_tv":"…","notes":"…","force":false,"sha256":"可选"}
 *  手机版只认文件名带 Phone 的包，电视盒子版只认带 TV 的包，不会装错。
 */
object Updater {
    data class Info(val code: Int, val name: String, val apk: String, val notes: String, val force: Boolean, val sha256: String, val size: Long)

    private val tv get() = BuildConfig.TV
    private val tag get() = if (tv) "TV" else "Phone"

    /** "用户/仓库"、"https://github.com/用户/仓库/…"、"https://api.github.com/repos/用户/仓库/…" → "用户/仓库"；不是 GitHub 返回 null */
    fun githubRepo(url: String): String? {
        val u = url.trim().removeSuffix("/").removeSuffix(".git")
        Regex("""^([\w.-]+)/([\w.-]+)$""").matchEntire(u)?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
        Regex("""^https?://(?:www\.)?github\.com/([\w.-]+)/([\w.-]+)""").find(u)?.let { return "${it.groupValues[1]}/${it.groupValues[2].removeSuffix(".git")}" }
        Regex("""^https?://api\.github\.com/repos/([\w.-]+)/([\w.-]+)""").find(u)?.let { return "${it.groupValues[1]}/${it.groupValues[2]}" }
        return null
    }

    fun mirrored(url: String): String {
        val m = Store.updateMirror.trim()
        return if (m.startsWith("http") && url.startsWith("https://github.com/")) m.trimEnd('/') + "/" + url else url
    }

    suspend fun check(url: String = Store.updateUrl): Result<Info?> = withContext(Dispatchers.IO) {
        runCatching {
            require(url.isNotBlank()) { "还没设置更新地址" }
            val repo = githubRepo(url)
            val info = if (repo != null) githubCheck(repo) else {
                require(url.startsWith("http")) { "更新地址不对：填 GitHub 仓库或 version.json 地址" }
                val j = JSONObject(fetch(url))
                Info(j.optInt("versionCode", j.optInt("code")), j.optString("versionName", j.optString("name")),
                    resolve(url, j.optString(if (tv) "apk_tv" else "apk_phone").ifBlank { j.optString(if (tv) "apk_armv7" else "apk_arm64") }.ifBlank { j.optString("apk", j.optString("url")) }),
                    j.optString("notes", j.optString("changelog")), j.optBoolean("force"), j.optString("sha256").lowercase(), j.optLong("size"))
            }
            Store.updateLastCheck = System.currentTimeMillis()
            require(info.apk.startsWith("http")) { "没找到安装包地址" }
            if (info.code > BuildConfig.VERSION_CODE) info else null
        }
    }

    private fun fetch(url: String): String =
        Net.strictClient.newCall(Request.Builder().url(url).header("Cache-Control", "no-cache").header("Accept", "application/json").build())
            .execute().use { r -> check(r.isSuccessful) { "HTTP ${r.code}" }; r.body!!.string() }

    private fun githubCheck(repo: String): Info {
        val api = runCatching { github(JSONObject(fetch("https://api.github.com/repos/$repo/releases/latest"))) }
        api.getOrNull()?.let { return it }
        // API 被限流（每小时 60 次）或连不上：看 releases/latest 跳到哪个 tag，按工作流的文件名拼地址
        val tag = runCatching {
            Net.strictClient.newBuilder().followRedirects(false).build()
                .newCall(Request.Builder().url(mirrored("https://github.com/$repo/releases/latest")).build()).execute()
                .use { r -> r.header("Location")?.substringAfterLast("/tag/", "")?.takeIf { it.isNotBlank() } }
        }.getOrNull() ?: throw api.exceptionOrNull() ?: IllegalStateException("仓库里还没有发布 Release")
        val name = tag.removePrefix("v").substringBefore('+').substringBefore('(')
        val apk = "https://github.com/$repo/releases/download/$tag/YingXia_v${name}_${this.tag}.apk"
        return Info(codeOf(tag, name), name, apk, "", false, "", 0)
    }

    private fun github(j: JSONObject): Info {
        val tag = j.optString("tag_name")
        val a = j.getJSONArray("assets")
        val apks = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("name").endsWith(".apk") }
        fun mine(n: String) = if (tv) ("_tv" in n || "-tv" in n || "armv7" in n) else ("_phone" in n || "-phone" in n || "arm64" in n)
        val apk = apks.firstOrNull { mine(it.optString("name").lowercase()) } ?: error("Release 里没有${if (tv) "电视盒子" else "手机"}版的安装包")
        val name = tag.removePrefix("v").substringBefore('+').substringBefore('(')
        return Info(codeOf(tag, name), name, apk.optString("browser_download_url"), j.optString("body"), false, "", apk.optLong("size"))
    }

    /** tag 例：v4.2.0+18 / 4.2.0(18) / v4.2.0 —— 没写 versionCode 时按版本号比较 */
    private fun codeOf(tag: String, name: String) =
        Regex("""[+(](\d+)""").find(tag)?.groupValues?.get(1)?.toInt() ?: if (newer(name, BuildConfig.VERSION_NAME)) BuildConfig.VERSION_CODE + 1 else 0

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
        Net.strictClient.newCall(Request.Builder().url(mirrored(info.apk)).build()).execute().use { r ->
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
