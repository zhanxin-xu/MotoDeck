// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 「显示区域」：画面从四边各往里收多少，避开仪表盖在投屏画面上的界面（docs/design/safe-area.md）。
 * 单位是占整屏宽（左右）或高（上下）的整数百分比，换屏幕形状、仪表协商出别的尺寸时不用换算。
 */
data class ScreenInsets(val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0) {
    enum class Edge { LEFT, TOP, RIGHT, BOTTOM }

    /** 像素矩形，原点在左上角。 */
    data class Area(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        /** 含边线，避免按比例换算取整后，画面最边上一像素点不中。 */
        fun contains(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom
    }

    operator fun get(edge: Edge): Int = when (edge) {
        Edge.LEFT -> left
        Edge.TOP -> top
        Edge.RIGHT -> right
        Edge.BOTTOM -> bottom
    }

    /** 改一条边，超出 0～[MAX] 时停在边界上。 */
    fun with(edge: Edge, percent: Int): ScreenInsets {
        val p = percent.coerceIn(0, MAX)
        return when (edge) {
            Edge.LEFT -> copy(left = p)
            Edge.TOP -> copy(top = p)
            Edge.RIGHT -> copy(right = p)
            Edge.BOTTOM -> copy(bottom = p)
        }
    }

    /** [width]×[height] 的整屏里，收过四边之后剩下的区域。 */
    fun area(width: Int, height: Int): Area = Area(
        left = (width * left / 100f).roundToInt(), top = (height * top / 100f).roundToInt(),
        right = width - (width * right / 100f).roundToInt(), bottom = height - (height * bottom / 100f).roundToInt(),
    )

    /** 在 [width]×[height] 的预览上按下 ([x], [y]) 时要拖哪条线：取最近的，离得都超过 [reach] 就不拖。 */
    fun edgeNear(x: Float, y: Float, width: Int, height: Int, reach: Float): Edge? {
        val a = area(width, height)
        fun distance(edge: Edge) = when (edge) {
            Edge.LEFT -> abs(x - a.left)
            Edge.TOP -> abs(y - a.top)
            Edge.RIGHT -> abs(x - a.right)
            Edge.BOTTOM -> abs(y - a.bottom)
        }
        return Edge.entries.minBy(::distance).takeIf { distance(it) <= reach }
    }

    /** 从现在的位置拖动 ([dx], [dy]) 像素之后的值；[edge] 只跟自己方向的位移走。 */
    fun dragged(edge: Edge, dx: Float, dy: Float, width: Int, height: Int): ScreenInsets {
        if (width <= 0 || height <= 0) return this
        val delta = when (edge) {
            Edge.LEFT -> dx / width
            Edge.TOP -> dy / height
            Edge.RIGHT -> -dx / width
            Edge.BOTTOM -> -dy / height
        }
        return with(edge, this[edge] + (delta * 100).roundToInt())
    }

    companion object {
        val NONE = ScreenInsets()
        /** 每边最多收这么多（%），保证四边都收满时还剩 40%×40%。 */
        const val MAX = 30
    }
}
