// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：TailingConnection.easyConnCaptureReply()、
// zontes150DCaptureReply()、easyConnTimeSyncReply()（上游 4e2ebf2 + #271~#280）。字节布局逐项保留；
// 改动：按车型的判断换成 PxcVariant 参数，时间由调用方传入便于测试。
package dev.motodeck.cluster.protocol.pxc

import dev.motodeck.cluster.protocol.pxc.PxcVariant.MediaGeometry
import dev.motodeck.cluster.protocol.pxc.PxcVariant.MediaReplyLength
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** PXC 里不依赖连接状态的回包，抽成纯函数便于单元测试。 */
object PxcReplies {
    /**
     * 媒体协商（配套帧 `0x10`）回包：encoder、对齐后的宽高、请求第 30 字节。
     * 请求前 4 字节是小端宽高，第 8~11 字节是仪表想要的 encoder（没有时视为 2，0 也视为 2）。
     */
    fun mediaConfig(payload: ByteArray, encoder: Int?, length: MediaReplyLength, geometry: MediaGeometry): ByteArray {
        if (payload.size < 4) throw IOException("媒体配置过短")
        val data = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val width = data.short.toInt() and 0xFFFF
        val height = data.short.toInt() and 0xFFFF
        val valid = when (geometry) {
            MediaGeometry.EVEN_UP_TO_1080 -> width in 240..1920 && height in 240..1080
            MediaGeometry.ALIGN16_PIXEL_LIMIT -> width in 240..1920 && height in 240..1920 && width.toLong() * height <= 1920L * 1080L
        }
        if (!valid) throw IOException("仪表报的画面尺寸无效：${width}×$height")
        val (w, h) = when (geometry) {
            MediaGeometry.EVEN_UP_TO_1080 -> (width and 1.inv()) to ((height + 1) and 1.inv())
            MediaGeometry.ALIGN16_PIXEL_LIMIT -> (width and 15.inv()) to (height and 15.inv())
        }
        val requested = if (payload.size >= 12) data.getInt(8) else 2
        val reply = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(encoder ?: if (requested == 0) 2 else requested)
            .putShort(w.toShort()).putShort(h.toShort())
            .put(if (payload.size >= 30) payload[29] else 0).array()
        return when (length) {
            MediaReplyLength.NINE -> reply
            MediaReplyLength.NINE_IF_SET -> if (reply[8].toInt() == 0) reply.copyOf(8) else reply
            MediaReplyLength.EIGHT -> reply.copyOf(8)
        }
    }

    /** 媒体协商请求第 32 字节起是 Base64 的签名 HUID（后面可能补了 0），必须与 [signed] 一致。 */
    fun checkIdentityEcho(payload: ByteArray, signed: ByteArray?) {
        if (payload.size <= 32 || signed == null) throw IOException("媒体协商里的身份回显不匹配")
        var end = payload.size
        while (end > 32 && payload[end - 1].toInt() == 0) end--
        val echo = try {
            Base64.getDecoder().decode(payload.copyOfRange(32, end))
        } catch (e: IllegalArgumentException) {
            throw IOException("媒体协商里的身份回显格式无效", e)
        }
        if (!MessageDigest.isEqual(echo, signed)) throw IOException("媒体协商里的身份回显不匹配")
    }

    /**
     * `0x10600` 二进制时间同步回包，至少 45 字节：前 16 字节头（请求不足 16 字节时填 -2,0,1,0），
     * 第 16 字节起 29 字节时间文本 `yyyy-MM-dd HH:mm:ss.SSS000000`。
     * 仪表带来的时间不是 1970 年前后（没校时）就原样回显，否则填手机当前时间。
     */
    fun binaryTimeSync(payload: ByteArray?, nowMs: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault()): ByteArray {
        val length = maxOf(45, payload?.size ?: 0)
        val out = ByteArray(length)
        if (payload != null && payload.isNotEmpty()) payload.copyInto(out, 0, 0, minOf(payload.size, length))
        if (payload == null || payload.size < 16) {
            ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putInt(-2).putInt(0).putInt(1).putInt(0)
        }
        val stamp = if (payload != null && payload.size >= 16) {
            String(payload, 16, minOf(payload.size, 45) - 16, Charsets.UTF_8).replace("\u0000", "").trim()
        } else ""
        val year = stamp.take(4).takeIf { it.length == 4 }?.toIntOrNull() ?: 0
        val echo = payload != null && payload.size >= 16 && stamp.isNotEmpty() && (year < 1969 || year > 1971)
        if (!echo) {
            val text = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).apply { timeZone = zone }.format(Date(nowMs)) + "000000"
            val bytes = text.toByteArray(Charsets.UTF_8)
            bytes.copyInto(out, 16, 0, minOf(29, bytes.size))
        }
        return out
    }
}
