package com.ggaag.filmbox.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 5.8.0 设置内搜索：设置页顶部输入关键词，只显示标题 / 说明 / 关键词里含这些字的设置项。
 * MineRow 自己判断要不要显示；分组标题在搜索时隐藏；滑块、主题这种不是 MineRow 的用 SettingBlock 包一下。
 */
val LocalSettingQuery = compositionLocalOf { "" }

/** 关键词用空格分开时要全部命中；不区分大小写 */
fun settingMatch(q: String, vararg texts: String?): Boolean {
    if (q.isBlank()) return true
    val hay = texts.filterNotNull().joinToString(" ").lowercase()
    return q.trim().lowercase().split(Regex("\\s+")).all { hay.contains(it) }
}

@Composable fun SettingHeader(title: String, top: Int = 16) {
    if (LocalSettingQuery.current.isBlank()) Text(title, color = C.Sub, fontSize = 13.sp, modifier = Modifier.padding(start = 20.dp, top = top.dp, bottom = 6.dp))
}

@Composable fun SettingBlock(keys: String, content: @Composable () -> Unit) {
    if (settingMatch(LocalSettingQuery.current, keys)) content()
}
