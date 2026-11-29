package com.ggaag.filmbox.data

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.ggaag.filmbox.MainActivity
import com.ggaag.filmbox.R
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/** 收藏追更：每天联网时检查一次收藏的剧，集数/更新备注变了就发通知，收藏页和首页打「有更新」标记 */
class FollowWorker(ctx: Context, p: WorkerParameters) : CoroutineWorker(ctx, p) {
    override suspend fun doWork(): Result {
        if (!Store.followCheck) return Result.success()
        val updated = check()
        if (updated.isNotEmpty()) notify(applicationContext, updated)
        return Result.success()
    }

    companion object {
        private const val NAME = "follow_check"

        fun schedule(ctx: Context) {
            val wm = WorkManager.getInstance(ctx)
            if (!Store.followCheck) { wm.cancelUniqueWork(NAME); return }
            val req = PeriodicWorkRequestBuilder<FollowWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(30, TimeUnit.MINUTES).build()
            wm.enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        /** 返回本次新出现更新的收藏 */
        suspend fun check(): List<FavItem> = coroutineScope {
            val sem = Semaphore(4)
            val res = Store.favs.value.map { f ->
                async {
                    sem.withPermit {
                        val site = Store.source(f.siteKey) ?: return@withPermit null
                        val v = withTimeoutOrNull(15_000) { runCatching { CmsApi.detail(site, f.vodId) }.getOrNull() } ?: return@withPermit null
                        val ec = runCatching { CmsApi.parseLines(v).maxOfOrNull { it.episodes.size } ?: -1 }.getOrDefault(-1)
                        val changed = (f.epCount in 0 until ec) || (f.epCount < 0 && v.remarks.isNotBlank() && f.remarks.isNotBlank() && v.remarks != f.remarks)
                        Store.updateFav(f.key, v.remarks.ifBlank { f.remarks }, ec, changed)
                        if (changed) f.copy(remarks = v.remarks, epCount = ec) else null
                    }
                }
            }.awaitAll().filterNotNull()
            Store.followLastCheck = System.currentTimeMillis()
            res
        }

        private fun notify(ctx: Context, list: List<FavItem>) {
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("follow", "追更提醒", NotificationManager.IMPORTANCE_DEFAULT))
            val title = if (list.size == 1) "《${list[0].name}》更新了" else "${list.size} 部收藏的剧更新了"
            val text = list.joinToString("、") { "${it.name} ${it.remarks}".trim() }
            val pi = PendingIntent.getActivity(ctx, 3, Intent(ctx, MainActivity::class.java).putExtra("open", "favs").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(31, NotificationCompat.Builder(ctx, "follow").setSmallIcon(R.drawable.ic_stat_play).setContentTitle(title).setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(pi).build())
        }
    }
}
