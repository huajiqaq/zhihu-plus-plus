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

package com.github.zly2006.zhihu.markdown

import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import com.hrm.markdown.renderer.MarkdownMathRenderer
import com.hrm.markdown.renderer.MarkdownRenderKeys
import com.hrm.markdown.runtime.MarkdownDirectivePlugin
import com.hrm.markdown.runtime.MarkdownPluginRegistrar

/** 已验证的不可变字体快照；null 保留 HRM 默认公式，字体替换会更新 renderer 身份。 */
@Composable
expect fun rememberCustomMarkdownMathRenderer(
    fontBytes: ByteArray?,
    hostTextStyle: TextStyle = LocalTextStyle.current,
): MarkdownMathRenderer?

/** 正文与设置预览共用注册方式；字体快照改变时替换插件，使 HRM 重测公式。 */
@Composable
fun rememberCustomMarkdownMathPlugin(
    fontBytes: ByteArray?,
    hostTextStyle: TextStyle = LocalTextStyle.current,
): MarkdownDirectivePlugin? {
    val renderer = rememberCustomMarkdownMathRenderer(fontBytes, hostTextStyle) ?: return null
    return remember(renderer) {
        object : MarkdownDirectivePlugin {
            override val id = "custom-math"

            override fun registerReplacements(registrar: MarkdownPluginRegistrar) {
                registrar.replace(MarkdownRenderKeys.Math, renderer)
            }
        }
    }
}
