// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ThinkerRideProtocol.java（上游 4e2ebf2 + #271~#280），
// CarWithin 又移植自 MOTO-HUB ThinkerRideProtocol.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 帧格式与字节逐项保留；改动：握手里的设备名由调用方传入；没有移植没有车型启用的 ByteCat 蓝牙分帧。
package dev.motodeck.cluster.protocol.thinkerride

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * ThinkerRide 的帧（**大端**，和 PXC 的小端相反）：
 * - 控制 JSON：`EE FD` + 4 字节长度 + UTF-8 JSON + `FF`；
 * - 心跳：`02 01 00 00 00 00`（6 字节，控制 / 镜像 / 视频三个通道共用）；
 * - 握手：290 字节，第 22 字节起 256 字节是手机设备名；
 * - 视频头：69 字节，第 1 字节起 `android`，第 65 字节起大端宽高；之后视频通道直接写 Annex-B。
 */
object ThinkerRideFrames {
    val KEEPALIVE = byteArrayOf(2, 1, 0, 0, 0, 0)
    private const val JSON = 0xEEFD
    private const val MAX_CONTROL_BODY = 65536

    fun controlJson(json: String): ByteArray {
        val body = json.toByteArray(Charsets.UTF_8)
        require(body.size <= MAX_CONTROL_BODY) { "ThinkerRide 控制长度异常" }
        return ByteBuffer.allocate(7 + body.size).putShort(JSON.toShort()).putInt(body.size).put(body).put(0xFF.toByte()).array()
    }

    fun activationQuery() = controlJson("{\"act\":\"GET\",\"func\":\"TUC\",\"msg_id\":27}")

    fun navigationQuery(query: Int) = controlJson("{\"func\":\"INSIDENAVI\",\"msg_id\":27,\"query\":$query}")

    /** 读一个控制包；返回 true 表示这是仪表心跳、要回一个心跳。仪表报「互联未激活」时抛异常。 */
    @Throws(IOException::class)
    fun readControl(input: DataInputStream): Boolean {
        val marker = input.readUnsignedShort()
        val length = input.readInt()
        if (length < 0 || length > MAX_CONTROL_BODY) throw IOException("ThinkerRide 控制长度异常")
        if (marker == 0x0201 && length == 0) return true
        if (marker != JSON && (marker ushr 8) != 1) throw IOException("ThinkerRide 未知控制帧")
        val body = ByteArray(length)
        input.readFully(body)
        if (marker == JSON) {
            if (input.readUnsignedByte() != 0xFF) throw IOException("ThinkerRide 控制尾标记异常")
            try {
                when (val json = JSONTokener(String(body, Charsets.UTF_8)).nextValue()) {
                    is JSONObject -> {
                        val active = json.opt("tucs")
                        if (json.optString("func") == "TUC" && (active == false || (active is Number && active.toInt() != 1)))
                            throw IOException("仪表互联尚未激活，请先用官方 App 完成激活")
                    }
                    is JSONArray -> {}
                    else -> throw IOException("ThinkerRide 控制 JSON 无效")
                }
            } catch (e: JSONException) {
                throw IOException("ThinkerRide 控制 JSON 无效", e)
            }
        }
        return false
    }

    /** 290 字节握手；[name] 是报给仪表的手机设备名（ASCII，最多 256 字节）。 */
    fun handshake(name: String): ByteArray {
        val packet = ByteBuffer.allocate(290)
        packet.put(byteArrayOf(1, 1, 0, 0, 0, 0, 1, 0x17, 0, 0, 0, 4, 0, 0, 0, 2, 1, 0x12, 0, 0, 1, 0))
        val nameEnd = packet.position() + 256
        packet.put(name.toByteArray(Charsets.US_ASCII).copyOf(minOf(256, name.length)))
        packet.position(nameEnd)
        packet.put(byteArrayOf(1, 0x0E, 0, 0, 0, 0, 1, 0x11, 0, 0, 0, 0))
        return packet.array()
    }

    fun videoHeader(width: Int, height: Int): ByteArray {
        val header = ByteBuffer.allocate(69)
        header.position(1)
        header.put("android".toByteArray(Charsets.US_ASCII)) // ThinkerRide 线上标识
        header.position(65)
        header.putShort(width.toShort()).putShort(height.toShort())
        return header.array()
    }

    /** 蓝牙 JSON 按 [maxWrite] 原样切块（可能切开多字节字符，仪表端按字节流重组）。 */
    fun rawChunks(json: ByteArray, maxWrite: Int): List<ByteArray> {
        require(maxWrite > 0) { "无效的 BLE 写入长度" }
        return (json.indices step maxWrite).map { json.copyOfRange(it, minOf(json.size, it + maxWrite)) }
    }

    /** 把跨通知边界的 UTF-8 JSON 对象重新拼起来。 */
    class JsonStream {
        private val pending = ByteArrayOutputStream()
        private var depth = 0
        private var quoted = false
        private var escaped = false

        fun append(fragment: ByteArray): List<JSONObject> {
            val messages = ArrayList<JSONObject>()
            for (value in fragment) {
                if (depth == 0 && value != '{'.code.toByte()) continue
                if (pending.size() == MAX_OBJECT_BYTES) {
                    pending.reset(); depth = 0; quoted = false; escaped = false
                    if (value != '{'.code.toByte()) continue
                }
                pending.write(value.toInt())
                when {
                    escaped -> escaped = false
                    quoted && value == '\\'.code.toByte() -> escaped = true
                    value == '"'.code.toByte() -> quoted = !quoted
                    !quoted && value == '{'.code.toByte() -> depth++
                    !quoted && value == '}'.code.toByte() && --depth == 0 -> {
                        // 坏掉的一条不影响后面的
                        try { messages.add(JSONObject(String(pending.toByteArray(), Charsets.UTF_8))) } catch (_: JSONException) {}
                        pending.reset()
                    }
                }
            }
            return messages
        }

        private companion object { const val MAX_OBJECT_BYTES = 8192 }
    }
}
