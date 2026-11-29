package com.ggaag.filmbox.vault

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.util.concurrent.ArrayBlockingQueue
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** AES-CTR 工具与高速搬运。不依赖 Android，SealV2 的单元测试直接用它。 */
object Crypto {
    fun ctrIv(iv: ByteArray, blockIndex: Long): ByteArray {
        val n = BigInteger(1, iv).add(BigInteger.valueOf(blockIndex)).mod(BigInteger.ONE.shiftLeft(128))
        val b = n.toByteArray()
        val out = ByteArray(16)
        val src = if (b.size > 16) b.copyOfRange(b.size - 16, b.size) else b
        System.arraycopy(src, 0, out, 16 - src.size, src.size)
        return out
    }

    fun ctrCipher(k: ByteArray, iv: ByteArray, pos: Long): Cipher {
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), IvParameterSpec(ctrIv(iv, pos / 16)))
        val skip = (pos % 16).toInt()
        if (skip > 0) c.update(ByteArray(skip))
        return c
    }

    private const val CHUNK = 1 shl 20

    /** 高速搬运：独立线程预读（多块 1MB 缓冲轮转），主线程原地加/解密后整块写出，读写重叠；进度回调限频 150ms */
    internal fun pump(input: InputStream, output: OutputStream, transform: (ByteArray, Int) -> Int, onBytes: (Long) -> Unit) {
        val pool = ArrayBlockingQueue<ByteArray>(5).apply { repeat(5) { add(ByteArray(CHUNK)) } }
        val q = ArrayBlockingQueue<Pair<ByteArray, Int>>(5)
        val errRef = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val reader = thread(isDaemon = true, name = "vault-read") {
            try {
                while (true) {
                    val b = pool.take(); var n = 0
                    while (n < CHUNK) { val r = input.read(b, n, CHUNK - n); if (r < 0) break; n += r }
                    q.put(b to n); if (n < CHUNK) break
                }
            } catch (e: InterruptedException) {
            } catch (e: Throwable) { errRef.set(e); runCatching { q.put(ByteArray(0) to -1) } }
        }
        try {
            var done = 0L; var last = 0L
            while (true) {
                val (b, n) = q.take()
                if (n < 0) throw errRef.get() ?: IOException("读取失败")
                if (n > 0) { val m = transform(b, n); output.write(b, 0, m); done += n }
                pool.put(b)
                val now = System.nanoTime() / 1_000_000
                if (now - last > 150) { onBytes(done); last = now }
                if (n < CHUNK) break
            }
            onBytes(done)
        } finally { reader.interrupt() }
    }

}
