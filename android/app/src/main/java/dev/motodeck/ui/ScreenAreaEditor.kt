// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import dev.motodeck.cluster.vehicle.ScreenInsets

/**
 * 盖在主界面预览上的「显示区域」调整层：上下左右四条线，拖哪条动哪条，线外面是黑的（docs/design/safe-area.md）。
 * 铺满预览、画在它上面，所以调整时的触摸不会传给虚拟屏上的应用。
 * [onChange] 在拖动中每动一格调一次，[onRelease] 在松手时调一次（位置变了才调）。
 */
@Composable
fun ScreenAreaEditor(insets: ScreenInsets, onChange: (ScreenInsets) -> Unit, onRelease: (ScreenInsets) -> Unit, modifier: Modifier = Modifier) {
    val current by rememberUpdatedState(insets)
    val change by rememberUpdatedState(onChange)
    val release by rememberUpdatedState(onRelease)
    // 眼睛看着仪表时手机可能一直没人碰，熄屏会退出调整
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    Canvas(
        // 横屏仪表的预览几乎占满手机宽度，拖左右两条线会碰到系统的侧滑返回
        modifier.systemGestureExclusion().pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val start = current
                val edge = start.edgeNear(down.position.x, down.position.y, size.width, size.height, REACH.toPx()) ?: return@awaitEachGesture
                // 消费掉事件，外层的上下滚动才不会跟着动
                down.consume()
                var last = start
                drag(down.id) {
                    it.consume()
                    val moved = it.position - down.position
                    val next = start.dragged(edge, moved.x, moved.y, size.width, size.height)
                    if (next != last) { last = next; change(next) }
                }
                if (last != start) release(last)
            }
        },
    ) {
        val a = insets.area(size.width.toInt(), size.height.toInt())
        val left = a.left.toFloat(); val top = a.top.toFloat(); val right = a.right.toFloat(); val bottom = a.bottom.toFloat()
        rect(Color.Black, 0f, 0f, size.width, top)
        rect(Color.Black, 0f, bottom, size.width, size.height)
        rect(Color.Black, 0f, 0f, left, size.height)
        rect(Color.Black, right, 0f, size.width, size.height)
        val line = LINE.toPx()
        rect(Moto.Accent, left, top, right, top + line)
        rect(Moto.Accent, left, bottom - line, right, bottom)
        rect(Moto.Accent, left, top, left + line, bottom)
        rect(Moto.Accent, right - line, top, right, bottom)
        // 把手贴在线的里侧：收边为 0 时线就在预览边上，画在外侧会被裁掉
        val long = HANDLE_LONG.toPx(); val short = HANDLE_SHORT.toPx()
        val cx = (left + right) / 2; val cy = (top + bottom) / 2
        handle(cx - long / 2, top, long, short)
        handle(cx - long / 2, bottom - short, long, short)
        handle(left, cy - long / 2, short, long)
        handle(right - short, cy - long / 2, short, long)
    }
}

private fun DrawScope.rect(color: Color, left: Float, top: Float, right: Float, bottom: Float) {
    if (right > left && bottom > top) drawRect(color, Offset(left, top), Size(right - left, bottom - top))
}

private fun DrawScope.handle(x: Float, y: Float, w: Float, h: Float) =
    drawRoundRect(Moto.Accent, Offset(x, y), Size(w, h), CornerRadius(minOf(w, h) / 2))

/** 手指离线多远以内算拖它。 */
private val REACH = 48.dp
private val LINE = 2.dp
private val HANDLE_LONG = 36.dp
private val HANDLE_SHORT = 6.dp
