package com.ggaag.filmbox.vault

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.SecureRandom

/** 加密视频的明文读取接口（FBV1 / FBV2 通用） */
interface VReader : Closeable {
    val length: Long
    /** 从明文偏移 pos 读最多 len 字节到 b，返回读到的字节数，-1 表示结束 */
    fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int
}

/**
 * FBV2：轻加密。目的只是让其他播放器、相册读不出来，不追求整文件加密。
 *
 * 文件 = [视频数据，其中头 4MB、尾 4MB、每 64MB 的第 1 个 1MB 已异或] + [64 字节尾部]
 *   尾部：0-3 "FBV2" | 4 state | 5 alg | 6 prof | 8-23 iv | 24-31 plainLen | 32-39 p | 40-47 done
 *   alg：0 = AES-256-CTR，1 = ChaCha20（只有 4.1 及以前在老 CPU 上写过，这里照常能读）
 *   prof：哪些块被加密。0 = 旧版 8/8/32，1、2 = 4/4/64
 *   state：1 加密中（c < p 的快速块已加密）/ 2 已加密 / 3 还原中（c >= p 的仍是密文）
 *   done：只有 4.1 及以前的「后台补全」会推进，c < done 的块也是密文；新文件恒为 0
 *
 * 头尾坏了 MP4/MKV 的文件头和索引，其他播放器打不开；抽样块让 TS 这类能跳着读的格式也花屏。
 * 加密/还原都是原地改这十几个 1MB 块，几 GB 的视频也是一瞬间。不做断电保护。
 */
object SealV2 {
    const val CHUNK = 1 shl 20
    const val FOOTER = 64
    private val MAGIC = "FBV2".toByteArray()
    private val PROFILES = arrayOf(intArrayOf(8, 8, 32), intArrayOf(4, 4, 64), intArrayOf(4, 4, 64))
    const val PROF_NEW = 2

    class Footer(val iv: ByteArray, val plainLen: Long, var state: Int, var p: Long, val done: Long, val alg: Int, val prof: Int) {
        val n get() = (plainLen + CHUNK - 1) / CHUNK
    }

    fun isFast(c: Long, f: Footer): Boolean { val pr = PROFILES[f.prof]; return c < pr[0] || c >= f.n - pr[1] || c % pr[2] == 0L }
    private fun sealed(c: Long, f: Footer) = isFast(c, f) || c < f.done
    fun isEnc(c: Long, f: Footer): Boolean = when (f.state) {
        1 -> isFast(c, f) && c < f.p
        2 -> sealed(c, f)
        3 -> sealed(c, f) && c >= f.p
        else -> false
    }

    fun readFooter(raf: RandomAccessFile): Footer? {
        val len = raf.length(); if (len < FOOTER) return null
        val b = ByteArray(FOOTER); raf.seek(len - FOOTER); raf.readFully(b)
        if (!b.copyOfRange(0, 4).contentEquals(MAGIC)) return null
        val bb = ByteBuffer.wrap(b)
        val plain = bb.getLong(24); if (plain != len - FOOTER) return null
        val alg = b[5].toInt(); if (alg !in 0..1) return null
        val prof = b[6].toInt(); if (prof !in PROFILES.indices) return null
        return Footer(b.copyOfRange(8, 24), plain, b[4].toInt(), bb.getLong(32), bb.getLong(40), alg, prof)
    }

    fun footerOf(f: File): Footer? = runCatching { RandomAccessFile(f, "r").use { readFooter(it) } }.getOrNull()
    fun isV2(f: File) = footerOf(f) != null

    private fun writeFooter(raf: RandomAccessFile, f: Footer) {
        val bb = ByteBuffer.allocate(FOOTER)
        bb.put(MAGIC); bb.put(4, f.state.toByte()); bb.put(5, f.alg.toByte()); bb.put(6, f.prof.toByte()); bb.position(8); bb.put(f.iv)
        bb.putLong(24, f.plainLen); bb.putLong(32, f.p); bb.putLong(40, f.done)
        raf.seek(f.plainLen); raf.write(bb.array())
    }

    /** 从明文偏移 pos 开始的密钥流，xor 之后自动往后推进 */
    interface KStream { fun xor(b: ByteArray, off: Int, n: Int) }
    fun stream(alg: Int, k: ByteArray, iv: ByteArray, pos: Long): KStream =
        if (alg == 1) ChaCha20(k, iv, pos)
        else Crypto.ctrCipher(k, iv, pos).let { c -> object : KStream { override fun xor(b: ByteArray, off: Int, n: Int) { c.update(b, off, n, b, off) } } }

