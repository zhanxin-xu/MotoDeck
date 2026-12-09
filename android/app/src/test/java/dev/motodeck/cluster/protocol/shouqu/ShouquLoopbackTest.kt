// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
//
// 假仪表的时序来自 CarWithin（xmz28，AGPL-3.0）：Tools/ShouquProtocolSmoke.swift（上游 4e2ebf2）。
package dev.motodeck.cluster.protocol.shouqu

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol.VideoSize
import dev.motodeck.cluster.protocol.pxc.PhoneInfo
import dev.motodeck.cluster.protocol.pxc.PxcFraming
import dev.motodeck.cluster.protocol.pxc.PxcIdentity
import dev.motodeck.cluster.protocol.pxc.PxcIdentityStore
import dev.motodeck.cluster.protocol.shouqu.ShouquParams.Mode
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 首驱的假仪表：在回环上收投屏请求、回连手机的各个端口，按 CarWithin iOS 冒烟测试的时序核对报文。
 * 端口整体错开（回环上不能占用真仪表端口）。没有实车，这是这几款车唯一的端到端验证。
 */
class ShouquLoopbackTest {
    private val lo = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val route = ClusterRoute("lo0", lo, lo, "测试")
    private val phone = PhoneInfo("Brand", "Model", "16", 1080, 2400)
    private val identity = PxcIdentity(KEYS, "phone-uuid-1")
    private val store = PxcIdentityStore { identity }

    private fun params(mode: Mode, heights: IntRange, base: Int, verify: Boolean = false) = ShouquParams(
        mode, heights, verify,
        helloPort = base, controlPort = base + 1, viewPort = base + 2, imagePort = base + 3, mediaPort = base + 4, videoPort = base + 5,
        helloRetryMs = 50,
    )

    private fun <T> background(block: () -> T) = FutureTask(block).also { Thread(it, "shouqu-test").start() }

    private fun dims(w: Int, h: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort(w.toShort()).putShort(h.toShort()).array()

    /** 一块假仪表。[sq] 时读手机回包不校验 tag（手机用固定 tag）。 */
    private inner class Dash(val p: ShouquParams) : AutoCloseable {
        val sq = p.mode == Mode.H264_PULL
        val hello = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(lo, p.helloPort)); soTimeout = 5000 }
        private val opened = ArrayList<Socket>()
        var proof = ""

        fun open(port: Int): Socket = Socket().also {
            it.connect(InetSocketAddress(lo, port), 2000)
            it.soTimeout = 5000
            opened.add(it)
        }

        fun acceptHello(status: Boolean = true) {
            hello.accept().use { s ->
                s.soTimeout = 5000
                assertEquals(0x70000010, ShouquFrames.readControl(s.getInputStream(), sq = false).command)
                // 回包分两段写，和冒烟测试一样
                val reply = ShouquFrames.control(false, 0x70000011, 0, "{\n \"status\": $status\n}")
                s.getOutputStream().write(reply, 0, 16)
                Thread.sleep(15)
                s.getOutputStream().write(reply, 16, reply.size - 16)
            }
        }

        fun send(s: Socket, command: Int, body: String? = null, id: Int = 77) =
            s.getOutputStream().write(ShouquFrames.control(false, command, id, body))

        fun read(s: Socket) = ShouquFrames.readControl(s.getInputStream(), sq)

        fun exchangeCaps(s: Socket, first: Boolean) {
            send(s, 0x10000)
            read(s).let { assertEquals(0x10001, it.command); assertEquals(if (sq) 0 else 77, it.id) }
            send(s, 0x10010, "{\"HUID\":\"fixture-shouqu-identity\",\"carModel\":\"fcm362k\",\"carConfig\":\"Plus\"}")
            if (first) assertEquals(0x70000020, read(s).command)
            val caps = read(s)
            assertEquals(0x10011, caps.command)
            assertEquals(if (sq) 0 else 77, caps.id)
            val info = JSONObject(caps.body)
            assertEquals("com.skymotor.wujie", info.getString("package"))
            assertEquals("phone-uuid-1", info.getString("phoneUUID"))
            proof = info.getString("encryptedHUID")
        }

