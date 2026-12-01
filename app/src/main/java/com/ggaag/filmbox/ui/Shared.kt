package com.ggaag.filmbox.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier

/**
 * 海报共享元素（5.0.0）：列表里的海报点进详情时平滑放大飞到详情页的海报位置，返回时飞回去。
 * key 用「片源 + 影片 id」，同一屏不会重复。
 */
@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedScope = compositionLocalOf<SharedTransitionScope?> { null }
val LocalAnimScope = compositionLocalOf<AnimatedVisibilityScope?> { null }

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun SharedHost(enabled: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    if (!enabled) { Box(modifier) { content() }; return }
    SharedTransitionLayout(modifier) { CompositionLocalProvider(LocalSharedScope provides this) { content() } }
}

@Composable
fun WithAnim(scope: AnimatedVisibilityScope, content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalAnimScope provides scope) { content() }

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedPoster(key: String?): Modifier {
    val s = LocalSharedScope.current ?: return this
    val a = LocalAnimScope.current ?: return this
    if (key.isNullOrBlank()) return this
    return with(s) { this@sharedPoster.sharedElement(rememberSharedContentState("poster:$key"), a) }
}
