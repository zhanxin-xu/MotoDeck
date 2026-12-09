// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.ninebot

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.Random
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 九号的假仪表：在回环上收手机发的 UDP，按 CarWithin `MirrorSession` 九号分支的时序核对报文。
 * 本地端口和仪表端口错开（回环上不能两边都绑 5012）。没有实车，这是这几款车唯一的验证。
 */
class NinebotLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val size = ClusterProtocol.VideoSize(848, 480)

    private fun params(mode: NinebotParams.Mode, base: Int) = NinebotParams(
        mode, videoPort = base + 12, controlPort = base + 13, remoteVideoPort = base + 112, remoteControlPort = base + 113,
    )

    private fun route(remote: Inet4Address? = loopback) = ClusterRoute("lo0", loopback, remote, "测试")

    /** 假仪表的两个端口；回包发到手机的本地端口。 */
    private inner class Dash(val p: NinebotParams) : AutoCloseable {
        val video = DatagramSocket(InetSocketAddress(loopback, p.remoteVideoPort)).apply { soTimeout = 3000 }
        val control = DatagramSocket(InetSocketAddress(loopback, p.remoteControlPort)).apply { soTimeout = 3000 }
        fun receive(s: DatagramSocket): ByteArray = DatagramPacket(ByteArray(2048), 2048).let { s.receive(it); it.data.copyOf(it.length) }
        fun replyControl(bytes: ByteArray) = control.send(DatagramPacket(bytes, bytes.size, InetSocketAddress(loopback, p.controlPort)))
        fun replyVideo(bytes: ByteArray, n: Int = bytes.size) = video.send(DatagramPacket(bytes, n, InetSocketAddress(loopback, p.videoPort)))
        /** 跳过心跳，等某种控制报文。 */
        fun awaitControl(predicate: (ByteArray) -> Boolean): ByteArray {
            while (true) receive(control).let { if (predicate(it)) return it }
        }
        override fun close() { video.close(); control.close() }
    }

    private fun idr(length: Int) = ByteArray(length).also { Random(1).nextBytes(it); it[0] = 0; it[1] = 0; it[2] = 0; it[3] = 1; it[4] = 0x65 }

    private fun reply(counter: Int, conversation: Long? = null): ByteArray {
        val r = NinebotFrames.heartbeat(counter).copyOf(if (conversation != null) 24 else 20)
        r[7] = 1
        if (conversation != null) {
            r[3] = 5
            for (i in 0 until 4) r[20 + i] = (conversation ushr (8 * i)).toByte()
        }
        return r
    }

    private fun <T> background(block: () -> T) = FutureTask(block).also { Thread(it, "ninebot-test").start() }

    @Test fun fiveInchPushesRtpWithoutHandshakeThenHeartbeatsAndSaysBye() {
        val p = params(NinebotParams.Mode.H264_RTP, 53_000)
        Dash(p).use { dash ->
            val session = NinebotSession(route(), p, size, {})
            // 5 寸没有握手：start 立刻返回
            assertEquals(size, session.start())
            val frame = idr(1500)
            session.sendFrame(frame)
            val a = dash.receive(dash.video)
            val b = dash.receive(dash.video)
            assertEquals("90 20 00 00 00 00 00 00 00 00 00 00 00 00 00 01 00 11", NinebotFrames.hex(a, 18))
            assertEquals(0x09, b[17].toInt())
            assertArrayEquals(frame, a.copyOfRange(20, a.size) + b.copyOfRange(20, b.size))
            // 第一个心跳在 1 秒后，计数从 1 开始
            assertArrayEquals(NinebotFrames.heartbeat(1), dash.receive(dash.control))
            dash.replyControl(reply(1))
            session.close()
            assertArrayEquals(NinebotFrames.bye(), dash.awaitControl { it.size == 4 })
        }
    }

    @Test fun sevenInchNegotiatesKcpAndDeliversRtpPacketsReliably() {
        val p = params(NinebotParams.Mode.H264_KCP, 53_200)
        Dash(p).use { dash ->
            val session = NinebotSession(route(), p, size, {})
            val started = background { session.start() }
            assertArrayEquals(NinebotFrames.heartbeat(0), dash.receive(dash.control))
            assertArrayEquals(NinebotFrames.bye(), dash.receive(dash.control))
            dash.replyControl(reply(0, conversation = 3))
            assertEquals(size, started.get(3, TimeUnit.SECONDS))

            val frame = idr(3000)
            session.sendFrame(frame)
            // 仪表端：同一会话号的 KCP，收段、回确认、拼出手机送进 KCP 的每个报文
            val expected = ArrayList<ByteArray>()
            NinebotFrames.H264Packer().sendFrame(frame, 0, key = true, repeatKey = false) { expected.add(it) }
            val peer = Kcp(3) { d, n -> dash.replyVideo(d, n) }
            peer.setNodelay(1, 10, 2, true)
            peer.setMtu(1400)
            val got = ArrayList<ByteArray>()
            dash.video.soTimeout = 20
            val deadline = System.currentTimeMillis() + 3000
            while (got.size < expected.size && System.currentTimeMillis() < deadline) {
                try { peer.input(dash.receive(dash.video)) } catch (_: SocketTimeoutException) {}
                peer.update(System.currentTimeMillis())
                while (true) got.add(peer.recv() ?: break)
            }
            assertEquals(expected.size, got.size)
            for (i in expected.indices) assertArrayEquals(expected[i], got[i])
            session.close()
            assertArrayEquals(NinebotFrames.bye(), dash.awaitControl { it.size == 4 })
        }
    }

    @Test fun sevenInchFailsWhenTheDashboardNeverNegotiates() {
        val p = params(NinebotParams.Mode.H264_KCP, 53_300).copy(kcpNegotiateMs = 300)
        Dash(p).use {
            val e = assertThrows(SocketTimeoutException::class.java) { NinebotSession(route(), p, size, {}).start() }
            assertTrue(e.message!!.contains("KCP"))
        }
    }

    @Test fun fourInchWaitsForAValidHeartbeatReplyBeforeSendingJpeg() {
        val p = params(NinebotParams.Mode.JPEG_RTP, 53_400)
        Dash(p).use { dash ->
            val session = NinebotSession(route(), p, ClusterProtocol.VideoSize(480, 272), {}, random = Random(7))
            val started = background { session.start() }
            // 第一个心跳立即发出，计数 0，带 mpv
            assertArrayEquals(NinebotFrames.jpegHeartbeat(0), dash.receive(dash.control))
            assertTrue("没回应前不能算就绪", !started.isDone)
            dash.replyControl(reply(5)) // 不是本会话发过的探测，不算
            Thread.sleep(150)
            assertTrue(!started.isDone)
            dash.replyControl(reply(0))
            started.get(3, TimeUnit.SECONDS)

            val jpg = ByteArray(3000).also { Random(3).nextBytes(it) }
            jpg[0] = 0xFF.toByte(); jpg[1] = 0xD8.toByte(); jpg[2998] = 0xFF.toByte(); jpg[2999] = 0xD9.toByte()
            session.sendFrame(jpg)
            val recovered = ByteArrayOutputStream()
            val packets = (0 until 3).map { dash.receive(dash.video) }
            val ssrc = packets[0].copyOfRange(8, 12)
            for (pk in packets) {
                assertArrayEquals("每段都带同一个 SSRC", ssrc, pk.copyOfRange(8, 12))
                assertEquals(1, pk[17].toInt())
                recovered.write(pk, 20, pk.size - 20)
            }
            assertArrayEquals(jpg, recovered.toByteArray())
            session.close()
            val bye = dash.awaitControl { it.size == 72 }
            assertEquals(200, bye[1].toInt() and 255)
            assertArrayEquals(ssrc, bye.copyOfRange(4, 8))
        }
    }

    @Test fun fourInchGivesUpWhenTheDashboardNeverAnswers() {
        val p = params(NinebotParams.Mode.JPEG_RTP, 53_500).copy(readyTimeoutMs = 400)
        Dash(p).use {
            assertThrows(SocketTimeoutException::class.java) { NinebotSession(route(), p, size, {}).start() }
        }
    }

    @Test fun cancelEndsTheWaitPromptly() {
        val p = params(NinebotParams.Mode.JPEG_RTP, 53_600)
        Dash(p).use { dash ->
            val session = NinebotSession(route(), p, size, {})
            val started = background { session.start() }
            dash.receive(dash.control)
            val began = System.nanoTime()
            session.cancel()
            assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
            assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(2))
        }
    }

    /** 仪表端口没人收：5 寸握手照样成功（上游也没有握手），但随后发送 / 心跳收到端口不可达，会话失败而不是一直推。 */
    @Test fun fiveInchFailsWhenNothingListens() {
        val p = params(NinebotParams.Mode.H264_RTP, 53_800)
        val session = NinebotSession(route(), p, size, {})
        session.start()
        val deadline = System.currentTimeMillis() + 4000
        val error = assertThrows(IOException::class.java) {
            while (System.currentTimeMillis() < deadline) { session.sendFrame(idr(100)); Thread.sleep(50) }
        }
        assertTrue(error.message, error is java.net.PortUnreachableException || error.message!!.contains("不可达"))
        session.close()
    }

    /** 4.3 寸：端口不可达算暂时性错误（上游如此），继续等到回应超时。 */
    @Test fun fourInchKeepsWaitingWhenNothingListens() {
        val p = params(NinebotParams.Mode.JPEG_RTP, 53_900).copy(readyTimeoutMs = 1200)
        val began = System.nanoTime()
        assertThrows(SocketTimeoutException::class.java) { NinebotSession(route(), p, size, {}).start() }
        assertTrue("应等满超时", System.nanoTime() - began >= TimeUnit.MILLISECONDS.toNanos(1100))
    }

    @Test fun needsTheDashboardAddress() {
        val p = params(NinebotParams.Mode.H264_RTP, 53_700)
        val e = assertThrows(IOException::class.java) { NinebotSession(route(remote = null), p, size, {}).start() }
        assertTrue(e.message!!.contains("仪表地址"))
    }

    @Test fun defaultsMatchCarWithin() {
        val d = NinebotParams(NinebotParams.Mode.H264_RTP)
        assertEquals(5012, d.videoPort); assertEquals(5013, d.controlPort)
        assertEquals(5012, d.remoteVideoPort); assertEquals(5013, d.remoteControlPort)
        assertEquals(false, d.repeatKeyFrames)
        assertEquals(3_000L, d.kcpNegotiateMs)
    }
}
