// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 XuZhanXin and MotoDeck contributors
package dev.motodeck.cluster.protocol.leqi

import dev.motodeck.cluster.link.ClusterRoute
import dev.motodeck.cluster.protocol.ClusterProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/**
 * 乐骑机车的假仪表：按仪表蓝牙特征的四种组合（控制口有无 × 视频 TCP / UDP）在回环上开口，
 * 核对手机发的开始投屏、尺寸报文和视频报文，回 OK。没有实车，这是乐骑机车通用唯一的验证。
 */
class LeqiLoopbackTest {
    private val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    /** 手机屏幕 1200×2670：开始投屏发 1150、2560，尺寸报文发 2670、1200。 */
    private val phone = ClusterProtocol.VideoSize(1200, 2670)
    private val start = hex("AA BB CC 04 00 00 00 00 04 00 00 00 7E 04 00 0A")
    private val size = hex("AA BB CC 06 00 00 00 00 04 00 00 00 6E 0A B0 04")
    /** 竖屏 470×1024，横屏 1024×470，30fps，2000kbps。 */
    private val ok = hex("4F 4B D6 01 00 04 00 04 D6 01 1E D0 07")
    private val sps = hex("00 00 00 01 67 42 C0 1E 8C 8D")
    private val pps = hex("00 00 00 01 68 CE 3C 80")
    private val idr = hex("00 00 00 01 65 88 84 00")

    private fun hex(s: String) = s.split(" ").filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()
    private fun route(vararg features: String) = ClusterRoute("lo0", loopback, loopback, "测试", features = features.toSet())
    private fun <T> background(block: () -> T) = FutureTask(block).also { Thread(it, "leqi-test").start() }

    /** 手机侧不用 11111（假仪表也在本机），其余照默认值，只缩短重发间隔；收到 OK 后的 0.5 秒另有测试。 */
    private fun params(control: Int, video: Int) = LeqiParams(
        controlPort = control, videoPort = video, udpLocalPort = 0,
        controlConnectTimeoutMs = 1_000, startResendMs = 150, okSettleMs = 0,
    )

    private class MemoryStore : LeqiSession.BufferStore {
        @Volatile var value = 0
        override fun load() = value
        override fun save(bytes: Int) { value = bytes }
    }

    private fun session(
        route: ClusterRoute, params: LeqiParams, log: (String) -> Unit = {},
        store: LeqiSession.BufferStore = MemoryStore(), clock: (() -> Long)? = null,
    ) = if (clock == null) LeqiSession(route, params, { phone }, store, log)
    else LeqiSession(route, params, { phone }, store, log, clock = clock)

