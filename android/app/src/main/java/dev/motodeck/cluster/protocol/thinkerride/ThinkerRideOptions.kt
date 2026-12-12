// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.thinkerride

import org.json.JSONObject
import java.net.URI

/** 只解析仪表二维码，不访问其中的网址。避免默认 toString 暴露凭据。 */
internal class ThinkerHotspot private constructor(val ssid: String, val password: String, val ap: Boolean) {
    companion object {
        fun parse(raw: String): ThinkerHotspot? {
            if (raw.length !in 1..512) return null
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
            if (uri.scheme !in listOf("http", "https") || !uri.host.equals("update.support.thinkerride.com", true) ||
                uri.userInfo != null || uri.port != -1 || uri.fragment != null || uri.path !in listOf("", "/")) return null
            val fields = uri.rawQuery?.split('&') ?: return null
            if (fields.size !in 2..3 || (fields.size == 3 && fields[2] !in listOf("ap=0", "ap=1"))) return null
            val name = fields[0]
            val key = fields[1]
            if (name.isBlank() || name.toByteArray().size !in 1..32 || name.any { it.isISOControl() } ||
                key.length !in 8..63 || key.any { it.code !in 32..126 }) return null
            return ThinkerHotspot(name, key, fields.getOrNull(2) == "ap=1")
        }
    }
}

/** 广播服务数据决定配对方式。旧版绑定没有保存广播标志，保留透传确认流程。 */
internal object ThinkerPairing {
    const val PAIR_INFO = 1
    const val CONNECT_FIRST = 2
    const val NO_BOND = 4

    fun flags(record: ByteArray, noBond: Boolean): Int {
        var flags = if (noBond) NO_BOND else 0
        var i = 0
        while (i < record.size) {
            val length = record[i].toInt() and 255
            if (length == 0 || i + length >= record.size) break
            if (length >= 3 && record[i + 1].toInt() == 0x16) {
                flags = flags or (record[i + 3].toInt() and (PAIR_INFO or CONNECT_FIRST))
            }
            i += length + 1
        }
        return flags
    }

    fun accepted(json: JSONObject): Boolean = when (json.optString("act")) {
        "send_pairinfo" -> json.optInt("info", -1) == 1
        "send_pairresult" -> json.optInt("result", -1) in 1..2
        else -> false
    }
}
