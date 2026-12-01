/*
 * Zhihu++ - Free & Ad-Free Zhihu client for all platforms.
 * Copyright (C) 2024-2026, zly2006 <i@zly2006.me>
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation (version 3 only).
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.github.zly2006.zhihu.ui

import android.graphics.Point
import android.os.Build
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.zly2006.zhihu.MainActivity
import com.github.zly2006.zhihu.navigation.AppNavHost
import com.github.zly2006.zhihu.platform.AndroidWindowMessageSink
import com.github.zly2006.zhihu.platform.rememberUserMessageSink
import com.github.zly2006.zhihu.viewmodel.ArticleViewModel

private const val TABLET_SHORTEST_SIDE_DP = 600
private const val ARTICLE_MESSAGE_SINK_KEY = "article_message_sink"

/** 多窗口的 sw 限定符是应用窗口的短边，不代表它所在的屏幕；实际分栏仍按主壳约束。 */
@Suppress("DEPRECATION")
private fun MainActivity.hasTabletDisplay(): Boolean {
    val shortSidePx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        windowManager.maximumWindowMetrics.bounds.run { minOf(width(), height()) }
    } else {
        Point().apply { windowManager.defaultDisplay.getRealSize(this) }.let { minOf(it.x, it.y) }
    }
    return shortSidePx / resources.displayMetrics.density >= TABLET_SHORTEST_SIDE_DP
}

@Composable
fun AndroidZhihuMain(navHost: AppNavHost) {
    val activity = LocalActivity.current as MainActivity
    val isTablet = LocalConfiguration.current.smallestScreenWidthDp >= TABLET_SHORTEST_SIDE_DP ||
        (activity.isInMultiWindowMode && activity.hasTabletDisplay())
    ZhihuMain(
        navHost = navHost,
        tabsState = activity.tabsState,
        navigate = { route -> activity.navigate(route) },
        navigateContent = { route, targetHost -> activity.navigate(route, targetHost) },
        enableLandscapeListDetail = true,
        isListDetailCapable = isTablet,
        articleContent = { article ->
            val entryLifecycle = LocalLifecycleOwner.current
            val messages = rememberUserMessageSink()
            val viewModel: ArticleViewModel = viewModel {
                val messageSink = AndroidWindowMessageSink(activity.applicationContext)
                ArticleViewModel(article, activity.httpClient, messageSink) { onPause ->
                    entryLifecycle.lifecycle.addObserver(object : DefaultLifecycleObserver {
                        override fun onPause(owner: LifecycleOwner) {
                            onPause()
                        }
                    })
                }.apply { addCloseable(ARTICLE_MESSAGE_SINK_KEY, messageSink) }
            }
            // 页面 ViewModel 可能跨 Activity 重建保留，消息绑定不能随旧窗口留存。
            LifecycleStartEffect(viewModel, messages, lifecycleOwner = activity) {
                val binding = checkNotNull(viewModel.getCloseable<AndroidWindowMessageSink>(ARTICLE_MESSAGE_SINK_KEY)).bind(messages)
                onStopOrDispose { binding.close() }
            }
            ArticleScreen(article, viewModel)
        },
        blocklistSettingsNlpContent = { onNavigateBack ->
            NLPKeywordManagementScreen(
                innerPadding = PaddingValues(),
                onNavigateBack = onNavigateBack,
            )
        },
    )
}
