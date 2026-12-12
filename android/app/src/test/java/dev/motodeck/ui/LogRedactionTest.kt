// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LogRedactionTest {
    @Test fun masksAddressesAndNetworkNamesButKeepsTimesAndVersions() {
        val raw = "12:30:45 凯越：控制口已连接 192.168.49.1:5000，蓝牙 A4:C1:38:12:34:56，" +
            "SSID: DIRECT-xy-TEST 热点名「KOVE 450」 版本 1.2.3 Tailscale 100.101.102.103"
        val out = LogRedaction.redact(raw)
        assertEquals(
            "12:30:45 凯越：控制口已连接 192.*.*.*:5000，蓝牙 **:**:**:**:**:56，" +
                "SSID: *** 热点名*** 版本 1.2.3 Tailscale 100.*.*.*",
            out,
        )
        assertFalse(out.contains("A4:C1"))
    }

    /** 按仓库里实际的日志格式核对（亿连 P2P、Wi‑Fi 直连、热点链路、亿连 BLE）。 */
    @Test fun masksRealLogFormats() {
        val lines = listOf(
            "亿连 P2P：创建 5GHz 组主 DIRECT-ab-Phone",
            "亿连 P2P：热点就绪 ssid=DIRECT-ab-Phone iface=p2p-wlan0-0 ip=192.168.49.1，通过蓝牙下发 (0x52)",
            "已建热点 MyHotspot，等待仪表连入…",
            "Wi‑Fi 直连：向 DIRECT-go-SDH-1234（02:11:22:33:44:55）发起连接",
            "亿连 BLE：开始连接 KOVE (A4:C1:38:12:34:56)",
            "思骑热点：wlan0 10.10.10.2 → 等仪表回连",
        )
        val out = lines.map(LogRedaction::redact)
        assertEquals("亿连 P2P：创建 5GHz 组主 ***", out[0])
        assertEquals("亿连 P2P：热点就绪 ssid=*** iface=p2p-wlan0-0 ip=192.*.*.*，通过蓝牙下发 (0x52)", out[1])
        assertEquals("已建热点 ***，等待仪表连入…", out[2])
        assertEquals("Wi‑Fi 直连：向 DIRECT-***（**:**:**:**:**:55）发起连接", out[3])
        assertEquals("亿连 BLE：开始连接 KOVE (**:**:**:**:**:56)", out[4])
        assertEquals("思骑热点：wlan0 10.*.*.* → 等仪表回连", out[5])
    }
}