        /** 投屏请求 → 两次控制连接 → 0x20000，返回正在用的控制连接。 */
        fun negotiateControl(): Socket {
            acceptHello()
            open(p.controlPort).use { exchangeCaps(it, true) }
            val ctl = open(p.controlPort)
            exchangeCaps(ctl, false)
            if (sq) {
                send(ctl, 0x103e0)
                assertArrayEquals(
                    byteArrayOf(0xe1.toByte(), 3, 1, 0, 16, 0, 0, 0, 0xe0.toByte(), 3, 1, 0, 77, 0, 0, 0),
                    PxcFraming.exact(ctl.getInputStream(), 16),
                )
            }
            send(ctl, 0x20000)
            assertEquals(0x20001, read(ctl).command)
            return ctl
        }

        /** 10711：报尺寸（带身份回显）、报视区、两种心跳。 */
        fun negotiateView(w: Int, h: Int, echo: String = proof) {
            val view = open(p.viewPort)
            val out = view.getOutputStream()
            val body = dims(w, h) + ByteArray(28) + echo.toByteArray(Charsets.US_ASCII)
            out.write(PxcFraming.auxiliary(0x10, 9, body))
            val ack = PxcFraming.readAuxiliary(view.getInputStream())
            assertEquals(0x11, ack.command)
            assertEquals(if (sq) 0 else 9, ack.token)
            assertArrayEquals(byteArrayOf(1, 0, 0, 0) + dims(w, h) + byteArrayOf(1, 0, 0, 0), ack.payload)
            val json = if (sq) "{\"screenPhysicsSize\":{\"physWidth\":\"0.00\",\"physHeight\":\"0.00\"},\"mirrorFeature\":0}"
            else "{\"viewAreaConfig\":{\"viewAreas\":[{\"width\":$w,\"height\":$h}]}}"
            out.write(PxcFraming.auxiliary(0x60, 0, json.toByteArray()))
            val config = PxcFraming.readAuxiliary(view.getInputStream())
            assertEquals(0x61, config.command)
            assertEquals(ShouquFrames.VIEW_OK, String(config.payload))
            for (c in intArrayOf(0x40, 0x70)) {
                out.write(PxcFraming.auxiliary(c, 0, null))
                val pong = PxcFraming.readAuxiliary(view.getInputStream())
                assertEquals(c + 1, pong.command)
                assertEquals(0, pong.payload.size)
            }
        }

        fun poll(image: Socket): ByteArray? {
            image.getOutputStream().write(byteArrayOf(0x72, 0, 0, 0, 0, 0, 0, 0))
            val n = ByteBuffer.wrap(PxcFraming.exact(image.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
            return if (n == 0) null else PxcFraming.exact(image.getInputStream(), n)
        }

        override fun close() {
            opened.forEach { runCatching { it.close() } }
            hello.close()
        }
    }

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
    private val h264 = byteArrayOf(0, 0, 0, 1, 0x65, 0xaa.toByte())

    @Test fun fourInchJpegVerifiesIdentityAndServesPolledFrames() {
        val p = params(Mode.JPEG_PULL, 208..208, 54_000, verify = true)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(480, 208), store, phone, {})
            val started = background { session.start() }
            val ctl = dash.negotiateControl()
            dash.negotiateView(480, 208)
            val image = dash.open(p.imagePort)
            assertEquals(VideoSize(480, 208), started.get(5, TimeUnit.SECONDS))

            assertEquals(null, dash.poll(image))
            session.sendFrame(jpeg)
            assertArrayEquals(jpeg, dash.poll(image))
            assertEquals("新帧拿走后再拉是空", null, dash.poll(image))
            session.sendFrame(jpeg.clone())
            assertEquals("同一张不重复给", null, dash.poll(image))
            Thread.sleep(1100)
            assertArrayEquals("画面不变时 1 秒后再给一次", jpeg, dash.poll(image))
            assertEquals(null, dash.poll(image))
            // 超过 40KB 的帧仪表收不下，不换
            session.sendFrame(byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(ShouquFrames.MAX_JPEG_BYTES) + byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
            assertEquals(null, dash.poll(image))
            // 仪表换一条拉帧连接：先拿到最近一帧
            val replacement = dash.open(p.imagePort)
            assertArrayEquals(jpeg, dash.poll(replacement))

            // 初始化消息和每秒心跳都到了
            val seen = HashSet<Int>()
            val deadline = System.currentTimeMillis() + 4000
            while (System.currentTimeMillis() < deadline && !seen.containsAll(listOf(0x204c0, 0x20490, 0x20020, 0x20210, 0x201e0, 0x200e0, 0x70000000)))
                seen.add(dash.read(ctl).command)
            assertTrue(seen.toString(), seen.containsAll(listOf(0x204c0, 0x20490, 0x20020, 0x20210, 0x201e0, 0x200e0, 0x70000000)))
            session.close()
        }
    }

