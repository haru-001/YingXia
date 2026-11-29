package com.ggaag.filmbox

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** 桌面图标伪装：在「影匣」和「计算器」两个入口之间切换（同一个 App，只换图标和名字） */
object Disguise {
    private fun cn(ctx: Context, n: String) = ComponentName(ctx.packageName, "com.ggaag.filmbox.$n")

    fun isOn(ctx: Context) = ctx.packageManager.getComponentEnabledSetting(cn(ctx, "LauncherDisguise")) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun set(ctx: Context, on: Boolean) {
        val pm = ctx.packageManager
        // 先启用新入口再停用旧入口，避免短时间里桌面一个图标都没有
        pm.setComponentEnabledSetting(cn(ctx, if (on) "LauncherDisguise" else "LauncherDefault"), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        pm.setComponentEnabledSetting(cn(ctx, if (on) "LauncherDefault" else "LauncherDisguise"), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
    }
}
