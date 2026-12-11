package com.ggaag.filmbox.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

/**
 * 5.8.0 片源健康度：后台每 12 小时（联网、电量不低时）给所有启用的片源测一次速，结果记进 SourceHealth。
 * 连续 3 次连不上的源自动挪到片源列表最后（Store.sourceAutoSink，默认开），搜索、换源本来就按健康分排序。
 */
class HealthWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result { runCatching { checkAll() }; return Result.success() }

    companion object {
        private const val NAME = "source_health"

        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (!Store.sourceHealthCheck) { wm.cancelUniqueWork(NAME); return }
            val req = PeriodicWorkRequestBuilder<HealthWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .setInitialDelay(20, TimeUnit.MINUTES).build()
            wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        /** 测一遍所有启用的源；返回 (测了几个, 挂了几个) */
        suspend fun checkAll(onEach: (String, Long) -> Unit = { _, _ -> }): Pair<Int, Int> = coroutineScope {
            val sem = Semaphore(6)
            val list = Store.sources.value.filter { !it.disabled }
            val res = list.map { s ->
                async { sem.withPermit { val p = CmsApi.ping(s); SourceHealth.record(s.key, p >= 0, p.coerceAtLeast(0)); onEach(s.key, p); p } }
            }.awaitAll()
            Store.sourceHealthLast = System.currentTimeMillis()
            if (Store.sourceAutoSink) SourceHealth.sink(Store.sources.value, { it.key })?.let { Store.saveSources(it) }
            list.size to res.count { it < 0 }
        }
    }
}