    @Test fun fourInchRejectsAWrongIdentityEcho() {
        val p = params(Mode.JPEG_PULL, 208..208, 54_100, verify = true)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(480, 208), store, phone, {})
            val started = background { session.start() }
            dash.negotiateControl()
            val other = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val forged = ShouquFrames.phoneInfo("fixture-shouqu-identity", other, "x", phone, 0).getString("encryptedHUID")
            runCatching { dash.negotiateView(480, 208, echo = forged) }
            val e = assertThrows(ExecutionException::class.java) { started.get(5, TimeUnit.SECONDS) }
            assertTrue(e.cause.toString(), e.cause!!.message!!.contains("身份"))
        }
    }

    @Test fun fiveInchSqUsesFixedTagsAndHandsOverH264() {
        val p = params(Mode.H264_PULL, 432..432, 54_200)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(800, 432), store, phone, {})
            val started = background { session.start() }
            dash.negotiateControl()
            dash.negotiateView(800, 432)
            val image = dash.open(p.imagePort)
            assertEquals(VideoSize(800, 432), started.get(5, TimeUnit.SECONDS))
            session.sendFrame(h264)
            assertArrayEquals(h264, dash.poll(image))
            assertEquals(null, dash.poll(image))
            // 3 字节起始码补成 4 字节
            session.sendFrame(byteArrayOf(0, 0, 1, 0x41, 1))
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x41, 1), dash.poll(image))
            session.close()
        }
    }

    @Test fun fiveInchSqRejectsAnUnexpectedSize() {
        val p = params(Mode.H264_PULL, 432..432, 54_300)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(800, 432), store, phone, {})
            val started = background { session.start() }
            dash.negotiateControl()
            runCatching { dash.negotiateView(800, 480) }
            val e = assertThrows(ExecutionException::class.java) { started.get(5, TimeUnit.SECONDS) }
            assertTrue(e.cause!!.message!!, e.cause!!.message!!.contains("800×480"))
        }
    }

    @Test fun fiveInchJpegTakesTheReportedHeight() {
        val p = params(Mode.JPEG_PULL, 400..480, 54_400)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(800, 480), store, phone, {})
            val started = background { session.start() }
            dash.negotiateControl()
            // 不核对身份：回显随便填
            dash.negotiateView(800, 432, echo = "")
            dash.open(p.imagePort)
            assertEquals(VideoSize(800, 432), started.get(5, TimeUnit.SECONDS))
            session.close()
        }
    }

    @Test fun sixPointTwoInchNegotiatesMediaAndPushesFrames() {
        for ((base, reported) in listOf(54_500 to 512, 54_600 to 544)) {
            val p = params(Mode.H264_PUSH, 480..576, base)
            Dash(p).use { dash ->
                val session = ShouquSession(route, p, VideoSize(1024, 512), store, phone, {})
                val started = background { session.start() }
                dash.negotiateControl()
                val media = dash.open(p.mediaPort)
                media.getOutputStream().write(PxcFraming.auxiliary(16, 33, dims(1024, reported)))
                val config = PxcFraming.readAuxiliary(media.getInputStream())
                assertEquals(17, config.command); assertEquals(33, config.token)
                assertArrayEquals(byteArrayOf(2, 0, 0, 0) + dims(1024, reported) + byteArrayOf(0), config.payload)
                media.getOutputStream().write(PxcFraming.auxiliary(112, 34, null))
                assertEquals(113, PxcFraming.readAuxiliary(media.getInputStream()).command)
                val video = dash.open(p.videoPort)
                assertEquals(VideoSize(1024, reported), started.get(5, TimeUnit.SECONDS))
                session.sendFrame(h264)
                val n = ByteBuffer.wrap(PxcFraming.exact(video.getInputStream(), 4)).order(ByteOrder.LITTLE_ENDIAN).int
                assertEquals(h264.size, n)
                assertArrayEquals(h264, PxcFraming.exact(video.getInputStream(), n))
                session.close()
            }
        }
    }

    @Test fun rejectedHelloFails() {
        val p = params(Mode.JPEG_PULL, 208..208, 54_700)
        Dash(p).use { dash ->
            val started = background { ShouquSession(route, p, VideoSize(480, 208), store, phone, {}).start() }
            dash.acceptHello(status = false)
            val e = assertThrows(ExecutionException::class.java) { started.get(5, TimeUnit.SECONDS) }
            assertTrue(e.cause!!.message!!.contains("未接受"))
        }
    }

    @Test fun nothingListeningGivesUpAfterFourTries() {
        val p = params(Mode.JPEG_PULL, 208..208, 54_800)
        assertThrows(ConnectException::class.java) { ShouquSession(route, p, VideoSize(480, 208), store, phone, {}).start() }
    }

    @Test fun dashboardThatNeverCallsBackTimesOut() {
        val p = params(Mode.JPEG_PULL, 208..208, 54_900).copy(readyTimeoutMs = 500)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(480, 208), store, phone, {})
            val started = background { session.start() }
            dash.acceptHello()
            val e = assertThrows(ExecutionException::class.java) { started.get(5, TimeUnit.SECONDS) }
            assertTrue(e.cause is SocketTimeoutException)
            session.close()
        }
    }

    @Test fun cancelWakesAnUnfinishedHandshake() {
        val p = params(Mode.JPEG_PULL, 208..208, 55_000)
        Dash(p).use { dash ->
            val session = ShouquSession(route, p, VideoSize(480, 208), store, phone, {})
            val started = background { session.start() }
            dash.acceptHello()
            Thread.sleep(100)
            val began = System.nanoTime()
            session.cancel()
            assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
            assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(2))
            assertThrows(IOException::class.java) { session.sendFrame(jpeg) }
        }
    }

    @Test fun needsTheDashboardAddress() {
        val p = params(Mode.JPEG_PULL, 208..208, 55_100)
        val e = assertThrows(IOException::class.java) {
            ShouquSession(route.copy(remote = null), p, VideoSize(480, 208), store, phone, {}).start()
        }
        assertTrue(e.message!!.contains("仪表地址"))
    }

    @Test fun defaultsMatchCarWithin() {
        val d = ShouquParams(Mode.JPEG_PULL, 208..208)
        assertEquals(listOf(10930, 10922, 10711, 10710, 10921, 10920), listOf(d.helloPort, d.controlPort, d.viewPort, d.imagePort, d.mediaPort, d.videoPort))
        assertEquals(20_000L, d.readyTimeoutMs)
        assertEquals(4, d.helloAttempts)
        assertEquals(1_200L, d.helloRetryMs)
        assertEquals(1_000L, d.jpegRefreshMs)
        assertEquals(40 * 1024, ShouquFrames.MAX_JPEG_BYTES)
    }

    private companion object {
        /** 生成一次就够（2048 位 RSA 生成较慢）。 */
        val KEYS = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    }
}
