// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：EasyConnBleProtocol.kt（上游 4e2ebf2 + #271~#280），
// 帧格式、命令字与 JSON 字段逐字保留，只改了包名和类名。
// 握手回应、建网状态、时间和许可帧按亿连骑行 5.4.1（versionCode 42）的收发行为补充，只对照行为，没有使用其代码。
package dev.motodeck.cluster.link

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/**
 * CarbitLink / EasyConn BLE BTP framing (`0x24 <cmd> <len> <payload...> <xor> 0x0A`)
 * used by motorcycle dashboards such as KOVE 450RR Man Island (1st gen, channel 21318)
 * to exchange handshake info and bootstrap a phone-hosted Wi-Fi Direct group.
 */
object EasyConnBleFrames {
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val HEAD: Byte = 0x24
    const val TAIL: Byte = 0x0A

    const val CMD_SYNC_TIME = 0x01
    /** 手机发的握手；老仪表也用同一个命令字回 JSON。 */
    const val CMD_HANDSHAKE_REQ = 0x30
    const val CMD_BUILD_NET = 0x50
    const val CMD_SEND_AP_INFO = 0x52
    const val CMD_CAR_NET_INFO = 0x53
    const val CMD_QUERY_TIME = 0x55
    /** 只收蓝牙导航信息的仪表的握手回应，里面没有建网能力位。 */
    const val CMD_HANDSHAKE_RESP_HUD = 0x58
    const val CMD_HANDSHAKE_RESP = 0x59
    const val CMD_VERIFY_RESULT = 0x60

    const val BUILD_STATUS_DENIED = -2
    const val BUILD_STATUS_NOT_READY = -1
    /** 手机和仪表已在同一个局域网，用 mDNS 找仪表。 */
    const val BUILD_STATUS_SAME_LAN = 0
    /** 手机加入仪表给出的网络。 */
    const val BUILD_STATUS_JOIN_CLUSTER = 1
    const val BUILD_STATUS_PHONE_P2P_GO = 2

    data class Frame(val cmd: Int, val payload: ByteArray) {
        fun payloadText(): String = payload.toString(Charsets.UTF_8)
    }

    fun encode(cmd: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val total = payload.size + 5
        require(total in 5..256) { "EasyConn BLE frame size out of range: $total" }
        val out = ByteArray(total)
        out[0] = HEAD
        out[1] = (cmd and 0xFF).toByte()
        out[2] = ((total - 1) and 0xFF).toByte()
        if (payload.isNotEmpty()) System.arraycopy(payload, 0, out, 3, payload.size)
        var xor = 0
        for (i in 0 until total - 2) {
            xor = xor xor (out[i].toInt() and 0xFF)
        }
        out[total - 2] = (xor and 0xFF).toByte()
        out[total - 1] = TAIL
        return out
    }

    /** 把一帧的内容换成 [map] 后的结果，重算长度和校验。 */
    fun mapPayload(frame: ByteArray, map: (ByteArray) -> ByteArray): ByteArray =
        encode(frame[1].toInt() and 0xFF, map(frame.copyOfRange(3, frame.size - 2)))

    fun handshakeFrame(phoneId: String): ByteArray {
        val json = """{"phoneType":0,"phoneID":${JSONObject.quote(phoneId)}}"""
        return encode(CMD_HANDSHAKE_REQ, json.toByteArray(Charsets.UTF_8))
    }

    fun buildNetRequestFrame(): ByteArray = encode(CMD_BUILD_NET)

    /** [ip]：仪表在握手里声明支持时才带上手机在直连组里的地址。 */
    fun apInfoFrame(ssid: String, password: String, mac: String = "", ip: String? = null): ByteArray {
        val address = if (ip == null) "" else "\"ip\":${JSONObject.quote(ip)},"
        val json = """{"auth":"WPA2",$address"mac":${JSONObject.quote(mac)},"pwd":${JSONObject.quote(password)},"ssid":${JSONObject.quote(ssid)}}"""
        return encode(CMD_SEND_AP_INFO, json.toByteArray(Charsets.UTF_8))
    }

