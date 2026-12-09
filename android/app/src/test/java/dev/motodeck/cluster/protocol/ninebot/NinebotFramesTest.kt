// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 部分代码来自 CarWithin（xmz28，AGPL-3.0）：ProtocolTest.java、JpegProtocolTest.java、NinebotJpegHeartbeatTest.java
// （上游 4e2ebf2），抓包字节与期望值逐项保留，只改成 Kotlin。
package dev.motodeck.cluster.protocol.ninebot

import dev.motodeck.cluster.protocol.ninebot.NinebotJpegHeartbeat.State.LOST
import dev.motodeck.cluster.protocol.ninebot.NinebotJpegHeartbeat.State.READY
import dev.motodeck.cluster.protocol.ninebot.NinebotJpegHeartbeat.State.WAITING
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Random

class NinebotFramesTest {
    // ---- 5 / 7 寸 H.264（ProtocolTest）----

    @Test fun firstIdrHeaderMatchesCapture() {
        val nal = ByteArray(1500); nal[3] = 1; nal[4] = 0x27
        val p = ArrayList<ByteArray>()
        NinebotFrames.H264Packer().sendFrame(nal, 0, key = true, repeatKey = false) { p.add(it) }
        assertEquals(2, p.size)
        assertEquals(1400, p[0].size)
        assertEquals("90 20 00 00 00 00 00 00 00 00 00 00 00 00 00 01 00 11 00 04", NinebotFrames.hex(p[0], 20))
        assertEquals(0xA0, p[1][1].toInt() and 255)
        assertEquals(9, p[1][17].toInt())
        assertArrayEquals(nal, p[0].copyOfRange(20, p[0].size) + p[1].copyOfRange(20, p[1].size))
    }

    @Test fun timestampExtensionWrapsTenBitsNotAddition() {
        val p = ArrayList<ByteArray>()
        NinebotFrames.H264Packer().sendFrame(ByteArray(1), 1034, key = false, repeatKey = false) { p.add(it) }
        assertEquals("90 a0 00 00 00 00 04 0a 00 00 00 00 00 00 00 01 00 1a 0a 04", NinebotFrames.hex(p[0], 20))
    }

    @Test fun repeatedKeyframeUsesNewSequenceButSameData() {
        val p = ArrayList<ByteArray>()
        NinebotFrames.H264Packer().sendFrame(ByteArray(1381), 485, key = true, repeatKey = true) { p.add(it) }
        assertEquals(4, p.size)
        for (i in 0 until 4) assertEquals(i, p[i][3].toInt())
        assertArrayEquals(p[0].copyOfRange(4, 1400), p[2].copyOfRange(4, 1400))
    }

    @Test fun sequenceWrapsAt65536() {
        val n = NinebotFrames.H264Packer()
        val last = ArrayList<ByteArray>()
        for (i in 0 until 65537) n.sendFrame(ByteArray(1), i.toLong(), key = false, repeatKey = false) { p ->
            if ((p[2].toInt() and 255) == 0 && (p[3].toInt() and 255) == 0) last.add(p)
        }
        assertEquals(2, last.size)
        assertEquals(0, last[1][3].toInt())
    }

