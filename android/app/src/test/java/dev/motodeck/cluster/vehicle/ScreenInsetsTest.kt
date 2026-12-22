// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.cluster.vehicle.ScreenInsets.Edge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 「显示区域」的换算：百分比、像素、拖动手势、虚拟屏尺寸。 */
class ScreenInsetsTest {
    /** issue #11 车主的 525X：800×480 上 72、下 64 像素，取整到 15% 和 14%。 */
    private val kove525x = ScreenInsets(top = 15, bottom = 14)

    @Test fun areaIsWhatRemainsInsideTheScreen() {
        assertEquals(ScreenInsets.Area(0, 0, 800, 480), ScreenInsets.NONE.area(800, 480))
        val a = kove525x.area(800, 480)
        assertEquals(ScreenInsets.Area(0, 72, 800, 413), a)
        assertEquals(800 to 341, a.width to a.height)
        // 左右按宽、上下按高算，四边互不影响
        assertEquals(ScreenInsets.Area(80, 96, 640, 456), ScreenInsets(10, 20, 20, 5).area(800, 480))
        assertTrue(a.contains(0f, 72f) && a.contains(800f, 413f))
        assertFalse(a.contains(400f, 71f) || a.contains(400f, 414f))
    }

    @Test fun draggingInwardShrinksAndStopsAtLimits() {
        val none = ScreenInsets.NONE
        // 四边都是往里拖变大，且只跟自己方向的位移走
        assertEquals(ScreenInsets(left = 10), none.dragged(Edge.LEFT, 80f, 300f, 800, 480))
        assertEquals(ScreenInsets(top = 10), none.dragged(Edge.TOP, 300f, 48f, 800, 480))
        assertEquals(ScreenInsets(right = 10), none.dragged(Edge.RIGHT, -80f, 300f, 800, 480))
        assertEquals(ScreenInsets(bottom = 10), none.dragged(Edge.BOTTOM, 300f, -48f, 800, 480))
        assertEquals(kove525x.copy(top = 5), kove525x.dragged(Edge.TOP, 0f, -48f, 800, 480))
        // 往外拖到边、往里拖到上限都停住
        assertEquals(none, none.dragged(Edge.TOP, 0f, -200f, 800, 480))
        assertEquals(ScreenInsets.MAX, none.dragged(Edge.TOP, 0f, 400f, 800, 480).top)
        assertEquals(kove525x, kove525x.dragged(Edge.TOP, 0f, 10f, 0, 0))
    }

    @Test fun picksTheNearestLineWithinReach() {
        assertEquals(Edge.TOP, kove525x.edgeNear(400f, 90f, 800, 480, 60f))
        assertEquals(Edge.BOTTOM, kove525x.edgeNear(400f, 400f, 800, 480, 60f))
        assertEquals(Edge.LEFT, kove525x.edgeNear(20f, 240f, 800, 480, 60f))
        assertEquals(Edge.RIGHT, kove525x.edgeNear(790f, 240f, 800, 480, 60f))
        // 按在黑边上也能拖旁边那条线；按在画面中间不拖
        assertEquals(Edge.TOP, kove525x.edgeNear(400f, 40f, 800, 480, 60f))
        assertNull(kove525x.edgeNear(400f, 240f, 800, 480, 60f))
    }

    @Test fun virtualDisplayFollowsTheRemainingAreaButOutputStaysFull() {
        val full = DisplaySpec.forCluster(800, 480, host = 520)
        val vd = DisplaySpec.forCluster(800, 480, host = 520, insets = kove525x)
        assertEquals(800 to 480, vd.outWidth to vd.outHeight)
        assertEquals(520, vd.dpi)
        assertEquals(kove525x, vd.insets)
        // 比例等于剩下的区域，画面不会被压扁
        assertEquals(800 / 341.0, vd.width / vd.height.toDouble(), 0.005)
        // 最短边不变（布局照旧），所以仪表上的字变小
        assertEquals(full.smallestWidthDp.toDouble(), vd.smallestWidthDp.toDouble(), 6.0)
        assertEquals(0.71, DisplaySpec.clusterDpi(800, 480, insets = kove525x) / DisplaySpec.clusterDpi(800, 480).toDouble(), 0.01)
        // 没收边时和原来完全一样
        assertEquals(full, DisplaySpec.forCluster(800, 480, host = 520, insets = ScreenInsets.NONE))
    }

    @Test fun portraitClusterKeepsFontSizeWhenOnlyTopAndBottomShrink() {
        val insets = ScreenInsets(top = 12, bottom = 11)
        assertEquals(DisplaySpec.clusterDpi(600, 1024), DisplaySpec.clusterDpi(600, 1024, insets = insets))
        val full = DisplaySpec.forCluster(600, 1024, host = 520)
        val vd = DisplaySpec.forCluster(600, 1024, host = 520, insets = insets)
        assertEquals(full.width, vd.width)
        assertTrue(vd.height < full.height)
        // 收得再多，竖屏仪表也按竖屏的规则算字号
        val max = ScreenInsets(top = ScreenInsets.MAX, bottom = ScreenInsets.MAX)
        assertEquals(DisplaySpec.clusterDpi(592, 800), DisplaySpec.clusterDpi(592, 800, insets = max))
        assertTrue(DisplaySpec.forCluster(592, 800, host = 520, insets = max).let { it.width > it.height })
    }

    @Test fun everyVehicleStaysWithinLimitsAtMaximumInsets() {
        val max = ScreenInsets(ScreenInsets.MAX, ScreenInsets.MAX, ScreenInsets.MAX, ScreenInsets.MAX)
        for (v in Vehicles.all) for (insets in listOf(max, max.copy(left = 0, right = 0), max.copy(top = 0, bottom = 0))) {
            val vd = v.copy(insets = insets).virtualDisplay
            assertTrue("${v.id} ${vd.width}×${vd.height}", vd.width in 1..DisplaySpec.MAX_SIDE && vd.height in 1..DisplaySpec.MAX_SIDE)
            assertEquals(v.virtualDisplay.dpi, vd.dpi)
            assertEquals(v.video.width to v.video.height, vd.outWidth to vd.outHeight)
        }
    }
}
