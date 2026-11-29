package com.ggaag.filmbox.vault

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Random
import org.junit.Test

/** 随机步长读完整个文件，边读边和明文比较（不在内存里再拼一份） */
private fun readsAs(r: VReader, plain: ByteArray, step: Int, rnd: Random): Boolean {
    var p = 0L; val b = ByteArray(step)
    while (true) {
        val n = r.read(p, b, 0, 1 + rnd.nextInt(step)); if (n < 0) break
        for (i in 0 until n) if (b[i] != plain[(p + i).toInt()]) return false
        p += n
    }
    return p == plain.size.toLong()
}
private fun bytesAt(f: File, pos: Long, n: Int) = ByteArray(n).also { b -> RandomAccessFile(f, "r").use { it.seek(pos); it.readFully(b) } }
private fun check(name: String, ok: Boolean) { if (!ok) throw AssertionError(name) }
private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class SealV2Test {
    private val rnd = Random(1)
    private val k = ByteArray(32).also { rnd.nextBytes(it) }
    private val sizes = listOf(0, 100, 1 shl 20, 5_000_001, 41_000_123, 70_000_123)

    @Test fun chacha20Vector() {
        // RFC 8439 2.4.2（counter=1 → 偏移 64）
        val key = ByteArray(32) { it.toByte() }
        val iv = hex("000000000000004a00000000") + ByteArray(4)
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray()
        val exp = hex("6e2e359a2568f98041ba0728dd0d6981e97e7aec1d4360c20a27afccfd9fae0bf91b65c5524733ab8f593dabcd62b3571639d624e65152ab8f530c359f0861d807ca0dbf500d6a6156a38e088a22b65e52bc514d16ccf806818ce91ab77937365af90bbf74a35be6b40b8eedf2785e42874d")
        val b = pt.copyOf(); ChaCha20(key, iv, 64).xor(b, 0, b.size); check("rfc8439 vector", b.contentEquals(exp))
        val all = ByteArray(1000); ChaCha20(key, iv, 0).xor(all, 0, all.size)
        for (p in listOf(1, 63, 64, 65, 333, 999)) { val t = ByteArray(1000 - p); ChaCha20(key, iv, p.toLong()).xor(t, 0, t.size); check("chacha offset $p", t.contentEquals(all.copyOfRange(p, 1000))) }
    }

    /** 新文件：加密 → 头尾已变 → 读出等于明文 → 还原等于明文 */
    @Test fun sealReadUnseal() {
        for (size in sizes) {
            val plain = ByteArray(size).also { rnd.nextBytes(it) }
            val f = File.createTempFile("sealv", ".bin"); f.writeBytes(plain)
            val ft = SealV2.seal(f, k)
            check("$size len", f.length() == size + 64L)
            check("$size prof", ft.prof == SealV2.PROF_NEW && ft.state == 2)
            if (size > 0) {
                val h = minOf(size, 4096)
                check("$size head changed", !bytesAt(f, 0, h).contentEquals(plain.copyOf(h)))
                check("$size tail changed", !bytesAt(f, size - h.toLong(), h).contentEquals(plain.copyOfRange(size - h, size)))
            }
            if (size > 65 * SealV2.CHUNK) check("$size stride changed", !bytesAt(f, 64L * SealV2.CHUNK, 4096).contentEquals(plain.copyOfRange(64 * SealV2.CHUNK, 64 * SealV2.CHUNK + 4096)))
            SealV2.Reader(f, k).use { r ->
                check("$size read", readsAs(r, plain, 300_000, rnd))
                if (size > 10) { val b = ByteArray(10); r.read(size - 10L, b, 0, 10); check("$size random tail", b.contentEquals(plain.copyOfRange(size - 10, size))) }
            }
            SealV2.seal(f, k)   // 重复调用不能再加密一次
            SealV2.Reader(f, k).use { check("$size reseal idempotent", readsAs(it, plain, 1 shl 20, rnd)) }
            SealV2.unseal(f, k)
            check("$size unseal", f.length() == size.toLong() && bytesAt(f, 0, size).contentEquals(plain))
            f.delete()
        }
    }

    /** 4.1 及以前的文件：prof 0、ChaCha20、后台补全到一半（done > 0）都要能读、能还原 */
    @Test fun oldFiles() {
        for (alg in 0..1) for (prof in 0..1) for (doneFrac in listOf(0.0, 0.5, 1.0)) {
            val size = 41_000_123
            val plain = ByteArray(size).also { rnd.nextBytes(it) }
            val iv = ByteArray(16).also { rnd.nextBytes(it) }
            val n = (size + SealV2.CHUNK - 1L) / SealV2.CHUNK
            val done = (n * doneFrac).toLong()
            val ft = SealV2.Footer(iv, size.toLong(), 2, 0, done, alg, prof)
            val data = plain.copyOf()
            for (c in 0 until n) if (SealV2.isFast(c, ft) || c < done) {
                val pos = c * SealV2.CHUNK; val m = minOf(SealV2.CHUNK.toLong(), size - pos).toInt()
                SealV2.stream(alg, k, iv, pos).xor(data, pos.toInt(), m)
            }
            val f = File.createTempFile("sealo", ".bin"); f.writeBytes(data)
            RandomAccessFile(f, "rw").use { raf ->
                val bb = ByteBuffer.allocate(64); bb.put("FBV2".toByteArray()); bb.put(4, 2); bb.put(5, alg.toByte()); bb.put(6, prof.toByte())
                bb.position(8); bb.put(iv); bb.putLong(24, size.toLong()); bb.putLong(32, 0); bb.putLong(40, done)
                raf.seek(size.toLong()); raf.write(bb.array())
            }
            val tag = "alg$alg prof$prof done$doneFrac"
            SealV2.Reader(f, k).use { check("$tag read", readsAs(it, plain, 777_777, rnd)) }
            SealV2.unseal(f, k); check("$tag unseal", f.readBytes().contentEquals(plain))
            f.delete()
        }
    }
}
