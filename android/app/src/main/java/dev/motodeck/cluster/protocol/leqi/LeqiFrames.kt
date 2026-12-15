// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.leqi

import dev.motodeck.cluster.protocol.ClusterProtocol

import dev.motodeck.cluster.protocol.kovetcp.KoveTcpFrames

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
     * 积压时判断一个待发报文能不能放行：从某个 0 字节起，往后第 13~15 字节是 `00 00 01`、紧接着的 NAL 类型是 5（IDR）。
     * 视频报文里这正好落在「时间戳之后的第一个起始码」上；判断会越界的位置当作不是。
     */
    fun carriesIdr(packet: ByteArray): Boolean {
        for (i in 0 until packet.size - 15) {
            if (packet[i] != ZERO || packet[i + 13] != ZERO || packet[i + 14] != ZERO || packet[i + 15] != ONE) continue
            // 起始码正好在报文末尾时，乐骑机车会读到报文之外而出错
            if (i + 16 >= packet.size) throw ClusterProtocol.Fatal("报文以起始码结尾，无法判断是否关键帧")
            if ((packet[i + 16].toInt() and 31) == 5) return true
        }
        return false
    }

    private const val ZERO: Byte = 0
    private const val ONE: Byte = 1

    /** 回包是不是 `OK` 开头（长度不足 13 字节的也算，由调用方处理）。 */
    fun isOk(reply: ByteArray, length: Int = reply.size) =
        length >= 2 && reply[0] == 'O'.code.toByte() && reply[1] == 'K'.code.toByte()

    /**
     * 解析 13 字节的 `OK` 能力报告：四个尺寸是无符号 16 位小端，奇数加一；帧率是有符号的 1 个字节；最后是码率。
     */
    fun capability(reply: ByteArray): KoveTcpFrames.Capability {
        require(reply.size >= REPLY)
        fun u16(i: Int) = (reply[i].toInt() and 255) or ((reply[i + 1].toInt() and 255) shl 8)
        return KoveTcpFrames.Capability(
            roundUpEven(u16(2)), roundUpEven(u16(4)), roundUpEven(u16(6)), roundUpEven(u16(8)),
            reply[10].toInt(), u16(11),
        )
    }
}
