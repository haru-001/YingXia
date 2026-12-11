package com.ggaag.filmbox.data

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.ConcurrentHashMap

/**
 * 片源健康分：记录每个源最近的成功率和耗时（指数滑动平均），持久化。
 * 用于搜索排序、聚合时选默认源、片源管理页的红黄绿标记。
 */
object SourceHealth {
    data class Stat(val ok: Double, val ms: Double, val n: Int, val failStreak: Int)
    private lateinit var sp: SharedPreferences
    private val mem = ConcurrentHashMap<String, Stat>()

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("source_health", Context.MODE_PRIVATE)
        sp.all.forEach { (k, v) ->
            val p = (v as? String)?.split(',') ?: return@forEach
            if (p.size == 4) mem[k] = Stat(p[0].toDouble(), p[1].toDouble(), p[2].toInt(), p[3].toInt())
        }
    }

    fun record(key: String, ok: Boolean, ms: Long) {
        val o = mem[key] ?: Stat(0.8, 3000.0, 0, 0)
        val a = 0.3
        val s = Stat(o.ok * (1 - a) + (if (ok) 1.0 else 0.0) * a, if (ok) o.ms * (1 - a) + ms * a else o.ms, (o.n + 1).coerceAtMost(9999), if (ok) 0 else o.failStreak + 1)
        mem[key] = s
        if (::sp.isInitialized) sp.edit().putString(key, "${s.ok},${s.ms},${s.n},${s.failStreak}").apply()
    }

    /** 0~100，没有数据给 60 */
    fun score(key: String): Double {
        val s = mem[key] ?: return 60.0
        val speed = (1.0 - (s.ms.coerceIn(300.0, 10_000.0) - 300) / 9700).coerceIn(0.0, 1.0)
        return (s.ok * 70 + speed * 30) - s.failStreak.coerceAtMost(5) * 6
    }

    /** 连续失败 5 次以上视为「不稳定」 */
    fun unstable(key: String) = (mem[key]?.failStreak ?: 0) >= 5

    fun stat(key: String): Stat? = mem[key]

    /** 5.8.0：连续失败 3 次以上算「挂了」，片源列表里自动沉到最后 */
    fun dead(key: String) = (mem[key]?.failStreak ?: 0) >= 3

    /** 保持原有相对顺序，把挂了的挪到最后；没变化返回 null */
    fun <T> sink(list: List<T>, key: (T) -> String, isDead: (String) -> Boolean = ::dead): List<T>? {
        val (bad, good) = list.partition { isDead(key(it)) }
        val out = good + bad
        return if (out == list) null else out
    }

    /** 能用的源里最快的几个（平均耗时从小到大） */
    fun fastest(keys: Collection<String>, n: Int = 3, stats: Map<String, Stat> = mem): List<Pair<String, Long>> =
        keys.mapNotNull { k -> stats[k]?.takeIf { it.failStreak == 0 && it.n > 0 }?.let { k to it.ms.toLong() } }.sortedBy { it.second }.take(n)

    /** 0 好 1 一般 2 差 -1 没数据 */
    fun level(key: String): Int {
        val s = mem[key] ?: return -1
        val sc = score(key)
        return when { s.failStreak >= 3 || sc < 40 -> 2; sc < 65 -> 1; else -> 0 }
    }
}
