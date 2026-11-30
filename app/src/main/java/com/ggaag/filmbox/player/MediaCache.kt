package com.ggaag.filmbox.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.ggaag.filmbox.data.Store
import java.io.File

/**
 * 播放缓存（4.6.0）：点播看过的片段存在 cacheDir/media，按最久没用的先删，上限在设置里调（默认 500MB，0 关闭）。
 * 往回拖、重看同一集直接读本地。直播、私密空间、本地文件不走缓存。
 * 上限改了要重启 App 才生效（SimpleCache 同一目录只能开一个实例）。
 */
@OptIn(UnstableApi::class)
object MediaCache {
    private var cache: SimpleCache? = null
    private var tried = false
    fun dir(ctx: Context) = File(ctx.cacheDir, "media")

    @Synchronized fun get(ctx: Context): SimpleCache? {
        if (tried) return cache
        tried = true
        val mb = Store.mediaCacheMb
        if (mb <= 0) return null
        cache = runCatching {
            SimpleCache(dir(ctx), LeastRecentlyUsedCacheEvictor(mb.toLong() shl 20), StandaloneDatabaseProvider(ctx.applicationContext))
        }.getOrNull()
        return cache
    }

    /** 包一层缓存；缓存打不开就原样返回 */
    fun wrap(ctx: Context, upstream: DataSource.Factory): DataSource.Factory {
        val c = get(ctx) ?: return upstream
        return CacheDataSource.Factory().setCache(c).setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /** 已用多少字节 */
    fun usedBytes(ctx: Context): Long = cache?.cacheSpace ?: dirSize(dir(ctx))

    /** 清空：缓存开着就逐个删资源（不能直接删目录），没开就删目录 */
    @Synchronized fun clear(ctx: Context) {
        val c = cache
        if (c != null) runCatching { c.keys.toList().forEach { k -> runCatching { c.removeResource(k) } } }
        else dir(ctx).deleteRecursively()
    }

    fun dirSize(f: File): Long = if (!f.exists()) 0 else if (f.isFile) f.length() else (f.listFiles()?.sumOf { dirSize(it) } ?: 0)
}
