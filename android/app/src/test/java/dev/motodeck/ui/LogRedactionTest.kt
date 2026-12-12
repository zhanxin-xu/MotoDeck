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
}
