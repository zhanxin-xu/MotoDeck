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
    private var version = ""
    /** 仪表经蓝牙回过 TUC SEND（激活与否都算有结果）。 */
    var activationKnown = false
        private set
    /** 仪表回过 send_pairinfo；思骑在此之前每秒查一次配对信息，不管是否已配对。 */
    var pairInfoReceived = false
        private set

    /** 记录配对信息和激活结果；每条蓝牙消息都先过这里。 */
    fun observe(message: JSONObject) {
        if (message.optInt("msg_id") != 27) return
        when (message.optString("func")) {
            "PAIR" -> if (message.optString("act") == "send_pairinfo") pairInfoReceived = true
            "TUC" -> if (message.optString("act") == "SEND") activationKnown = true
        }
    }

    /** 和思骑一样：版本要求激活（含 `_TUC=`）而还没有激活结果时，要（至少隔 2 秒）再查激活。 */
    val needsActivation get() = versionReceived && "_TUC=" in version && !activationKnown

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
        version = message.optString("version")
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

        private fun item(message: JSONObject, item: Int) = message.optInt("msg_id") == 10 && message.optInt("item", -1) == item

        /** 仪表要求从某个包序起重发：msg_id 10、item 7，返回包序（缺字段按 0，和思骑一样清空）；不是这类消息返回 null。 */
        fun resendFrom(message: JSONObject): Int? =
            if (item(message, 7)) message.optInt("cur_package_index").coerceAtLeast(0) else null

        /** 仪表报告丢包：msg_id 10、item 9，返回丢包的包序；不是这类消息返回 null。 */
        fun lossAt(message: JSONObject): Int? =
            if (item(message, 9)) message.optInt("packet_loss_index").coerceAtLeast(0) else null

        /** 仪表要时间：msg_id 10、item 4，思骑立刻回 msg_id 11 并带回仪表给的 tag。 */
        fun timeReply(message: JSONObject, time: String): String? =
            if (item(message, 4)) JSONObject().put("msg_id", 11).put("time", time).put("tag", message.optInt("tag")).toString() else null
    }
}

/**
 * 蓝牙发送缓存，行为同思骑 3.7.1：包序就是本连接已缓存包的下标（mod 65536），没有逐包确认。
 * 仪表可以要求从某个包序重发（item 7），或报告丢包（item 9）让手机跳过整条消息、包序归零。
 */
internal class ThinkerBlePacketQueue {
    private val packets = ArrayList<ByteArray>()
    /** 每个缓存包属于第几条消息。 */
    private val owners = ArrayList<Int>()
    /** 每个缓存包是否写过包序发出去过。 */
    private val sent = ArrayList<Boolean>()
    private var messages = 0
    var next = 0
        private set

    val pending get() = next < packets.size

    fun add(json: String) {
        val message = messages++
        for (packet in ThinkerRideFrames.blePackets(json)) {
            packets += packet
            owners += message
            sent += false
        }
    }

    /** 下一个要写的包，已写好包序；包序用满 2 字节后丢掉已发的包，从 0 重新编号。 */
    fun peek(): ByteArray? {
        if (!pending) return null
        if (next > 0xFFFF) {
            packets.subList(0, next).clear()
            owners.subList(0, next).clear()
            sent.subList(0, next).clear()
            next = 0
        }
        return ThinkerRideFrames.stampSequence(packets[next], next)
    }

    fun advance() { sent[next] = true; next++ }

    /** 从包序 [from] 起重发。0 表示仪表重新计数，清空缓存；比已缓存的还大时用空 JSON 包补齐中间的包序。 */
    fun resend(from: Int) {
        if (from == 0) { packets.clear(); owners.clear(); sent.clear() }
        while (packets.size < from) add("{}")
        next = from
    }

    /**
     * 仪表报告第 [lost] 包丢了：丢掉它所在的整条消息及之前的缓存，从下一条消息的第一包起
     * 以包序 0 重新发送（已发过的也重发）；开头连续几个从没发过的包挪到末尾照发。
     * 丢的是最后一条消息或包序超出缓存时不处理，返回 false。
     */
    fun dropLost(lost: Int): Boolean {
        if (lost >= packets.size) return false
        val message = owners[lost]
        val from = (lost + 1 until packets.size).firstOrNull { owners[it] != message } ?: return false
        val keep = (0 until from).takeWhile { !sent[it] }
        val moved = keep.map { packets[it] } to keep.map { owners[it] }
        packets.subList(0, from).clear()
        owners.subList(0, from).clear()
        sent.subList(0, from).clear()
        packets += moved.first
        owners += moved.second
        repeat(keep.size) { sent += false }
        next = 0
        return true
    }
}
