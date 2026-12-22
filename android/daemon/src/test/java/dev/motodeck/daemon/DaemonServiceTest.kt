// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.daemon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DaemonServiceTest {
    @Test
    fun parseSettingValueOnlyAcceptsZeroAndOne() {
        assertEquals(1, DaemonService.parseSettingValue("1\n"))
        assertEquals(0, DaemonService.parseSettingValue("0"))
        assertEquals(-1, DaemonService.parseSettingValue("null"))
        assertEquals(-1, DaemonService.parseSettingValue(""))
        assertEquals(-1, DaemonService.parseSettingValue("2"))
    }

    @Test
    fun parseDisplayLetterboxedMatchesTopActivityOnTargetDisplay() {
        val dump = """
            Display #0 (activities from top to bottom):
              * Task{a1 #10 type=standard}
                * Hist  #0: ActivityRecord{111 u0 dev.motodeck.debug/dev.motodeck.ui.MainActivity t10}
                  areBoundsLetterboxed=false
            Display #147 (activities from top to bottom):
              * Task{b2 #99 type=standard}
                * Hist  #0: ActivityRecord{222 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity t99}
                  overrideOrientation=SCREEN_ORIENTATION_PORTRAIT
                  areBoundsLetterboxed=true
                * Hist  #1: ActivityRecord{333 u0 com.autonavi.minimap/com.autonavi.map.activity.SplashActivity t99}
                  areBoundsLetterboxed=false
            Display #148 (activities from top to bottom):
              * Task{c3 #100 type=standard}
                * Hist  #0: ActivityRecord{444 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity t100}
                  overrideOrientation=SCREEN_ORIENTATION_UNSPECIFIED
                  areBoundsLetterboxed=false
        """.trimIndent()

        assertFalse(DaemonService.parseDisplayLetterboxed(dump, 0))
        assertTrue(DaemonService.parseDisplayLetterboxed(dump, 147))
        assertFalse(DaemonService.parseDisplayLetterboxed(dump, 148))
        assertFalse(DaemonService.parseDisplayLetterboxed(dump, 999))
    }

    @Test
    fun parseDisplayLetterboxedFallsBackToCurrentConfiguration() {
        val dump = """
            Display #55 (activities from top to bottom):
              * Task{b2 #99 type=standard}
                * Hist  #0: ActivityRecord{222 u0 com.autonavi.minimap/.Main t99}
                  CurrentConfiguration={1.0 ?mcc?mnc [zh_CN] ldltr sw593dp w593dp h722dp 78dpi nrml port letterBoxed=true}
        """.trimIndent()
        assertTrue(DaemonService.parseDisplayLetterboxed(dump, 55))
    }

    /** 屏幕比高德支持的 2.5∶1 还扁时左右有细边，但已经是横屏；冷启动时裁成竖条的才需要破局。 */
    @Test
    fun parseDisplayLetterboxedIgnoresLandscapeWindowsWithSideMargins() {
        fun dump(bounds: String) = """
            Display #7 (activities from top to bottom):
              * Task{b2 #99 type=standard}
                * Hist  #0: ActivityRecord{222 u0 com.autonavi.minimap/com.autonavi.map.activity.NewMapActivity t99}
                  CurrentConfiguration={0.9 [zh_CN] ldltr sw498dp w1246dp h498dp 520dpi land winConfig={ mBounds=Rect($bounds) mAppBounds=Rect($bounds) }}
                  areBoundsLetterboxed=true
        """.trimIndent()
        assertFalse(DaemonService.parseDisplayLetterboxed(dump("23, 0 - 4073, 1620"), 7))
        assertTrue(DaemonService.parseDisplayLetterboxed(dump("1599, 0 - 2497, 1620"), 7))
    }
}
