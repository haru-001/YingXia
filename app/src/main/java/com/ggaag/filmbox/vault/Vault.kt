package com.ggaag.filmbox.vault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.math.BigInteger
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

data class VaultItem(
    val id: String, val name: String, val size: Long, val duration: Long, val added: Long,
    val vrMode: String = "", // 记住上次的 VR 设置
    val orig: String = "",   // 原来所在文件夹（相对存储根目录），解密时还原回去
    val full: Boolean = true, // false = 快速加密（只加密了头尾和抽样块），后台补全后变 true
    val src: String = "",     // 移入过程中的原始路径（崩溃恢复用），完成后清空
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("size", size); put("dur", duration); put("t", added); put("vr", vrMode); put("o", orig)
        put("full", full); if (src.isNotEmpty()) put("src", src)
    }
    companion object {
        fun fromJson(o: JSONObject) = VaultItem(o.getString("id"), o.optString("name"), o.optLong("size"), o.optLong("dur"), o.optLong("t"),
            o.optString("vr"), o.optString("o"), o.optBoolean("full", true), o.optString("src"))
    }
}

/** 批量导入结果：toDelete 是还需要删除原文件的（复制模式）；moved 是已经「搬进来」的（原文件已不存在） */
data class ImportResult(val okCount: Int, val toDelete: List<Uri>, val fail: List<String>)

/**
 * 加密库 v3
 *  - 密钥分层：随机 256 位 DEK 加密所有文件；密码 → PBKDF2-HMAC-SHA256(12 万次) → KEK，meta.json 只存 GCM(KEK, DEK)。
 *    改密码只重新包装 32 字节，不碰视频。旧版（DEK = 密码派生密钥）解锁时自动迁移，旧文件不用重加密。
 *  - FBV2（新）：库目录在 /sdcard/.FilmBoxVault，同一分区 renameTo 秒级搬入，原地 AES-CTR；先快速加密，后台补全完整加密。
 *    跨分区或没有「所有文件访问」权限时回退为复制 + 完整加密，同样写成 FBV2。
 *  - FBV1（旧）：文件头 "FBV1" + IV，仍可播放 / 还原。
 *  - 列表用 AES-GCM 存成 index.enc；缩略图加密。
 */
object Vault {
    private const val MAGIC = "FBV1"
    const val HEADER = 20
    private const val ITER = 120_000
    private const val CHECK = "filmbox-vault"

    private lateinit var dir: File
    private lateinit var appCtx: Context
    @Volatile private var key: ByteArray? = null

    private val _items = MutableStateFlow<List<VaultItem>>(emptyList())
    val items: StateFlow<List<VaultItem>> = _items
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked

    /** 选文件 / 系统弹窗时会触发 onStop，此时不要自动上锁 */
    @Volatile var holdLock = false

