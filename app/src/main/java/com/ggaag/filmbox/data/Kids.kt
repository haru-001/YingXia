package com.ggaag.filmbox.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest
import java.time.LocalDate

/**
 * 儿童模式（5.0.0）：
 *  - 首页、搜索只留动画 / 少儿 / 亲子类，直播只留少儿频道
 *  - 「我的」页只剩退出儿童模式，设置、片源、私密空间都进不去
 *  - 可设每天观看上限，到点播放器暂停并锁住，输密码才能继续
 *  - 开启和退出都要 4 位数字密码（只存哈希）
 */
object Kids {
    private val sp get() = Store.prefs()
    private val _on = MutableStateFlow(false)
    val on: StateFlow<Boolean> = _on
    fun init() { _on.value = sp.getBoolean("kids_on", false) }

    private fun hash(pin: String) = MessageDigest.getInstance("SHA-256").digest(("filmbox-kids:" + pin).toByteArray()).joinToString("") { "%02x".format(it) }
    fun hasPin() = !sp.getString("kids_pin", null).isNullOrBlank()
    fun checkPin(pin: String) = hash(pin) == sp.getString("kids_pin", "")

    fun enable(pin: String) { if (!hasPin()) sp.edit().putString("kids_pin", hash(pin)).apply(); if (checkPin(pin)) { sp.edit().putBoolean("kids_on", true).apply(); _on.value = true } }
    fun disable(pin: String): Boolean { if (!checkPin(pin)) return false; sp.edit().putBoolean("kids_on", false).apply(); _on.value = false; return true }
    fun resetPin(old: String, new: String): Boolean { if (!checkPin(old)) return false; sp.edit().putString("kids_pin", hash(new)).apply(); return true }

    /** 每天上限（分钟），0 = 不限 */
    var dailyLimitMin: Int
        get() = sp.getInt("kids_limit", 60)
        set(v) { sp.edit().putInt("kids_limit", v).apply() }

    private var usedMs = 0L
    private var usedDay = ""
    private fun roll() {
        val d = LocalDate.now().toString()
        if (usedDay != d) { usedDay = d; usedMs = if (sp.getString("kids_used_day", "") == d) sp.getLong("kids_used_ms", 0) else 0 }
    }
    @Synchronized fun tick(ms: Long) { roll(); usedMs += ms; if (usedMs % 15_000 < ms) sp.edit().putString("kids_used_day", usedDay).putLong("kids_used_ms", usedMs).apply() }
    @Synchronized fun usedMin(): Int { roll(); return (usedMs / 60_000).toInt() }
    /** 今天额外放行（输了密码继续看）到这个时间点 */
    @Volatile var extraUntil = 0L
    fun overLimit(): Boolean = _on.value && dailyLimitMin > 0 && usedMin() >= dailyLimitMin && System.currentTimeMillis() > extraUntil

    private val kidRe = Regex("动画|动漫|少儿|儿童|卡通|亲子|早教|绘本|幼儿|宝宝|童话|anime|cartoon", RegexOption.IGNORE_CASE)
    fun isKidType(typeName: String) = kidRe.containsMatchIn(typeName)
    fun allow(v: Vod) = !_on.value || isKidType(v.typeName) || isKidType(v.remarks)
    fun allowCategory(name: String) = !_on.value || isKidType(name)
}
