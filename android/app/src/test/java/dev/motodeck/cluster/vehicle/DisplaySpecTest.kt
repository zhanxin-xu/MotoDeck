// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplaySpecTest {
    @Test
    fun landscapeClusterKeepsMapsLandscapeWithLargestDpi() {
        val vd = DisplaySpec.forCluster(640, 352)
        assertEquals(640, vd.width); assertEquals(352, vd.height)
        assertEquals(78, vd.dpi)
        assertTrue(vd.smallestWidthDp >= DisplaySpec.LANDSCAPE_MAP_DP)
        // dpi 再加 1 就不够了：已是满足条件的最大 dpi
        assertTrue(352 * 160 / (vd.dpi + 1) < DisplaySpec.LANDSCAPE_MAP_DP)
        assertTrue(DisplaySpec.forCluster(800, 386).smallestWidthDp >= DisplaySpec.LANDSCAPE_MAP_DP)
        assertEquals(DisplaySpec(1280, 720, 160), DisplaySpec.forCluster(1280, 720))
    }

    @Test
    fun portraitClusterUsesPhoneLayout() {
        val vd = DisplaySpec.forCluster(480, 720)
        assertEquals(213, vd.dpi)
        assertEquals(360, vd.smallestWidthDp)
    }

    @Test
    fun overrideAndClamp() {
        assertEquals(80, DisplaySpec.forCluster(640, 352, 80).dpi)
        assertEquals(DisplaySpec.MIN_DPI, DisplaySpec.forCluster(240, 120).dpi)
    }

    @Test
    fun vehicleVirtualDisplayFollowsClusterResolution() {
        val v = Vehicles.KOVE_450RR_MAN_ISLAND_1
        assertEquals(DisplaySpec(640, 352, 78), v.virtualDisplay)
    }
}
