// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.kovetcp

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 凯越 TCP 的假仪表：在回环上开控制口和视频口（系统分配的空闲端口，传进参数），
 * 按 CarWithin `Kove450RRConnection` 的时序核对手机发的报文、回 OK 和事件。没有实车，这是这两款车唯一的验证。
 */
class KoveTcpLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    private val landscape = ClusterProtocol.VideoSize(640, 352)
    private val portrait = ClusterProtocol.VideoSize(592, 800)
    private val ok = hex("4F 4B 80 02 60 01 80 02 60 01 1E D0 07")
    private val sample = hex("00 00 00 01 27 4D 00 1E AB 40 50 16 C8 00 00 00 01 28 EE 3C 80 00 00 00 01 65 88")

    private fun hex(s: String) = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun route(remote: Inet4Address? = loopback) = ClusterRoute("lo0", loopback, remote, "测试")

    /** CarWithin `koveHard` 的参数（与 Vehicles.KOVE_800X_HARD 相同，只缩短等待）。 */
    private fun hard(base: KoveTcpParams) = base.copy(
        activate = true, okCheck = KoveTcpParams.OkCheck.NONZERO_SIZE, packing = KoveTcpParams.Packing.WHOLE_ACCESS_UNIT,
        sizeReportMs = null, sizeReportFrames = 30,
    )

    private inner class Dash : AutoCloseable {
        private val controlServer = ServerSocket(0, 1, loopback).apply { soTimeout = 3000 }
        private val videoServer = ServerSocket(0, 1, loopback).apply { soTimeout = 3000 }
        lateinit var control: Socket
        lateinit var video: Socket
        val controlIn get() = DataInputStream(control.getInputStream())
        val videoIn by lazy { DataInputStream(video.getInputStream()) }

        fun params(base: KoveTcpParams = KoveTcpParams()) = base.copy(controlPort = controlServer.localPort, videoPort = videoServer.localPort)

        /** 先等控制口、再等视频口（手机的连接顺序）。 */
        fun accept(): Dash {
            control = controlServer.accept().apply { soTimeout = 3000 }
            video = videoServer.accept().apply { soTimeout = 3000 }
            return this
        }
        fun readVideo(n: Int) = ByteArray(n).also { videoIn.readFully(it) }
        /** 读一个视频报文（12 字节头 + 载荷）。 */
        fun videoPacket(): ByteArray {
            val head = readVideo(12)
            val length = ByteBuffer.wrap(head, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            return head + readVideo(length)
        }
        /** 逐字节发（TCP 分片）。 */
        fun sendVideo(bytes: ByteArray, fragmented: Boolean = false) {
            val out = video.getOutputStream()
            if (fragmented) for (b in bytes) { out.write(byteArrayOf(b)); out.flush() } else out.write(bytes)
        }
        fun sendControl(bytes: ByteArray) = control.getOutputStream().write(bytes)
        fun eof(s: Socket): Boolean = try { s.getInputStream().read() == -1 } catch (_: IOException) { true }
        /** 控制口在 [ms] 内没收到任何字节。 */
        fun controlSilent(ms: Int): Boolean {
            control.soTimeout = ms
            return try { control.getInputStream().read(); false } catch (_: SocketTimeoutException) { true }
        }
        override fun close() {
            for (c in listOf(controlServer, videoServer)) runCatching { c.close() }
            if (this::control.isInitialized) runCatching { control.close() }
            if (this::video.isInitialized) runCatching { video.close() }
        }
    }

    private fun <T> background(block: () -> T) = FutureTask(block).also { Thread(it, "kove-test").start() }

    private fun event(json: String): ByteArray {
        val payload = json.toByteArray()
        return ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(0xaa.toByte()).put(0xbb.toByte()).put(0xcc.toByte()).put(0x0f.toByte()).putInt(0).putInt(payload.size).put(payload).array()
    }

    @Test fun perNalSessionHandshakesAndPushesWithFrameTimestamps() {
        Dash().use { dash ->
            var now = 10_000L
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(sizeReportMs = null)), landscape, {}, clock = { now })
            val started = background { session.start() }
            dash.accept()
            // 启动报文只发在视频口：短边、长边
            assertArrayEquals(hex("AA BB CC 04 00 00 00 00 04 00 00 00 60 01 80 02"), dash.readVideo(16))
            dash.sendVideo(ok, fragmented = true)
            assertEquals(landscape, started.get(3, TimeUnit.SECONDS))
            // 仪表的 JSON 事件照收不误
            dash.sendVideo(event("{\"fun\":\"status\"}"))

            session.sendFrame(sample)
            assertArrayEquals(KoveTcpFrames.perNal(sample, 0), dash.readVideo(KoveTcpFrames.perNal(sample, 0).size))
            now += 33
            session.sendFrame(sample)
            assertArrayEquals(KoveTcpFrames.perNal(sample, 33), dash.readVideo(KoveTcpFrames.perNal(sample, 33).size))
            // 曼岛二代：手机从不往控制口写
            assertTrue(dash.controlSilent(300))
            session.close()
            assertTrue(dash.eof(dash.video))
        }
    }

    @Test fun perNalSessionReportsSizePeriodically() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(sizeReportMs = 100)), landscape, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            dash.sendVideo(ok)
            started.get(3, TimeUnit.SECONDS)
            // 尺寸报文（长边、短边）按时间发，不依赖送帧；和视频报文共用一个写者、不交错
            val sender = background { repeat(20) { session.sendFrame(sample); Thread.sleep(10) } }
            var periodic = 0
            var nals = 0
            val deadline = System.currentTimeMillis() + 3000
            while ((periodic < 3 || nals < 60) && System.currentTimeMillis() < deadline) {
                val p = dash.videoPacket()
                assertArrayEquals(hex("AA BB CC"), p.copyOfRange(0, 3))
                when (p[3].toInt()) {
                    6 -> { assertArrayEquals(hex("80 02 60 01"), p.copyOfRange(12, 16)); periodic++ }
                    0 -> { assertArrayEquals(hex("00 00 00 01"), p.copyOfRange(16, 20)); nals++ }
                    else -> throw AssertionError("未知报文 ${p[3]}")
                }
            }
            sender.get(3, TimeUnit.SECONDS)
            assertTrue("周期尺寸报文 $periodic", periodic >= 3)
            assertEquals(60, nals)
            session.close()
        }
    }

    @Test fun wholeFrameSessionActivatesAndReportsSizeEveryThirtyFrames() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(hard(KoveTcpParams())), portrait, {}, clock = { 5_000L })
            val started = background { session.start() }
            dash.accept()
            // 控制口先收到 EY activate（大端）
            val head = ByteArray(10).also { dash.controlIn.readFully(it) }
            assertArrayEquals(hex("45 59 00 00 00 1D 00 00 00 00"), head)
            val json = ByteArray(29).also { dash.controlIn.readFully(it) }
            assertEquals("{\"fun\":\"activate\",\"type\":\"1\"}", String(json))
            // 启动报文：592、800
            assertArrayEquals(KoveTcpFrames.dimensions(4, 592, 800), dash.readVideo(16))
            assertArrayEquals(hex("50 02 20 03"), KoveTcpFrames.dimensions(4, 592, 800).copyOfRange(12, 16))
            // 整帧封装的仪表只要求前两个尺寸非 0
            dash.sendVideo(hex("4F 4B 50 02 20 03 00 00 00 00 00 00 00"))
            assertEquals(portrait, started.get(3, TimeUnit.SECONDS))
            repeat(30) { session.sendFrame(sample) }
            repeat(30) { assertArrayEquals(KoveTcpFrames.wholeAccessUnit(sample, 0), dash.videoPacket()) }
            // 第 30 帧之后：周期尺寸报文（长边、短边）= 800、592
            assertArrayEquals(KoveTcpFrames.dimensions(6, 800, 592), dash.videoPacket())
            assertArrayEquals(hex("20 03 50 02"), KoveTcpFrames.dimensions(6, 800, 592).copyOfRange(12, 16))
            session.close()
        }
    }

    @Test fun mismatchedOrZeroOkFails() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(), landscape, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            val bad = ok.clone().also { it[11] = (it[11].toInt() xor 1).toByte() } // 尾值 2000 → 2001
            dash.sendVideo(bad)
            val e = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(e.cause?.message, e.cause?.message!!.contains("不符"))
            assertTrue(dash.eof(dash.video))
        }
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(hard(KoveTcpParams())), portrait, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            dash.sendVideo(hex("4F 4B 00 00 20 03 00 00 00 00 00 00 00"))
            val e = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(e.cause?.message, e.cause?.message!!.contains("尺寸无效"))
        }
    }

    @Test fun okNeverArrivesTimesOut() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(negotiateTimeoutMs = 300)), landscape, {})
            val started = background { session.start() }
            dash.accept()
            val e = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(e.cause?.message, e.cause?.message!!.contains("未返回"))
            dash.readVideo(16)
            assertTrue(dash.eof(dash.video))
            assertTrue(dash.eof(dash.control))
        }
    }

    @Test fun clusterStopCommandEndsSession() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(sizeReportMs = null)), landscape, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            dash.sendVideo(ok)
            started.get(3, TimeUnit.SECONDS)
            val json = "{\"fun\":\"mirrorControl\",\"type\":\"0\"}".toByteArray()
            dash.sendControl(ByteBuffer.allocate(10 + json.size).put(0x45.toByte()).put(0x59.toByte()).putInt(json.size).putInt(0).put(json).array())
            // 仪表退出：两个口都被关掉，送帧抛出
            assertTrue(dash.eof(dash.control))
            val e = assertThrows(IOException::class.java) { session.sendFrame(sample) }
            assertTrue(e.message, e.message!!.contains("退出互联"))
            session.close()
        }
    }

    @Test fun badVideoEventEndsSession() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(sizeReportMs = null)), landscape, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            dash.sendVideo(ok)
            started.get(3, TimeUnit.SECONDS)
            dash.sendVideo(event("{"))
            assertTrue(dash.eof(dash.control))
            assertThrows(IOException::class.java) { session.sendFrame(sample) }
        }
    }

    @Test fun cancelWakesHandshakeWithoutSending() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(negotiateTimeoutMs = 10_000)), landscape, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            val t = System.nanoTime()
            session.cancel()
            assertThrows(ExecutionException::class.java) { started.get(2, TimeUnit.SECONDS) }
            assertTrue((System.nanoTime() - t) / 1_000_000 < 1500)
            // start 失败后关连接，之前没有多发任何东西
            assertTrue(dash.eof(dash.video))
            assertTrue(dash.eof(dash.control))
        }
    }

    @Test fun cancelStopsPeriodicReportsAndRejectsFrames() {
        Dash().use { dash ->
            val session = KoveTcpSession(route(), dash.params(KoveTcpParams(sizeReportMs = 50)), landscape, {})
            val started = background { session.start() }
            dash.accept()
            dash.readVideo(16)
            dash.sendVideo(ok)
            started.get(3, TimeUnit.SECONDS)
            session.cancel()
            assertThrows(IOException::class.java) { session.sendFrame(sample) }
            Thread.sleep(100)
            // cancel 不关连接、也不再发周期报文：读完已在路上的，之后视频口安静
            dash.video.soTimeout = 300
            var silent = false
            try { while (true) dash.videoPacket() } catch (_: SocketTimeoutException) { silent = true }
            assertTrue(silent)
            session.close()
            dash.video.soTimeout = 3000
            assertTrue(dash.eof(dash.video))
        }
    }

    @Test fun missingClusterAddressFailsImmediately() {
        val e = assertThrows(IOException::class.java) { KoveTcpSession(route(remote = null), KoveTcpParams(), landscape, {}).start() }
        assertTrue(e.message!!.contains("仪表地址"))
    }

    @Test fun refusedControlPortFails() {
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        assertThrows(IOException::class.java) {
            KoveTcpSession(route(), KoveTcpParams(controlPort = port, videoPort = port), landscape, {}).start()
        }
    }
}
