package com.ggaag.filmbox.vault

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** 加密视频的明文读取接口（FBV1 / FBV2 通用） */
interface VReader : Closeable {
    val length: Long
    /** 从明文偏移 pos 读最多 len 字节到 b，返回读到的字节数，-1 表示结束 */
    fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int
}

/**
 * FBV2：长度不变的原地加密（AES-256-CTR，按绝对偏移取密钥流，可任意位置解密）
 * 文件 = [视频数据：部分/全部 1MB 块已异或] + [64 字节尾部]
 *   尾部：0-3 "FBV2" | 4 state | 5 alg | 6 prof | 8-23 iv | 24-31 plainLen | 32-39 p | 40-47 done
 *   prof 0 = 旧快速档（头 8MB、尾 8MB、每 32MB 抽 1MB）；1 = 4.2 起的快速档（头 4MB、尾 4MB、每 64MB 抽 1MB）。旧文件 prof 字节是 0，照常读写
 *   alg 0 = AES-256-CTR（有 AES 硬件指令的 CPU）；1 = ChaCha20（RFC 8439，没有 AES 指令的老 armv7，纯软件实现时比 AES 快）
 *   旧文件 alg 字节是 0，照常按 AES 读写
 * state 1 = 快速加密中：isFast(c) && c < p 已加密
 * state 2 = 已封存：   isFast(c) || c < done 已加密（后台补全时 done 往后推，done >= 块数即完整加密）
 * state 3 = 还原中：   (isFast(c) || c < done) && c >= p 仍是密文
 * 每段先把原数据写进 .jr 日志并落盘，再改原文件，最后推进尾部进度；断电后 recover() 能回到一致状态。
 */
object SealV2 {
    const val CHUNK = 1 shl 20
    const val FOOTER = 64
    private const val WIN = 8
    /** 快速档参数 [头, 尾, 抽样间隔]（单位 1MB 块）。MP4 的 moov 在头或尾，头尾加密后播放器/相册都认不出来 */
    private val PROFILES = arrayOf(intArrayOf(8, 8, 32), intArrayOf(4, 4, 64))
    /** 快速加密一次提交的最多块数：块先全部进一个日志、只落盘一次，再统一改原文件、再落盘一次 */
    private const val BATCH = 48
    /** 新文件用的快速档 */
    @Volatile var defaultProf = 1
    private val MAGIC = "FBV2".toByteArray()

    /** 新文件用哪种算法；App 启动时按 CPU 有没有 AES 指令设置 */
    @Volatile var defaultAlg = 0

    class Footer(val iv: ByteArray, val plainLen: Long, var state: Int, var p: Long, var done: Long, val alg: Int = 0, val prof: Int = 0) {
        val n get() = (plainLen + CHUNK - 1) / CHUNK
    }

    // 同一个文件：后台补全（写）与播放（读）互斥；读的时候拿到最新的 done
    private val locks = ConcurrentHashMap<String, ReentrantReadWriteLock>()
    private val liveDone = ConcurrentHashMap<String, Long>()
    fun lockOf(f: File): ReentrantReadWriteLock = locks.getOrPut(f.absolutePath) { ReentrantReadWriteLock() }

    fun isFast(c: Long, f: Footer): Boolean { val pr = PROFILES[f.prof]; return c < pr[0] || c >= f.n - pr[1] || c % pr[2] == 0L }
    fun isEnc(c: Long, f: Footer): Boolean = when (f.state) {
        1 -> isFast(c, f) && c < f.p
        2 -> isFast(c, f) || c < f.done
        3 -> (isFast(c, f) || c < f.done) && c >= f.p
        else -> false
    }
    fun isFull(f: Footer) = f.state == 2 && f.done >= f.n

