// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.dock.LandscapeMode
import dev.motodeck.dock.QuickApps
import dev.motodeck.ui.FitRect
import dev.motodeck.ui.fitFrameRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    @Test
    fun breakoutDpiCoversTypicalAndSmallestLandscapeScreens() {
        assertEquals(64, DisplaySpec.breakoutDpi(640, 352, 78))
        assertEquals(130, DisplaySpec.breakoutDpi(1280, 720, 160))
        assertEquals(37, DisplaySpec.breakoutDpi(480, 208, 46))
        // 竖屏不需要破局脉冲；当前 dpi 已经足够低时也不需要
        assertNull(DisplaySpec.breakoutDpi(480, 720, 213))
        assertNull(DisplaySpec.breakoutDpi(640, 352, 64))
    }

    @Test
    fun allSupportedLandscapeVehiclesCanBreakOutOfLetterbox() {
        val landscape = Vehicles.all.filter { it.video.width >= it.video.height }
        val portrait = Vehicles.all.filter { it.video.width < it.video.height }
        assertTrue("expected landscape vehicles", landscape.isNotEmpty())
        assertTrue("expected portrait vehicles", portrait.isNotEmpty())
        for (v in landscape) {
            val vd = v.virtualDisplay
            val pulseDpi = DisplaySpec.breakoutDpi(vd.width, vd.height, vd.dpi)
            assertNotNull("${v.id} (${vd.width}x${vd.height}/${vd.dpi}) should produce a breakout dpi", pulseDpi)
            assertTrue("${v.id} pulseDpi=$pulseDpi must be >= PULSE_MIN_DPI", pulseDpi!! >= DisplaySpec.PULSE_MIN_DPI)
            assertTrue("${v.id} pulseDpi=$pulseDpi must be < normal dpi=${vd.dpi}", pulseDpi < vd.dpi)
            val pulseSw = minOf(vd.width, vd.height) * 160.0 / pulseDpi
            val letterboxedSw = pulseSw / 1.22
            assertTrue(
                "${v.id}: 1.22-cropped sw=$letterboxedSw must exceed Amap 686dp threshold (pulseDpi=$pulseDpi)",
                letterboxedSw >= 686.0,
            )
        }
        for (v in portrait) {
            val vd = v.virtualDisplay
            assertNull("${v.id} portrait display should not trigger breakout pulse", DisplaySpec.breakoutDpi(vd.width, vd.height, vd.dpi))
        }
    }

    @Test
    fun breakoutPulsePolicyOnlyTriggersForWhitelistOrAlwaysMode() {
        val landscape = DisplaySpec(640, 352, 78)
        val portrait = DisplaySpec(480, 720, 213)
        // 白名单（高德）在自动与总是下触发，关闭时不触发
        assertTrue(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", landscape, LandscapeMode.AUTO))
        assertTrue(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", landscape, LandscapeMode.ALWAYS))
        assertFalse(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", landscape, LandscapeMode.OFF))
        // 非白名单应用：自动和关闭均不触发（避免纯竖屏应用闪烁），仅手动设为「总是」才触发
        assertFalse(QuickApps.wantsBreakoutPulse("com.example.portraitonly", landscape, LandscapeMode.AUTO))
        assertTrue(QuickApps.wantsBreakoutPulse("com.example.portraitonly", landscape, LandscapeMode.ALWAYS))
        assertFalse(QuickApps.wantsBreakoutPulse("com.example.portraitonly", landscape, LandscapeMode.OFF))
        // 竖屏仪表任何模式下都不触发
        assertFalse(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", portrait, LandscapeMode.AUTO))
        assertFalse(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", portrait, LandscapeMode.ALWAYS))
    }

    @Test
    fun fitFrameRectPreservesAspectRatioWithoutStretching() {
        // 竖屏帧落入横屏容器：左右留黑居中，不横向拉扁
        assertEquals(FitRect(360, 0, 240, 360), fitFrameRect(480, 720, 960, 360))
        // 超宽帧落入较方容器：上下留黑居中，不纵向拉高
        assertEquals(FitRect(0, 140, 960, 416), fitFrameRect(480, 208, 960, 696))
        // 比例一致时铺满容器
        assertEquals(FitRect(0, 0, 1280, 704), fitFrameRect(640, 352, 1280, 704))
    }
}
