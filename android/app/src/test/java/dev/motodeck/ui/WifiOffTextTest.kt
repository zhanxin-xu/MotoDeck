// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import dev.motodeck.cluster.ClusterSession
import dev.motodeck.cluster.link.ClusterLinks
import dev.motodeck.cluster.vehicle.LinkSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiOffTextTest {
    @Test fun onlyEasyConnBleRequiresWifiBeforeConnecting() {
        assertTrue(ClusterLinks.needsWifiOn(LinkSpec.EasyConnBle(namePrefixes = listOf("KY"))))
        // 能改用手机热点，或连接层已有自己的提示
        for (spec in listOf(LinkSpec.KoveBle, LinkSpec.LeqiBle, LinkSpec.ClusterWifi(namePattern = null), LinkSpec.ThinkerRide()))
            assertFalse(spec.label, ClusterLinks.needsWifiOn(spec))
    }

    @Test fun wifiOffIsShownAsIsWithoutHotspotAdvice() {
        val end = ClusterSession.End(ClusterLinks.WIFI_OFF, everStreamed = false, linkLost = true)
        assertEquals("请开启手机 Wi‑Fi 后再使用。", clusterFailureText(end, "我的车", thinkerRide = false, prepareHint = "打开互联页"))
    }

    /** 连接层让用户改用扫码时，不能被「超时」「热点」等通用说法盖掉。 */
    @Test fun qrAdviceIsShownAsIs() {
        for (reason in listOf("蓝牙配网超时：请改用扫码连接", "二维码里的热点名无效"))
            assertEquals("$reason。", clusterFailureText(ClusterSession.End(reason, everStreamed = false, linkLost = true), "我的车", thinkerRide = false, prepareHint = "打开互联页"))
    }

    private fun text(reason: String) =
        clusterFailureText(ClusterSession.End(reason, everStreamed = false, linkLost = true), "我的车", thinkerRide = false, prepareHint = "打开互联页")

    /** 各家连接层自己写明了怎么做的，不能换成别家仪表的页面名。 */
    @Test fun specificAdviceIsKept() {
        assertEquals("连接异常，请开关 Wi‑Fi 后再试。", text("连接异常，请开关 Wi‑Fi 后再试"))
        assertEquals("连接异常，请开关 Wi‑Fi 后再试。", text("画面推送恢复失败（连接异常，请开关 Wi‑Fi 后再试）"))
        assertEquals("读取仪表标识超时，请重启仪表后再试。", text("读取仪表标识超时，请重启仪表后再试"))
    }

    @Test fun bareTimeoutUsesTheVehiclesOwnHint() {
        assertEquals("没连上「我的车」的仪表。请确认仪表已打开，按这一步准备好再重试：打开互联页。", text("仪表蓝牙已断开（status=8）"))
    }

    @Test fun bluetoothOffIsRecognisedForEveryLink() {
        for (reason in listOf("请开启蓝牙后重试", "请开启手机蓝牙")) assertEquals("请先打开手机蓝牙。", text(reason))
    }

    @Test fun onlyBluetoothLinksAskForBluetooth() {
        for (spec in listOf(LinkSpec.EasyConnBle(namePrefixes = listOf("KY")), LinkSpec.KoveBle, LinkSpec.LeqiBle, LinkSpec.ThinkerRide()))
            assertTrue(spec.label, ClusterLinks.usesBluetooth(spec))
        assertFalse(ClusterLinks.usesBluetooth(LinkSpec.ClusterWifi(namePattern = null)))
    }
}
