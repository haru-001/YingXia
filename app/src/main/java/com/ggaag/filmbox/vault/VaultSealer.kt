package com.ggaag.filmbox.vault

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ggaag.filmbox.R
import com.ggaag.filmbox.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Collections

/**
 * 后台补全：把「快速加密」的视频补成完整加密。
 *  - 串行处理，前台服务保活（离开页面、锁屏都不中断）
 *  - 播放同一个视频时按块读写互斥，不会读到半截数据
 *  - 每个任务带着自己的文件、密钥副本和所属空间（主空间/伪装空间互不串）；做完立刻清掉密钥
 */
object VaultSealer {
    private class Task(val id: String, val file: File, val key: ByteArray, val space: File)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Collections.synchronizedList(ArrayList<Task>())
    private val cancelled = Collections.synchronizedSet(HashSet<String>())
    @Volatile private var job: Job? = null

    /** (剩余个数, 当前文件进度)，空闲时为 null */
    private val _state = MutableStateFlow<Pair<Int, Float>?>(null)
    val state: StateFlow<Pair<Int, Float>?> = _state

    fun onUnlocked(ctx: Context, k: ByteArray, space: File) {
        scope.launch {
            runCatching { Vault.recoverAll(k) }.getOrDefault(emptyList()).forEach { id -> add(Task(id, Vault.file(id), k.copyOf(), space)) }
            kick(ctx)
        }
    }

    fun enqueue(ctx: Context, id: String, file: File, k: ByteArray, space: File) {
        cancelled.remove(id); add(Task(id, file, k.copyOf(), space)); kick(ctx)
    }

    private fun add(t: Task) = synchronized(queue) { if (queue.none { it.id == t.id }) queue.add(t) else t.key.fill(0) }

    fun cancel(id: String) {
        cancelled.add(id)
        synchronized(queue) { queue.filter { it.id == id }.forEach { it.key.fill(0); queue.remove(it) } }
    }

    /** 设置里重新打开「后台补全」时调用 */
    fun resume(ctx: Context) = kick(ctx)

    @Synchronized private fun kick(ctx: Context) {
        if (!Store.vaultFullSeal || queue.isEmpty() || job?.isActive == true) return
        val app = ctx.applicationContext
        runCatching { ContextCompat.startForegroundService(app, Intent(app, VaultSealService::class.java)) }
        job = scope.launch {
            try {
                while (Store.vaultFullSeal) {
                    val t = synchronized(queue) { queue.removeFirstOrNull() } ?: break
                    try {
                        cancelled.remove(t.id)
                        if (!t.file.exists()) continue
                        _state.value = (queue.size + 1) to 0f
                        val done = runCatching {
                            SealV2.fullPass(t.file, t.key, stop = { t.id in cancelled || !Store.vaultFullSeal }) { p -> _state.value = (queue.size + 1) to p }
                        }.getOrDefault(false)
                        if (done) Vault.markFull(t.id, t.key, t.space)
                        else if (t.id !in cancelled && t.file.exists()) { add(Task(t.id, t.file, t.key.copyOf(), t.space)); delay(1000) } // 暂停的放回队尾
                    } finally { t.key.fill(0) }
                    if (!Store.vaultFullSeal) break
                }
            } finally { _state.value = null }
        }
    }
}

class VaultSealService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("seal", "后台整理", NotificationManager.IMPORTANCE_MIN))
        ServiceCompat.startForeground(this, 9, build(0), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        scope.coroutineContext[Job]?.children?.forEach { it.cancel() }
        scope.launch {
            delay(1500)
            VaultSealer.state.collect { s ->
                if (s == null) { ServiceCompat.stopForeground(this@VaultSealService, ServiceCompat.STOP_FOREGROUND_REMOVE); stopSelf() }
                else nm.notify(9, build((s.second * 100).toInt()))
            }
        }
        return START_NOT_STICKY
    }

    // 通知里不出现「私密」「加密」等字样
    private fun build(p: Int): Notification = NotificationCompat.Builder(this, "seal")
        .setSmallIcon(R.drawable.ic_stat_download).setContentTitle("影匣").setContentText("正在整理文件…")
        .setProgress(100, p, false).setOngoing(true).setOnlyAlertOnce(true).setPriority(NotificationCompat.PRIORITY_MIN)
        .build()

    override fun onDestroy() { scope.coroutineContext[Job]?.cancel(); super.onDestroy() }
}
