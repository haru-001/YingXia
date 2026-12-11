package com.ggaag.filmbox

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.coroutineScope
import kotlinx.coroutines.launch
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.ggaag.filmbox.data.Net
import com.ggaag.filmbox.data.Store
import com.ggaag.filmbox.download.Downloads
import com.ggaag.filmbox.vault.Vault

@OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
class App : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        com.ggaag.filmbox.data.CrashLog.install(this)
        Store.init(this); com.ggaag.filmbox.data.Shorts.initFavs(); com.ggaag.filmbox.data.Shorts.initSources(); Vault.init(this); Downloads.init(this); com.ggaag.filmbox.data.Live.init(this); com.ggaag.filmbox.data.DouyuSign.init(this)
        com.ggaag.filmbox.data.Epg.init(this); com.ggaag.filmbox.data.LivePlatform.init()
        com.ggaag.filmbox.data.CmsApi.diskDir = java.io.File(cacheDir, "cms")
        com.ggaag.filmbox.data.SourceHealth.init(this)
        // App 退到后台时上锁加密库：可设宽限期；选文件等系统弹窗期间(holdLock)不锁，但最多放宽 10 分钟，避免标志没复位导致永远不锁
        val h = android.os.Handler(mainLooper)
        val lockNow = Runnable { if (Store.vaultAutoLock) { Vault.holdLock = false; Vault.lock() } }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                h.removeCallbacks(lockNow)
                // 5.0.0：多设备同步——回到前台拉一次
                androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.coroutineScope.launch { com.ggaag.filmbox.data.Sync.auto() }
            }
            override fun onStop(owner: LifecycleOwner) {
                Store.flushHistory()
                // 切后台推一次（看完一集切走，另一台设备马上能接着看）
                kotlinx.coroutines.GlobalScope.launch { com.ggaag.filmbox.data.Sync.auto(30_000) }
                com.ggaag.filmbox.data.Stats.flush()
                if (!Store.vaultAutoLock || !Vault.unlocked.value) return
                h.removeCallbacks(lockNow)
                val delay = if (Vault.holdLock) 10 * 60_000L else Store.vaultLockDelay * 1000L
                if (delay <= 0) lockNow.run() else h.postDelayed(lockNow, delay)
            }
        })
        // WorkManager 排期也放到首帧之后
        h.post { com.ggaag.filmbox.data.FollowWorker.schedule(this); com.ggaag.filmbox.data.SyncWorker.schedule(this); com.ggaag.filmbox.data.HealthWorker.schedule(this)
            com.ggaag.filmbox.data.DeviceLink.init(); if (Store.lanRemote) com.ggaag.filmbox.data.RemoteServer.start(this) }
    }

    private val lowRam by lazy { (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).let { it.isLowRamDevice || it.memoryClass <= 128 } }

    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient(Net.client)
        .components { add(VideoFrameDecoder.Factory()) }
        // 低内存盒子：内存缓存降到 12%，不做淡入动画（老盒子 GPU 弱，海报一多就掉帧）
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(if (lowRam) 0.12 else 0.2).build() }
        .diskCache { DiskCache.Builder().directory(cacheDir.resolve("img")).maxSizeBytes(200L shl 20).build() }
        .crossfade(!lowRam)
        // 低内存机器（老电视盒）用 RGB565，图片内存减半
        .allowRgb565(lowRam)
        .respectCacheHeaders(false)
        .build()
}