    /** 把第 c 块原地异或一遍 */
    private fun flip(raf: RandomAccessFile, k: ByteArray, f: Footer, c: Long, buf: ByteArray) {
        val pos = c * CHUNK
        val n = (minOf(pos + CHUNK, f.plainLen) - pos).toInt(); if (n <= 0) return
        raf.seek(pos); raf.readFully(buf, 0, n)
        stream(f.alg, k, f.iv, pos).xor(buf, 0, n)
        raf.seek(pos); raf.write(buf, 0, n)
    }

    /** 加密：明文文件（已在库目录）→ 只改头尾和抽样块，末尾加 64 字节尾部 */
    fun seal(file: File, k: ByteArray): Footer = RandomAccessFile(file, "rw").use { raf ->
        var f = readFooter(raf)
        if (f != null && f.state == 3) { unsealLocked(raf, k, f); f = null }   // 上次还原到一半：先还原完再重新加密
        val ff = f ?: Footer(ByteArray(16).also { SecureRandom().nextBytes(it) }, raf.length(), 1, 0, 0, 0, PROF_NEW).also { writeFooter(raf, it) }
        if (ff.state == 1) {
            val buf = ByteArray(CHUNK)
            for (c in ff.p until ff.n) if (isFast(c, ff)) { flip(raf, k, ff, c, buf); ff.p = c + 1; writeFooter(raf, ff) }
            ff.state = 2; writeFooter(raf, ff)
        }
        ff
    }

    private fun unsealLocked(raf: RandomAccessFile, k: ByteArray, f: Footer) {
        val buf = ByteArray(CHUNK)
        if (f.state == 1) { for (c in 0 until f.p) if (isFast(c, f)) flip(raf, k, f, c, buf) }
        else {
            if (f.state == 2) { f.state = 3; f.p = 0; writeFooter(raf, f) }
            for (c in f.p until f.n) if (sealed(c, f)) { flip(raf, k, f, c, buf); f.p = c + 1; writeFooter(raf, f) }
        }
        raf.setLength(f.plainLen)
    }

    /** 还原成明文并去掉尾部；之后再 renameTo 回原文件夹 */
    fun unseal(file: File, k: ByteArray) {
        RandomAccessFile(file, "rw").use { raf -> readFooter(raf)?.let { unsealLocked(raf, k, it) } }
        File(file.path + ".jr").delete()   // 4.1 及以前留下的日志，没用了
    }

    /**
     * 播放用：任意位置读。按 1MB 整块读进来（只解密被加密的那几块），缓存最近 4 块。
     * 播放器探测格式时会反复读文件头、MP4 还要跳到文件尾读索引，这些都直接命中缓存；
     * 顺序播放时每 1MB 才有一次磁盘读取，和直接读明文文件一样快。
     */
    class Reader(file: File, private val k: ByteArray) : VReader {
        private val raf = RandomAccessFile(file, "r")
        private val f = readFooter(raf) ?: run { raf.close(); error("不是 FBV2") }
        override val length get() = f.plainLen
        private class Slot(val c: Long, val data: ByteArray, val n: Int)
        private val cache = ArrayDeque<Slot>(4)
        private val spare = ArrayDeque<ByteArray>(4)

        private fun chunk(c: Long): Slot {
            cache.firstOrNull { it.c == c }?.let { s -> cache.remove(s); cache.addFirst(s); return s }
            val buf = spare.removeFirstOrNull() ?: ByteArray(CHUNK)
            val pos = c * CHUNK
            val n = minOf(CHUNK.toLong(), f.plainLen - pos).toInt()
            raf.seek(pos); raf.readFully(buf, 0, n)
            if (isEnc(c, f)) stream(f.alg, k, f.iv, pos).xor(buf, 0, n)
            val s = Slot(c, buf, n)
            cache.addFirst(s)
            while (cache.size > 4) spare.addLast(cache.removeLast().data)
            return s
        }

        override fun read(pos: Long, b: ByteArray, off: Int, len: Int): Int {
            if (pos >= f.plainLen || len <= 0) return if (len <= 0) 0 else -1
            val want = minOf(len.toLong(), f.plainLen - pos).toInt()
            var p = pos; var o = off; var left = want
            while (left > 0) {
                val s = chunk(p / CHUNK)
                val inChunk = (p - s.c * CHUNK).toInt()
                val m = minOf(left, s.n - inChunk); if (m <= 0) break
                System.arraycopy(s.data, inChunk, b, o, m)
                p += m; o += m; left -= m
            }
            return want - left
        }
        override fun close() { cache.clear(); spare.clear(); raf.close() }
    }
}

/**
 * ChaCha20（RFC 8439）密钥流，可以从任意字节偏移开始。只用来读 4.1 及以前在老 CPU 上加密的文件。
 * 密钥 32 字节；nonce 取 iv 的前 12 字节；块计数器 = 偏移 / 64。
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