    fun chunks(bytes: ByteArray, maxChunkSize: Int = 20): List<ByteArray> {
        require(maxChunkSize > 0) { "maxChunkSize must be positive" }
        if (bytes.isEmpty()) return emptyList()
        val result = ArrayList<ByteArray>((bytes.size + maxChunkSize - 1) / maxChunkSize)
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + maxChunkSize, bytes.size)
            result.add(bytes.copyOfRange(offset, end))
            offset = end
        }
        return result
    }

    /** 时间同步：小端 8 字节，值是当地时间的毫秒数（UTC 毫秒 + 时区偏移，含夏令时）。 */
    fun syncTimeFrame(utcMs: Long, zoneOffsetMs: Int): ByteArray =
        encode(CMD_SYNC_TIME, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(utcMs + zoneOffsetMs).array())

    fun queryTimeFrame(text: String): ByteArray = encode(CMD_QUERY_TIME, text.toByteArray(Charsets.UTF_8))

    /** 许可结果。0 是亿连骑行校验通过、或没法联网校验时都会发的值；MotoDeck 不连亿连服务器，按后一种情况发。 */
    fun verifyResultFrame(): ByteArray = encode(CMD_VERIFY_RESULT, byteArrayOf(0))

    /** 仪表的握手回应。[functions] 为 null 表示这种回应里没有能力位。 */
    data class Hello(val functions: Int?, val channel: Int? = null, val needsVerify: Boolean = false) {
        val canBuildNet get() = functions != null && functions and 2 != 0
        /** `0x52` 里要带手机的 IP。 */
        val wantsPhoneIp get() = functions != null && functions and 8 != 0
    }

    /**
     * 不是握手回应、或长度不够时返回 null。多字节整数都是小端。
     * 老仪表用手机发握手的同一个命令字 `0x30` 回 JSON；内容读不懂也算回应（能力未知），
     * 只有手机自己那条被原样弹回来时不算。
     */
    fun parseHello(frame: Frame): Hello? {
        val p = frame.payload
        val le = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
        return when (frame.cmd) {
            CMD_HANDSHAKE_REQ -> {
                val json = runCatching { JSONObject(frame.payloadText()) }.getOrNull()
                when {
                    json == null -> Hello(null)
                    json.has("supportFunction") -> Hello(json.optInt("supportFunction"), needsVerify = json.optInt("blesdk") == 1)
                    json.has("phoneID") -> null
                    else -> Hello(null, needsVerify = json.optInt("blesdk") == 1)
                }
            }
            // channel 4 + uuid 32 + pwd 32 + supportFunction 4 + blesdk 1 + wpn 1，后面可能还有品牌车型
            CMD_HANDSHAKE_RESP -> if (p.size < 74) null else
                Hello(le.getInt(68), channel = le.getInt(0), needsVerify = p[72].toInt() == 1)
            CMD_HANDSHAKE_RESP_HUD -> Hello(null)
            else -> null
        }
    }

    /** 握手回应里有哪些字段，只列名字：值里有仪表的编号和口令，不能进日志。 */
    fun helloFields(frame: Frame): String = if (frame.cmd != CMD_HANDSHAKE_REQ) "二进制" else
        runCatching { JSONObject(frame.payloadText()).keys().asSequence().sorted().joinToString("/") }.getOrDefault("不是 JSON")

    /** 建网状态 `0x50`。[phoneApFrequency] 是仪表指定的手机热点频率（MHz），0 表示没指定。 */
    data class BuildNet(val status: Int, val phoneApFrequency: Int = 0, val cluster: ClusterNet? = null)

    /** 状态 1 时仪表给的网络；亿连骑行只处理 [mode] 为 8（Wi‑Fi 直连）的情况。 */
    data class ClusterNet(val mode: Int, val name: String, val mac: String) {
        val isP2p get() = mode == 8
    }

    fun parseBuildNet(payload: ByteArray): BuildNet? = runCatching {
        val json = JSONObject(payload.toString(Charsets.UTF_8))
        if (!json.has("status")) return@runCatching null
        BuildNet(
            json.getInt("status"), json.optInt("phoneApFrequency"),
            json.optJSONObject("carNetDeviceInfo")?.let { ClusterNet(it.optInt("mode"), it.optString("name").trim(), it.optString("mac").trim()) },
        )
    }.getOrNull()

    /** 仪表连入后的地址：亿连骑行只用第一条，且条数要和 `cnt` 一致；第一条不是 IPv4 时退回找 `wlan0`、再找任意一条。 */
    fun parseCarIpv4(payload: ByteArray): String? = runCatching {
        val json = JSONObject(payload.toString(Charsets.UTF_8))
        val list = json.optJSONArray("data") ?: return@runCatching null
        if (json.has("cnt") && json.getInt("cnt") != list.length()) return@runCatching null
        val valid = (0 until list.length()).mapNotNull { i ->
            list.optJSONObject(i)?.let { Triple(i, it.optString("name"), it.optString("ip").trim()) }
        }.filter { EasyConnQr.isIpv4(it.third) }
        (valid.firstOrNull { it.first == 0 } ?: valid.firstOrNull { it.second.equals("wlan0", ignoreCase = true) } ?: valid.firstOrNull())?.third
    }.getOrNull()

    class FrameAssembler {
        private val buffer = ByteArrayOutputStream()

        fun append(chunk: ByteArray): List<Frame> {
            if (chunk.isEmpty()) return emptyList()
            buffer.write(chunk)
            val data = buffer.toByteArray()
            val frames = ArrayList<Frame>()
            var pos = 0
            while (pos < data.size) {
                if (data[pos] != HEAD) {
                    pos++
                    continue
                }
                if (data.size - pos < 3) break
                val total = (data[pos + 2].toInt() and 0xFF) + 1
                if (total < 5) {
                    pos++
                    continue
                }
                if (data.size - pos < total) break
                val tailOk = data[pos + total - 1] == TAIL
                var xor = 0
                for (i in 0 until total - 2) {
                    xor = xor xor (data[pos + i].toInt() and 0xFF)
                }
                val checksumOk = (xor and 0xFF) == (data[pos + total - 2].toInt() and 0xFF)
                if (tailOk && checksumOk) {
                    val cmd = data[pos + 1].toInt() and 0xFF
                    val payload = data.copyOfRange(pos + 3, pos + total - 2)
                    frames.add(Frame(cmd, payload))
                    pos += total
                } else {
                    pos++
                }
            }
            buffer.reset()
            if (pos < data.size) {
                buffer.write(data, pos, data.size - pos)
            }
            return frames
        }

        fun reset() {
            buffer.reset()
        }
    }
}
