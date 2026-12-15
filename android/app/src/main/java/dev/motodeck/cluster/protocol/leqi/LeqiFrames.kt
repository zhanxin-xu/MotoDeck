// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.leqi

import dev.motodeck.cluster.protocol.kovetcp.KoveTcpFrames
import dev.motodeck.cluster.video.Avc
import java.io.IOException

/**
 * 乐骑机车（尔雅方案）的报文。报文头、尺寸报文、`OK` 能力报告与凯越 TCP 完全相同，直接用 [KoveTcpFrames]；
 * 这里只放乐骑机车 2.0.7 做法不同的部分（对照见 docs/vehicles/leqi.md）。
 */
object LeqiFrames {
    /** 仪表提供这个蓝牙特征时，手机先连控制口 11113。 */
    const val FEATURE_CONTROL = "aaa9"
    /** 仪表提供这个蓝牙特征时，视频口走 TCP，否则走 UDP。 */
    const val FEATURE_TCP_VIDEO = "aaaa"

    /** 仪表回包固定 13 字节：`OK` + 11 字节能力报告。 */
    const val REPLY = 2 + KoveTcpFrames.OK_BODY
    /** 一个 UDP 报文最多带多少字节（IPv4 上限）。 */
    const val MAX_DATAGRAM = 65_507
    /** 乐骑机车收 UDP 回包的缓冲区大小。 */
    const val UDP_RECEIVE = 1472

    /** 传输方式由仪表的蓝牙特征决定，四种组合。 */
    data class Transport(val control: Boolean, val tcpVideo: Boolean) {
        val label get() = (if (control) "控制口 + " else "") + (if (tcpVideo) "TCP 视频" else "UDP 视频")

        companion object {
            fun of(features: Set<String>) = Transport(FEATURE_CONTROL in features, FEATURE_TCP_VIDEO in features)
        }
    }

    /**
     * 开始投屏报文里的两个数：手机屏幕（像素）先把超过 [max] 的宽缩到 [max]、高按比例缩小，再看高，
     * 最后发（短边、长边）。缩出来的边取偶数。
     */
    fun startDimensions(width: Int, height: Int, max: Int = 2560): Pair<Int, Int> {
        var w = width
        var h = height
        if (w > max) {
            h = even((h / (w / max.toFloat())).toInt())
            w = max
        }
        if (h > max) {
            w = even((w / (h / max.toFloat())).toInt())
            h = max
        }
        return minOf(w, h) to maxOf(w, h)
    }

    private fun even(v: Int) = if (v % 2 != 0) v - 1 else v

    /** 仪表上报的尺寸是奇数时加一。 */
    fun roundUpEven(v: Int) = if (v % 2 != 0) v + 1 else v

    fun start(width: Int, height: Int): ByteArray {
        val (short, long) = startDimensions(width, height)
        return KoveTcpFrames.dimensions(KoveTcpFrames.CMD_START, short, long)
    }

    /** 尺寸报文 0x06：手机屏幕的高、宽（像素，不缩放）。 */
    fun size(width: Int, height: Int): ByteArray = KoveTcpFrames.dimensions(KoveTcpFrames.CMD_SIZE, height, width)

    /** 视频报文：载荷 = 毫秒时间戳（小端 32 位）+ 一段 Annex-B。 */
    fun video(annexB: ByteArray, milliseconds: Long): ByteArray =
        KoveTcpFrames.packet(KoveTcpFrames.CMD_VIDEO, 4 + annexB.size).putInt(milliseconds.toInt()).put(annexB).array()

    /**
     * 一帧拆成几个报文：开头的 SPS、PPS 各自单独一个（乐骑机车把编码器的配置数据分两包发），剩下的整帧一个。
     */
    fun split(annexB: ByteArray): List<ByteArray> {
        if (annexB.isEmpty() || Avc.startLength(annexB, 0) == 0) throw IOException("H.264 帧格式无效")
        val out = ArrayList<ByteArray>(3)
        var cursor = 0
        while (cursor < annexB.size) {
            val header = cursor + Avc.startLength(annexB, cursor)
            if (header >= annexB.size) break
            val type = annexB[header].toInt() and 31
            if (type != 7 && type != 8) break
            var end = header + 1
            while (end < annexB.size && Avc.startLength(annexB, end) == 0) end++
            out += annexB.copyOfRange(cursor, end)
            cursor = end
        }
        if (cursor < annexB.size) out += annexB.copyOfRange(cursor, annexB.size)
        return out
    }

    /** 回包是不是 `OK` 能力报告。 */
    fun isOk(reply: ByteArray, length: Int = reply.size) =
        length >= REPLY && reply[0] == 'O'.code.toByte() && reply[1] == 'K'.code.toByte()

    /** 解析 `OK` 后面的能力报告；四个尺寸奇数加一。 */
    fun capability(reply: ByteArray): KoveTcpFrames.Capability {
        val c = KoveTcpFrames.Capability.parse(reply.copyOfRange(2, REPLY))
        return c.copy(a = roundUpEven(c.a), b = roundUpEven(c.b), c = roundUpEven(c.c), d = roundUpEven(c.d))
    }
}
