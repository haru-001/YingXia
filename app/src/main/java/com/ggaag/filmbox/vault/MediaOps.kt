package com.ggaag.filmbox.vault

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import java.io.File
import java.io.OutputStream

/**
 * 加密“移动”进私密空间：记住原来所在文件夹 → 加密 → 删掉原文件（相册里消失）；
 * 解密还原：写回原文件夹（相册里重新出现）→ 从私密空间删除。
 */
object MediaOps {
    private val root get() = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/') + "/"

    /** 文档 URI / 文件 → MediaStore URI（拿不到返回 null） */
    fun mediaUri(ctx: Context, u: Uri): Uri? = when {
        u.authority == MediaStore.AUTHORITY -> u
        Build.VERSION.SDK_INT >= 29 && runCatching { DocumentsContract.isDocumentUri(ctx, u) }.getOrDefault(false) ->
            runCatching { MediaStore.getMediaUri(ctx, u) }.getOrNull()
        else -> null
    }

    /** 原文件所在文件夹，相对存储根目录，例如 "DCIM/Camera/"；不知道返回 "" */
    fun origDir(ctx: Context, u: Uri): String = runCatching {
        if (u.scheme == "file") return@runCatching rel(File(u.path!!).parent ?: "")
        if (u.authority == "com.android.externalstorage.documents") {
            val id = DocumentsContract.getDocumentId(u)
            if (id.startsWith("primary:")) return@runCatching id.removePrefix("primary:").substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
        }
        val m = mediaUri(ctx, u) ?: return@runCatching ""
        if (Build.VERSION.SDK_INT >= 29) {
            ctx.contentResolver.query(m, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: ""
        } else {
            @Suppress("DEPRECATION")
            val data = ctx.contentResolver.query(m, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            data?.let { rel(File(it).parent ?: "") } ?: ""
        }
    }.getOrDefault("")

    private fun rel(absDir: String): String {
        val d = absDir.trimEnd('/') + "/"
        return if (d.startsWith(root)) d.removePrefix(root) else ""
    }

    fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "video/mp4"

    /** 不用弹窗就能删的情况：自己的文件、Android 10 及以下有存储权限、文档提供方支持删除 */
    fun tryDelete(ctx: Context, u: Uri): Boolean = runCatching {
        when {
            u.scheme == "file" -> File(u.path!!).delete()
            u.authority == MediaStore.AUTHORITY -> ctx.contentResolver.delete(u, null, null) > 0
            DocumentsContract.isDocumentUri(ctx, u) -> DocumentsContract.deleteDocument(ctx.contentResolver, u)
            else -> false
        }
    }.getOrDefault(false)

    /** 能否直接按路径读写任意文件夹：Android 11+ 开了「所有文件访问」，或 Android 10 及以下有存储权限 */
    fun canWriteAnywhere(ctx: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT == 29 -> Environment.isExternalStorageLegacy() && !needLegacyWrite(ctx)
        else -> !needLegacyWrite(ctx)
    }

    /** MediaStore 条目 → 绝对路径 */
    @Suppress("DEPRECATION")
    fun pathOf(ctx: Context, u: Uri): String? = runCatching {
        if (u.scheme == "file") return@runCatching u.path
        val m = mediaUri(ctx, u) ?: return@runCatching null
        ctx.contentResolver.query(m, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** 有全部文件权限时直接删（不弹窗） */
    fun deleteDirect(ctx: Context, u: Uri): Boolean {
        val m = mediaUri(ctx, u)
        val path = pathOf(ctx, u)
        if (m != null && runCatching { ctx.contentResolver.delete(m, null, null) > 0 }.getOrDefault(false)) return true
        if (path != null && File(path).delete()) {
            MediaScannerConnection.scanFile(ctx, arrayOf(path), null, null)
            m?.let { runCatching { ctx.contentResolver.delete(it, null, null) } }
            return true
        }
        return tryDelete(ctx, u)
    }

    /** 把明文写回存储；返回最终位置（相对路径），失败抛异常 */
    fun writeOut(ctx: Context, name: String, wantDir: String, write: (OutputStream) -> Unit): String {
        val mime = mimeOf(name)
        val fallback = "Movies/影匣/"
        var dir = wantDir.trim('/').let { if (it.isEmpty()) fallback else "$it/" }
        if (Build.VERSION.SDK_INT >= 29 && !canWriteAnywhere(ctx)) {
            val top = dir.substringBefore('/')
            val collection = when {
                top.equals("Download", true) -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                top in listOf("DCIM", "Movies", "Pictures") -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else -> { dir = fallback; MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) }
            }
            fun insert(c: Uri, d: String) = ctx.contentResolver.insert(c, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, d); put(MediaStore.MediaColumns.IS_PENDING, 1)
            })
            val uri = runCatching { insert(collection, dir) }.getOrNull()
                ?: insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), fallback).also { dir = fallback }
                ?: error("无法写入存储")
            try {
                ctx.contentResolver.openOutputStream(uri)!!.use(write)
                ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }; throw e
            }
            return dir + name
        }
        @Suppress("DEPRECATION")
        var d = File(Environment.getExternalStorageDirectory(), dir)
        if (!d.exists() && !d.mkdirs()) { dir = fallback; @Suppress("DEPRECATION") run { d = File(Environment.getExternalStorageDirectory(), dir) }; d.mkdirs() }
        var f = File(d, name); var i = 1
        val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
        while (f.exists()) { f = File(d, "$base ($i)" + if (ext.isNotEmpty()) ".$ext" else ""); i++ }
        try { java.io.FileOutputStream(f).use(write) } catch (e: Exception) { f.delete(); throw e }
        MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), arrayOf(mime), null)
        return dir + f.name
    }

    fun needLegacyWrite(ctx: Context) = Build.VERSION.SDK_INT <= 29 &&
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
}

