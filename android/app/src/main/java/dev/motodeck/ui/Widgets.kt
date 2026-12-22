// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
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
import androidx.compose.ui.unit.Dp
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

/** 虚拟屏上浮着的按钮图标：用线条画，不用字符（字符的字形大小、基线不一，圆里对不正）。 */
enum class OverlayIcon { EXPAND, COLLAPSE, BACK, CLOSE, AREA, CHECK }

/**
 * 浮在虚拟屏画面上的圆形按钮：深色半透明底 + 白色线条图标，各图标同大小、居中。
 * [label] 不为空时变成「图标 + 文字」的胶囊（全屏页用）。
 */
@Composable
fun OverlayButton(icon: OverlayIcon, onClick: () -> Unit, modifier: Modifier = Modifier, label: String? = null, size: Dp = 36.dp) {
    Row(
        modifier.height(size).clip(RoundedCornerShape(size / 2)).background(Color(0x99000000)).clickable(onClick = onClick)
            .padding(horizontal = if (label == null) 0.dp else 12.dp).then(if (label == null) Modifier.width(size) else Modifier),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.size(size * 0.42f)) { drawOverlayIcon(icon, Color.White) }
        if (label != null) {
            Spacer(Modifier.width(6.dp))
            Text(label, color = Color.White, fontSize = 13.sp)
        }
    }
}

/**
 * 虚拟屏外面的工具按钮（主界面预览下方一排）：卡片底色、图标 + 文字，高 36dp。
 * 放在画面外面，不挡虚拟屏上的应用，也不用先全屏才能点。[primary] 用强调色，表示这一排里该点的那个。
 */
@Composable
fun ToolButton(icon: OverlayIcon, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = false) {
    val content = if (primary) Color.Black else Moto.Text
    Row(
        // 左右留 10dp：360dp 宽的手机上四个按钮刚好放得下一排
        modifier.height(36.dp).clip(RoundedCornerShape(10.dp)).background(if (primary) Moto.Accent else Moto.Card)
            .clickable(onClick = onClick).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.size(14.dp)) { drawOverlayIcon(icon, content) }
        Spacer(Modifier.width(6.dp))
        Text(label, color = content, fontSize = 13.sp, maxLines = 1)
    }
}

private fun DrawScope.drawOverlayIcon(icon: OverlayIcon, c: Color) {
    val w = size.width
    val sw = 1.8.dp.toPx()
    val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val k = w * 0.32f // 角的边长
    fun corner(x: Float, y: Float, dx: Float, dy: Float) {
        drawPath(Path().apply { moveTo(x, y + dy * k); lineTo(x, y); lineTo(x + dx * k, y) }, c, style = stroke)
    }
    when (icon) {
        // 四个角朝外
        OverlayIcon.EXPAND -> { corner(0f, 0f, 1f, 1f); corner(w, 0f, -1f, 1f); corner(0f, w, 1f, -1f); corner(w, w, -1f, -1f) }
        // 四个角朝内
        OverlayIcon.COLLAPSE -> {
            val a = w * 0.36f; val b = w - a
            drawPath(Path().apply { moveTo(a, 0f); lineTo(a, a); lineTo(0f, a) }, c, style = stroke)
            drawPath(Path().apply { moveTo(b, 0f); lineTo(b, a); lineTo(w, a) }, c, style = stroke)
            drawPath(Path().apply { moveTo(a, w); lineTo(a, b); lineTo(0f, b) }, c, style = stroke)
            drawPath(Path().apply { moveTo(b, w); lineTo(b, b); lineTo(w, b) }, c, style = stroke)
        }
        // 朝左的空心三角（安卓返回键）
        OverlayIcon.BACK -> drawPath(Path().apply { moveTo(w * 0.78f, w * 0.12f); lineTo(w * 0.18f, w * 0.5f); lineTo(w * 0.78f, w * 0.88f); close() }, c, style = stroke)
        OverlayIcon.CLOSE -> {
            val p = w * 0.15f
            drawLine(c, Offset(p, p), Offset(w - p, w - p), sw, StrokeCap.Round)
            drawLine(c, Offset(w - p, p), Offset(p, w - p), sw, StrokeCap.Round)
        }
        // 屏幕外框，中间一块实心的是显示区域
        OverlayIcon.AREA -> {
            drawRoundRect(c, Offset(sw / 2, w * 0.1f), Size(w - sw, w * 0.8f), CornerRadius(w * 0.12f), style = stroke)
            drawRect(c, Offset(w * 0.3f, w * 0.36f), Size(w * 0.4f, w * 0.28f))
        }
        OverlayIcon.CHECK -> drawPath(Path().apply { moveTo(w * 0.1f, w * 0.54f); lineTo(w * 0.4f, w * 0.82f); lineTo(w * 0.92f, w * 0.2f) }, c, style = stroke)
    }
}
