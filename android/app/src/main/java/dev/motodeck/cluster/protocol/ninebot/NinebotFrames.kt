// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：NinebotProtocol.java、NinebotJpegProtocol.java、NinebotJpegHeartbeat.java
// （上游 4e2ebf2 + #271~#280，CarWithin 注明来自其维护者的 Ninebot Pro）。字节逐项保留，只改成 Kotlin。
package dev.motodeck.cluster.protocol.ninebot

/**
 * 九号仪表的 UDP 报文（按实车抓包，不是标准 RFC 6184 / 2435）。
 * - 视频端口：20 字节类 RTP 头 + 一段画面；H.264 每段 1380 字节、JPEG 每段 1400 字节；
 * - 控制端口：类 RTCP 心跳，仪表按同一计数回应。
 * 多字节字段大端，心跳计数是小端。
 */
object NinebotFrames {
    const val HEADER = 20
    const val H264_CHUNK = 1380
    const val JPEG_CHUNK = 1400

    fun interface Sink { fun send(packet: ByteArray) }

    /** H.264：整帧 Annex-B 切段，第 17 字节标关键帧 / 首段 / 末段，第 18~19 字节是 10 位时间戳扩展。 */
    class H264Packer {
        var sequence = 0
            private set

        fun sendFrame(annexB: ByteArray, timestampMs: Long, key: Boolean, repeatKey: Boolean, sink: Sink) {
            if (annexB.isEmpty()) return
            repeat(if (key && repeatKey) 2 else 1) {
                var off = 0
                while (off < annexB.size) {
                    val size = minOf(H264_CHUNK, annexB.size - off)
                    val first = off == 0
                    val last = off + size == annexB.size
                    val p = ByteArray(HEADER + size)
                    p[0] = 0x90.toByte()
                    p[1] = (0x20 or (if (last) 0x80 else 0)).toByte()
                    put16(p, 2, sequence++ and 0xFFFF)
                    put32(p, 4, timestampMs)
                    p[15] = 1
                    p[17] = ((if (key) 1 else 2) or (if (first) 0x10 else 0) or (if (last) 8 else 0)).toByte()
                    val ext = (timestampMs.toInt() and 0x3FF) or 0x400
                    p[18] = ext.toByte()
                    p[19] = (ext shr 8).toByte()
                    System.arraycopy(annexB, off, p, HEADER, size)
                    sink.send(p)
                    off += size
                }
            }
        }
    }

    /** 4.3 寸 JPEG：整张 JPEG 切段，头里带 SSRC；收发计数用于结束时的 SR。 */
    class JpegPacker(private val ssrc: Int) {
        private var sequence = 0
        private var packets = 0L
        private var octets = 0L

        fun sendFrame(jpeg: ByteArray, timestamp: Long, sink: Sink) {
            require(
                jpeg.size >= 4 && jpeg[0] == 0xFF.toByte() && jpeg[1] == 0xD8.toByte() &&
                    jpeg[jpeg.size - 2] == 0xFF.toByte() && jpeg[jpeg.size - 1] == 0xD9.toByte(),
            ) { "JPEG首尾标记不完整" }
            var off = 0
            while (off < jpeg.size) {
                val n = minOf(JPEG_CHUNK, jpeg.size - off)
                val p = ByteArray(HEADER + n)
                p[0] = 0x90.toByte()
                p[1] = (0x20 or (if (off + n == jpeg.size) 0x80 else 0)).toByte()
                put16(p, 2, sequence++ and 0xFFFF)
                put32(p, 4, timestamp)
                put32(p, 8, ssrc.toLong() and 0xFFFFFFFFL)
                p[15] = 1
                p[17] = 1
                System.arraycopy(jpeg, off, p, HEADER, n)
                sink.send(p)
                packets++
                octets += n
                off += n
            }
        }

        /** SR + BYE 复合包，原因沿用抓包里的 jlibrtp 字样；SR 带本端真实的包数和字节数。 */
        fun bye(timestamp: Long, unixMillis: Long): ByteArray {
            val reason = "jlibrtp says bye bye!".toByteArray(Charsets.US_ASCII)
            val byeLength = 44 // 抓到的 jlibrtp BYE 多留了补零空间
            val p = ByteArray(28 + byeLength)
            p[0] = 0x80.toByte(); p[1] = 200.toByte(); p[3] = 6
            put32(p, 4, ssrc.toLong() and 0xFFFFFFFFL)
            put32(p, 8, unixMillis / 1000 + 2208988800L)
            put32(p, 12, (unixMillis % 1000) * 0x100000000L / 1000)
            put32(p, 16, timestamp)
            put32(p, 20, packets)
            put32(p, 24, octets)
            p[28] = 0x81.toByte(); p[29] = 203.toByte()
            put16(p, 30, byeLength / 4 - 1)
            put32(p, 32, ssrc.toLong() and 0xFFFFFFFFL)
            p[36] = reason.size.toByte()
            System.arraycopy(reason, 0, p, 37, reason.size)
            return p
        }
    }

