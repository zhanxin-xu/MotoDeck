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
            // 老码只有两段。新码取最后一个问号后的原始内容，密码中的 + 不转成空格。
            val text = raw.trimEnd('\r', '\n')
            if ('?' in text) {
                val uri = runCatching { URI(text) }.getOrNull() ?: return null
                if (uri.scheme !in listOf("http", "https") || !uri.host.equals("update.support.thinkerride.com", true) ||
                    uri.userInfo != null || uri.port != -1 || uri.fragment != null || uri.path !in listOf("", "/")) return null
            } else if ("://" in text) return null
            val fields = text.substringAfterLast('?').split('&')
            if (fields.size !in 2..3 || (fields.size == 3 && fields[2] !in listOf("ap=0", "ap=1"))) return null
            return create(fields[0], fields[1], fields.getOrNull(2) == "ap=1")
        }

        fun create(name: String, key: String, ap: Boolean): ThinkerHotspot? {
            if (name.isBlank() || name.toByteArray().size !in 1..32 || name.any { it.isISOControl() } ||
                key.length !in 8..63 || key.any { it.code !in 32..126 }) return null
            return ThinkerHotspot(name, key, ap)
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

/** 只发送连接阶段的查询。记录仪录像和镜像设置不属于仪表视频传输。 */
internal class ThinkerBleHandshake(private val flags: Int?) {
    val needsPairInfo = flags == null || flags and ThinkerPairing.PAIR_INFO != 0
    var versionReceived = false
        private set

    fun ready(bonded: Boolean, reply: JSONObject? = null): Boolean {
        if (!needsPairInfo) return true
        val noBond = flags != null && flags and ThinkerPairing.NO_BOND != 0
        if (flags != null && !noBond && bonded) return true
        return reply != null && ThinkerPairing.accepted(reply) && (flags == null || bonded || noBond)
    }

    fun onVersion(message: JSONObject, time: String): List<String> {
        if (versionReceived || message.optInt("msg_id") != 10 || message.optInt("item", -1) != 6 ||
            message.optString("version").isBlank()) return emptyList()
        versionReceived = true
        return listOf(
            """{"msg_id":11,"time":"$time","tag":-1}""",
            """{"msg_id":24,"unique_info":""}""",
            """{"msg_id":26}""",
            """{"msg_id":27,"func":"ADAS","act":"get_connect_mode"}""",
            """{"msg_id":54}""",
            ThinkerRideFrames.navigationMessage(2),
            ThinkerRideFrames.navigationMessage(1),
        )
    }

    companion object {
        const val PAIR_QUERY = """{"msg_id":27,"func":"PAIR","act":"get_pairinfo"}"""
        const val VERSION_QUERY = """{"msg_id":13}"""
    }
}