    private fun packet(input: DataInputStream): ByteArray {
        val head = ByteArray(12).also { input.readFully(it) }
        val length = ByteBuffer.wrap(head, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return head + ByteArray(length).also { input.readFully(it) }
    }

    private fun ey(json: String): ByteArray {
        val payload = json.toByteArray()
        return ByteBuffer.allocate(10 + payload.size).put(0x45).put(0x59).putInt(payload.size).putInt(0).put(payload).array()
    }

    /** 读完对端已发出的字节，最后看到连接关闭。 */
    private fun eof(s: Socket): Boolean = try {
        s.soTimeout = 3000
        val buffer = ByteArray(4096)
        while (s.getInputStream().read(buffer) >= 0) Unit
        true
    } catch (_: SocketTimeoutException) {
        false
    } catch (_: IOException) {
        true
    }

    /** 尺寸报文由单独的线程在第一帧时发，和视频报文的先后不固定：分开核对。编码器的一段输出原样一个报文。 */
    private fun assertFirstFrame(packets: List<ByteArray>, frame: ByteArray, ms: Long) {
        assertEquals(2, packets.size)
        assertEquals(1, packets.count { it.contentEquals(size) })
        assertArrayEquals(LeqiFrames.video(frame, ms), packets.single { !it.contentEquals(size) })
    }

    private fun isSize(packet: ByteArray) = packet[3] == 0x06.toByte()

    @Test fun controlAndTcpVideoHandshakeResendsStartAndPushes() {
        ServerSocket(0, 1, loopback).use { controlServer ->
            ServerSocket(0, 1, loopback).use { videoServer ->
                controlServer.soTimeout = 3000
                videoServer.soTimeout = 3000
                var now = 10_000L
                val session = session(
                    route("aaa9", "aaaa"), params(controlServer.localPort, videoServer.localPort), clock = { now },
                ).also { assertEquals(LeqiFrames.Transport(control = true, tcpVideo = true), it.transport) }
                // 冻结的时钟只用来核对时间戳；重发间隔另用真实时钟的会话测
                val started = background { session.start() }
                val control = controlServer.accept()
                val video = videoServer.accept().apply { soTimeout = 3000 }
                val input = DataInputStream(video.getInputStream())
                assertArrayEquals(start, packet(input))
                // 控制口：EY 事件照收，开头不是 EY 的字节跳过
                control.getOutputStream().write(hex("00 00") + ey("{\"fun\":\"funSwitch\",\"data\":[]}"))
                // 非 OK 的回包忽略，OK 分两段到
                video.getOutputStream().write(hex("AA BB CC 0F 00 00 00 00 00 00 00 00 00"))
                video.getOutputStream().write(ok.copyOf(5))
                video.getOutputStream().write(ok.copyOfRange(5, ok.size))
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))

                now += 40
                session.sendFrame(sps + pps + idr)
                assertFirstFrame(List(2) { packet(input) }, sps + pps + idr, 40)
                now += 33
                session.sendFrame(idr)
                assertArrayEquals(LeqiFrames.video(idr, 73), packet(input))
                // 控制口只收不发
                control.soTimeout = 200
                assertThrows(SocketTimeoutException::class.java) { control.getInputStream().read() }
                // 控制口断了只是不再读，投屏照常
                control.close()
                Thread.sleep(200)
                now += 33
                session.sendFrame(idr)
                assertArrayEquals(LeqiFrames.video(idr, 106), packet(input))
                // 仪表关了视频口：断开，交给会话从头重连（不是 Fatal）
                video.close()
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline) {
                    try { session.sendFrame(idr); Thread.sleep(20) } catch (_: IOException) { break }
                }
                val error = assertThrows(IOException::class.java) { session.sendFrame(idr) }
                assertFalse(generateSequence<Throwable>(error) { it.cause }.any { it is ClusterProtocol.Fatal })
                session.close()
            }
        }
    }

    @Test fun startIsResentEverySecondUntilOk() {
        ServerSocket(0, 1, loopback).use { videoServer ->
            videoServer.soTimeout = 3000
            val session = session(route("aaaa"), params(1, videoServer.localPort))
            val started = background { session.start() }
            val video = videoServer.accept().apply { soTimeout = 3000 }
            val input = DataInputStream(video.getInputStream())
            val first = System.nanoTime()
            repeat(3) { assertArrayEquals(start, packet(input)) }
            assertTrue((System.nanoTime() - first) / 1_000_000 >= 2 * 150 - 50)
            video.getOutputStream().write(ok)
            assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
            session.close()
            assertTrue(eof(video))
        }
    }

    @Test fun everyOkRestartsTheEncoderHalfASecondLater() {
        ServerSocket(0, 1, loopback).use { videoServer ->
            videoServer.soTimeout = 3000
            val firstOk = java.util.concurrent.CountDownLatch(1)
            val session = LeqiSession(
                route("aaaa"), params(1, videoServer.localPort).copy(okSettleMs = 500), { phone }, MemoryStore(), {},
                onFirstOk = { firstOk.countDown() },
            )
            val started = background { session.start() }
            val video = videoServer.accept().apply { soTimeout = 3000 }
            assertArrayEquals(start, packet(DataInputStream(video.getInputStream())))
            val okAt = System.nanoTime()
            video.getOutputStream().write(ok)
            // 第一个 OK 一到就通知连接层（不等 0.5 秒后开始编码）
            assertTrue(firstOk.await(400, TimeUnit.MILLISECONDS))
            assertFalse(started.isDone)
            assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
            assertTrue((System.nanoTime() - okAt) / 1_000_000 >= 450)
            assertEquals(null, session.restartWanted())
            // 第二次 OK：0.5 秒后要求按新参数重建编码器，取走一次就清掉
            val againAt = System.nanoTime()
            video.getOutputStream().write(hex("4F 4B 00 02 00 01 00 02 00 01 0F D0 07"))
            var restart: ClusterProtocol.VideoSize? = null
            while (restart == null && (System.nanoTime() - againAt) / 1_000_000 < 3000) {
                restart = session.restartWanted()
                if (restart == null) Thread.sleep(20)
            }
            assertEquals(ClusterProtocol.VideoSize(512, 256, 15), restart)
            assertTrue((System.nanoTime() - againAt) / 1_000_000 >= 450)
            assertEquals(null, session.restartWanted())
            // 连着两个 OK：按收到的顺序各重建一次，不会互相覆盖
            video.getOutputStream().write(hex("4F 4B 00 02 00 01 00 02 00 01 0F D0 07") + ok)
            Thread.sleep(700)
            assertEquals(ClusterProtocol.VideoSize(512, 256, 15), session.restartWanted())
            assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), session.restartWanted())
            assertEquals(null, session.restartWanted())
            // 不出帧时编码循环也能从这里得知视频口断了
            video.close()
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline) {
                try { session.restartWanted(); Thread.sleep(20) } catch (_: IOException) { break }
            }
            assertThrows(IOException::class.java) { session.restartWanted() }
            session.close()
        }
    }

    @Test fun tcpVideoWithoutControlPortNeverDialsIt() {
        ServerSocket(0, 1, loopback).use { controlServer ->
            ServerSocket(0, 1, loopback).use { videoServer ->
                controlServer.soTimeout = 300
                videoServer.soTimeout = 3000
                val session = session(route("aaaa"), params(controlServer.localPort, videoServer.localPort))
                val started = background { session.start() }
                val video = videoServer.accept()
                assertArrayEquals(start, packet(DataInputStream(video.getInputStream())))
                video.getOutputStream().write(ok)
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
                assertThrows(SocketTimeoutException::class.java) { controlServer.accept() }
                session.close()
            }
        }
    }

    /** 乐骑机车按 OK 的横屏宽高和帧率建编码器，这些值不可用时它会出错：这里结束会话。 */
    @Test fun unusableOkEndsTheSession() {
        for (reply in listOf(
            "4F 4B D6 01 00 04 00 00 00 00 1E D0 07", // 横屏尺寸为 0
            "4F 4B D6 01 00 04 00 04 D6 01 00 D0 07", // 帧率 0
        )) {
            ServerSocket(0, 1, loopback).use { videoServer ->
                videoServer.soTimeout = 3000
                val session = session(route("aaaa"), params(1, videoServer.localPort))
                val started = background { session.start() }
                val video = videoServer.accept()
                assertArrayEquals(start, packet(DataInputStream(video.getInputStream())))
                video.getOutputStream().write(hex(reply))
                val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
                assertTrue(error.cause is ClusterProtocol.Fatal)
                assertTrue(eof(video))
            }
        }
    }

    @Test fun udpLocalPortInUseEndsTheSession() {
        DatagramSocket(InetSocketAddress(0)).use { taken ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
                val session = session(route(), params(1, dash.localPort).copy(udpLocalPort = taken.localPort))
                val error = assertThrows(ClusterProtocol.Fatal::class.java) { session.start() }
                assertTrue(error.message!!.contains("被占用"))
            }
        }
    }

    @Test fun udpVideoWithControlPort() {
        ServerSocket(0, 1, loopback).use { controlServer ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
                controlServer.soTimeout = 3000
                dash.soTimeout = 3000
                var now = 5_000L
                val session = session(route("aaa9"), params(controlServer.localPort, dash.localPort), clock = { now })
                val started = background { session.start() }
                val control = controlServer.accept()
                val first = receive(dash)
                assertArrayEquals(start, first.second)
                // 仪表按来源地址回 OK
                dash.send(DatagramPacket(ok, ok.size, first.first))
                assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
                now += 20
                session.sendFrame(idr)
                assertFirstFrame(List(2) { receive(dash).second }, idr, 20)
                // 超过 UDP 上限的一段发不出去：和乐骑机车一样断开，交给会话从头重连（不是 Fatal）
                session.sendFrame(byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(70_000))
                val deadline = System.currentTimeMillis() + 3000
                while (System.currentTimeMillis() < deadline) {
                    try { session.sendFrame(idr); Thread.sleep(20) } catch (_: IOException) { break }
                }
                val error = assertThrows(IOException::class.java) { session.sendFrame(idr) }
                assertFalse(generateSequence<Throwable>(error) { it.cause }.any { it is ClusterProtocol.Fatal })
                assertTrue(eof(control))
                session.close()
            }
        }
    }

    @Test fun udpVideoOnly() {
        DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
            dash.soTimeout = 3000
            val session = session(route(), params(1, dash.localPort))
            assertEquals(LeqiFrames.Transport(control = false, tcpVideo = false), session.transport)
            val started = background { session.start() }
            val first = receive(dash)
            assertArrayEquals(start, first.second)
            // 短于 12 字节的回包丢掉
            dash.send(DatagramPacket(ok, 11, first.first))
            val again = receive(dash)
            assertArrayEquals(start, again.second)
            dash.send(DatagramPacket(ok, ok.size, again.first))
            assertEquals(ClusterProtocol.VideoSize(1024, 470, 30), started.get(3, TimeUnit.SECONDS))
            session.close()
        }
    }

    /** 12 字节的 OK 读不到帧率之后的码率，乐骑机车会出错：这里结束会话。 */
    @Test fun twelveByteOkEndsTheSession() {
        DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
            dash.soTimeout = 3000
            val session = session(route(), params(1, dash.localPort))
            val started = background { session.start() }
            val first = receive(dash)
            dash.send(DatagramPacket(ok, 12, first.first))
            val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(error.cause is ClusterProtocol.Fatal)
            assertTrue(error.cause!!.message!!.contains("不完整"))
        }
    }

    /** 没有 OK 就一直每秒重发，不设上限；停止投屏才结束。 */
    @Test fun withoutOkOnlyCancelStopsTheHandshake() {
        DatagramSocket(InetSocketAddress(loopback, 0)).use { dash ->
            dash.soTimeout = 3000
            val session = session(route(), params(1, dash.localPort))
            val started = background { session.start() }
            repeat(5) { assertArrayEquals(start, receive(dash).second) }
            assertFalse(started.isDone)
            session.cancel()
            val error = assertThrows(ExecutionException::class.java) { started.get(3, TimeUnit.SECONDS) }
            assertTrue(error.cause is IOException)
        }
    }

    /** 队列超过 30 包就进入积压，只放行带 IDR 的报文，放行一个才解除。 */
    @Test fun backlogDropsUntilAnIdr() {
        ServerSocket().use { videoServer ->
            videoServer.receiveBufferSize = 4096
            videoServer.bind(InetSocketAddress(loopback, 0), 1)
            videoServer.soTimeout = 3000
            val session = session(route("aaaa"), params(1, videoServer.localPort).copy(socketBufferBytes = 4096))
            val started = background { session.start() }
            val video = videoServer.accept().apply { soTimeout = 5000 }
            val input = DataInputStream(video.getInputStream())
            assertArrayEquals(start, packet(input))
            video.getOutputStream().write(ok)
            started.get(3, TimeUnit.SECONDS)
            // 仪表不读：发送线程卡在第一、二个大报文上，后面的排在队列里
            fun slice(index: Int) = byteArrayOf(0, 0, 0, 1, 0x41, index.toByte()) + ByteArray(200_000)
            repeat(40) { session.sendFrame(slice(it)) }
            session.sendFrame(idr)
            session.sendFrame(slice(99))
            val received = mutableListOf<ByteArray>()
            while (received.lastOrNull()?.let { it.size > 20 && it[20] == 0x65.toByte() } != true) {
                packet(input).let { if (!isSize(it)) received += it }
            }
            // 放行 IDR 时队列仍超过 30 包，紧接着的 99 号又进入积压；之后队列读空了也要等下一个 IDR 才恢复
            fun next(): ByteArray { var p = packet(input); while (isSize(p)) p = packet(input); return p }
            session.sendFrame(slice(77))
            session.sendFrame(idr)
            session.sendFrame(slice(78))
            assertArrayEquals(idr, next().let { it.copyOfRange(16, it.size) })
            assertEquals(78, next()[21].toInt())
            // 视频报文头 16 字节，之后是起始码和 NAL
            val slices = received.takeWhile { it[20] == 0x41.toByte() }.map { it[21].toInt() }
            assertEquals(slices.indices.toList(), slices)
            assertTrue(slices.size in 30..39)
            assertArrayEquals(idr, received[slices.size].copyOfRange(16, received[slices.size].size))
            assertEquals(slices.size + 1, received.size)
            session.close()
        }
    }

    /** 头 60 个报文总长 × 3 记下来，下次 TCP 视频口用作缓冲区。 */
    @Test fun firstSixtyPacketsSizeTheNextTcpBuffer() {
        val store = MemoryStore()
        ServerSocket(0, 1, loopback).use { videoServer ->
            videoServer.soTimeout = 3000
            val logs = mutableListOf<String>()
            // 积压上限调大：70 帧一口气排进队列，机器慢时会进入积压，第一帧后立刻上报的尺寸报文（不带 IDR）被丢掉，
            // 但它已计入「头 60 个报文」，收到的报文和记下的总长就对不上（CI 上偶发）。本测试只验证取样规则
            val session = session(route("aaaa"), params(1, videoServer.localPort).copy(backlogLimit = 1_000), { synchronized(logs) { logs += it } }, store)
            val started = background { session.start() }
            val video = videoServer.accept().apply { soTimeout = 3000 }
            val input = DataInputStream(video.getInputStream())
            val packets = mutableListOf(packet(input))
            video.getOutputStream().write(ok)
            started.get(3, TimeUnit.SECONDS)
            assertTrue(synchronized(logs) { logs.any { "缓冲区 ${512 * 1024} 字节" in it } })
            repeat(70) { session.sendFrame(idr + ByteArray(it)) }
            while (packets.size < 60) packets += packet(input)
            assertEquals(packets.sumOf { it.size } * 3, store.value)
            session.close()
        }
        ServerSocket(0, 1, loopback).use { videoServer ->
            videoServer.soTimeout = 3000
            val logs = mutableListOf<String>()
            val session = session(route("aaaa"), params(1, videoServer.localPort), { synchronized(logs) { logs += it } }, store)
            val started = background { session.start() }
            videoServer.accept().use { video ->
                video.getOutputStream().write(ok)
                started.get(3, TimeUnit.SECONDS)
            }
            assertTrue(synchronized(logs) { logs.any { "缓冲区 ${store.value} 字节" in it } })
            session.close()
        }
    }

    @Test fun controlPortRefusedGivesUpAfterTheConfiguredAttempts() {
        val closedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        var attempts = 0
        val session = session(
            route("aaa9", "aaaa"), params(closedPort, closedPort).copy(controlAttempts = 3),
            { if ("控制口第" in it) attempts++ },
        )
        val error = assertThrows(ClusterProtocol.Fatal::class.java) { session.start() }
        assertTrue(error.message!!.contains("重启仪表"))
        assertEquals(3, attempts)
    }

    private fun receive(socket: DatagramSocket): Pair<java.net.SocketAddress, ByteArray> {
        val buffer = ByteArray(70_000)
        val packet = DatagramPacket(buffer, buffer.size)
        socket.receive(packet)
        return packet.socketAddress to buffer.copyOf(packet.length)
    }
}
