// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.check

import dev.motodeck.auto.AutoLaunch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 运行检查分组过滤、默认自动启动策略与主界面提示条规则。 */
class RunChecksTest {
    private fun item(
        id: RunChecks.Id,
        group: RunChecks.Group,
        ok: Boolean = false,
        optional: Boolean = false,
    ) = RunChecks.Item(
        id = id,
        group = group,
        title = id.name,
        hint = "",
        ok = ok,
        action = "去设置",
        optional = optional,
    )

    private fun sampleItems(usbOk: Boolean, autoOn: Boolean) = listOf(
        item(RunChecks.Id.NOTIFICATIONS, RunChecks.Group.REQUIRED, ok = true),
        item(RunChecks.Id.BATTERY, RunChecks.Group.REQUIRED, ok = true),
        item(RunChecks.Id.MIUI_AUTOSTART, RunChecks.Group.REQUIRED, ok = false),
        item(RunChecks.Id.MIUI_NOTIF_STYLE, RunChecks.Group.REQUIRED, ok = true),
        item(RunChecks.Id.DEV_OPTIONS, RunChecks.Group.REQUIRED, ok = true),
        item(RunChecks.Id.USB_DEBUG, RunChecks.Group.OUTDOOR, ok = usbOk, optional = !autoOn),
        item(RunChecks.Id.MIUI_USB_SECURITY, RunChecks.Group.REQUIRED, ok = true),
        item(RunChecks.Id.PAIRED, RunChecks.Group.REQUIRED, ok = false),
        item(RunChecks.Id.AUTO_LAUNCH, RunChecks.Group.OUTDOOR, ok = autoOn, optional = !autoOn),
        item(RunChecks.Id.NEARBY, RunChecks.Group.CLUSTER, ok = false),
    )

    @Test
    fun autoLaunchEnabledByDefault() {
        assertTrue(AutoLaunch.DEFAULT_ENABLED)
    }

    @Test
    fun guideStep1IncludesRequiredAndUsbDebugInOrder() {
        val filtered = RunChecks.filterForScreen(sampleItems(usbOk = false, autoOn = true), guide = true)
        assertEquals(
            listOf(
                RunChecks.Id.NOTIFICATIONS,
                RunChecks.Id.BATTERY,
                RunChecks.Id.MIUI_AUTOSTART,
                RunChecks.Id.MIUI_NOTIF_STYLE,
                RunChecks.Id.DEV_OPTIONS,
                RunChecks.Id.USB_DEBUG,
                RunChecks.Id.MIUI_USB_SECURITY,
            ),
            filtered.map { it.id },
        )
    }

    @Test
    fun fullRunCheckKeepsAllItems() {
        val all = sampleItems(usbOk = false, autoOn = true)
        assertEquals(all, RunChecks.filterForScreen(all, guide = false))
    }

    @Test
    fun outdoorBannerSilentWhenAutoLaunchDisabled() {
        val items = sampleItems(usbOk = false, autoOn = false)
        assertNull(RunChecks.outdoorBanner(items, autoLaunchEnabled = false))
    }

    @Test
    fun outdoorBannerWarnsOnlyWhenAutoLaunchEnabledAndPrereqMissing() {
        val missing = sampleItems(usbOk = false, autoOn = true)
        assertEquals(RunChecks.Id.USB_DEBUG, RunChecks.outdoorBanner(missing, autoLaunchEnabled = true)?.id)

        val ready = sampleItems(usbOk = true, autoOn = true)
        assertNull(RunChecks.outdoorBanner(ready, autoLaunchEnabled = true))
    }
}