/**
 * 删除原文件。Android 11+ 一次系统确认弹窗批量删除；Android 10 及以下用存储权限直接删。
 * onDone(未能删除的个数)
 */
@Composable
fun rememberOriginalDeleter(onDone: (failed: Int) -> Unit): (List<Uri>) -> Unit {
    val ctx = LocalContext.current
    var failedBefore by remember { mutableIntStateOf(0) }
    var askCount by remember { mutableIntStateOf(0) }
    var waitingPerm by remember { mutableStateOf<List<Uri>?>(null) }
    val sysDelete = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        Vault.holdLock = false
        onDone(failedBefore + if (r.resultCode == Activity.RESULT_OK) 0 else askCount)
    }
    fun run(uris: List<Uri>) {
        if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) {
            onDone(uris.count { !MediaOps.deleteDirect(ctx, it) }); return
        }
        var failed = 0
        val ask = ArrayList<Uri>()
        for (u in uris) {
            if (Build.VERSION.SDK_INT >= 30) {
                val m = MediaOps.mediaUri(ctx, u)
                if (m != null) { ask += m; continue }
                if (!MediaOps.tryDelete(ctx, u)) failed++
            } else {
                val m = MediaOps.mediaUri(ctx, u)
                if (!MediaOps.tryDelete(ctx, u) && (m == null || !MediaOps.tryDelete(ctx, m))) failed++
            }
        }
        if (ask.isEmpty()) { onDone(failed); return }
        failedBefore = failed; askCount = ask.size
        try {
            Vault.holdLock = true
            sysDelete.launch(IntentSenderRequest.Builder(MediaStore.createDeleteRequest(ctx.contentResolver, ask).intentSender).build())
        } catch (e: Exception) { Vault.holdLock = false; onDone(failed + ask.size) }
    }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        Vault.holdLock = false
        waitingPerm?.let { l -> waitingPerm = null; run(l) }
    }
    return { uris ->
        if (uris.isNotEmpty()) {
            if (MediaOps.needLegacyWrite(ctx)) { waitingPerm = uris; Vault.holdLock = true; perm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }
            else run(uris)
        }
    }
}
