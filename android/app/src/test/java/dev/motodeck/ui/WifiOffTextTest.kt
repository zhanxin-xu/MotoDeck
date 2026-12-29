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
        assertEquals("请开启手机 Wi‑Fi 后再使用。", clusterFailureText(end, "我的车", thinkerRide = false))
    }

    /** 连接层让用户改用扫码时，不能被「超时」「热点」等通用说法盖掉。 */
    @Test fun qrAdviceIsShownAsIs() {
        for (reason in listOf("蓝牙配网超时：请改用扫码连接", "二维码里的热点名无效"))
            assertEquals("$reason。", clusterFailureText(ClusterSession.End(reason, everStreamed = false, linkLost = true), "我的车", thinkerRide = false))
    }
}
