// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：TailingProtocol.java（上游 4e2ebf2 + #271~#280），
// 帧格式与校验规则逐字保留，仅改写为 Kotlin。
package dev.motodeck.cluster.protocol.pxc

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PXC 的两种帧（均为小端）：
 * - 控制帧（10922 等控制通道）：`[command:4][size:4][command^size:4][id:4][payload]`，size 含 16 字节头。
 * - 配套帧（10921 媒体、10920 拉帧）：`[command:2][size:2][token:4][payload]`，size 不含头。
 */
object PxcFraming {
    class Message(val command: Int, val id: Int, val payload: ByteArray)
    class Auxiliary(val command: Int, val token: Int, val payload: ByteArray)

    const val MAX_AUXILIARY = 8192
    const val MAX_CONTROL = 65536

    fun message(command: Int, id: Int = 0, json: String? = null): ByteArray =
        messageBytes(command, id, json?.toByteArray(Charsets.UTF_8) ?: ByteArray(0))

    fun messageBytes(command: Int, id: Int, payload: ByteArray?): ByteArray {
        val body = payload ?: ByteArray(0)
        val size = 16 + body.size
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(size).putInt(command xor size).putInt(id).put(body).array()
    }

    /** @param allowInstrumentTag 亿连 / 极核仪表会在第 4 个字段填请求 id，台铃必须为 0。 */
    @Throws(IOException::class)
    fun read(input: InputStream, allowInstrumentTag: Boolean = false): Message {
        val b = ByteBuffer.wrap(exact(input, 16)).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.int
        val size = b.int
        val check = b.int
        val reserved = b.int
        if (size < 16 || size > MAX_CONTROL || check != (command xor size) || (!allowInstrumentTag && reserved != 0))
            throw IOException("PXC 控制帧格式不匹配，命令 0x" + Integer.toHexString(command))
        return Message(command, reserved, exact(input, size - 16))
    }

    fun auxiliary(command: Int, token: Int, payload: ByteArray?): ByteArray {
        val size = payload?.size ?: 0
        require(size <= MAX_AUXILIARY) { "配套帧过长" }
        val b = ByteBuffer.allocate(8 + size).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(command.toShort()).putShort(size.toShort()).putInt(token)
        if (size > 0) b.put(payload!!)
        return b.array()
    }

    @Throws(IOException::class)
    fun readAuxiliary(input: InputStream): Auxiliary {
        val b = ByteBuffer.wrap(exact(input, 8)).order(ByteOrder.LITTLE_ENDIAN)
        val command = b.short.toInt() and 0xFFFF
        val size = b.short.toInt() and 0xFFFF
        val token = b.int
        if (size > MAX_AUXILIARY) throw IOException("PXC 配套帧超出支持长度")
        return Auxiliary(command, token, exact(input, size))
    }

    @Throws(IOException::class)
    fun exact(input: InputStream, size: Int): ByteArray {
        val b = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val n = input.read(b, offset, size - offset)
            if (n < 0) throw EOFException("PXC 连接已关闭")
            offset += n
        }
        return b
    }
}
