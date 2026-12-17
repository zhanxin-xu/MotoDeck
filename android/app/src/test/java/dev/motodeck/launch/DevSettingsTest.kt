// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.launch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** issue #10：Android 17 QPR1 起系统对应用把 USB 调试、开发者选项报成 0。 */
class DevSettingsTest {
    private val noShell: () -> Int? = { fail("本机读数可信时不该问守护进程"); null }
    private val adb = DevSettings.ADB
    private val dev = DevSettings.DEV

    @Test
    fun localOneIsAlwaysTrusted() {
        // 系统只会把 1 报成 0，读到 1 一定是真的开着
        assertEquals(1, DevSettings.resolve(adb, 1, 0, 37, noShell))
        assertEquals(1, DevSettings.resolve(dev, 1, 1, 34, noShell))
    }

    @Test
    fun zeroBeforeAndroid17IsTrusted() {
        assertEquals(0, DevSettings.resolve(adb, 0, 0, 36, noShell))
        assertEquals(0, DevSettings.resolve(dev, 0, 0, 34, noShell))
    }

    @Test
    fun usbZeroIsTrustedWhenDevOptionsReadOne() {
        // 两项总是一起被屏蔽：开发者选项读得到 1，说明没被屏蔽（不受影响的 Android 17，如小米）
        assertEquals(0, DevSettings.resolve(adb, 0, 1, 37, noShell))
    }

    @Test
    fun wirelessDebuggingIsNotRedacted() {
        assertEquals(0, DevSettings.resolve(DevSettings.ADB_WIFI, 0, 0, 37, noShell))
    }

    @Test
    fun zeroOnAndroid17AsksDaemon() {
        assertEquals(1, DevSettings.resolve(adb, 0, 0, 37) { 1 })
        assertEquals(0, DevSettings.resolve(adb, 0, 0, 37) { 0 })
        assertEquals(1, DevSettings.resolve(dev, 0, 0, 38) { 1 })
        assertEquals(0, DevSettings.resolve(dev, 0, 0, 37) { 0 })
    }

    @Test
    fun zeroOnAndroid17WithoutDaemonIsUnknown() {
        assertNull(DevSettings.resolve(adb, 0, 0, 37) { null })
        assertNull(DevSettings.resolve(dev, 0, 0, 37) { null })
        // 守护进程给出读不懂的值（-1）也算不知道
        assertNull(DevSettings.resolve(adb, 0, 0, 37) { -1 })
    }
}