    fun readFooter(raf: RandomAccessFile): Footer? {
        val len = raf.length(); if (len < FOOTER) return null
        val b = ByteArray(FOOTER); raf.seek(len - FOOTER); raf.readFully(b)
        if (!b.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        val bb = ByteBuffer.wrap(b)
        val plain = bb.getLong(24)
        if (plain != len - FOOTER) return null
        val alg = b[5].toInt(); if (alg !in 0..1) return null
        val prof = b[6].toInt(); if (prof !in PROFILES.indices) return null
        return Footer(b.copyOfRange(8, 24), plain, b[4].toInt(), bb.getLong(32), bb.getLong(40), alg, prof)
    }

    fun footerOf(f: File): Footer? = runCatching { RandomAccessFile(f, "r").use { readFooter(it) } }.getOrNull()
    fun isV2(f: File) = footerOf(f) != null

    private fun footerBytes(f: Footer): ByteArray {
        val bb = ByteBuffer.allocate(FOOTER)
        bb.put(MAGIC); bb.put(4, f.state.toByte()); bb.put(5, f.alg.toByte()); bb.put(6, f.prof.toByte()); bb.position(8); bb.put(f.iv)
        bb.putLong(24, f.plainLen); bb.putLong(32, f.p); bb.putLong(40, f.done)
        return bb.array()
    }

    private fun writeFooter(raf: RandomAccessFile, f: Footer) {
        raf.seek(f.plainLen); raf.write(footerBytes(f)); raf.fd.sync()
    }

    private fun journal(f: File) = File(f.path + ".jr")

    /** 从明文偏移 pos 开始的密钥流，xor 之后自动往后推进 */
    interface KStream { fun xor(b: ByteArray, off: Int, n: Int) }
    fun stream(alg: Int, k: ByteArray, iv: ByteArray, pos: Long): KStream =
        if (alg == 1) ChaCha20(k, iv, pos)
        else Crypto.ctrCipher(k, iv, pos).let { c -> object : KStream { override fun xor(b: ByteArray, off: Int, n: Int) { c.update(b, off, n, b, off) } } }

    private fun xor(k: ByteArray, f: Footer, pos: Long, b: ByteArray, off: Int, n: Int) = stream(f.alg, k, f.iv, pos).xor(b, off, n)

    /** 把 [s, e) 块原地异或一遍；commit 负责推进进度字段 */
    private fun flip(raf: RandomAccessFile, file: File, k: ByteArray, f: Footer, s: Long, e: Long, buf: ByteArray, commit: () -> Unit) {
        val pos = s * CHUNK
        val n = (minOf(e * CHUNK, f.plainLen) - pos).toInt()
        if (n <= 0) { commit(); writeFooter(raf, f); return }
        raf.seek(pos); raf.readFully(buf, 0, n)
        RandomAccessFile(journal(file), "rw").use { j ->       // 1. 原块先进日志
            j.setLength(0); j.writeLong(s); j.writeLong(e); j.writeInt(n); j.write(buf, 0, n); j.fd.sync()
        }
        xor(k, f, pos, buf, 0, n)                            // 2. 原地异或
        raf.seek(pos); raf.write(buf, 0, n); raf.fd.sync()
        commit(); writeFooter(raf, f)                            // 3. 提交进度
        journal(file).delete()                                   // 4. 清日志
    }

    /** 处理上次断电留下的半截操作 */
    fun recover(raf: RandomAccessFile, file: File, f: Footer) {
        val jf = journal(file); if (!jf.exists()) return
        runCatching {
            RandomAccessFile(jf, "r").use { j ->
                if (j.length() < 20) return@use
                val first = j.readLong()
                if (first == BATCH_MARK) { recoverBatch(raf, j, f); return@use }
                val s = first; j.readLong(); val n = j.readInt()
                if (j.length() < 20L + n) return@use             // 日志没写完，原文件还没动过
                val committed = when (f.state) { 1, 3 -> f.p > s; 2 -> f.done > s; else -> true }
                if (!committed) { val b = ByteArray(n); j.readFully(b); raf.seek(s * CHUNK); raf.write(b); raf.fd.sync() }
            }
        }
        jf.delete()
    }

    private const val BATCH_MARK = -0x4642563242L   // 批量日志开头的标记（旧日志开头是块号，不会是负数）

    /** 批量日志：MARK | count(int) | count × [块号(long) 长度(int) 原数据] | 结束标记 END(long) */
    private const val BATCH_END = 0x454e444a524e4cL
    private fun recoverBatch(raf: RandomAccessFile, j: RandomAccessFile, f: Footer) {
        val cnt = j.readInt(); if (cnt <= 0) return
        val heads = ArrayList<Triple<Long, Int, Long>>(cnt)       // 块号, 长度, 数据在日志里的位置
        for (i in 0 until cnt) {
            if (j.filePointer + 12 > j.length()) return               // 日志没写完 → 原文件还没动过
            val c = j.readLong(); val n = j.readInt()
            if (n < 0 || j.filePointer + n > j.length()) return
            heads += Triple(c, n, j.filePointer); j.seek(j.filePointer + n)
        }
        if (j.filePointer + 8 > j.length() || j.readLong() != BATCH_END) return
        val s = heads.first().first
        val committed = when (f.state) { 1, 3 -> f.p > s; 2 -> f.done > s; else -> true }
        if (committed) return
        val b = ByteArray(CHUNK)
        for ((c, n, at) in heads) { j.seek(at); j.readFully(b, 0, n); raf.seek(c * CHUNK); raf.write(b, 0, n) }
        raf.fd.sync()
    }

    /**
     * 批量原地异或：先把这批块的原数据顺序写进一个日志、落盘一次，再逐块异或写回、落盘一次，最后提交进度。
     * 旧做法每 1MB 抽样块都要单独建日志 + 3 次 fsync，几 GB 的视频光 fsync 就要几百次，这是快速加密慢的主要原因。
     */
    private fun flipBatch(raf: RandomAccessFile, file: File, k: ByteArray, f: Footer, chunks: List<Long>, buf: ByteArray, commit: () -> Unit) {
        val segs = chunks.mapNotNull { c -> val pos = c * CHUNK; val n = (minOf(pos + CHUNK, f.plainLen) - pos).toInt(); if (n > 0) c to n else null }
        if (segs.isEmpty()) { commit(); writeFooter(raf, f); return }
        java.io.DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(journal(file)), 1 shl 16)).use { j ->
            j.writeLong(BATCH_MARK); j.writeInt(segs.size)
            for ((c, n) in segs) { raf.seek(c * CHUNK); raf.readFully(buf, 0, n); j.writeLong(c); j.writeInt(n); j.write(buf, 0, n) }
            j.writeLong(BATCH_END); j.flush()
        }
        RandomAccessFile(journal(file), "rw").use { it.fd.sync() }                 // 1. 原块进日志，落盘一次
        for ((c, n) in segs) {                                                       // 2. 逐块原地异或（页缓存里刚读过，很快）
            val pos = c * CHUNK
            raf.seek(pos); raf.readFully(buf, 0, n)
            xor(k, f, pos, buf, 0, n)
            raf.seek(pos); raf.write(buf, 0, n)
        }
        raf.fd.sync()                                                                // 3. 落盘一次
        commit(); writeFooter(raf, f)                                                // 4. 提交进度
        journal(file).delete()                                                       // 5. 清日志
    }

    /** 在 [from, to) 里挑出 pick 的块，按 BATCH 一批批处理；每批提交到该批最后一块 + 1 */
    private inline fun batches(from: Long, to: Long, pick: (Long) -> Boolean, block: (List<Long>, Long) -> Unit) {
        var c = from
        val cur = ArrayList<Long>(BATCH)
        while (c < to) {
            if (pick(c)) { cur += c; if (cur.size >= BATCH) { block(cur.toList(), c + 1); cur.clear() } }
            c++
        }
        if (cur.isNotEmpty()) block(cur.toList(), cur.last() + 1)
    }

    /** 快速封存：明文文件（已在库目录）→ 只加密头/尾/抽样块。I/O 约为文件的 3%~4% */
    fun sealFast(file: File, k: ByteArray): Footer = lockOf(file).write {
        RandomAccessFile(file, "rw").use { raf ->
            var f = readFooter(raf)?.also { recover(raf, file, it) }
            if (f != null && f.state == 3) {             // 还原到一半中断：先还原完，再重新封存
                unsealLocked(raf, file, k, f) {}
                f = null
            }
            val ff = f ?: Footer(ByteArray(16).also { SecureRandom().nextBytes(it) }, raf.length(), 1, 0, 0, defaultAlg, defaultProf).also { writeFooter(raf, it) }
            if (ff.state == 1) {
                val buf = ByteArray(CHUNK)
                batches(ff.p, ff.n, { isFast(it, ff) }) { list, e -> flipBatch(raf, file, k, ff, list, buf) { ff.p = e } }
                ff.state = 2; ff.done = 0; writeFooter(raf, ff)
            }
            liveDone[file.absolutePath] = ff.done
            ff
        }
    }

    /** 后台补全成完整加密；stop() 返回 true 时暂停，下次从 done 继续。返回是否已完整加密 */
    fun fullPass(file: File, k: ByteArray, stop: () -> Boolean, progress: (Float) -> Unit = {}): Boolean {
        val lock = lockOf(file)
        val raf = RandomAccessFile(file, "rw")
        try {
            val f = lock.write { readFooter(raf)?.also { recover(raf, file, it) } } ?: return false
            if (f.state != 2) return false
            val buf = ByteArray(WIN * CHUNK)
            var c = f.done
            while (c < f.n) {
                if (stop()) return false
                if (isFast(c, f)) { c++; f.done = c; continue }            // 快速档已加密的块跳过，不能异或两次
                val s = c; while (c < f.n && !isFast(c, f) && c - s < WIN) c++
                val end = c
                lock.write {
                    if (!file.exists()) return false
                    flip(raf, file, k, f, s, end, buf) { f.done = end }
                    liveDone[file.absolutePath] = f.done
                }
                progress(c.toFloat() / f.n)
            }
            lock.write { f.done = f.n; writeFooter(raf, f); liveDone[file.absolutePath] = f.done }
            return true
        } finally { raf.close() }
    }

    private fun unsealLocked(raf: RandomAccessFile, file: File, k: ByteArray, f: Footer, progress: (Float) -> Unit) {
        if (f.state == 1) {   // 快速加密中断：先把快速加密做完，状态统一后再还原
            val buf = ByteArray(CHUNK)
            batches(f.p, f.n, { isFast(it, f) }) { list, e -> flipBatch(raf, file, k, f, list, buf) { f.p = e } }
            f.state = 2; f.done = 0; writeFooter(raf, f)
        }
        if (f.state == 2) { f.state = 3; f.p = 0; writeFooter(raf, f) }
        if (f.state == 3) {
            val buf = ByteArray(CHUNK)
            val done = f.done
            batches(f.p, f.n, { isFast(it, f) || it < done }) { list, e -> flipBatch(raf, file, k, f, list, buf) { f.p = e }; progress(e.toFloat() / f.n) }
        }
        raf.setLength(f.plainLen); raf.fd.sync()
        liveDone.remove(file.absolutePath)
    }

    /** 原地还原成明文并去掉尾部；之后再 renameTo 回原文件夹 */
    fun unseal(file: File, k: ByteArray, progress: (Float) -> Unit = {}) = lockOf(file).write {
        RandomAccessFile(file, "rw").use { raf ->
            val f = readFooter(raf) ?: return@use
            recover(raf, file, f)
            unsealLocked(raf, file, k, f, progress)
        }
    }

    /** 复制模式（跨分区/没有所有文件权限时）：边读边整文件加密写成 FBV2（完整加密） */
    fun encryptCopy(input: InputStream, out: File, k: ByteArray, onBytes: (Long) -> Unit) {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val alg = defaultAlg
        val c = stream(alg, k, iv, 0)
        var total = 0L
        java.io.FileOutputStream(out).use { os ->
            Crypto.pump(input, os, { b, n -> c.xor(b, 0, n); n }) { d -> total = d; onBytes(d) }
            val f = Footer(iv, total, 2, 0, 0, alg, defaultProf); f.done = f.n
            os.write(footerBytes(f))
            os.fd.sync()
        }
    }

    /** 播放用：任意位置读，只解密加密过的块 */
    class Reader(private val file: File, private val k: ByteArray) : VReader {
        private val raf = RandomAccessFile(file, "r")
        private val lock = lockOf(file)
        private val f = readFooter(raf) ?: run { raf.close(); error("不是 FBV2") }
        override val length get() = f.plainLen
        private var cipher: KStream? = null
        private var cipherPos = -1L

        override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int = lock.read {
            if (pos >= f.plainLen) return@read -1
            liveDone[file.absolutePath]?.let { if (f.state == 2) f.done = it }
            raf.seek(pos)
            val got = raf.read(b, off, minOf(len.toLong(), f.plainLen - pos).toInt())
            if (got <= 0) return@read -1
            var p = pos; var o = off; val end = pos + got
            while (p < end) {
                val c = p / CHUNK
                val m = (minOf(end, (c + 1) * CHUNK) - p).toInt()
                if (isEnc(c, f)) {
                    if (cipher == null || cipherPos != p) cipher = stream(f.alg, k, f.iv, p)
                    cipher!!.xor(b, o, m)
                    cipherPos = p + m
                }
                p += m; o += m
            }
            got
        }
        override fun close() = raf.close()
    }
}

