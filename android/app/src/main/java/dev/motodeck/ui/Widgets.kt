// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 文字链接：没有左右内边距，文字和内容边缘对齐（Material TextButton 自带 12dp 左右内边距，放在页面里会错位）。
 * 上下留 10dp，点击区域够大。
 */
@Composable
fun Link(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Moto.Accent,
    fontSize: TextUnit = 14.sp,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text,
        modifier.clip(RoundedCornerShape(6.dp)).clickable(enabled = enabled, onClick = onClick).padding(vertical = 10.dp),
        color = if (enabled) color else Moto.Gray, fontSize = fontSize,
    )
}

/**
 * 页面顶部栏：高 56dp；返回符号贴着内容左边缘（点击区域 44dp 往右延伸），标题紧随其后。
 * [onBack] 为 null 时没有返回符号，标题贴左边缘。
 */
@Composable
fun TopBar(title: String, onBack: (() -> Unit)?, glyph: String = "‹", subtitle: String? = null) {
    Row(Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onBack), contentAlignment = Alignment.CenterStart) {
                Text(glyph, fontSize = if (glyph == "‹") 30.sp else 20.sp, color = Moto.Text)
            }
        }
        Column {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Moto.Text, maxLines = 1)
            subtitle?.let { Text(it, fontSize = 12.sp, color = Moto.Accent) }
        }
    }
}
