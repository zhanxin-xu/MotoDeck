// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：YunmoConnection.java 的 `header()`、`simple()`、`little()`、`magic()`、
// `send()` 与 `read()` 里的帧格式（上游 4e2ebf2）。CarWithin 注明它是 iOS 1.0.8 YunmoConnection / YunmoProtocol 的
// Android 移植，上游为 MOTO-HUB YunmoProtocol.kt / YunmoTransport.kt（16b14b8）：
// Copyright (C) 2026 Vincenzo Buonomano and the MOTO-HUB contributors（AGPL-3.0）。
// 字节逐项保留；改动：改成 Kotlin，帧格式从会话里拆出来，便于单元测试。
package dev.motodeck.cluster.protocol.yunmo

import java.io.DataInputStream
import java.io.IOException

/**
 * Yunmo 仪表的 TCP 帧（双向同一种外壳）：
 * `FE FE FE FE`、命令、长度（大端 16 位）、长度两字节之和、载荷、尾校验（命令起到载荷末的字节和）。
 * 手机发的 JPEG 帧是另一种外壳：同样的 8 字节头（长度按 32 字节计）后接 32 字节扩展头，再接 JPEG 和补齐到 32 字节的 0，没有尾校验。
 */
object YunmoFrames {
    /** 仪表帧载荷上限。 */
    const val MAX_PAYLOAD = 10240
    /** JPEG 外壳头长度。 */
    const val JPEG_HEADER = 40

    const val CMD_VIDEO = 0x1d
    const val CMD_QUERY = 0xb0
    const val CMD_STATE = 0xa0
    const val CMD_SIZE = 0x32
    const val CMD_SIZE_ALT = 0x33
    const val CMD_REFUSED = 0x34
    /** 上游放过的一个坏校验：命令 0x41、长度 513、尾字节 0（625X 实车会发，CarWithin Android 版不分车型都放过）。 */
    const val CMD_LOOSE = 0x41

    /** 仪表状态（[CMD_STATE] 载荷第一个字节）。 */
    const val STATE_ACK = 0
    const val STATE_EXIT = 2
    const val STATE_LEFT = 5
    const val STATE_CONFIRMED = 6

    class Frame(val command: Int, val payload: ByteArray)

    /** 8 字节头，后面补 0 到 [bytes] 字节。 */
    fun header(command: Int, size: Int, bytes: Int): ByteArray {
        val result = ByteArray(bytes)
        result.fill(0xFE.toByte(), 0, 4)
        result[4] = command.toByte()
        result[5] = (size shr 8).toByte()
        result[6] = size.toByte()
        result[7] = (result[5] + result[6]).toByte()
        return result
    }

    /** 带尾校验的短帧，如查询 `b0 01 00 01`、状态 `a0 06`。 */
    fun simple(command: Int, vararg payload: Int): ByteArray {
        val result = header(command, payload.size, 9 + payload.size)
        for (i in payload.indices) result[8 + i] = payload[i].toByte()
        var sum = 0
        for (i in 4 until result.size - 1) sum += result[i]
        result[result.size - 1] = sum.toByte()
        return result
    }

    /** 一张 JPEG 的完整外壳：40 字节头（JPEG 长度、字节和低 16 位、帧序号，小端）+ JPEG + 补齐到 32 字节的 0。 */
    fun jpeg(jpeg: ByteArray, id: Long): ByteArray {
        val padded = (jpeg.size + 31) / 32 * 32
        if (jpeg.isEmpty() || padded > (65535 - 1) * 32) throw IOException("JPEG 长度无效")
        val header = header(CMD_VIDEO, padded / 32 + 1, JPEG_HEADER)
        little(header, 8, jpeg.size.toLong(), 4)
        var sum = 0
        for (b in jpeg) sum += b.toInt() and 255
        little(header, 12, sum.toLong(), 2)
        little(header, 16, id, 4)
        val out = ByteArray(JPEG_HEADER + padded)
        System.arraycopy(header, 0, out, 0, JPEG_HEADER)
        System.arraycopy(jpeg, 0, out, JPEG_HEADER, jpeg.size)
        return out
    }

    /** 读一帧；前面有杂字节时逐字节找帧头，找 4096 字节还找不到判失败。 */
    fun read(input: DataInputStream): Frame {
        val h = ByteArray(8)
        input.readFully(h)
        var skip = 0
        while (!magic(h)) {
            if (skip == 4096) throw IOException("Yunmo 帧同步失败")
            System.arraycopy(h, 1, h, 0, 7)
            h[7] = input.readByte()
            skip++
        }
        val command = h[4].toInt() and 255
        val size = (h[5].toInt() and 255) * 256 + (h[6].toInt() and 255)
        if (size > MAX_PAYLOAD || (h[5] + h[6]).toByte() != h[7]) throw IOException("Yunmo 帧长度异常")
        val data = ByteArray(size)
        input.readFully(data)
        val trailer = input.readUnsignedByte()
        var sum = command + h[5] + h[6] + h[7]
        for (b in data) sum += b
        if ((sum and 255) != trailer && !(command == CMD_LOOSE && size == 513 && trailer == 0)) {
            throw IOException("Yunmo 帧校验失败")
        }
        return Frame(command, data)
    }

    /** 尺寸帧（[CMD_SIZE] / [CMD_SIZE_ALT]）载荷第 4~7 字节：宽、高（大端，去掉最低位）；超出 16~1920 × 16~1080 返回 null。 */
    fun dimensions(data: ByteArray): Pair<Int, Int>? {
        if (data.size < 8) return null
        val w = ((data[4].toInt() and 255) * 256 + (data[5].toInt() and 255)) and 1.inv()
        val h = ((data[6].toInt() and 255) * 256 + (data[7].toInt() and 255)) and 1.inv()
        return if (w in 16..1920 && h in 16..1080) w to h else null
    }

    /** 帧确认（[CMD_STATE]、首字节 [STATE_ACK]）里的帧序号，小端 32 位；不是确认返回 null。 */
    fun ack(data: ByteArray): Long? {
        if (data.size < 5 || data[0].toInt() != STATE_ACK) return null
        var id = 0L
        for (j in 0 until 4) id = id or ((data[j + 1].toLong() and 255) shl (j * 8))
        return id
    }

    private fun magic(h: ByteArray) =
        h[0] == 0xFE.toByte() && h[1] == 0xFE.toByte() && h[2] == 0xFE.toByte() && h[3] == 0xFE.toByte() && h[4] != 0xFE.toByte()

    private fun little(bytes: ByteArray, offset: Int, value: Long, count: Int) {
        for (i in 0 until count) bytes[offset + i] = (value shr (8 * i)).toByte()
    }

    fun hex(b: ByteArray, max: Int = b.size): String =
        b.take(max).joinToString(" ") { "%02x".format(it.toInt() and 255) }
}
