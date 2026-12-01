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

package com.github.zly2006.zhihu.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.github.zly2006.zhihu.i18n.WidgetsStrings
import com.github.zly2006.zhihu.platform.rememberSettingsStore
import com.github.zly2006.zhihu.theme.AppThemeContent
import com.github.zly2006.zhihu.theme.LocalAppSkinTokens
import com.github.zly2006.zhihu.theme.ThemeStyle
import com.github.zly2006.zhihu.theme.currentSystemInDarkTheme
import com.github.zly2006.zhihu.theme.platformDynamicThemeSeedColor
import com.github.zly2006.zhihu.theme.rememberThemeSnapshot
import org.jetbrains.compose.resources.painterResource
import zhihu.uicomponents.generated.resources.Res
import zhihu.uicomponents.generated.resources.splash_accent
import zhihu.uicomponents.generated.resources.splash_cat

const val APP_STARTUP_SPLASH_TAG = "app_startup_splash"

@Composable
fun AppStartupSplash(content: @Composable () -> Unit) {
    var finished by rememberSaveable { mutableStateOf(false) }
    Box(Modifier.fillMaxSize()) {
        if (finished) {
            content()
        } else {
            AppSplashScreen(onFinished = { finished = true })
        }
    }
}

@Composable
fun AppSplashScreen(onFinished: () -> Unit) {
    var completed by rememberSaveable { mutableStateOf(false) }
    val accentAlpha = remember { Animatable(if (completed) 1f else 0f) }
    val finish by rememberUpdatedState(onFinished)
    val snapshot by rememberThemeSnapshot(rememberSettingsStore())
    val theme = snapshot.resolve(currentSystemInDarkTheme(), null, platformDynamicThemeSeedColor())

    LaunchedEffect(Unit) {
        if (!completed) {
            if (coroutineContext[MotionDurationScale]?.scaleFactor == 0f) {
                accentAlpha.snapTo(1f)
            } else {
                accentAlpha.animateTo(1f, tween(200, easing = LinearOutSlowInEasing))
            }
            completed = true
        }
        // 恢复已完成的启动页仍需交接；同一次组合内的重组不重复回调。
        finish()
    }

    AppThemeContent(theme) {
        val colors = LocalAppSkinTokens.current
        Box(
            Modifier
                .fillMaxSize()
                .background(if (theme.style == ThemeStyle.MIUIX) colors.surface else colors.background)
                .testTag(APP_STARTUP_SPLASH_TAG)
                .semantics { paneTitle = WidgetsStrings.startupScreen }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(288.dp)) {
                Image(
                    painterResource(Res.drawable.splash_cat),
                    contentDescription = null,
                    modifier = Modifier.matchParentSize(),
                )
                Image(
                    painterResource(Res.drawable.splash_accent),
                    contentDescription = null,
                    modifier = Modifier.matchParentSize().graphicsLayer { alpha = accentAlpha.value },
                )
            }
        }
    }
}
