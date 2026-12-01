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
    val path: String = "",    // 加密文件的绝对路径（4.2 起记录；SD 卡、下载目录里的文件就在原分区原地改名，不在默认库目录）
    val od: String = "",      // 原文件所在文件夹的绝对路径（4.2 起记录），还原时直接改名回这里
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("size", size); put("dur", duration); put("t", added); put("vr", vrMode); put("o", orig)
        put("full", full); if (src.isNotEmpty()) put("src", src); if (path.isNotEmpty()) put("p", path); if (od.isNotEmpty()) put("od", od)
    }
    companion object {
        fun fromJson(o: JSONObject) = VaultItem(o.getString("id"), o.optString("name"), o.optLong("size"), o.optLong("dur"), o.optLong("t"),
            o.optString("vr"), o.optString("o"), o.optBoolean("full", true), o.optString("src"), o.optString("p"), o.optString("od"))
    }
}

/** 批量导入结果：toDelete 是还需要删除原文件的（复制模式）；moved 是已经「搬进来」的（原文件已不存在） */
data class ImportResult(val okCount: Int, val toDelete: List<Uri>, val fail: List<String>)

/**
 * 加密库 v3
 *  - 密钥分层：随机 256 位 DEK 加密所有文件；密码 → PBKDF2-HMAC-SHA256(12 万次) → KEK，meta.json 只存 GCM(KEK, DEK)。
 *    改密码只重新包装 32 字节，不碰视频。旧版（DEK = 密码派生密钥）解锁时自动迁移，旧文件不用重加密。
 *  - FBV2：库目录在 /sdcard/.FilmBoxVault，同一分区 renameTo 搬入，原地只加密头尾和抽样块（轻加密，让其他播放器读不出来）。
 *    跨分区或没有「所有文件访问」权限时先原样复制进库，再同样轻加密。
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
    /**
     * 加密用的主密钥（DEK）在本机 App 私有目录里也存一份：加密视频、写列表不需要先打开私密空间，
     * 在本地视频、下载里点「加密隐藏」直接就加密了。密码只管「看」：浏览列表、播放、还原要先解锁。
     */
    @Volatile private var dek: ByteArray? = null
    private val dekFile get() = File(dir, "dek.bin")
    /** 4.5.0 起：DEK 用 Android Keystore 里的硬件密钥再包一层存成 dek.ks，root 后直接读文件也拿不到明文 */
    private val dekKsFile get() = File(dir, "dek.ks")
    private const val KS_ALIAS = "filmbox_dek_wrap"

    private fun ksKey(): javax.crypto.SecretKey? {
        if (android.os.Build.VERSION.SDK_INT < 23) return null
        return runCatching {
            val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(KS_ALIAS, null) as? javax.crypto.SecretKey) ?: javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(android.security.keystore.KeyGenParameterSpec.Builder(KS_ALIAS, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
                generateKey()
            }
        }.getOrNull()
    }
    private fun ksWrap(k: ByteArray): ByteArray? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, ksKey() ?: return null)
        c.iv + c.doFinal(k)   // Keystore 自己生成 12 字节 IV
    }.getOrNull()
    private fun ksUnwrap(b: ByteArray): ByteArray? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, ksKey() ?: return null, GCMParameterSpec(128, b, 0, 12))
        c.doFinal(b, 12, b.size - 12).takeIf { it.size == 32 }
    }.getOrNull()

    private fun saveDek(k: ByteArray) {
        dek = k
        // 能用 Keystore 就只存包过的；包好后先解一遍核对，确认无误才删明文。老盒子（安卓 5）或 Keystore 坏了就退回明文存
        val w = ksWrap(k)
        if (w != null && ksUnwrap(w)?.contentEquals(k) == true) {
            val t = File(dir, "dek.ks.tmp"); t.writeBytes(w); t.renameTo(dekKsFile); dekFile.delete()
        } else { val t = File(dir, "dek.tmp"); t.writeBytes(k); t.renameTo(dekFile) }
    }
    private fun loadDek(): ByteArray? {
        if (dekKsFile.exists()) ksUnwrap(dekKsFile.readBytes())?.let { return it }
        // 旧版明文：读出来顺手迁移成 Keystore 包装
        val plain = runCatching { dekFile.readBytes().takeIf { it.size == 32 } }.getOrNull() ?: return null
        saveDek(plain)
        return plain
    }
    /** 现在能不能直接加密（不用解锁） */
    fun canSeal(): Boolean { awaitInit(); return key != null || dek != null || !isSetUp() }
    private fun sealKey(): ByteArray = awaitInit().let { key } ?: dek ?: synchronized(this) {
        dek ?: run {
            check(!isSetUp()) { "升级后需要先打开一次私密空间（输一次密码），之后加密就不用再解锁了" }
            ByteArray(32).also { SecureRandom().nextBytes(it); saveDek(it) }
        }
    }

    private val _items = MutableStateFlow<List<VaultItem>>(emptyList())
    val items: StateFlow<List<VaultItem>> = _items
    private val _unlocked = MutableStateFlow(false)
    val unlocked: StateFlow<Boolean> = _unlocked

    /** 选文件 / 系统弹窗时会触发 onStop，此时不要自动上锁 */
    @Volatile var holdLock = false

    private val thumbCache = LruCache<String, Bitmap>(60)

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        dir = File(ctx.filesDir, "vault").apply { mkdirs() }
        File(dir, "thumbs").mkdirs()
        // 5.0.0：读密钥（Keystore 解包）和解密索引放后台线程，不拖慢冷启动；用到时没读完就等它（通常早就好了）
        Thread({
            try { dek = runCatching { loadDek() }.getOrNull(); loadIndex() } finally { initLatch.countDown() }
        }, "vault-init").start()
    }
    private val initLatch = java.util.concurrent.CountDownLatch(1)
    private fun awaitInit() { if (initLatch.count > 0) runCatching { initLatch.await(10, java.util.concurrent.TimeUnit.SECONDS) } }

    @Suppress("DEPRECATION")
    private val extRoot: File get() = Environment.getExternalStorageDirectory()
    /** 共享存储上的库目录（和相册同一分区，搬入只需改名） */
    val extDir: File get() = File(extRoot, ".FilmBoxVault")

    private fun ensureExtDir(): File? = vaultDirOn(extRoot)

    /** 某个存储卷根目录下的库目录（/storage/xxxx/.FilmBoxVault），建不了返回 null */
    private fun vaultDirOn(root: File): File? = runCatching {
        File(root, ".FilmBoxVault").apply { mkdirs(); File(this, ".nomedia").let { if (!it.exists()) it.createNewFile() } }.takeIf { it.isDirectory && it.canWrite() }
    }.getOrNull()

    /** 所有存储卷的根目录：内置存储 + SD 卡 / U 盘 */
    private fun volumeRoots(): List<File> = (listOf(extRoot) + runCatching { appCtx.getExternalFilesDirs(null).filterNotNull().map { File(it.absolutePath.substringBefore("/Android/data/")) } }.getOrDefault(emptyList()))
        .distinctBy { it.absolutePath }
    private fun under(f: File, d: File) = f.absolutePath.startsWith(d.absolutePath.trimEnd('/') + "/")
    private fun volumeRoot(f: File): File? = volumeRoots().firstOrNull { under(f, it) }
    /** 本 App 自己的外部目录（下载目录在这里），不用任何权限就能改名 */
    private fun ownDir(f: File): Boolean = runCatching { appCtx.getExternalFilesDirs(null).filterNotNull().any { under(f, File(it.absolutePath.substringBefore("/files"))) } }.getOrDefault(false)

    private val metaFile get() = File(dir, "meta.json")
    private val indexFile get() = File(dir, "index.enc")
    fun file(id: String): File {
        _items.value.firstOrNull { it.id == id }?.path?.takeIf { it.isNotEmpty() }?.let { return File(it) }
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
        awaitInit()
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        // 没设密码前就加密过视频的话，沿用那把密钥，之前加密的视频照常能看
        val d = dek ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
        writeMeta(salt, derive(pwd, salt), d)
        saveDek(d); key = d; loadIndex(); saveIndex(); _unlocked.value = true
    }

    suspend fun unlock(pwd: String): Boolean = withContext(Dispatchers.Default) {
        awaitInit()
        val k = dekFor(pwd) ?: return@withContext false
        onUnlocked(k); true
    }

    fun bioFile() = File(dir, "bio.json")

    /** 指纹解锁拿到的主密钥（DEK） */
    fun unlockWithKey(k: ByteArray): Boolean {
        awaitInit()
        val m = JSONObject(metaFile.readText())
        val ok = runCatching { String(gcmDec(k, unb64(m.getString("check")))) == CHECK }.getOrDefault(false)
        if (!ok) return false
        onUnlocked(k); return true
    }

    private fun onUnlocked(k: ByteArray) {
        if (dek == null) saveDek(k)        // 旧版用户第一次解锁：把密钥存一份，以后加密不用再解锁
        key = k; loadIndex(); _unlocked.value = true
        Thread { runCatching { recoverAll() } }.start()
    }

    /** 改密码：只重新包装 DEK，秒级完成，指纹也不用重开 */
    suspend fun changePassword(old: String, new: String, progress: (Float) -> Unit): Boolean = withContext(Dispatchers.Default) {
        awaitInit()
        val dek = dekFor(old) ?: return@withContext false
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        writeMeta(salt, derive(new, salt), dek)
        progress(1f)
        if (key == null) onUnlocked(dek)
        true
    }

    /** 上锁：只是不能再看/播放/还原；列表留在内存里，方便上锁状态下继续加密新视频（界面只在解锁后才显示列表） */
    fun lock() { key = null; _unlocked.value = false; thumbCache.evictAll() }

    private fun loadIndex() {
        val k = key ?: dek ?: return
        _items.value = if (!indexFile.exists()) emptyList() else runCatching {
            val a = JSONArray(String(gcmDec(k, indexFile.readBytes())))
            (0 until a.length()).map { VaultItem.fromJson(a.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    private val indexLock = Any()
    private fun saveIndex() {
        val k = key ?: dek ?: return
        synchronized(indexLock) {
            val a = JSONArray().apply { _items.value.forEach { put(it.toJson()) } }
            val tmp = File(dir, "index.tmp"); tmp.writeBytes(gcmEnc(k, a.toString().toByteArray())); tmp.renameTo(indexFile)
        }
    }
    private fun updateItems(f: (List<VaultItem>) -> List<VaultItem>) { awaitInit(); synchronized(indexLock) { _items.value = f(_items.value) }; saveIndex() }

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

    private fun probe(uri: Uri): Pair<Long, ByteArray?> =
        probeWith { r -> if (uri.scheme == "file") r.setDataSource(uri.path) else r.setDataSource(appCtx, uri) }

    private fun probeWith(src: (MediaMetadataRetriever) -> Unit): Pair<Long, ByteArray?> {
        val r = MediaMetadataRetriever()
        return try {
            src(r)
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

    /** 能直接按路径改名的源文件路径；不行（没权限、是别的 App 提供的内容）返回 null */
    private fun movablePath(uri: Uri): String? = runCatching {
        val p = when {
            uri.scheme == "file" -> uri.path
            uri.authority == "com.android.externalstorage.documents" -> DocumentsContract.getDocumentId(uri).let { id ->
                val vol = id.substringBefore(':'); val rel = id.substringAfter(':', "")
                if (vol == "primary") File(extRoot, rel).path else File("/storage/$vol", rel).path
            }
            else -> MediaOps.pathOf(appCtx, uri)
        } ?: return@runCatching null
        val f = File(p)
        if (!f.isFile || under(f, dir) || f.absolutePath.contains("/.FilmBoxVault/")) return@runCatching null
        if (!ownDir(f) && (!MediaOps.canWriteAnywhere(appCtx) || volumeRoot(f) == null)) return@runCatching null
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
        val k = sealKey()
        val id = UUID.randomUUID().toString().replace("-", "")
        val name = displayName ?: queryName(uri)
        val orig = if (deleteSourceFile != null) "Movies/影匣/" else MediaOps.origDir(appCtx, uri)

        // ---- 快速通道：只改名不复制。优先搬进同一存储卷的 .FilmBoxVault；改名失败（下载目录等不同挂载点）就在原文件夹里改成隐藏的 .<id>.vbx
        //      然后原地只加密头尾和抽样块。封面、时长等加密完再从加密文件里后台取，不耽误。
        val path = movablePath(uri)
        if (path != null) {
            val src = File(path)
            val cands = listOfNotNull(volumeRoot(src)?.let { vaultDirOn(it) }?.let { File(it, "$id.vbx") }, src.parentFile?.let { File(it, ".$id.vbx") })
            for (dst in cands) {
                val pending = VaultItem(id, name, src.length(), 0, System.currentTimeMillis(), orig = orig, full = true, src = path,
                    path = dst.absolutePath, od = if (deleteSourceFile != null) "" else src.parent ?: "")
                updateItems { listOf(pending) + it }
                if (!src.renameTo(dst)) { updateItems { l -> l.filter { it.id != id } }; continue }
                try {
                    SealV2.seal(dst, k)
                } catch (e: Exception) {
                    runCatching { SealV2.unseal(dst, k); dst.renameTo(src) }
                    updateItems { l -> l.filter { it.id != id } }
                    throw e
                }
                progress(1f)
                MediaScannerConnection.scanFile(appCtx, arrayOf(path), null, null)
                val item = pending.copy(src = "")
                updateItems { l -> l.map { if (it.id == id) item else it } }
                thumbLater(id, k)
                return@withContext item to true
            }
        }
        val (dur, thumb) = probe(uri)   // 复制通道：原文件还在，直接取
        thumb?.let { t -> runCatching { encryptStream(t.inputStream(), thumbFile(id), k) {} } }

        // ---- 复制通道（跨分区 / 没有所有文件权限）：原样复制进库，再和快速通道一样只加密头尾和抽样块
        val total = sizeOf(uri)
        val outDir = if (MediaOps.canWriteAnywhere(appCtx)) ensureExtDir() ?: dir else dir
        val out = File(outDir, "$id.vbx")
        try {
            val input = if (uri.scheme == "file") File(uri.path!!).inputStream() else appCtx.contentResolver.openInputStream(uri)!!
            input.use { inp -> FileOutputStream(out).use { os -> pump(inp, os, { _, n -> n }) { n -> if (total > 0) progress(n.toFloat() / total * 0.98f) } } }
            SealV2.seal(out, k)
        } catch (e: Exception) { out.delete(); thumbFile(id).delete(); throw e }
        val item = VaultItem(id, name, out.length() - SealV2.FOOTER, dur, System.currentTimeMillis(), orig = orig, full = true, path = out.absolutePath)
        updateItems { listOf(item) + it }
        deleteSourceFile?.delete()
        item to false
    }

    /** 从加密文件里取时长和封面（边读边解密，Android 6+），后台做，导入本身不用等 */
    private val thumbPool = java.util.concurrent.Executors.newSingleThreadExecutor()
    private fun thumbLater(id: String, k: ByteArray) {
        if (android.os.Build.VERSION.SDK_INT < 23) return
        val kk = k.copyOf()
        thumbPool.execute {
            runCatching {
                val r = openReader(id, kk)
                val (dur, jpg) = r.use { rd ->
                    probeWith { mmr -> mmr.setDataSource(object : android.media.MediaDataSource() {
                        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = if (size == 0) 0 else rd.read(position, buffer, offset, size)
                        override fun getSize() = rd.length
                        override fun close() {}
                    }) }
                }
                jpg?.let { runCatching { encryptStream(it.inputStream(), thumbFile(id), kk) {} } }
                if (dur > 0 || jpg != null) updateItems { l -> l.map { if (it.id == id) it.copy(duration = if (dur > 0) dur else it.duration, added = it.added + 1) else it } }
            }
            kk.fill(0)
        }
    }

    fun delete(item: VaultItem) {
        val f = file(item.id)
        f.delete(); File(f.path + ".jr").delete()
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

    private fun uniqueIn(d: File, name: String): File {
        var f = File(d, name); var i = 1
        val base = name.substringBeforeLast('.'); val ext = name.substringAfterLast('.', "")
        while (f.exists()) { f = File(d, "$base ($i)" + if (ext.isNotEmpty()) ".$ext" else ""); i++ }
        return f
    }

    private fun uniqueTarget(dirRel: String, name: String, root: File = extRoot): Pair<File, String> {
        var rel = dirRel.trim('/').let { if (it.isEmpty()) "Movies/影匣/" else "$it/" }
        var d = File(root, rel)
        if (!d.exists() && !d.mkdirs()) { rel = "Movies/影匣/"; d = File(root, rel); d.mkdirs() }
        val f = uniqueIn(d, name)
        return f to rel + f.name
    }

    /** 解密还原：写回原文件夹（相册里重新出现），成功后从私密空间移除。返回还原位置 */
    suspend fun restore(item: VaultItem, progress: (Float) -> Unit = {}): String = withContext(Dispatchers.IO) {
        val k = key ?: error("加密库未解锁")
        val f = file(item.id)
        val v2 = SealV2.isV2(f)
        // 快速通道：加密文件在共享存储上（不在 App 私有目录）→ 原地解密 + 改名回原文件夹，不复制
        val inShared = !under(f, dir)
        if (v2 && inShared && (MediaOps.canWriteAnywhere(appCtx) || ownDir(f)) && f.parentFile?.canWrite() == true) {
            SealV2.unseal(f, k)
            val back = item.od.takeIf { it.isNotEmpty() }?.let { File(it) }?.takeIf { d -> (d.isDirectory || d.mkdirs()) && volumeRoot(d) == volumeRoot(f) }
            val (target, rel) = if (back != null) uniqueIn(back, item.name).let { t -> t to (volumeRoot(t)?.let { r -> t.absolutePath.removePrefix(r.absolutePath).trimStart('/') } ?: t.absolutePath) }
                else uniqueTarget(item.orig, item.name, volumeRoot(f) ?: extRoot)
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

    /** 解锁后收尾：上次搬到一半的条目、加密或还原到一半的文件（再跑一遍 seal 就能补齐） */
    private fun recoverAll() {
        var changed = false
        val fixed = _items.value.mapNotNull { it0 ->
            var it = it0
            val f = file(it.id)
            if (it.src.isNotEmpty()) {
                if (!f.exists()) { changed = true; thumbFile(it.id).delete(); return@mapNotNull null }
                it = it.copy(src = ""); changed = true
            }
            if (f.exists() && !under(f, dir)) {
                val k = key ?: return
                val ft = SealV2.footerOf(f)
                if (ft == null || ft.state != 2) runCatching { SealV2.seal(f, k) }
                File(f.path + ".jr").delete()
            }
            it
        }
        if (changed) { synchronized(indexLock) { _items.value = fixed }; saveIndex() }
    }
}
