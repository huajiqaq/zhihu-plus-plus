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

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

/** 仅替换已确认的同义图标，品牌与业务图标保留原图。 */
@Composable
fun appIconVector(image: ImageVector): ImageVector =
    if (settingSkinIsMiuix()) miuixAppIconVector(image) else image

@Composable
fun AppIcon(
    imageVector: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        imageVector = appIconVector(imageVector),
        contentDescription = contentDescription,
        modifier = modifier,
        tint = tint,
    )
}

@Composable
fun AppVerticalChevron(up: Boolean, contentDescription: String?, tint: Color = LocalContentColor.current) {
    if (settingSkinIsMiuix()) {
        // Miuix 的 Expand 图标表示全屏；纵向操作使用原生箭头。
        AppIcon(Icons.Default.KeyboardArrowRight, contentDescription, Modifier.rotate(if (up) -90f else 90f), tint)
    } else {
        AppIcon(if (up) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription, Modifier.size(AppDimens.IconSizeMedium), tint)
    }
}

@Composable
internal expect fun miuixAppIconVector(image: ImageVector): ImageVector