    /** 5 / 7 寸心跳（20 字节）。 */
    fun heartbeat(counter: Int): ByteArray {
        val p = ByteArray(20)
        p[0] = 0x85.toByte(); p[1] = 0xCC.toByte(); p[3] = 4
        for (i in 0 until 4) p[12 + i] = (counter ushr (8 * i)).toByte()
        p[16] = 2
        return p
    }

    /** 4.3 寸心跳（16 字节，带 `mpv`）。 */
    fun jpegHeartbeat(counter: Int): ByteArray {
        val p = ByteArray(16)
        p[0] = 0x85.toByte(); p[1] = 0xCC.toByte(); p[3] = 3; p[7] = 1
        p[8] = 'm'.code.toByte(); p[9] = 'p'.code.toByte(); p[10] = 'v'.code.toByte()
        for (i in 0 until 4) p[12 + i] = (counter ushr (i * 8)).toByte()
        return p
    }

    fun bye() = byteArrayOf(0x80.toByte(), 0xCB.toByte(), 0, 0)

    /** 只认完整的仪表心跳回应（20 字节，或 7 寸带会话号的 24 字节），返回计数；不是则 -1。 */
    fun heartbeatReply(p: ByteArray): Int {
        if ((p.size != 20 && p.size != 24) || (p[0].toInt() and 255) != 0x85 || (p[1].toInt() and 255) != 0xCC ||
            p[2].toInt() != 0 || p[3].toInt() != (if (p.size == 24) 5 else 4) ||
            p[4].toInt() != 0 || p[5].toInt() != 0 || p[6].toInt() != 0 || p[7].toInt() != 1 ||
            p[8].toInt() != 0 || p[9].toInt() != 0 || p[10].toInt() != 0 || p[11].toInt() != 0 ||
            p[16].toInt() != 2 || p[17].toInt() != 0 || p[18].toInt() != 0 || p[19].toInt() != 0
        ) return -1
        return (p[12].toInt() and 255) or ((p[13].toInt() and 255) shl 8) or ((p[14].toInt() and 255) shl 16) or ((p[15].toInt() and 255) shl 24)
    }

    /** 7 寸心跳回应第 20~23 字节（小端）是 KCP 会话号。 */
    fun kcpConversation(reply: ByteArray): Long {
        require(reply.size == 24 && heartbeatReply(reply) >= 0) { "七寸心跳格式无效" }
        return (reply[20].toLong() and 255) or ((reply[21].toLong() and 255) shl 8) or
            ((reply[22].toLong() and 255) shl 16) or ((reply[23].toLong() and 255) shl 24)
    }

    internal fun put16(p: ByteArray, i: Int, n: Int) { p[i] = (n ushr 8).toByte(); p[i + 1] = n.toByte() }
    internal fun put32(p: ByteArray, i: Int, n: Long) { for (k in 0 until 4) p[i + k] = (n ushr (24 - k * 8)).toByte() }

    fun hex(p: ByteArray, max: Int) = p.take(minOf(max, p.size)).joinToString(" ") { "%02x".format(it.toInt() and 255) }
}

/**
 * 4.3 寸的心跳状态：发出的探测在 4 秒内收到回应才算仪表在线；只认比上次确认更新的探测；
 * 已在线后 4 秒没有新确认就算掉线。时间由调用方传入。
 */
class NinebotJpegHeartbeat {
    enum class State { WAITING, READY, LOST }

    private val pending = LinkedHashMap<Int, Long>()
    private var lastConfirmedProbe = -1L

    fun sent(counter: Int, now: Long) {
        pending.values.removeIf { sentAt -> now - sentAt >= TIMEOUT_MS }
        pending[counter] = now
    }

    /** 返回往返毫秒；不是本会话近期发出的探测返回 -1。 */
    fun receive(counter: Int, now: Long): Long {
        if (counter == -1 || state(now) == State.LOST) return -1
        val sentAt = pending.remove(counter) ?: return -1
        if (sentAt <= lastConfirmedProbe || now - sentAt >= TIMEOUT_MS) return -1
        lastConfirmedProbe = sentAt
        return now - sentAt
    }

    fun state(now: Long): State = when {
        lastConfirmedProbe < 0 -> State.WAITING
        now - lastConfirmedProbe < TIMEOUT_MS -> State.READY
        else -> State.LOST
    }

    private companion object { const val TIMEOUT_MS = 4_000L }
}
