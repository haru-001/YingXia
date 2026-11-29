package com.ggaag.filmbox.vault
import java.io.*
import java.util.Random
import org.junit.Test
private fun readAll(r: VReader, step: Int, rnd: Random): ByteArray {
    val out = ByteArrayOutputStream(); var p = 0L; val b = ByteArray(step)
    while (true) { val n = r.read(p, b, 0, 1 + rnd.nextInt(step)); if (n < 0) break; out.write(b, 0, n); p += n }
    return out.toByteArray()
}
private fun check(name: String, ok: Boolean) { if (!ok) throw AssertionError(name) }
private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
class SealV2Test {
@Test fun chacha20AndSealBothAlgs() {
    // RFC 8439 2.4.2 测试向量（counter=1 → 偏移 64）
    run {
        val key = ByteArray(32) { it.toByte() }
        val iv = hex("000000000000004a00000000") + ByteArray(4)
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.".toByteArray()
        val exp = hex("6e2e359a2568f98041ba0728dd0d6981e97e7aec1d4360c20a27afccfd9fae0bf91b65c5524733ab8f593dabcd62b3571639d624e65152ab8f530c359f0861d807ca0dbf500d6a6156a38e088a22b65e52bc514d16ccf806818ce91ab77937365af90bbf74a35be6b40b8eedf2785e42874d")
        val b = pt.copyOf(); ChaCha20(key, iv, 64).xor(b, 0, b.size); check("rfc8439 vector", b.contentEquals(exp))
        // 任意偏移起步 == 连续流
        val all = ByteArray(1000); ChaCha20(key, iv, 0).xor(all, 0, all.size)
        for (p in listOf(1, 63, 64, 65, 333, 999)) { val t = ByteArray(1000 - p); ChaCha20(key, iv, p.toLong()).xor(t, 0, t.size); check("chacha offset $p", t.contentEquals(all.copyOfRange(p, 1000))) }
    }
    // 两种算法 × 两种快速档（prof 0 = 旧版文件，prof 1 = 4.2 新快速档）
    for (prof in 0..1) for (alg in 0..1) { SealV2.defaultProf = prof; SealV2.defaultAlg = alg; suite() }
    SealV2.defaultAlg = 0; SealV2.defaultProf = 1
    batchCrash()
}
private fun suite() {
    val rnd = Random(1); val k = ByteArray(32).also { rnd.nextBytes(it) }
    for (size in listOf(0, 100, 1 shl 20, 5_000_001, 41_000_123)) {
        val plain = ByteArray(size).also { rnd.nextBytes(it) }
        val f = File.createTempFile("sealv", ".bin"); f.writeBytes(plain)
        val ft = SealV2.sealFast(f, k)
        check("$size sealed len", f.length() == size + 64L)
        val raw = f.readBytes().copyOf(size)
        if (size > 0) check("$size head encrypted", !raw.copyOf(minOf(size, 4096)).contentEquals(plain.copyOf(minOf(size, 4096))))
        SealV2.Reader(f, k).use { check("$size read fast", readAll(it, 300_000, rnd).contentEquals(plain)) }
        // 后台补全中途停止再继续
        var c = 0
        SealV2.fullPass(f, k, stop = { c++ > 3 })
        SealV2.Reader(f, k).use { check("$size read partial full", readAll(it, 777_777, rnd).contentEquals(plain)) }
        val done = SealV2.fullPass(f, k, stop = { false })
        check("$size full done", done && SealV2.isFull(SealV2.footerOf(f)!!))
        SealV2.Reader(f, k).use { r ->
            check("$size read full", readAll(r, 1 shl 20, rnd).contentEquals(plain))
            if (size > 10) { val b = ByteArray(10); r.read(size - 10L, b, 0, 10); check("$size random tail", b.contentEquals(plain.copyOfRange(size - 10, size))) }
        }
        // 全加密后原始字节不应和明文大块相同
        if (size >= (1 shl 20)) { val raw2 = f.readBytes(); var same = 0; for (i in 0 until size step 4096) if (raw2[i] == plain[i]) same++; check("$size mostly ciphertext", same < size / 4096 / 50 + 5) }
        SealV2.unseal(f, k)
        check("$size unseal", f.readBytes().contentEquals(plain))
        // 模拟断电：快速加密后，在补全某段中途留下日志（原块已写日志、文件已被异或、但进度没提交）
        if (size >= (40 shl 20)) {
            f.writeBytes(plain); SealV2.sealFast(f, k)
            val ff = SealV2.footerOf(f)!!
            val c0 = (1 until ff.n).first { !SealV2.isFast(it, ff) }
            val pos = c0 * SealV2.CHUNK.toLong(); val n = SealV2.CHUNK
            RandomAccessFile(f, "rw").use { raf ->
                val buf = ByteArray(n); raf.seek(pos); raf.readFully(buf)
                RandomAccessFile(File(f.path + ".jr"), "rw").use { j -> j.writeLong(c0); j.writeLong(c0 + 1); j.writeInt(n); j.write(buf) }
                SealV2.stream(ff.alg, k, ff.iv, pos).xor(buf, 0, n); raf.seek(pos); raf.write(buf, 0, n / 2) // 只写了一半就断电
            }
            SealV2.fullPass(f, k, stop = { false })
            SealV2.Reader(f, k).use { check("$size crash recover full", readAll(it, 1 shl 20, rnd).contentEquals(plain)) }
            // 还原中断
            RandomAccessFile(f, "rw").use { raf -> val g = SealV2.readFooter(raf)!! }
            SealV2.unseal(f, k); check("$size unseal after crash", f.readBytes().contentEquals(plain))
            // 快速加密中断（state1）后 sealFast 继续
            f.writeBytes(plain)
            SealV2.sealFast(f, k); SealV2.unseal(f, k); check("$size reseal", f.readBytes().contentEquals(plain))
        }
        // 复制模式
        val out = File.createTempFile("sealc", ".bin"); SealV2.encryptCopy(ByteArrayInputStream(plain), out, k) {}
        SealV2.Reader(out, k).use { check("$size copy read", readAll(it, 500_000, rnd).contentEquals(plain)) }
        check("$size copy full", SealV2.isFull(SealV2.footerOf(out)!!))
        check("$size alg", SealV2.footerOf(out)!!.alg == SealV2.defaultAlg && ft.alg == SealV2.defaultAlg)
        check("$size prof", ft.prof == SealV2.defaultProf && SealV2.footerOf(out)!!.prof == SealV2.defaultProf)
        SealV2.unseal(out, k); check("$size copy unseal", out.readBytes().contentEquals(plain))
    }
}

/** 快速加密的批量日志：断电在「日志已写、原文件改到一半、进度没提交」时，下次能还原成明文再重新封存 */
private fun batchCrash() {
    val rnd = Random(7); val k = ByteArray(32).also { rnd.nextBytes(it) }
    val size = 300_000_123
    val plain = ByteArray(size).also { rnd.nextBytes(it) }
    val f = File.createTempFile("sealb", ".bin")
    // 1) 正常封存一次，看快速档块数
    f.writeBytes(plain)
    val t0 = System.nanoTime(); SealV2.sealFast(f, k); val ms = (System.nanoTime() - t0) / 1_000_000
    val ft = SealV2.footerOf(f)!!
    val fast = (0 until ft.n).count { SealV2.isFast(it, ft) }
    println("300MB 快速封存：$fast 块，用时 ${ms}ms")
    check("batch no journal left", !File(f.path + ".jr").exists())
    SealV2.Reader(f, k).use { check("batch read", readAll(it, 1 shl 20, rnd).contentEquals(plain)) }
    SealV2.unseal(f, k); check("batch unseal", f.readBytes().contentEquals(plain))
    // 2) 模拟断电：手工造 state1 尾部 + 完整批量日志 + 原文件前几块已被异或
    for (mode in 0..2) {
        f.writeBytes(plain)
        val iv = ByteArray(16).also { rnd.nextBytes(it) }
        RandomAccessFile(f, "rw").use { raf ->
            val bb = java.nio.ByteBuffer.allocate(64); bb.put("FBV2".toByteArray()); bb.put(4, 1); bb.put(5, 0); bb.put(6, 1)
            bb.position(8); bb.put(iv); bb.putLong(24, size.toLong()); bb.putLong(32, 0); bb.putLong(40, 0)
            raf.seek(size.toLong()); raf.write(bb.array())
            val ff = SealV2.readFooter(raf)!!
            val chunks = (0 until ff.n).filter { SealV2.isFast(it, ff) }.take(10)
            java.io.DataOutputStream(FileOutputStream(File(f.path + ".jr"))).use { j ->
                j.writeLong(-0x4642563242L); j.writeInt(chunks.size)
                val lim = if (mode == 2) 5 else chunks.size     // mode 2：日志本身没写完
                for ((i, c) in chunks.withIndex()) { if (i >= lim) break; val b = ByteArray(SealV2.CHUNK); raf.seek(c * SealV2.CHUNK.toLong()); raf.readFully(b); j.writeLong(c); j.writeInt(b.size); j.write(b) }
                if (mode != 2) j.writeLong(0x454e444a524e4cL)
            }
            if (mode >= 1) for (c in chunks.take(if (mode == 2) 0 else 4)) {  // mode 1：原文件前 4 块已异或
                val b = ByteArray(SealV2.CHUNK); val pos = c * SealV2.CHUNK.toLong(); raf.seek(pos); raf.readFully(b)
                SealV2.stream(0, k, iv, pos).xor(b, 0, b.size); raf.seek(pos); raf.write(b)
            }
        }
        SealV2.sealFast(f, k)
        SealV2.Reader(f, k).use { check("batch crash $mode read", readAll(it, 1 shl 20, rnd).contentEquals(plain)) }
        SealV2.unseal(f, k); check("batch crash $mode unseal", f.readBytes().contentEquals(plain))
    }
    f.delete()
}
}
