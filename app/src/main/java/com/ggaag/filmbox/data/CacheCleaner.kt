package com.ggaag.filmbox.data

import android.content.Context
import coil.imageLoader
import com.ggaag.filmbox.player.MediaCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 一键清除缓存（4.6.0）。
 * 清：封面图片、片源列表缓存、播放缓存、节目单、搜索结果、解析结果、DNS、豆瓣热搜、弹幕匹配、安装包残留。
 * 不清：观看历史、收藏、下载、私密空间、片源和直播源设置、线路测速分（这些不是缓存）。
 * WebView 目录不动（斗鱼签名正在用的 WebView 会出错）。
 */
object CacheCleaner {
    private val SKIP = setOf("WebView", "webview", "media", "img")

    suspend fun size(ctx: Context): Long = withContext(Dispatchers.IO) {
        val dirs = listOfNotNull(ctx.cacheDir, ctx.externalCacheDir)
        dirs.sumOf { d -> d.listFiles()?.filter { it.name !in setOf("WebView", "webview", "media") }?.sumOf { MediaCache.dirSize(it) } ?: 0L } +
            MediaCache.usedBytes(ctx)
    }

    /** 返回清掉的字节数（估算：清前减清后） */
    suspend fun clear(ctx: Context): Long = withContext(Dispatchers.IO) {
        val before = size(ctx)
        runCatching { ctx.imageLoader.memoryCache?.clear() }
        runCatching { ctx.imageLoader.diskCache?.clear() }
        runCatching { MediaCache.clear(ctx) }
        listOfNotNull(ctx.cacheDir, ctx.externalCacheDir).forEach { d ->
            d.listFiles()?.filter { it.name !in SKIP }?.forEach { f -> runCatching { if (f.isDirectory) f.deleteRecursively() else f.delete() } }
        }
        // Epg.init 时建的目录删了要补回来
        File(ctx.cacheDir, "epg").mkdirs()
        CmsApi.clearCache(); PlayResolver.clearCache(); Net.FastDns.clear()
        Epg.clearCache(); Douban.clearCache(); Danmaku.clearCache()
        com.ggaag.filmbox.ui.SearchCache.clear()
        (before - size(ctx)).coerceAtLeast(0)
    }

    fun fmt(b: Long): String = when {
        b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0)
        b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
        b >= 1024 -> "${b / 1024} KB"
        else -> "$b B"
    }
}
