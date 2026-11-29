package com.ggaag.filmbox.vault

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import kotlin.concurrent.thread

/** 仅本机可访问的小型 HTTP 服务：给 VLC 内核播放加密库视频（边读边解密，支持 Range） */
object VaultHttpServer {
    private var server: ServerSocket? = null
    private val token = UUID.randomUUID().toString().replace("-", "")

    @Synchronized fun urlFor(id: String): String {
        val s = server ?: ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).also { ss ->
            server = ss
            thread(isDaemon = true, name = "vault-http") {
                while (!ss.isClosed) { val c = runCatching { ss.accept() }.getOrNull() ?: break; thread(isDaemon = true) { handle(c) } }
            }
        }
        return "http://127.0.0.1:${s.localPort}/v/$token/$id"
    }

    private fun handle(sock: Socket) = sock.use { s ->
        runCatching {
            val rd = BufferedReader(InputStreamReader(s.getInputStream()))
            val first = rd.readLine() ?: return@runCatching
            var range: String? = null
            while (true) { val l = rd.readLine() ?: break; if (l.isEmpty()) break; if (l.startsWith("Range:", true)) range = l.substringAfter(':').trim() }
            val path = first.split(' ').getOrNull(1) ?: ""
            val parts = path.trim('/').split('/')
            val out = s.getOutputStream()
            val key = Vault.keyOrNull()
            if (parts.size != 3 || parts[0] != "v" || parts[1] != token || key == null || !Vault.file(parts[2]).exists()) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return@runCatching
            }
            val id = parts[2]; val size = Vault.plainSize(id)
            var start = 0L; var end = size - 1
            range?.removePrefix("bytes=")?.split('-')?.let { r ->
                r.getOrNull(0)?.toLongOrNull()?.let { start = it }
                r.getOrNull(1)?.toLongOrNull()?.let { end = minOf(it, size - 1) }
            }
            val len = end - start + 1
            val head = if (range != null) "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $start-$end/$size\r\n" else "HTTP/1.1 200 OK\r\n"
            out.write((head + "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: $len\r\nConnection: close\r\n\r\n").toByteArray())
            if (first.startsWith("HEAD")) return@runCatching
            Vault.ReaderStream(Vault.openReader(id, key), start).use { inp ->
                val buf = ByteArray(1 shl 18); var left = len
                while (left > 0) { val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n <= 0) break; out.write(buf, 0, n); left -= n }
            }
            out.flush()
        }
    }
}
