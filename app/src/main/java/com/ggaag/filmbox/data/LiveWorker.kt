package com.ggaag.filmbox.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * 直播源后台更新：联网且不在省电模式时，每 12 小时从 GitHub 重新拉一次直播源，
 * 再给收藏、最近看过和央视、卫视测一次速，打开直播页就能直接看到哪些台能连，不用每次手动测。
 * 只有打开过直播页（拉过源）才会安排，没用过直播的人不会多出这个后台任务。
 */
class LiveWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        if (Live.channels.value.isEmpty()) return Result.success()
        runCatching { Live.refresh() }.onFailure { return Result.retry() }
        val ch = Live.channels.value
        val pick = (Live.favs.value.mapNotNull { k -> ch.firstOrNull { it.key == k } } +
            Live.recent.value.mapNotNull { k -> ch.firstOrNull { it.key == k } } +
            ch.filter { it.group == "央视" || it.group == "卫视" }).distinctBy { it.key }.take(160)
        runCatching { Live.probe(pick) }
        return Result.success()
    }

    companion object {
        private const val NAME = "live_refresh"
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<LiveWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .setInitialDelay(6, TimeUnit.HOURS).build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }
    }
}