    private val thumbCache = LruCache<String, Bitmap>(60)

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        SealV2.defaultAlg = if (cpuHasAes()) 0 else 1
        dir = File(ctx.filesDir, "vault").apply { mkdirs() }
        File(dir, "thumbs").mkdirs()
    }

    @Suppress("DEPRECATION")
    private val extRoot: File get() = Environment.getExternalStorageDirectory()
    /** 共享存储上的库目录（和相册同一分区，搬入只需改名） */
    val extDir: File get() = File(extRoot, ".FilmBoxVault")

    /** CPU 有 AES 指令（几乎所有 arm64、x86）就用 AES-CTR，否则（老 armv7）用 ChaCha20 */
    private fun cpuHasAes(): Boolean = runCatching {
        File("/proc/cpuinfo").readLines().filter { it.startsWith("Features") || it.startsWith("flags") }
            .let { l -> if (l.isEmpty()) true else l.any { line -> line.substringAfter(':').split(' ').contains("aes") } }
    }.getOrDefault(true)
    private fun ensureExtDir(): File? = runCatching {
        extDir.apply { mkdirs(); File(this, ".nomedia").let { if (!it.exists()) it.createNewFile() } }.takeIf { it.isDirectory && it.canWrite() }
    }.getOrNull()

    private val metaFile get() = File(dir, "meta.json")
    private val indexFile get() = File(dir, "index.enc")
    fun file(id: String): File {
        val e = File(extDir, "$id.vbx")
        if (runCatching { e.exists() }.getOrDefault(false)) return e
        return File(dir, "$id.vbx")
    }
    private fun thumbFile(id: String) = File(dir, "thumbs/$id.thm")

    fun isSetUp() = metaFile.exists()
    fun keyOrNull() = key

    private fun derive(pwd: String, salt: ByteArray): ByteArray {
        // 手写 PBKDF2-HMAC-SHA256（系统自带的 PBKDF2WithHmacSHA256 要 Android 8.0+，这样 5.0 也能用）
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pwd.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        mac.update(salt); mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal(); val t = u.copyOf()
        for (i in 1 until ITER) { u = mac.doFinal(u); for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte() }
        return t
    }

    private fun gcmEnc(k: ByteArray, data: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        return iv + c.doFinal(data)
    }
    private fun gcmDec(k: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, data, 0, 12))
        return c.doFinal(data, 12, data.size - 12)
    }
    private fun b64(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP)
    private fun unb64(s: String) = Base64.decode(s, Base64.NO_WRAP)

    private fun writeMeta(salt: ByteArray, kek: ByteArray, dek: ByteArray, at: File = dir) {
        val tmp = File(at, "meta.tmp")
        tmp.writeText(JSONObject().apply {
            put("v", 2); put("salt", b64(salt)); put("iter", ITER)
            put("check", b64(gcmEnc(dek, CHECK.toByteArray())))
            put("wdek", b64(gcmEnc(kek, dek)))
        }.toString())
        tmp.renameTo(File(at, "meta.json"))
    }

    /** 用密码解出 DEK；密码错返回 null。旧版 meta 会顺便迁移成密钥分层 */
    private fun dekFor(pwd: String): ByteArray? {
        val m = JSONObject(metaFile.readText())
        val salt = unb64(m.getString("salt"))
        val kek = derive(pwd, salt)
        if (m.has("wdek")) return runCatching { gcmDec(kek, unb64(m.getString("wdek"))) }.getOrNull()
        val ok = runCatching { String(gcmDec(kek, unb64(m.getString("check")))) == CHECK }.getOrDefault(false)
        if (!ok) return null
        writeMeta(salt, kek, kek) // 迁移：旧文件都是用派生密钥加密的，直接把它当 DEK
        return kek
    }

    suspend fun setUp(pwd: String) = withContext(Dispatchers.Default) {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val dek = ByteArray(32).also { SecureRandom().nextBytes(it) }
        writeMeta(salt, derive(pwd, salt), dek)
        key = dek; _items.value = emptyList(); saveIndex(); _unlocked.value = true
    }

    suspend fun unlock(pwd: String): Boolean = withContext(Dispatchers.Default) {
        val k = dekFor(pwd) ?: return@withContext false
        onUnlocked(k); true
    }

    fun bioFile() = File(dir, "bio.json")

    /** 指纹解锁拿到的主密钥（DEK） */
    fun unlockWithKey(k: ByteArray): Boolean {
        val m = JSONObject(metaFile.readText())
        val ok = runCatching { String(gcmDec(k, unb64(m.getString("check")))) == CHECK }.getOrDefault(false)
        if (!ok) return false
        onUnlocked(k); return true
    }

    private fun onUnlocked(k: ByteArray) {
        key = k; loadIndex(); _unlocked.value = true
        VaultSealer.onUnlocked(appCtx, k, dir)
    }

    /** 改密码：只重新包装 DEK，秒级完成，指纹也不用重开 */
    suspend fun changePassword(old: String, new: String, progress: (Float) -> Unit): Boolean = withContext(Dispatchers.Default) {
        val dek = dekFor(old) ?: return@withContext false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writeMeta(salt, derive(new, salt), dek)
        progress(1f)
        if (key == null) onUnlocked(dek)
        true
    }

    fun lock() { key = null; _unlocked.value = false; _items.value = emptyList(); thumbCache.evictAll() }

    private fun loadIndex() {
        val k = key ?: return
        _items.value = if (!indexFile.exists()) emptyList() else runCatching {
            val a = JSONArray(String(gcmDec(k, indexFile.readBytes())))
            (0 until a.length()).map { VaultItem.fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    private val indexLock = Any()
    private fun saveIndex() {
        val k = key ?: return
        synchronized(indexLock) {
            val a = JSONArray().apply { _items.value.forEach { put(it.toJson()) } }
            val tmp = File(dir, "index.tmp"); tmp.writeBytes(gcmEnc(k, a.toString().toByteArray())); tmp.renameTo(indexFile)
        }
    }
    private fun updateItems(f: (List<VaultItem>) -> List<VaultItem>) { synchronized(indexLock) { _items.value = f(_items.value) }; saveIndex() }

    /** 后台加密用：库上锁后列表被清空，这里直接改索引文件 */
    internal fun markFull(id: String, k: ByteArray, space: File) {
        synchronized(indexLock) {
            if (_unlocked.value && space == dir) { _items.value = _items.value.map { if (it.id == id) it.copy(full = true) else it }; saveIndex(); return }
            runCatching {
                val idx = File(space, "index.enc")
                val a = JSONArray(String(gcmDec(k, idx.readBytes())))
                for (i in 0 until a.length()) { val o = a.getJSONObject(i); if (o.optString("id") == id) o.put("full", true) }
                val tmp = File(space, "index.tmp"); tmp.writeBytes(gcmEnc(k, a.toString().toByteArray())); tmp.renameTo(idx)
            }
        }
    }

    // ------------------------------------------------------------------ CTR（实现在 Crypto.kt，纯 JVM，单元测试可直接跑）
    fun ctrIv(iv: ByteArray, blockIndex: Long) = Crypto.ctrIv(iv, blockIndex)
    fun ctrCipher(k: ByteArray, iv: ByteArray, pos: Long) = Crypto.ctrCipher(k, iv, pos)
    internal fun pump(input: InputStream, output: OutputStream, transform: (ByteArray, Int) -> Int, onBytes: (Long) -> Unit) =
        Crypto.pump(input, output, transform, onBytes)

    /** 旧格式写入（只剩缩略图在用） */
    private fun encryptStream(input: InputStream, out: File, k: ByteArray, onBytes: (Long) -> Unit) {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/CTR/NoPadding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(iv))
        FileOutputStream(out).use { os ->
            os.write(MAGIC.toByteArray()); os.write(iv)
            pump(input, os, { b, n -> c.update(b, 0, n, b, 0) }, onBytes)
            c.doFinal()?.let { if (it.isNotEmpty()) os.write(it) }
        }
    }

    /** FBV1 读取 */
    private class V1Reader(f: File, private val k: ByteArray) : VReader {
        private val raf = RandomAccessFile(f, "r")
        private val iv: ByteArray
        override val length: Long = f.length() - HEADER
        private var cipher: Cipher? = null
        private var cipherPos = -1L
        init {
            val head = ByteArray(HEADER); raf.readFully(head)
            if (String(head, 0, 4) != MAGIC) { raf.close(); throw IOException("不是加密库文件") }
            iv = head.copyOfRange(4, 20)
        }
        override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
            if (pos >= length) return -1
            raf.seek(HEADER + pos)
            val n = raf.read(b, off, minOf(len.toLong(), length - pos).toInt()); if (n <= 0) return -1
            if (cipher == null || cipherPos != pos) cipher = ctrCipher(k, iv, pos)
            cipher!!.update(b, off, n, b, off); cipherPos = pos + n
            return n
        }
        override fun close() = raf.close()
    }

    /** 打开加密视频的明文读取器（自动识别 FBV1/FBV2） */
    fun openReader(id: String, k: ByteArray = key ?: throw IOException("加密库已上锁")): VReader {
        val f = file(id)
        return if (SealV2.isV2(f)) SealV2.Reader(f, k) else V1Reader(f, k)
    }

    /** 顺序读取的明文流 */
    class ReaderStream(private val r: VReader, start: Long = 0) : InputStream() {
        private var pos = start
        private val one = ByteArray(1)
        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        override fun read(b: ByteArray, off: Int, len: Int): Int { val n = r.read(pos, b, off, len); if (n > 0) pos += n; return n }
        override fun close() = r.close()
    }


    fun plainSize(id: String): Long {
        val f = file(id)
        return SealV2.footerOf(f)?.plainLen ?: (f.length() - HEADER).coerceAtLeast(0)
    }

    // ------------------------------------------------------------------ 导入 / 导出
    private fun queryName(uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path!!).name
        return appCtx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "video_${System.currentTimeMillis()}.mp4"
    }

    private fun probe(uri: Uri): Pair<Long, ByteArray?> {
        val r = MediaMetadataRetriever()
        return try {
            if (uri.scheme == "file") r.setDataSource(uri.path) else r.setDataSource(appCtx, uri)
            val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val at = minOf(dur * 1000 / 10, 10_000_000L)
            // Android 8.1+ 直接让解码器出 480 宽的小图，比先解整帧 4K 再缩放快很多
            val bmp = if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480)
                else r.getFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            val jpg = bmp?.let { b ->
                val scale = 480f / maxOf(b.width, 1)
                val s = if (scale < 1f) Bitmap.createScaledBitmap(b, 480, (b.height * scale).toInt().coerceAtLeast(1), true) else b
                ByteArrayOutputStream().also { s.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
            }
            dur to jpg
        } catch (e: Exception) { 0L to null } finally { runCatching { r.release() } }
    }

    private fun sizeOf(uri: Uri): Long = runCatching {
        if (uri.scheme == "file") File(uri.path!!).length()
        else appCtx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
    }.getOrDefault(-1L)

    /** 能直接按路径改名的源文件路径（同一分区、有写权限）；不行返回 null */
    private fun movablePath(uri: Uri): String? = runCatching {
        if (!MediaOps.canWriteAnywhere(appCtx)) return@runCatching null
        val p = when {
            uri.scheme == "file" -> uri.path
            uri.authority == "com.android.externalstorage.documents" ->
                DocumentsContract.getDocumentId(uri).takeIf { it.startsWith("primary:") }?.let { File(extRoot, it.removePrefix("primary:")).path }
            else -> MediaOps.pathOf(appCtx, uri)
        } ?: return@runCatching null
        val f = File(p)
        val root = extRoot.absolutePath.trimEnd('/') + "/"
        if (!f.isFile || !f.absolutePath.startsWith(root) || f.absolutePath.startsWith(extDir.absolutePath)) return@runCatching null
        if (f.parentFile?.canWrite() != true) return@runCatching null
        f.absolutePath
    }.getOrNull()

    /** 批量加密。能搬的（同分区，改名 + 快速加密，主要是取封面和两次 fsync）同时 4 个；需要复制整文件加密的同时 2 个 */
    suspend fun importMany(list: List<Pair<Uri, String?>>, onProgress: (String, Float) -> Unit): ImportResult = coroutineScope {
        val sizes = list.map { sizeOf(it.first).coerceAtLeast(0) }
        val totalBytes = sizes.sum().coerceAtLeast(1)
        val doneBytes = java.util.concurrent.atomic.AtomicLongArray(list.size)
        val finished = AtomicInteger(0)
        val semFast = Semaphore(4)
        val semCopy = Semaphore(2)
        val ok = AtomicInteger(0)
        val toDelete = java.util.Collections.synchronizedList(ArrayList<Uri>())
        val fail = java.util.Collections.synchronizedList(ArrayList<String>())
        fun report() = onProgress("已完成 ${finished.get()}/${list.size}", (0 until list.size).sumOf { doneBytes.get(it) }.toFloat() / totalBytes)
        report()
        list.mapIndexed { i, (u, n) ->
            async(Dispatchers.IO) {
                val sem = if (movablePath(u) != null) semFast else semCopy
                sem.withPermit {
                    runCatching { importOne(u, n, null) { f -> doneBytes.set(i, (f * sizes[i]).toLong()); report() } }
                        .onSuccess { (_, moved) -> ok.incrementAndGet(); if (!moved) toDelete += u }
                        .onFailure { fail += "${n ?: u.lastPathSegment}：${it.message}" }
                    doneBytes.set(i, sizes[i]); finished.incrementAndGet(); report()
                }
            }
        }.awaitAll()
        ImportResult(ok.get(), toDelete.toList(), fail.toList())
    }

    suspend fun import(uri: Uri, displayName: String? = null, deleteSourceFile: File? = null, progress: (Float) -> Unit = {}): VaultItem =
        importOne(uri, displayName, deleteSourceFile, progress).first

    /** 返回 (条目, 是否是改名搬入的) */
    private suspend fun importOne(uri: Uri, displayName: String?, deleteSourceFile: File?, progress: (Float) -> Unit): Pair<VaultItem, Boolean> = withContext(Dispatchers.IO) {
        val k = key ?: error("加密库未解锁")
        val id = UUID.randomUUID().toString().replace("-", "")
        val name = displayName ?: queryName(uri)
        val orig = if (deleteSourceFile != null) "Movies/影匣/" else MediaOps.origDir(appCtx, uri)
        val (dur, thumb) = probe(uri)   // 搬走之前先取时长和封面
        thumb?.let { t -> runCatching { encryptStream(t.inputStream(), thumbFile(id), k) {} } }

        // ---- 快速通道：同分区改名 + 原地快速加密
        val path = movablePath(uri)
        val ext = if (path != null) ensureExtDir() else null
        if (path != null && ext != null) {
            val src = File(path); val dst = File(ext, "$id.vbx")
            val pending = VaultItem(id, name, src.length(), dur, System.currentTimeMillis(), orig = orig, full = false, src = path)
            updateItems { listOf(pending) + it }
            if (src.renameTo(dst)) {
                try {
                    SealV2.sealFast(dst, k)
                } catch (e: Exception) {
                    runCatching { SealV2.unseal(dst, k); dst.renameTo(src) }
                    updateItems { l -> l.filter { it.id != id } }; thumbFile(id).delete()
                    throw e
                }
                progress(1f)
                MediaScannerConnection.scanFile(appCtx, arrayOf(path, dst.path), null, null)
                val item = pending.copy(src = "")
                updateItems { l -> l.map { if (it.id == id) item else it } }
                VaultSealer.enqueue(appCtx, id, dst, k, dir)
                return@withContext item to true
            }
            updateItems { l -> l.filter { it.id != id } } // 改名失败（跨挂载点等）→ 走复制
        }

        // ---- 复制通道：整文件加密写成 FBV2
        val total = sizeOf(uri)
        val outDir = if (MediaOps.canWriteAnywhere(appCtx)) ensureExtDir() ?: dir else dir
        val out = File(outDir, "$id.vbx")
        try {
            val input = if (uri.scheme == "file") File(uri.path!!).inputStream() else appCtx.contentResolver.openInputStream(uri)!!
            input.use { SealV2.encryptCopy(it, out, k) { n -> if (total > 0) progress(n.toFloat() / total) } }
        } catch (e: Exception) { out.delete(); thumbFile(id).delete(); throw e }
        val item = VaultItem(id, name, out.length() - SealV2.FOOTER, dur, System.currentTimeMillis(), orig = orig, full = true)
        updateItems { listOf(item) + it }
        deleteSourceFile?.delete()
        item to false
    }

    fun delete(item: VaultItem) {
        VaultSealer.cancel(item.id)
        val f = file(item.id)
        SealV2.lockOf(f).writeLock().let { l -> l.lock(); try { f.delete(); File(f.path + ".jr").delete() } finally { l.unlock() } }
        thumbFile(item.id).delete(); thumbCache.remove(item.id)
        updateItems { l -> l.filter { it.id != item.id } }
    }

    fun rename(item: VaultItem, name: String) = updateItems { l -> l.map { if (it.id == item.id) it.copy(name = name) else it } }

    fun setVrMode(id: String, mode: String) = updateItems { l -> l.map { if (it.id == id) it.copy(vrMode = mode) else it } }

    fun thumb(id: String): Bitmap? {
        thumbCache.get(id)?.let { return it }
        val k = key ?: return null
        val f = thumbFile(id); if (!f.exists()) return null
        return runCatching { ReaderStream(V1Reader(f, k)).use { BitmapFactory.decodeStream(it) } }.getOrNull()?.also { thumbCache.put(id, it) }
    }

    private fun uniqueTarget(dirRel: String, name: String): Pair<File, String> {
        var rel = dirRel.trim('/').let { if (it.isEmpty()) "Movies/影匣/" else "$it/" }
        var d = File(extRoot, rel)
        if (!d.exists() && !d.mkdirs()) { rel = "Movies/影匣/"; d = File(extRoot, rel); d.mkdirs() }
        var f = File(d, name); var i = 1
        val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
        while (f.exists()) { f = File(d, "$base ($i)" + if (ext.isNotEmpty()) ".$ext" else ""); i++ }
        return f to rel + f.name
    }

    /** 解密还原：写回原文件夹（相册里重新出现），成功后从私密空间移除。返回还原位置 */
    suspend fun restore(item: VaultItem, progress: (Float) -> Unit = {}): String = withContext(Dispatchers.IO) {
        val k = key ?: error("加密库未解锁")
        VaultSealer.cancel(item.id)
        val f = file(item.id)
        val v2 = SealV2.isV2(f)
        // 快速通道：库目录在共享存储上 → 原地解密 + 改名回去
        if (v2 && f.parentFile?.absolutePath == extDir.absolutePath && MediaOps.canWriteAnywhere(appCtx)) {
            SealV2.unseal(f, k, progress)
            val (target, rel) = uniqueTarget(item.orig, item.name)
            if (f.renameTo(target)) {
                MediaScannerConnection.scanFile(appCtx, arrayOf(target.absolutePath), arrayOf(MediaOps.mimeOf(item.name)), null)
                thumbFile(item.id).delete(); thumbCache.remove(item.id)
                updateItems { l -> l.filter { it.id != item.id } }
                progress(1f)
                return@withContext rel
            }
            // 改名失败：文件已是明文，复制出去后删除
            val loc = MediaOps.writeOut(appCtx, item.name, item.orig) { os -> f.inputStream().use { it.copyTo(os, 1 shl 20) } }
            delete(item); return@withContext loc
        }
        val total = plainSize(item.id).coerceAtLeast(1)
        val loc = MediaOps.writeOut(appCtx, item.name, item.orig) { os ->
            ReaderStream(openReader(item.id, k)).use { inp -> pump(inp, os, { _, n -> n }) { d -> progress(d.toFloat() / total) } }
        }
        delete(item)
        loc
    }

    /** 批量还原，同时 2 个。返回 (成功位置列表, 失败信息) */
    suspend fun restoreMany(list: List<VaultItem>, onProgress: (String, Float) -> Unit): Pair<List<String>, List<String>> = coroutineScope {
        val sizes = list.map { plainSize(it.id) }
        val totalBytes = sizes.sum().coerceAtLeast(1)
        val doneBytes = java.util.concurrent.atomic.AtomicLongArray(list.size)
        val finished = AtomicInteger(0)
        val sem = Semaphore(2)
        val ok = java.util.Collections.synchronizedList(ArrayList<String>())
        val fail = java.util.Collections.synchronizedList(ArrayList<String>())
        fun report() = onProgress("已完成 ${finished.get()}/${list.size}", (0 until list.size).sumOf { doneBytes.get(it) }.toFloat() / totalBytes)
        report()
        list.mapIndexed { i, v ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    runCatching { restore(v) { f -> doneBytes.set(i, (f * sizes[i]).toLong()); report() } }
                        .onSuccess { ok += it }.onFailure { fail += "${v.name}：${it.message}" }
                    doneBytes.set(i, sizes[i]); finished.incrementAndGet(); report()
                }
            }
        }.awaitAll()
        ok.toList() to fail.toList()
    }

    /** 解锁后的崩溃恢复：处理搬到一半 / 加密到一半 / 还原到一半的文件。返回需要后台补全的 id */
    internal fun recoverAll(k: ByteArray): List<String> {
        val pending = ArrayList<String>()
        var changed = false
        val fixed = _items.value.mapNotNull { it0 ->
            var it = it0
            val f = file(it.id)
            if (it.src.isNotEmpty()) {
                val src = File(it.src)
                if (!f.exists()) { changed = true; if (!src.exists()) return@mapNotNull null else { thumbFile(it.id).delete(); return@mapNotNull null } }
                it = it.copy(src = ""); changed = true
            }
            if (f.exists() && f.parentFile?.absolutePath == extDir.absolutePath) {
                val ft = SealV2.footerOf(f)
                if (ft == null || ft.state != 2 || File(f.path + ".jr").exists()) runCatching { SealV2.sealFast(f, k) }
                val ft2 = SealV2.footerOf(f)
                if (ft2 != null && !SealV2.isFull(ft2)) { pending += it.id; if (it.full) { it = it.copy(full = false); changed = true } }
                else if (ft2 != null && !it.full) { it = it.copy(full = true); changed = true }
            }
            it
        }
        if (changed) { synchronized(indexLock) { _items.value = fixed }; saveIndex() }
        return pending
    }
}
