// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：Kove450RRConnection.java 的 `packetize()`、`hardVideoPacket()`、
// `packet()`、`dimensions()`、EY `activate` 帧与 OK 校验（上游 4e2ebf2）。CarWithin 注明它基于其 iOS 1.0.8 的
// Kove450RRConnection / Kove450RRProtocol；整帧封装（`hardVideoPacket()`）与 EY `activate` 来自其 iOS 1.0.9 的
// Kove800XEYOutput.swift，后者改写自 xxjtong/carwithin-kove（e4c86510ca153a6c58661fb8ad434fca511242ac，AGPL-3.0）。
// 字节逐项保留；改动：改成 Kotlin，帧格式从会话里拆出来；按车型的判断改成参数。
package dev.motodeck.cluster.protocol.kovetcp

import dev.motodeck.cluster.video.Avc
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * 凯越 TCP 仪表的报文：
 * - 视频口（11111）：手机发 `AA BB CC 命令`、4 字节 0、载荷长度（小端 32 位）、载荷；仪表回 13 字节 `OK` 能力报告，
 *   或 `AA BB CC 0F` + 4 字节 + 长度（小端）+ JSON 事件。
 * - 控制口（11113）：EY 帧 `45 59`、JSON 长度（大端 32 位）、附加数据长度（大端 32 位）、JSON、附加数据。
 */
object KoveTcpFrames {
    /** 视频载荷上限（CarWithin `MAX_PAYLOAD`）。 */
    const val MAX_PAYLOAD = 2 * 1024 * 1024
    /** 一帧最多几个 NAL。 */
    const val MAX_NALS = 256
    /** 整帧封装时一帧的上限。 */
    const val MAX_ACCESS_UNIT = 512 * 1024
    /** OK 之后的能力报告长度。 */
    const val OK_BODY = 11
    const val MAX_CONTROL_JSON = 65536
    const val MAX_VIDEO_JSON = 4096

    const val CMD_VIDEO = 0x00
    const val CMD_START = 0x04
    const val CMD_SIZE = 0x06
    const val CMD_EVENT = 0x0f

    /** 控制口握手后发的 EY 消息（整帧封装的仪表要它）。 */
    const val ACTIVATE = "{\"fun\":\"activate\",\"type\":\"1\"}"

    /** 视频口报文头，后面留出 [length] 字节载荷。 */
    fun packet(command: Int, length: Int): ByteBuffer =
        ByteBuffer.allocate(12 + length).order(ByteOrder.LITTLE_ENDIAN)
            .put(0xaa.toByte()).put(0xbb.toByte()).put(0xcc.toByte()).put(command.toByte())
            .putInt(0).putInt(length)

    /** 尺寸报文（启动 0x04、周期 0x06）：两个小端 16 位。 */
    fun dimensions(command: Int, first: Int, second: Int): ByteArray =
        packet(command, 4).putShort(first.toShort()).putShort(second.toShort()).array()

    /** 控制口 EY 帧（大端），附加数据长度 0。 */
    fun ey(json: String): ByteArray {
        val payload = json.toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(10 + payload.size).put(0x45.toByte()).put(0x59.toByte())
            .putInt(payload.size).putInt(0).put(payload).array()
    }

    /** 整帧封装：一帧 Annex-B 原样放进一个视频报文，载荷 = 毫秒时间戳（小端）+ Annex-B。 */
    fun wholeAccessUnit(annexB: ByteArray, milliseconds: Long): ByteArray {
        if (annexB.size > MAX_ACCESS_UNIT || Avc.startLength(annexB, 0) == 0) throw IOException("H.264 帧格式或长度无效")
        return packet(CMD_VIDEO, 4 + annexB.size).putInt(milliseconds.toInt()).put(annexB).array()
    }

    /**
     * 逐 NAL 封装：每个 NAL 一个视频报文，载荷 = 毫秒时间戳 + `00 00 00 01` + NAL（3 字节起始码也改成 4 字节），
     * 同一帧共用时间戳。NAL 头的禁止位、类型 0 或 >12、只有 1 字节的非 10 / 11 类型都判无效。
     */
    fun perNal(annexB: ByteArray, milliseconds: Long): ByteArray {
        if (annexB.isEmpty() || annexB.size > MAX_PAYLOAD - 4) throw IOException("H.264 帧长度无效")
        val wire = ByteArrayOutputStream(annexB.size)
        var cursor = 0
        var count = 0
        while (cursor < annexB.size) {
            val prefix = Avc.startLength(annexB, cursor)
            if (prefix == 0 || ++count > MAX_NALS) throw IOException("H.264 NAL 格式无效")
            val start = cursor + prefix
            var end = start
            if (end < annexB.size && Avc.startLength(annexB, end) == 0) end++
            while (end < annexB.size && Avc.startLength(annexB, end) == 0) end++
            val length = end - start
            if (length <= 0 || length > MAX_PAYLOAD - 8) throw IOException("H.264 NAL 长度无效")
            val header = annexB[start].toInt() and 255
            val type = header and 31
            if ((header and 128) != 0 || type == 0 || type > 12 || (length == 1 && type != 10 && type != 11)) {
                throw IOException("H.264 NAL 类型无效")
            }
            wire.write(
                packet(CMD_VIDEO, length + 8).putInt(milliseconds.toInt())
                    .putInt(0x01000000).put(annexB, start, length).array(),
            )
            cursor = end
        }
        return wire.toByteArray()
    }

    /**
     * `OK` 后面的 11 字节（小端）：四个 16 位（实测 640、352、640、352，宽高的方向命名来自参考实现）、
     * 1 字节帧率（30）、16 位尾值（2000，含义未证实）。
     */
    data class Capability(val a: Int, val b: Int, val c: Int, val d: Int, val fps: Int, val tail: Int) {
        companion object {
            fun parse(body: ByteArray): Capability {
                require(body.size == OK_BODY)
                val p = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                return Capability(
                    p.short.toInt(), p.short.toInt(), p.short.toInt(), p.short.toInt(),
                    p.get().toInt(), p.short.toInt(),
                )
            }
        }
    }

    fun hex(b: ByteArray, max: Int = b.size): String =
        b.take(max).joinToString(" ") { "%02x".format(it.toInt() and 255) }
}
