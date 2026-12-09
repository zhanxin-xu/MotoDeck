// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：Avc.java（上游 4e2ebf2 + #271~#280），改写为 Kotlin。
package dev.motodeck.cluster.video

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** H.264 码流小工具：统一成 Annex-B、查 NAL 类型、拼接。 */
object Avc {
    /** 编码器输出可能是 Annex-B，也可能是 4 字节长度前缀的 AVC；其他封装直接拒绝。 */
    fun annexB(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        if (startLength(bytes, 0) > 0) return bytes.clone()
        val out = ByteArrayOutputStream()
        var at = 0
        while (at < bytes.size) {
            require(bytes.size - at >= 4) { "H.264 长度前缀不完整" }
            val size = ((bytes[at].toLong() and 255) shl 24) or ((bytes[at + 1].toLong() and 255) shl 16) or
                ((bytes[at + 2].toLong() and 255) shl 8) or (bytes[at + 3].toLong() and 255)
            at += 4
            require(size > 0 && size <= bytes.size - at) { "未知 H.264 封装" }
            out.write(byteArrayOf(0, 0, 0, 1), 0, 4)
            out.write(bytes, at, size.toInt())
            at += size.toInt()
        }
        return out.toByteArray()
    }

    fun bytes(b: ByteBuffer): ByteArray {
        val c = b.duplicate()
        return ByteArray(c.remaining()).also { c.get(it) }
    }

    fun hasNal(b: ByteArray, type: Int): Boolean {
        for (i in 0 until b.size - 3) {
            val n = startLength(b, i)
            if (n > 0 && i + n < b.size && (b[i + n].toInt() and 31) == type) return true
        }
        return false
    }

    fun join(a: ByteArray, b: ByteArray): ByteArray = a + b

    /** 起始码长度：`00 00 01` 返回 3，`00 00 00 01` 返回 4，否则 0。 */
    fun startLength(b: ByteArray, i: Int): Int {
        if (i + 2 < b.size && b[i].toInt() == 0 && b[i + 1].toInt() == 0) {
            if (b[i + 2].toInt() == 1) return 3
            if (i + 3 < b.size && b[i + 2].toInt() == 0 && b[i + 3].toInt() == 1) return 4
        }
        return 0
    }
}
