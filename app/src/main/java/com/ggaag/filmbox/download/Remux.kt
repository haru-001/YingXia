package com.ggaag.filmbox.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

/**
 * TS → MP4 只换封装不重编码（几秒完成）：别的播放器拖动更准、体积更小、相册能识别。
 * 处理 HLS 拼接后的时间戳跳变（插播/DISCONTINUITY），保证每条轨道时间单调递增。
 * 任何一步失败返回 false，调用方保留原 TS。
 */
object Remux {
    fun tsToMp4(src: File, dst: File): Boolean {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            ex.setDataSource(src.path)
            val map = HashMap<Int, Int>()
            val mux = MediaMuxer(dst.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            var hasVideo = false
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                val ok = mime == "video/avc" || mime == "video/hevc" || mime == "audio/mp4a-latm"
                if (!ok) { if (mime.startsWith("video/")) return false else continue }
                if (mime.startsWith("video/")) hasVideo = true
                ex.selectTrack(i)
                map[i] = mux.addTrack(f)
            }
            if (!hasVideo || map.isEmpty()) return false
            mux.start(); started = true
            val buf = ByteBuffer.allocate(4 shl 20)
            val info = MediaCodec.BufferInfo()
            val last = HashMap<Int, Long>()      // 每条轨道上一帧输出时间
            val offset = HashMap<Int, Long>()    // 时间跳变补偿
            val step = HashMap<Int, Long>()      // 估计的帧间隔
            var samples = 0
            while (true) {
                val track = ex.sampleTrackIndex
                if (track < 0) break
                val out = map[track]
                if (out == null) { ex.advance(); continue }
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                var t = ex.sampleTime + (offset[track] ?: 0L)
                val prev = last[track]
                if (prev != null) {
                    val d = t - prev
                    if (d <= 0 || d > 5_000_000) {             // 倒退或跳太远：接在上一帧后面
                        val st = step[track] ?: 40_000L
                        val fix = prev + st - t
                        offset[track] = (offset[track] ?: 0L) + fix
                        t += fix
                    } else step[track] = d
                }
                last[track] = t
                info.set(0, n, t, if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                mux.writeSampleData(out, buf, info)
                samples++
                ex.advance()
            }
            if (samples < 10) return false
            mux.stop(); started = false
            mux.release(); muxer = null
            return dst.length() > src.length() / 3
        } catch (e: Throwable) {
            return false
        } finally {
            runCatching { if (started) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { ex.release() }
        }
    }
}
