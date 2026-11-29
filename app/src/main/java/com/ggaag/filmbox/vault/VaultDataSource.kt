package com.ggaag.filmbox.vault

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException

/** 播放加密库视频：vault://<id>，边读边解密（FBV1/FBV2 通用），支持任意位置 seek */
@UnstableApi
class VaultDataSource : BaseDataSource(false) {
    private var reader: VReader? = null
    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val id = dataSpec.uri.host ?: dataSpec.uri.lastPathSegment ?: throw IOException("bad uri")
        transferInitializing(dataSpec)
        val r = try { Vault.openReader(id) } catch (e: IllegalStateException) { throw IOException(e.message) }
        val plain = r.length
        pos = dataSpec.position
        if (pos > plain) { r.close(); throw IOException("position out of range") }
        reader = r
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else plain - pos
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val n = reader!!.read(pos, buffer, offset, minOf(length.toLong(), remaining).toInt())
        if (n < 0) return C.RESULT_END_OF_INPUT
        pos += n; remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        try { reader?.close() } finally {
            reader = null
            if (opened) { opened = false; transferEnded() }
        }
    }

    class Factory : DataSource.Factory { override fun createDataSource(): DataSource = VaultDataSource() }
}
