// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.vehicle

import dev.motodeck.dock.LandscapeMode
import dev.motodeck.dock.QuickApps
import dev.motodeck.ui.FitRect
import dev.motodeck.ui.fitFrameRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplaySpecTest {
    @Test
    fun landscapeClusterRendersAtPhoneDpiWithTargetSmallestWidth() {
        // 450RR 640×352，手机 520dpi：逻辑 3111×1711/520（最短边 ≈ 526dp），输出仍是仪表分辨率
        val vd = DisplaySpec.forCluster(640, 352, host = 520)
        assertEquals(DisplaySpec(3111, 1711, 520, 640, 352), vd)
        assertEquals(526, vd.smallestWidthDp)
        assertEquals(107, DisplaySpec.clusterDpi(640, 352))
        // 16:9 仪表同样是最短边 ≈ 526dp，比例不变
        val wide = DisplaySpec.forCluster(1280, 720, host = 520)
        assertEquals(DisplaySpec(3040, 1710, 520, 1280, 720), wide)
        assertEquals(526, wide.smallestWidthDp)
    }

    @Test
    fun dpiAlwaysEqualsHostSoMovingAppsNeverChangesDpi() {
        for (host in listOf(320, 440, 480, 520, 560)) {
            for ((w, h) in listOf(640 to 352, 800 to 386, 1280 to 720, 480 to 208, 1024 to 600, 480 to 720)) {
                val vd = DisplaySpec.forCluster(w, h, host = host)
                assertEquals("$w×$h@$host", host, vd.dpi)
                assertEquals(w, vd.outWidth); assertEquals(h, vd.outHeight)
                // 比例与仪表一致（缩放时不拉伸）
                assertEquals("$w×$h@$host 比例", w.toDouble() / h, vd.width.toDouble() / vd.height, 0.01)
                assertTrue(maxOf(vd.width, vd.height) <= DisplaySpec.MAX_SIDE)
            }
        }
    }

    @Test
    fun portraitClusterUsesPhoneLayout() {
        val vd = DisplaySpec.forCluster(480, 720, host = 520)
        assertEquals(DisplaySpec(1172, 1758, 520, 480, 720), vd)
        assertEquals(360, vd.smallestWidthDp)
        assertEquals(213, DisplaySpec.clusterDpi(480, 720))
    }

    @Test
    fun longSideIsCappedForVeryWideClustersOnDenseScreens() {
        // 480×208 在 640dpi 手机上按 526dp 要 4876 宽，超过上限：按比例缩到 4096，最短边略小（字略大）
        val vd = DisplaySpec.forCluster(480, 208, host = 640)
        assertEquals(4096, vd.width)
        assertEquals(1774, vd.height)
        assertTrue(vd.smallestWidthDp >= DisplaySpec.CROWDED_SW_DP)
    }

    @Test
    fun overrideAndClamp() {
        // 手动设置的是仪表等效 dpi：640×352 上 80dpi = 最短边 704dp
        assertEquals(80, DisplaySpec.clusterDpi(640, 352, 80))
        assertEquals(704, DisplaySpec.forCluster(1280, 704, 160, host = 320).smallestWidthDp)
        assertEquals(DisplaySpec.MIN_DPI, DisplaySpec.clusterDpi(240, 120))
    }

    @Test
    fun vehicleVirtualDisplayFollowsClusterResolution() {
        val v = Vehicles.KOVE_450RR_MAN_ISLAND_1
        assertEquals(DisplaySpec.forCluster(640, 352, host = DisplaySpec.hostDpi), v.virtualDisplay)
        assertEquals(640, v.virtualDisplay.outWidth)
        assertEquals(352, v.virtualDisplay.outHeight)
    }

    @Test
    fun breakoutPulseSwapsWidthAndHeightOnLandscapeOnly() {
        assertEquals(1711 to 3111, DisplaySpec(3111, 1711, 520, 640, 352).breakoutPulseSize())
        assertNull(DisplaySpec(1172, 1758, 520, 480, 720).breakoutPulseSize())
        for (v in Vehicles.all) {
            val vd = v.virtualDisplay
            if (v.video.width > v.video.height) assertEquals(v.id, vd.height to vd.width, vd.breakoutPulseSize())
            else assertNull(v.id, vd.breakoutPulseSize())
        }
    }

    @Test
    fun breakoutPulsePolicyOnlyTriggersForWhitelistOrAlwaysMode() {
        val landscape = DisplaySpec(3111, 1711, 520, 640, 352)
        val portrait = DisplaySpec(1172, 1758, 520, 480, 720)
        // 白名单（高德、百度）在自动与总是下触发，关闭时不触发
        for (pkg in listOf("com.autonavi.minimap", "com.baidu.BaiduMap")) {
            assertTrue(QuickApps.wantsBreakoutPulse(pkg, landscape, LandscapeMode.AUTO))
            assertTrue(QuickApps.wantsBreakoutPulse(pkg, landscape, LandscapeMode.ALWAYS))
            assertFalse(QuickApps.wantsBreakoutPulse(pkg, landscape, LandscapeMode.OFF))
        }
        // 非白名单应用：自动和关闭均不触发（避免纯竖屏应用闪烁），仅手动设为「总是」才触发
        assertFalse(QuickApps.wantsBreakoutPulse("com.example.portraitonly", landscape, LandscapeMode.AUTO))
        assertTrue(QuickApps.wantsBreakoutPulse("com.example.portraitonly", landscape, LandscapeMode.ALWAYS))
        assertFalse(QuickApps.wantsBreakoutPulse("com.example.portraitonly", landscape, LandscapeMode.OFF))
        // 竖屏仪表任何模式下都不触发
        assertFalse(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", portrait, LandscapeMode.AUTO))
        assertFalse(QuickApps.wantsBreakoutPulse("com.autonavi.minimap", portrait, LandscapeMode.ALWAYS))
    }

    @Test
    fun landscapeSettingAvailableOnAnyLandscapeClusterButCompatNeedsLargeScreen() {
        val landscape = DisplaySpec(3111, 1711, 520, 640, 352)
        assertTrue(QuickApps.landscapeAvailable(landscape))
        assertFalse(QuickApps.landscapeAvailable(DisplaySpec(1172, 1758, 520, 480, 720)))
        // 最短边 526dp < 600dp：系统兼容开关不生效，自动模式不去打开它
        assertFalse(QuickApps.compatEffective(landscape))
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
