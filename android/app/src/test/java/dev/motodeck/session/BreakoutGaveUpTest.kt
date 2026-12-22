// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BreakoutGaveUpTest {
    /** 显示区域收得太窄时破局失败，拖宽以后要重新试；同样或更窄的形状不再试。 */
    @Test
    fun retriesOnlyAfterTheScreenGetsWider() {
        val gaveUp = BreakoutGaveUp()
        assertFalse(gaveUp.contains("amap", 2174, 1716))
        gaveUp.add("amap", 2174, 1716)
        assertTrue(gaveUp.contains("amap", 2174, 1716))
        assertTrue("差一两个像素算同样的形状", gaveUp.contains("amap", 2168, 1710))
        assertTrue(gaveUp.contains("amap", 1995, 1710))
        assertFalse(gaveUp.contains("amap", 2451, 1710))
        assertFalse(gaveUp.contains("baidu", 2174, 1716))
        // 正常大小也失败过：说明确实没有横屏布局，更窄时失败不会让它重新开始试
        gaveUp.add("amap", 2850, 1710)
        gaveUp.add("amap", 1995, 1710)
        assertTrue(gaveUp.contains("amap", 2850, 1710))
    }
}
