// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.thinkerride

import org.json.JSONObject

/**
 * 只解析仪表二维码，不访问其中的网址。避免默认 toString 暴露凭据。
 * 和思骑 3.7.1 一样不检查域名：取最后一个 `?` 之后的内容按 `&` 切分，前两段是热点名和密码，
 * 第三段（可选）形如 `键=数字`，数字为 1 表示仪表开热点、手机自动连接。
 */
internal class ThinkerHotspot private constructor(val ssid: String, val password: String, val ap: Boolean) {
    companion object {
        fun parse(raw: String): ThinkerHotspot? {
            if (raw.length !in 1..512) return null
            // 取原始内容，密码中的 + 不转成空格
            val fields = raw.trimEnd('\r', '\n').substringAfterLast('?').split('&')
            if (fields.size < 2) return null
            val mode = fields.getOrNull(2)?.split('=')?.getOrNull(1)?.toIntOrNull()
            return create(fields[0], fields[1], mode == 1)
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

    /**
     * 广播要求配对确认时，和思骑 3.7.1 一样必须系统已配对才算就绪，不区分是不是免绑定服务
     * （免绑定只是手机不主动发起配对）。旧版绑定没有保存广播标志，只看仪表的配对结果。
     */
    fun ready(bonded: Boolean, reply: JSONObject? = null): Boolean {
        if (!needsPairInfo) return true
        if (flags != null && bonded) return true
        return reply != null && ThinkerPairing.accepted(reply) && (flags == null || bonded)
    }

    fun onVersion(message: JSONObject, time: String): List<String> {
        if (versionReceived || message.optInt("msg_id") != 10 || message.optInt("item", -1) != 6 ||
            message.optString("version").isBlank()) return emptyList()
        versionReceived = true
        // 顺序同思骑 3.7.1；思骑还会发手机所在街道名，MotoDeck 不发位置。1.5 秒后另发一次 [CONNECT_MODE]。
        return listOf(
            """{"msg_id":11,"time":"$time","tag":-1}""",
            JSONObject().put("msg_id", 24).put("unique_info", ThinkerRideFrames.CONNECT_NAME).toString(),
            """{"msg_id":26}""",
            CONNECT_MODE,
            """{"msg_id":27,"func":"SCPT","act":"get_scpt"}""",
            """{"msg_id":54}""",
            ThinkerRideFrames.navigationMessage(2),
            ThinkerRideFrames.navigationMessage(1),
        )
    }

    companion object {
        const val PAIR_QUERY = """{"msg_id":27,"func":"PAIR","act":"get_pairinfo"}"""
        const val VERSION_QUERY = """{"msg_id":13}"""
        const val CONNECT_MODE = """{"msg_id":27,"func":"ADAS","act":"get_connect_mode"}"""

        /** 仪表要求从某个包序起重发：msg_id 10、item 7，返回包序；不是这类消息返回 null。 */
        fun resendFrom(message: JSONObject): Int? =
            if (message.optInt("msg_id") == 10 && message.optInt("item", -1) == 7) message.optInt("cur_package_index", -1).takeIf { it >= 0 }
            else null
    }
}
