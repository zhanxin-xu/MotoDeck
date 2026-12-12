// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.ui

/**
 * 复制给别人看的日志去掉能定位到人或设备的信息：IPv4 只留第一段，蓝牙 / Wi‑Fi MAC 只留最后一字节，
 * 「SSID / 热点名」后面的名称整段替换。界面上的预览不受影响。
 */
internal object LogRedaction {
    private val ipv4 = Regex("""\b(\d{1,3})\.\d{1,3}\.\d{1,3}\.\d{1,3}\b""")
    private val mac = Regex("""\b(?:[0-9A-Fa-f]{2}[:-]){5}([0-9A-Fa-f]{2})\b""")
    private val ssid = Regex("""(?i)((?:ssid|热点名称|热点名|网络名称)\s*[:：=]?\s*)("[^"]*"|「[^」]*」|[^\s，,。；;）)]+)""")

    fun redact(text: String): String = text
        .replace(mac) { "**:**:**:**:**:${it.groupValues[1]}" }
        .replace(ipv4) { "${it.groupValues[1]}.*.*.*" }
        .replace(ssid) { "${it.groupValues[1]}***" }
}