/**
 * ChaCha20（RFC 8439）密钥流，可以从任意字节偏移开始。
 * 密钥 32 字节；nonce 取 iv 的前 12 字节；块计数器 = 偏移 / 64（32 位，单文件上限 256GB）。
 * 纯 Kotlin 实现，不依赖系统提供 ChaCha20（Android 9 以下没有）。
 */
class ChaCha20(key: ByteArray, iv: ByteArray, pos: Long) : SealV2.KStream {
    private val st = IntArray(16)
    private val x = IntArray(16)
    private val ks = ByteArray(64)
    private var used = 64

    init {
        require(key.size == 32 && iv.size >= 12)
        st[0] = 0x61707865; st[1] = 0x3320646e; st[2] = 0x79622d32; st[3] = 0x6b206574
        for (i in 0 until 8) st[4 + i] = le(key, i * 4)
        st[12] = (pos ushr 6).toInt()
        for (i in 0 until 3) st[13 + i] = le(iv, i * 4)
        val skip = (pos and 63).toInt()
        if (skip > 0) { block(); used = skip }
    }

    private fun le(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
        ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    private fun block() {
        System.arraycopy(st, 0, x, 0, 16)
        repeat(10) {
            qr(0, 4, 8, 12); qr(1, 5, 9, 13); qr(2, 6, 10, 14); qr(3, 7, 11, 15)
            qr(0, 5, 10, 15); qr(1, 6, 11, 12); qr(2, 7, 8, 13); qr(3, 4, 9, 14)
        }
        for (i in 0 until 16) {
            val v = x[i] + st[i]; val o = i * 4
            ks[o] = v.toByte(); ks[o + 1] = (v ushr 8).toByte(); ks[o + 2] = (v ushr 16).toByte(); ks[o + 3] = (v ushr 24).toByte()
        }
        st[12]++
        used = 0
    }

    private fun qr(a: Int, b: Int, c: Int, d: Int) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 16)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 12)
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] xor x[a], 8)
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] xor x[c], 7)
    }

    override fun xor(b: ByteArray, off: Int, n: Int) {
        var i = off; val end = off + n
        while (i < end) {
            if (used == 64) block()
            val m = minOf(64 - used, end - i)
            for (j in 0 until m) b[i + j] = (b[i + j].toInt() xor ks[used + j].toInt()).toByte()
            used += m; i += m
        }
    }
}
