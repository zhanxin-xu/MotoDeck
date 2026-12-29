// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 按亿连骑行 5.4.1（versionCode 42）扫码页的行为写，没有使用其代码。逐项对照见 docs/vehicles/easyride.md。
package dev.motodeck.cluster.link

import java.net.URLDecoder

/** 亿连仪表二维码：一个网址，参数里写着怎么连。只在手机上解析，不访问这个网址。 */
internal sealed interface EasyConnQr {
    /** 按设备名找到仪表，走 Wi‑Fi 直连。[ip] 是仪表指定的地址。 */
    data class P2p(val name: String, val mac: String?, val ip: String?) : EasyConnQr

    /** 加入仪表的热点。不是 data class，免得密码随 toString 进日志。 */
    class Hotspot(val ssid: String, val password: String, val ip: String?) : EasyConnQr

    /** 蓝牙配网。[mac] 是仪表的蓝牙地址，码里没写时为 null。 */
    data class Ble(val mac: String?) : EasyConnQr

    data class Rejected(val reason: String) : EasyConnQr

    companion object {
        private const val HOTSPOT = 512
        private const val BLE_NET = 128
        /** 2：仪表侧热点能上网；8：Wi‑Fi 直连。官方对这两种都按 `name` 找 Wi‑Fi 直连设备。 */
        private const val BY_NAME = 2 or 8
        private val MAC = Regex("(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

        fun parse(raw: String): EasyConnQr {
            val q = query(raw)
            if (q.isEmpty()) return Rejected("这不是亿连仪表的二维码")
            fun value(key: String) = q[key]?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            val action = value("action").orEmpty()
            // `wifi`、空和 0 是老码，没有能力位
            val flags = action.split('|').mapNotNull { it.trim().toIntOrNull() }.fold(0) { acc, v -> acc or v }
            val name = value("name")
            // 密码可能以空格开头或结尾，不裁剪
            val password = q["pwd"].orEmpty()
            val ip = value("ip")?.takeIf(::isIpv4)
            return when {
                flags and HOTSPOT != 0 -> hotspot(q["ssid"].orEmpty(), password, ip)
                flags and BLE_NET != 0 && (name == null || flags and BY_NAME == 0) -> Ble(mac(value("bm")))
                action.equals("wifi", ignoreCase = true) && name == null && value("ssid") != null ->
                    Rejected("这是给 iPhone 用的二维码，请在仪表上切换到 Android 的二维码再扫")
                flags != 0 && flags and BY_NAME == 0 -> Rejected("这个二维码的连接方式（$action）不支持投屏")
                name == null -> Rejected("二维码里没有仪表名称，请确认扫的是仪表投屏页面的二维码")
                else -> P2p(name, mac(value("mac")), ip)
            }
        }

        private fun hotspot(ssid: String, password: String, ip: String?): EasyConnQr = when {
            ssid.isBlank() || ssid.toByteArray().size > 32 -> Rejected("二维码里的热点名无效")
            password.isNotEmpty() && (password.length !in 8..63 || password.any { it.code !in 32..126 }) -> Rejected("二维码里的热点密码无效")
            else -> Hotspot(ssid, password, ip)
        }

        private fun mac(value: String?) = value?.let { MAC.find(it)?.value?.uppercase() }?.takeIf { it != "00:00:00:00:00:00" }

        /** 取 `?` 后面的参数；参数写在 `#` 后面的（`…#/page?a=b`）也认。键不分大小写。 */
        private fun query(raw: String): Map<String, String> {
            if (raw.length > 2048) return emptyMap()
            val text = raw.trim()
            val main = text.substringBefore('#').substringAfter('?', "")
            val part = main.ifEmpty { text.substringAfter('#', "").substringAfter('?', "") }
            return part.split('&').mapNotNull { pair ->
                val at = pair.indexOf('=')
                if (at <= 0) return@mapNotNull null
                val decoded = runCatching { URLDecoder.decode(pair.substring(at + 1), "UTF-8") }.getOrNull() ?: return@mapNotNull null
                pair.substring(0, at).lowercase() to decoded
            }.toMap()
        }

        internal fun isIpv4(value: String): Boolean {
            val parts = value.split('.')
            return parts.size == 4 && value != "0.0.0.0" && parts.all { p -> p.length in 1..3 && p.all(Char::isDigit) && p.toInt() <= 255 }
        }
    }
}