    @Test fun heartbeatBytesMatchCaptureAndReplyRequiresCorrectSourceId() {
        val p = NinebotFrames.heartbeat(1)
        assertEquals("85 cc 00 04 00 00 00 00 00 00 00 00 01 00 00 00 02 00 00 00", NinebotFrames.hex(p, 20))
        assertEquals(-1, NinebotFrames.heartbeatReply(p))
        p[7] = 1
        assertEquals(1, NinebotFrames.heartbeatReply(p))
        p[16] = 3
        assertEquals(-1, NinebotFrames.heartbeatReply(p))
        assertEquals(-1, NinebotFrames.heartbeatReply(ByteArray(0)))
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0xCB.toByte(), 0, 0), NinebotFrames.bye())
    }

    @Test fun sevenInchHeartbeatReplyAcceptsCapturedVariants() {
        val reply = NinebotFrames.heartbeat(7).copyOf(24)
        reply[3] = 5; reply[7] = 1
        assertEquals(7, NinebotFrames.heartbeatReply(reply))
        assertEquals(0L, NinebotFrames.kcpConversation(reply))
        reply[20] = 3
        assertEquals(3L, NinebotFrames.kcpConversation(reply))
        assertEquals(7, NinebotFrames.heartbeatReply(reply))
        reply[7] = 0
        assertEquals(-1, NinebotFrames.heartbeatReply(reply))
        reply[7] = 1; reply[3] = 4
        assertEquals(-1, NinebotFrames.heartbeatReply(reply))
        reply[3] = 5; reply[16] = 3
        assertEquals(-1, NinebotFrames.heartbeatReply(reply))
    }

    // ---- 7 寸 KCP（ProtocolTest）----

    @Test fun kcpPushHeaderMatchesSevenInchCapture() {
        val out = ArrayList<ByteArray>()
        val k = Kcp(3) { d, n -> out.add(d.copyOf(n)) }
        k.setNodelay(1, 10, 2, true)
        k.send(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        k.update(0)
        assertFalse(out.isEmpty())
        val p = out[0]
        assertArrayEquals(byteArrayOf(3, 0, 0, 0), p.copyOf(4)) // conv=3 小端
        assertEquals(81, p[4].toInt() and 255) // PUSH，抓包里的 0x51
        assertEquals(0, p[5].toInt()) // 单段消息 frg=0
        assertArrayEquals(ByteArray(4), p.copyOfRange(12, 16)) // sn=0
        assertEquals(0, p[16].toInt()); assertEquals(0, p[17].toInt()) // una=0
        assertEquals(4, (p[20].toInt() and 255) or ((p[21].toInt() and 255) shl 8)) // len=4 小端
        assertEquals(0x11, p[24].toInt() and 255); assertEquals(0x44, p[27].toInt() and 255)
    }

    @Test fun kcpFragmentsRtpAndRetriesUntilAcknowledged() {
        val out = ArrayList<ByteArray>()
        val k = Kcp(4) { d, n -> out.add(d.copyOf(n)) }
        k.setNodelay(1, 10, 2, true); k.setMtu(1400)
        val rtp = ByteArray(1400); rtp[0] = 0x90.toByte()
        k.send(rtp); k.update(0)
        assertEquals(2, out.size)
        assertEquals(1400, out[0].size); assertEquals(48, out[1].size)
        assertEquals(4, out[0][0].toInt()); assertEquals(1, out[0][5].toInt()); assertEquals(0, out[1][5].toInt())
        val first = out[0]
        val ack = ByteArray(24); ack[0] = 4; ack[4] = 82; ack[7] = 40; ack[12] = 1
        k.input(ack)
        assertEquals(1, k.waitSnd())
        k.update(300)
        assertTrue(out.size > 2)
        assertArrayEquals(first.copyOfRange(24, first.size), out.last().copyOfRange(24, out.last().size))
        ack[12] = 0; ack[16] = 2; k.input(ack)
        assertEquals(0, k.waitSnd())
    }

    @Test fun kcpAckClearsRetransmitQueue() {
        val k = Kcp(3) { _, _ -> }
        k.setNodelay(1, 10, 2, true)
        k.send(byteArrayOf(1, 2, 3, 4)); k.update(0)
        assertEquals(1, k.waitSnd())
        val ack = ByteArray(24); ack[0] = 3; ack[4] = 82; ack[16] = 1
        k.input(ack)
        assertEquals(0, k.waitSnd())
    }

    // ---- 4.3 寸 JPEG（JpegProtocolTest）----

    @Test fun captureHeaderAndReassemblyDoNotUseH264Flags() {
        val jpg = ByteArray(2805).also { Random(3).nextBytes(it) }
        jpg[0] = 255.toByte(); jpg[1] = 216.toByte(); jpg[2803] = 255.toByte(); jpg[2804] = 217.toByte()
        val ps = ArrayList<ByteArray>()
        NinebotFrames.JpegPacker(0x6d9c3fc3).sendFrame(jpg, 0xc464f246L) { ps.add(it) }
        assertEquals(3, ps.size)
        assertEquals(1420, ps[0].size)
        val expected = byteArrayOf(0x90.toByte(), 0x20, 0, 0, 0xc4.toByte(), 0x64, 0xf2.toByte(), 0x46, 0x6d, 0x9c.toByte(), 0x3f, 0xc3.toByte(), 0, 0, 0, 1, 0, 1, 0, 0)
        assertArrayEquals(expected, ps[0].copyOf(20))
        assertEquals(0xA0, ps[2][1].toInt() and 255)
        assertEquals(1, ps[2][17].toInt())
        val recovered = ByteArrayOutputStream()
        for (p in ps) recovered.write(p, 20, p.size - 20)
        assertArrayEquals(jpg, recovered.toByteArray())
    }

    @Test fun jpegHeartbeatMatchesCapturedMpvAndZeroCounterReply() {
        assertArrayEquals(
            byteArrayOf(0x85.toByte(), 0xCC.toByte(), 0, 3, 0, 0, 0, 1, 'm'.code.toByte(), 'p'.code.toByte(), 'v'.code.toByte(), 0, 0, 0, 0, 0),
            NinebotFrames.jpegHeartbeat(0),
        )
        val reply = byteArrayOf(0x85.toByte(), 0xCC.toByte(), 0, 4, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 2, 0, 0, 0)
        assertEquals(0, NinebotFrames.heartbeatReply(reply))
        assertEquals(0x78, NinebotFrames.jpegHeartbeat(0x12345678)[12].toInt() and 255)
    }

    @Test fun compoundByeContainsSenderAndCapturedReason() {
        val p = NinebotFrames.JpegPacker(0x12345678).bye(9, 0)
        assertEquals(72, p.size)
        assertEquals(200, p[1].toInt() and 255)
        assertEquals(203, p[29].toInt() and 255)
        assertEquals(10, p[31].toInt())
        assertArrayEquals(byteArrayOf(0x12, 0x34, 0x56, 0x78), p.copyOfRange(32, 36))
        assertEquals(21, p[36].toInt())
    }

    @Test fun brokenJpegRejected() {
        assertThrows(IllegalArgumentException::class.java) { NinebotFrames.JpegPacker(1).sendFrame(ByteArray(4), 0) {} }
    }

    @Test fun jpegSequenceWrapsAcrossFrames() {
        val packer = NinebotFrames.JpegPacker(1)
        val jpg = byteArrayOf(255.toByte(), 216.toByte(), 255.toByte(), 217.toByte())
        for (i in 0 until 65536) packer.sendFrame(jpg, i.toLong()) {}
        val last = ArrayList<ByteArray>()
        packer.sendFrame(jpg, 65536) { last.add(it) }
        assertEquals(0, last[0][2].toInt()); assertEquals(0, last[0][3].toInt())
    }

    // ---- 4.3 寸心跳状态（NinebotJpegHeartbeatTest）----

    @Test fun waitsForReplyToARecentProbeSentByThisSession() {
        val h = NinebotJpegHeartbeat()
        assertEquals(-1, h.receive(0, 999))
        h.sent(0, 1_000)
        assertEquals(-1, h.receive(-1, 1_025))
        assertEquals(-1, h.receive(1, 1_050))
        assertEquals(WAITING, h.state(1_050))
        assertEquals(75, h.receive(0, 1_075))
        assertEquals(READY, h.state(1_075))
    }

    @Test fun expiredProbeCannotStartAWaitingSession() {
        val h = NinebotJpegHeartbeat()
        h.sent(0, 0)
        assertEquals(-1, h.receive(0, 4_000))
        assertEquals(WAITING, h.state(4_000))
        h.sent(1, 4_000)
        assertEquals(25, h.receive(1, 4_025))
        assertEquals(READY, h.state(4_025))
    }

    @Test fun onlyNewerConfirmedProbeExtendsSession() {
        val h = NinebotJpegHeartbeat()
        h.sent(0, 0)
        assertEquals(20, h.receive(0, 20))
        h.sent(1, 1_000)
        h.sent(2, 2_000)
        assertEquals(20, h.receive(2, 2_020))
        assertEquals(-1, h.receive(1, 2_030))
        assertEquals(-1, h.receive(2, 5_990))
        assertEquals(READY, h.state(5_999))
        h.sent(3, 5_999)
        assertEquals(-1, h.receive(3, 6_000))
        assertEquals(LOST, h.state(6_000))

        val restarted = NinebotJpegHeartbeat()
        assertEquals(-1, restarted.receive(3, 6_010))
        assertEquals(WAITING, restarted.state(6_010))
    }
}
